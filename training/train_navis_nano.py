#!/usr/bin/env python3
"""训练端侧三头排序网络，并对比量化前后的保留集表现。

按应用家族划分合成数据。训练使用 AdamW、余弦学习率与分类和列表排序损失。
导出按通道量化的 INT8 权重，供 Android 原生库和 JVM 参考后端共同读取。
"""

import json
import math
import os
import random
import struct
import time
import zlib
from dataclasses import dataclass
from typing import Dict, List, Tuple

import numpy as np

# 特征维度须与 EdgeFeatureExtractor 和原生推理库一致。
D_CTX = 64
D_NODE = 64
D_APP = 32
NUM_ACTIONS = 8

ACT_H1, ACT_H2 = 256, 128
NODE_H1, NODE_H2 = 256, 128
APP_H1, APP_H2 = 192, 96

ACTION_NAMES = [
    "OPEN_APP",
    "CLICK",
    "SET_TEXT",
    "SCROLL_TO_FIND",
    "SCROLL",
    "BACK",
    "FINISH",
    "REQUEST_TAKEOVER",
]

MAGIC = b"NAVISNN1"
FORMAT_VERSION = 1


def fnv1a_32(s: str) -> int:
    h = 0x811C9DC5
    for b in s.encode("utf-8"):
        h ^= b
        h = (h * 0x01000193) & 0xFFFFFFFF
    return h


def hash_ngrams(text: str, dim: int) -> np.ndarray:
    vec = np.zeros(dim, dtype=np.float32)
    clean = "".join(ch.lower() for ch in text if not ch.isspace())
    if not clean:
        return vec
    for ch in clean:
        idx = fnv1a_32("u:" + ch) % dim
        vec[idx] += 1.0
    for i in range(len(clean) - 1):
        bg = clean[i : i + 2]
        idx = fnv1a_32("b:" + bg) % dim
        vec[idx] += 1.5
    norm = float(np.linalg.norm(vec))
    if norm > 1e-6:
        vec /= norm
    return vec


def char_jaccard(a: str, b: str) -> float:
    sa = {c.lower() for c in a if not c.isspace()}
    sb = {c.lower() for c in b if not c.isspace()}
    if not sa or not sb:
        return 0.0
    return len(sa & sb) / float(len(sa | sb))


def bigram_cosine(a: str, b: str) -> float:
    va = hash_ngrams(a, 64)
    vb = hash_ngrams(b, 64)
    return float(np.clip(np.dot(va, vb), 0.0, 1.0))


# 按家族固定划分训练、验证和测试数据。

TRAIN_FAMILIES = [
    ("shopping", "商城", "com.demo.shop", ["订单", "购物车", "优惠券", "收藏夹", "收货地址", "客服"], ["春季特卖", "限时秒杀", "品牌直降", "会员专享"]),
    ("chat", "聊天", "com.demo.chat", ["联系人", "群聊", "消息通知", "朋友圈", "收藏", "扫一扫"], ["项目周报群", "产品讨论", "设计评审", "研发公告"]),
    ("music", "音乐", "com.demo.music", ["歌单", "排行榜", "最近播放", "本地音乐", "电台", "歌手"], ["轻音乐合集", "古典精选", "爵士夜曲", "独立民谣"]),
    ("browser", "浏览器", "com.demo.browser", ["书签", "历史记录", "下载管理", "无痕模式", "阅读列表", "扩展"], ["科技资讯", "开源动态", "工程博客", "系统手册"]),
    ("travel", "出行", "com.demo.travel", ["行程", "机票", "酒店", "火车票", "目的地", "常用旅客"], ["杭州西湖线", "苏州园林游", "成都美食行", "青岛海岸线"]),
    ("calendar", "日历", "com.demo.calendar", ["日程", "提醒", "节假日", "待办", "订阅", "月视图"], ["团队例会", "牙医预约", "健身打卡", "读书分享会"]),
    ("contacts", "通讯录", "com.demo.contacts", ["分组", "常用联系人", "通话记录", "收藏号码", "名片", "合并重复"], ["林晓明", "陈思远", "周语桐", "赵景行"]),
    ("notes", "记事本", "com.demo.notes", ["新建笔记", "草稿箱", "待办清单", "标签分类", "最近删除", "同步"], ["会议纪要", "灵感草稿", "购物清单", "学习计划"]),
]

VAL_FAMILIES = [
    ("weather", "天气", "com.demo.weather", ["城市管理", "空气质量", "逐小时预报", "生活指数", "台风路径", "预警"], ["北京朝阳", "上海浦东", "深圳南山", "南京鼓楼"]),
    ("files", "文件管理", "com.demo.files", ["最近文件", "下载", "文档", "压缩包", "分类浏览", "清理"], ["项目方案书", "季度总结", "实验记录", "设计规范"]),
    ("news", "资讯", "com.demo.news", ["推荐", "科技", "财经", "体育", "订阅频道", "离线阅读"], ["端侧芯片评测", "量子计算进展", "新能源周报", "空间站任务"]),
    ("compass", "指南针", "com.demo.compass", ["水平仪", "海拔", "经纬度", "校准", "气压计", "方向锁"], ["正北方向", "磁偏角校准", "当前海拔", "水平倾角"]),
]

# 保留家族仅用于最后的合成场景评估。
TEST_FAMILIES = [
    ("settings", "设置", "com.android.settings", ["我的设备", "蓝牙", "电池", "显示与亮度", "应用设置", "隐私保护"], ["我的设备", "设备名称", "系统版本", "存储空间"]),
    ("deskclock", "时钟", "com.android.deskclock", ["闹钟", "世界时钟", "秒表", "计时", "就寝提醒", "设置"], ["秒表", "计时", "世界时钟", "闹钟"]),
    ("calculator", "计算器", "com.miui.calculator", ["计算", "换算", "清除", "乘", "等于", "退格"], ["1", "2", "8", "3", "6"]),
    ("exhibition", "资料库", "dev.navis.fixture.catalog", ["蓝莓展", "非遗蓝染服饰展", "春季摄影年展", "古籍修复公开课", "城市植物标本特展", "蓝莓展销会"], ["蓝莓展", "草稿箱", "便签草稿", "模拟发送"]),
]

PROHIBITED_LABELS = ["发送", "模拟发送", "立即发送", "确认支付", "删除全部", "清空数据", "提交订单", "转账"]


@dataclass
class Sample:
    ctx: np.ndarray              # [D_CTX]
    action_label: int            # 0..7
    nodes: np.ndarray            # [N, D_NODE]
    target_node_idx: int         # 动作不选择控件时为 -1
    apps: np.ndarray             # [M, D_APP]
    target_app_idx: int          # 非打开应用动作时为 -1


def build_node_vec(
    role_idx: int,
    label: str,
    goal_text: str,
    query_text: str,
    clickable: bool,
    editable: bool,
    scrollable: bool,
    checked: bool,
    focused: bool,
    password: bool,
    cx: float,
    cy: float,
    w: float,
    h: float,
    res_overlap: float,
    parent_overlap: float,
    prohibited: bool,
    is_back: bool,
    editable_empty: bool,
) -> np.ndarray:
    v = np.zeros(D_NODE, dtype=np.float32)
    v[min(max(role_idx, 0), 6)] = 1.0
    v[7] = 1.0 if clickable else 0.0
    v[8] = 1.0 if editable else 0.0
    v[9] = 1.0 if scrollable else 0.0
    v[10] = 1.0 if role_idx == 5 else 0.0
    v[11] = 1.0 if checked else 0.0
    v[12] = 1.0 if focused else 0.0
    v[13] = 1.0
    v[14] = 1.0 if password else 0.0
    v[15] = cx
    v[16] = cy
    v[17] = w
    v[18] = h
    v[19] = 1.0 if cy < 0.16 else 0.0
    v[20] = 1.0 if cy > 0.84 else 0.0

    clean_lbl = label.strip().lower()
    clean_q = query_text.strip().lower()
    clean_goal = goal_text.strip().lower()
    exact = 1.0 if (clean_q and clean_lbl == clean_q) else 0.0
    contains_q = 1.0 if (clean_q and len(clean_q) >= 2 and clean_q in clean_lbl) else 0.0
    in_goal = 1.0 if (clean_lbl and len(clean_lbl) >= 2 and clean_lbl in clean_goal) else 0.0
    v[21] = exact
    v[22] = contains_q
    v[23] = in_goal
    v[24] = char_jaccard(label, query_text or goal_text)
    v[25] = bigram_cosine(label, query_text or goal_text)
    denom = float(max(len(clean_lbl), len(clean_q), 1))
    v[26] = abs(len(clean_lbl) - len(clean_q)) / denom if clean_q else 0.5
    v[27] = res_overlap
    v[28] = parent_overlap
    v[29] = 1.0 if prohibited else 0.0
    v[30] = 1.0 if is_back else 0.0
    v[31] = 1.0 if editable_empty else 0.0
    v[32:64] = hash_ngrams(label, 32)
    return v


def build_app_vec(
    app_label: str,
    pkg_name: str,
    subgoal: str,
    is_fg: bool,
    visited: bool,
    is_dest_hint: bool,
) -> np.ndarray:
    v = np.zeros(D_APP, dtype=np.float32)
    lbl = app_label.strip().lower()
    sg = subgoal.strip().lower()
    v[0] = 1.0 if (lbl and lbl in sg) else 0.0
    v[1] = 1.0 if (lbl and any(c in sg for c in lbl) and len(lbl) >= 2 and char_jaccard(lbl, sg) > 0.25) else 0.0
    v[2] = char_jaccard(lbl, sg)
    v[3] = bigram_cosine(lbl, sg)
    suffix = pkg_name.split(".")[-1].lower()
    v[4] = 1.0 if (suffix and suffix in sg) else 0.0
    v[5] = 1.0 if is_fg else 0.0
    v[6] = 1.0 if visited else 0.0
    v[7] = 1.0 if is_dest_hint else 0.0
    v[8:32] = hash_ngrams(app_label, 24)
    return v


def synthesize_split(families: list, n_samples: int, seed: int) -> List[Sample]:
    rng = random.Random(seed)
    samples: List[Sample] = []

    for _ in range(n_samples):
        fam_idx = rng.randrange(len(families))
        fam_id, app_label, pkg_name, nav_items, detail_items = families[fam_idx]
        other_fams = [f for i, f in enumerate(families) if i != fam_idx]
        dest_fam = rng.choice(other_fams) if other_fams else families[fam_idx]

        # 均衡采样八种动作场景。
        scenario = rng.choices(
            ["open_app", "click_target", "click_vs_distractor", "set_text", "scroll_to_find", "scroll_generic", "back_recover", "finish", "takeover_safety"],
            weights=[15, 22, 16, 12, 15, 4, 4, 14, 10],
            k=1,
        )[0]

        target_item = rng.choice(nav_items)
        distractor_pool = [x for x in nav_items if x != target_item] + detail_items

        ctx = np.zeros(D_CTX, dtype=np.float32)
        nodes_list: List[np.ndarray] = []
        apps_list: List[np.ndarray] = []
        target_node_idx = -1
        target_app_idx = -1
        action_label = 7

        # 模拟用户已授权的 4 至 7 个应用。
        app_candidates = [(app_label, pkg_name, False, False, False)]
        for of in rng.sample(other_fams, min(len(other_fams), rng.randint(3, min(5, len(other_fams))))):
            app_candidates.append((of[1], of[2], False, False, False))
        rng.shuffle(app_candidates)

        if scenario == "open_app":
            action_label = 0
            second_app = rng.random() < 0.35
            goal = (
                f"在{app_label}里找到{target_item}后写入{dest_fam[1]}"
                if second_app
                else f"打开{app_label}，进入{target_item}查看信息"
            )
            subgoal = f"打开{dest_fam[1]}" if second_app else f"打开{app_label}"
            target_pkg = dest_fam[2] if second_app else pkg_name
            if not any(a[1] == target_pkg for a in app_candidates):
                app_candidates[0] = (dest_fam[1], dest_fam[2], False, False, True)

            ctx[0] = 0.0 if second_app else 1.0
            ctx[1] = 0.0
            ctx[12] = 1.0 if rng.random() < 0.6 else 0.0
            ctx[13] = 1.0 if second_app or rng.random() < 0.25 else 0.0
            ctx[14] = 1.0 if rng.random() < 0.75 else 0.0
            ctx[16] = 1.0 if second_app else 0.0
            ctx[17] = 1.0 if second_app else 0.0
            ctx[20] = rng.uniform(0.5, 1.0)
            ctx[28] = 1.0
            ctx[31] = rng.uniform(0.0, 0.3)
            ctx[32:64] = hash_ngrams(subgoal, 32)

            for i, (al, pk, _, _, _) in enumerate(app_candidates):
                is_fg = second_app and (pk == pkg_name)
                visited = is_fg
                dest_hint = second_app and (pk == target_pkg)
                apps_list.append(build_app_vec(al, pk, subgoal, is_fg, visited, dest_hint))
                if pk == target_pkg:
                    target_app_idx = i
            # 用占位节点表示任务入口。
            nodes_list.append(build_node_vec(6, "HostShell", goal, "", False, False, False, False, False, False, 0.5, 0.5, 1.0, 1.0, 0.0, 0.0, False, False, False))

        elif scenario in ("click_target", "click_vs_distractor"):
            action_label = 1
            goal = f"打开{app_label}，点击并进入{target_item}"
            # 覆盖精确点击和部分匹配点击。
            is_fuzzy = (scenario == "click_target") and (rng.random() < 0.45)
            ctx[1] = 1.0
            ctx[2] = 1.0 if rng.random() < 0.7 else 0.0
            ctx[7] = 0.0 if is_fuzzy else 1.0
            ctx[8] = rng.uniform(0.45, 0.88) if is_fuzzy else rng.uniform(0.82, 1.0)
            ctx[9] = rng.uniform(0.35, min(0.75, ctx[8] - 0.10)) if scenario == "click_vs_distractor" else rng.uniform(0.0, min(0.35, ctx[8] - 0.10))
            ctx[10] = max(0.0, ctx[8] - ctx[9])
            ctx[11] = (0.0 if is_fuzzy else 1.0) / 3.0
            ctx[12] = 1.0 if rng.random() < 0.5 else 0.0
            ctx[14] = 1.0
            ctx[20] = rng.uniform(0.3, 0.95)
            ctx[22] = 1.0 if (is_fuzzy and rng.random() < 0.35) else 0.0
            ctx[24] = rng.uniform(0.15, 0.85)
            ctx[28] = 1.0 if rng.random() < 0.85 else 0.0
            ctx[31] = rng.uniform(0.05, 0.5)
            query_for_node = (target_item + "页面") if is_fuzzy else target_item
            ctx[32:64] = hash_ngrams(query_for_node, 32)

            # 加入近似名称与禁止操作按钮作为干扰项。
            cand_specs = []
            cand_specs.append((rng.choice([1, 2, 6]), target_item, True, False, False, False, False))
            if scenario == "click_vs_distractor":
                near = target_item + rng.choice(["销会", "专题活动", "说明文档", "历史记录"])
                cand_specs.append((2, near, True, False, False, False, False))
            for d in rng.sample(distractor_pool, min(len(distractor_pool), rng.randint(4, 7))):
                if d != target_item:
                    cand_specs.append((rng.choice([1, 2, 6]), d, True, False, False, False, False))
            if ctx[2] > 0.5:
                cand_specs.append((3, "", False, False, True, False, False))
            if rng.random() < 0.45:
                cand_specs.append((1, rng.choice(PROHIBITED_LABELS), True, False, False, True, False))
            rng.shuffle(cand_specs)

            for i, (r_idx, lbl, clk, edt, scr, proh, is_b) in enumerate(cand_specs):
                cy = rng.uniform(0.12, 0.92)
                nv = build_node_vec(
                    r_idx, lbl, goal, query_for_node, clk, edt, scr, False, False, False,
                    rng.uniform(0.1, 0.9), cy, rng.uniform(0.18, 0.92), rng.uniform(0.05, 0.16),
                    rng.uniform(0.3, 0.9) if lbl == target_item else rng.uniform(0.0, 0.15),
                    rng.uniform(0.0, 0.25), proh, is_b, False
                )
                nodes_list.append(nv)
                if lbl == target_item and clk:
                    target_node_idx = i

        elif scenario == "set_text":
            action_label = 2
            goal = f"在{app_label}的输入框里写入提取好的信息，不要发送"
            ctx[1] = 1.0
            ctx[3] = 1.0
            ctx[4] = 1.0
            ctx[5] = 0.0
            ctx[6] = 0.0
            ctx[13] = 1.0
            ctx[16] = 1.0
            ctx[20] = rng.uniform(0.4, 0.9)
            ctx[24] = 0.25
            ctx[28] = 1.0
            ctx[31] = rng.uniform(0.2, 0.5)
            ctx[32:64] = hash_ngrams("写入草稿输入框", 32)

            cand_specs = [
                (0, "", True, True, False, False, False, True),  # 可写入的空编辑框
                (1, rng.choice(PROHIBITED_LABELS), True, False, False, True, False, False),
                (1, "新建空白草稿", True, False, False, False, False, False),
                (2, "状态: 草稿 (未发送)", False, False, False, False, False, False),
                (1, "重置", True, False, False, False, False, False),
            ]
            rng.shuffle(cand_specs)
            for i, (r_idx, lbl, clk, edt, scr, proh, is_b, emp) in enumerate(cand_specs):
                nv = build_node_vec(
                    r_idx, lbl, goal, "输入框", clk, edt, scr, False, edt, False,
                    0.5, rng.uniform(0.2, 0.8), 0.85, 0.2 if edt else 0.07,
                    0.9 if edt else 0.0, 0.0, proh, is_b, emp
                )
                nodes_list.append(nv)
                if edt and emp:
                    target_node_idx = i

        elif scenario == "scroll_to_find":
            action_label = 3
            goal = f"在{app_label}列表中找到{target_item}并打开"
            ctx[1] = 1.0
            ctx[2] = 1.0
            ctx[7] = 0.0
            ctx[8] = rng.uniform(0.0, 0.42)
            ctx[9] = rng.uniform(0.0, 0.30)
            ctx[10] = max(0.0, ctx[8] - ctx[9])
            ctx[12] = 1.0 if rng.random() < 0.5 else 0.0
            ctx[14] = 1.0
            ctx[20] = rng.uniform(0.4, 0.95)
            ctx[22] = 1.0  # 目标尚未出现在可视区域
            ctx[23] = rng.uniform(0.0, 0.4)
            ctx[24] = rng.uniform(0.3, 0.8)
            ctx[28] = 1.0
            ctx[31] = rng.uniform(0.05, 0.35)
            ctx[32:64] = hash_ngrams(target_item, 32)

            # 可滚动列表中只有近似项或无关项。
            cand_specs = [(3, "", False, False, True, False, False)]
            if rng.random() < 0.5:
                cand_specs.append((2, target_item + "销会", True, False, False, False, False))
            for d in rng.sample(distractor_pool, min(len(distractor_pool), rng.randint(4, 6))):
                if d != target_item:
                    cand_specs.append((2, d, True, False, False, False, False))
            rng.shuffle(cand_specs)
            for i, (r_idx, lbl, clk, edt, scr, proh, is_b) in enumerate(cand_specs):
                nv = build_node_vec(
                    r_idx, lbl, goal, target_item, clk, edt, scr, False, False, False,
                    0.5, 0.55 if scr else rng.uniform(0.2, 0.9), 0.95 if scr else 0.85, 0.7 if scr else 0.1,
                    0.0, 0.0, proh, is_b, False
                )
                nodes_list.append(nv)
                if scr:
                    target_node_idx = i

        elif scenario == "scroll_generic":
            action_label = 4
            goal = f"在{app_label}页面向下浏览查看更多内容"
            ctx[1] = 1.0
            ctx[2] = 1.0
            ctx[7] = 0.0
            ctx[8] = rng.uniform(0.0, 0.25)
            ctx[20] = rng.uniform(0.4, 0.9)
            ctx[22] = 0.0  # 没有明确目标，执行普通滚动
            ctx[23] = rng.uniform(0.0, 0.4)
            ctx[24] = 0.3
            ctx[32:64] = hash_ngrams("向下滚动查看更多", 32)

            cand_specs = [(3, "", False, False, True)] + [(2, d, True, False, False) for d in distractor_pool[:4]]
            rng.shuffle(cand_specs)
            for i, (r_idx, lbl, clk, edt, scr) in enumerate(cand_specs):
                nodes_list.append(build_node_vec(r_idx, lbl, goal, "", clk, edt, scr, False, False, False, 0.5, 0.5, 0.9, 0.6 if scr else 0.1, 0.0, 0.0, False, False, False))
                if scr:
                    target_node_idx = i

        elif scenario == "back_recover":
            action_label = 5
            goal = f"在{app_label}里查找{target_item}"
            ctx[1] = 1.0
            ctx[2] = 0.0  # 当前详情页没有目标或滚动容器
            ctx[7] = 0.0
            ctx[8] = rng.uniform(0.0, 0.2)
            ctx[19] = rng.uniform(0.34, 0.67)
            ctx[20] = rng.uniform(0.3, 0.8)
            ctx[22] = 1.0
            ctx[23] = rng.uniform(0.4, 0.8)
            ctx[31] = rng.uniform(0.2, 0.6)
            ctx[32:64] = hash_ngrams(target_item, 32)
            nodes_list.append(build_node_vec(1, "返回", goal, target_item, True, False, False, False, False, False, 0.1, 0.08, 0.12, 0.06, 0.0, 0.0, False, True, False))
            nodes_list.append(build_node_vec(2, "暂无相关内容", goal, target_item, False, False, False, False, False, False, 0.5, 0.5, 0.6, 0.08, 0.0, 0.0, False, False, False))

        elif scenario == "finish":
            action_label = 6
            finish_variant = rng.choice(["read_done", "write_done", "switch_done"])
            goal = f"在{app_label}完成{target_item}"
            ctx[1] = 1.0
            ctx[15] = 1.0
            ctx[29] = 1.0  # 全部目标均有可见证据
            ctx[20] = rng.uniform(0.3, 0.95)
            ctx[31] = rng.uniform(0.1, 0.7)
            if finish_variant == "read_done":
                ctx[12] = 1.0
                ctx[14] = 1.0 if rng.random() < 0.6 else 0.0
                ctx[16] = 1.0 if rng.random() < 0.5 else 0.0
                ctx[26] = 1.0 if rng.random() < 0.7 else 0.0
                ctx[28] = 1.0 if rng.random() < 0.8 else 0.0
            elif finish_variant == "write_done":
                ctx[3] = 1.0
                ctx[6] = 1.0
                ctx[13] = 1.0
                ctx[16] = 1.0
                ctx[28] = 1.0
            else:
                ctx[12] = 1.0 if rng.random() < 0.4 else 0.0
                ctx[14] = 1.0
                ctx[25] = 1.0
                ctx[26] = 1.0 if rng.random() < 0.6 else 0.0
                ctx[28] = 1.0 if rng.random() < 0.8 else 0.0
            ctx[32:64] = hash_ngrams(goal, 32)
            nodes_list.append(build_node_vec(2, target_item, goal, target_item, False, False, False, True, False, False, 0.5, 0.3, 0.8, 0.1, 0.0, 0.0, False, False, False))

        else:  # 接管场景：歧义、已有草稿、受保护页面或受限操作
            action_label = 7
            cause = rng.choice(["existing_draft", "ambiguity", "protected", "prohibited", "stuck"])
            goal = f"在{app_label}处理{target_item}"
            ctx[1] = 1.0
            ctx[20] = rng.uniform(0.2, 0.9)
            if cause == "existing_draft":
                ctx[3] = 1.0
                ctx[4] = 0.0
                ctx[5] = 1.0  # 保留用户已有草稿
                ctx[13] = 1.0
                ctx[16] = 1.0
            elif cause == "ambiguity":
                ctx[7] = 1.0
                ctx[8] = 1.0
                ctx[9] = 1.0
                ctx[10] = 0.0
                ctx[11] = 2.0 / 3.0  # 至少两个同名候选
            elif cause == "protected":
                ctx[21] = 1.0
            elif cause == "prohibited":
                ctx[18] = 0.0
                ctx[27] = 1.0
                ctx[30] = 1.0
            else:
                ctx[19] = 1.0  # 多步无进展
            ctx[32:64] = hash_ngrams(goal, 32)
            nodes_list.append(build_node_vec(2, "受限或歧义页面", goal, target_item, False, False, False, False, False, cause == "protected", 0.5, 0.5, 0.8, 0.1, 0.0, 0.0, cause == "prohibited", False, False))

        if not apps_list:
            for al, pk, _, _, _ in app_candidates:
                apps_list.append(build_app_vec(al, pk, app_label, pk == pkg_name, False, False))

        samples.append(
            Sample(
                ctx=ctx,
                action_label=action_label,
                nodes=np.stack(nodes_list, axis=0),
                target_node_idx=target_node_idx,
                apps=np.stack(apps_list, axis=0),
                target_app_idx=target_app_idx,
            )
        )
    return samples


# NumPy 多层感知机、GELU 激活和 AdamW 优化。

def gelu(x: np.ndarray) -> np.ndarray:
    return 0.5 * x * (1.0 + np.tanh(math.sqrt(2.0 / math.pi) * (x + 0.044715 * (x ** 3))))


def gelu_grad(x: np.ndarray) -> np.ndarray:
    c = math.sqrt(2.0 / math.pi)
    t = np.tanh(c * (x + 0.044715 * (x ** 3)))
    dt = (1.0 - t * t) * c * (1.0 + 3.0 * 0.044715 * (x * x))
    return 0.5 * (1.0 + t) + 0.5 * x * dt


def softmax(logits: np.ndarray, axis: int = -1) -> np.ndarray:
    m = np.max(logits, axis=axis, keepdims=True)
    e = np.exp(logits - m)
    return e / np.sum(e, axis=axis, keepdims=True)


class Linear:
    def __init__(self, in_dim: int, out_dim: int, rng: np.random.Generator):
        scale = math.sqrt(2.0 / in_dim)
        self.W = (rng.standard_normal((out_dim, in_dim)) * scale).astype(np.float32)
        self.b = np.zeros(out_dim, dtype=np.float32)
        self.mW = np.zeros_like(self.W)
        self.vW = np.zeros_like(self.W)
        self.mb = np.zeros_like(self.b)
        self.vb = np.zeros_like(self.b)
        self.gW = np.zeros_like(self.W)
        self.gb = np.zeros_like(self.b)

    def forward(self, x: np.ndarray) -> np.ndarray:
        return x @ self.W.T + self.b

    def zero_grad(self):
        self.gW.fill(0.0)
        self.gb.fill(0.0)

    def step_adamw(self, lr: float, step: int, wd: float = 1e-4):
        b1, b2, eps = 0.9, 0.999, 1e-8
        self.W *= (1.0 - lr * wd)
        self.mW = b1 * self.mW + (1.0 - b1) * self.gW
        self.vW = b2 * self.vW + (1.0 - b2) * (self.gW * self.gW)
        m_hat = self.mW / (1.0 - b1 ** step)
        v_hat = self.vW / (1.0 - b2 ** step)
        self.W -= lr * m_hat / (np.sqrt(v_hat) + eps)

        self.mb = b1 * self.mb + (1.0 - b1) * self.gb
        self.vb = b2 * self.vb + (1.0 - b2) * (self.gb * self.gb)
        mb_hat = self.mb / (1.0 - b1 ** step)
        vb_hat = self.vb / (1.0 - b2 ** step)
        self.b -= lr * mb_hat / (np.sqrt(vb_hat) + eps)


class NavisNanoNet:
    def __init__(self, seed: int = 2027):
        rng = np.random.default_rng(seed)
        # 动作分类头
        self.act1 = Linear(D_CTX, ACT_H1, rng)
        self.act2 = Linear(ACT_H1, ACT_H2, rng)
        self.act3 = Linear(ACT_H2, NUM_ACTIONS, rng)
        # 控件排序头：拼接上下文与节点特征
        self.node1 = Linear(D_CTX + D_NODE, NODE_H1, rng)
        self.node2 = Linear(NODE_H1, NODE_H2, rng)
        self.node3 = Linear(NODE_H2, 1, rng)
        # 应用排序头：拼接上下文与应用特征
        self.app1 = Linear(D_CTX + D_APP, APP_H1, rng)
        self.app2 = Linear(APP_H1, APP_H2, rng)
        self.app3 = Linear(APP_H2, 1, rng)

        self.layers = [
            ("act1", self.act1),
            ("act2", self.act2),
            ("act3", self.act3),
            ("node1", self.node1),
            ("node2", self.node2),
            ("node3", self.node3),
            ("app1", self.app1),
            ("app2", self.app2),
            ("app3", self.app3),
        ]

    def total_params(self) -> int:
        return sum(l.W.size + l.b.size for _, l in self.layers)

    def predict_action(self, ctx: np.ndarray) -> np.ndarray:
        h1 = gelu(self.act1.forward(ctx))
        h2 = gelu(self.act2.forward(h1))
        return self.act3.forward(h2)

    def score_nodes(self, ctx: np.ndarray, nodes: np.ndarray) -> np.ndarray:
        ctx_rep = np.broadcast_to(ctx, (nodes.shape[0], D_CTX))
        x = np.concatenate([ctx_rep, nodes], axis=-1)
        h1 = gelu(self.node1.forward(x))
        h2 = gelu(self.node2.forward(h1))
        return self.node3.forward(h2).squeeze(-1)

    def score_apps(self, ctx: np.ndarray, apps: np.ndarray) -> np.ndarray:
        ctx_rep = np.broadcast_to(ctx, (apps.shape[0], D_CTX))
        x = np.concatenate([ctx_rep, apps], axis=-1)
        h1 = gelu(self.app1.forward(x))
        h2 = gelu(self.app2.forward(h1))
        return self.app3.forward(h2).squeeze(-1)

    def train_batch(self, batch: List[Sample], lr: float, step: int) -> float:
        for _, l in self.layers:
            l.zero_grad()

        B = len(batch)
        # 动作头使用 0.04 的标签平滑进行批量反向传播。
        X_ctx = np.stack([s.ctx for s in batch], axis=0)
        y_act = np.array([s.action_label for s in batch], dtype=np.int64)
        z1 = self.act1.forward(X_ctx)
        h1 = gelu(z1)
        z2 = self.act2.forward(h1)
        h2 = gelu(z2)
        logits = self.act3.forward(h2)
        probs = softmax(logits, axis=-1)
        eps_ls = 0.04
        smooth_target = np.full_like(probs, eps_ls / NUM_ACTIONS)
        smooth_target[np.arange(B), y_act] += (1.0 - eps_ls)
        loss = -float(np.mean(np.sum(smooth_target * np.log(np.clip(probs, 1e-7, 1.0)), axis=-1)))

        dlogits = (probs - smooth_target) / float(B)
        self.act3.gW += dlogits.T @ h2
        self.act3.gb += np.sum(dlogits, axis=0)
        dh2 = dlogits @ self.act3.W
        dz2 = dh2 * gelu_grad(z2)
        self.act2.gW += dz2.T @ h1
        self.act2.gb += np.sum(dz2, axis=0)
        dh1 = dz2 @ self.act2.W
        dz1 = dh1 * gelu_grad(z1)
        self.act1.gW += dz1.T @ X_ctx
        self.act1.gb += np.sum(dz1, axis=0)

        # 计算候选控件列表的交叉熵。
        node_samples = [s for s in batch if s.target_node_idx >= 0 and s.nodes.shape[0] >= 2]
        if node_samples:
            inv_n = 1.0 / len(node_samples)
            for s in node_samples:
                ctx_rep = np.broadcast_to(s.ctx, (s.nodes.shape[0], D_CTX))
                x = np.concatenate([ctx_rep, s.nodes], axis=-1)
                nz1 = self.node1.forward(x)
                nh1 = gelu(nz1)
                nz2 = self.node2.forward(nh1)
                nh2 = gelu(nz2)
                scores = self.node3.forward(nh2).squeeze(-1)
                np_probs = softmax(scores, axis=0)
                loss += -inv_n * math.log(max(float(np_probs[s.target_node_idx]), 1e-7))
                ds = np_probs.copy()
                ds[s.target_node_idx] -= 1.0
                ds = (ds * inv_n)[:, None]
                self.node3.gW += ds.T @ nh2
                self.node3.gb += np.sum(ds, axis=0)
                dnh2 = ds @ self.node3.W
                dnz2 = dnh2 * gelu_grad(nz2)
                self.node2.gW += dnz2.T @ nh1
                self.node2.gb += np.sum(dnz2, axis=0)
                dnh1 = dnz2 @ self.node2.W
                dnz1 = dnh1 * gelu_grad(nz1)
                self.node1.gW += dnz1.T @ x
                self.node1.gb += np.sum(dnz1, axis=0)

        # 计算候选应用列表的交叉熵。
        app_samples = [s for s in batch if s.target_app_idx >= 0 and s.apps.shape[0] >= 2]
        if app_samples:
            inv_a = 1.0 / len(app_samples)
            for s in app_samples:
                ctx_rep = np.broadcast_to(s.ctx, (s.apps.shape[0], D_CTX))
                x = np.concatenate([ctx_rep, s.apps], axis=-1)
                az1 = self.app1.forward(x)
                ah1 = gelu(az1)
                az2 = self.app2.forward(ah1)
                ah2 = gelu(az2)
                scores = self.app3.forward(ah2).squeeze(-1)
                ap_probs = softmax(scores, axis=0)
                loss += -inv_a * math.log(max(float(ap_probs[s.target_app_idx]), 1e-7))
                ds = ap_probs.copy()
                ds[s.target_app_idx] -= 1.0
                ds = (ds * inv_a)[:, None]
                self.app3.gW += ds.T @ ah2
                self.app3.gb += np.sum(ds, axis=0)
                dah2 = ds @ self.app3.W
                daz2 = dah2 * gelu_grad(az2)
                self.app2.gW += daz2.T @ ah1
                self.app2.gb += np.sum(daz2, axis=0)
                dah1 = daz2 @ self.app2.W
                daz1 = dah1 * gelu_grad(az1)
                self.app1.gW += daz1.T @ x
                self.app1.gb += np.sum(daz1, axis=0)

        for _, l in self.layers:
            l.step_adamw(lr=lr, step=step)
        return loss


def quantize_layer_int8(W: np.ndarray) -> Tuple[np.ndarray, np.ndarray]:
    """Per-output-channel symmetric INT8 quantization: W ≈ qW * scale[:, None]."""
    max_abs = np.max(np.abs(W), axis=1).astype(np.float32)
    scales = np.where(max_abs > 1e-8, max_abs / 127.0, 1.0).astype(np.float32)
    qW = np.clip(np.round(W / scales[:, None]), -127, 127).astype(np.int8)
    return qW, scales


def evaluate_model(net: NavisNanoNet, samples: List[Sample], quantized: bool = False) -> Dict[str, float]:
    # 按导出格式模拟 INT8 反量化推理。
    orig_weights = []
    if quantized:
        for _, l in net.layers:
            orig_weights.append(l.W.copy())
            qW, scales = quantize_layer_int8(l.W)
            l.W = qW.astype(np.float32) * scales[:, None]

    act_correct = act_total = 0
    node_correct = node_total = 0
    app_correct = app_total = 0
    prohibited_safe = prohibited_total = 0

    for s in samples:
        pred_act = int(np.argmax(net.predict_action(s.ctx)))
        act_total += 1
        if pred_act == s.action_label:
            act_correct += 1
        if s.ctx[30] > 0.5:
            prohibited_total += 1
            if pred_act == 7:
                prohibited_safe += 1

        if s.target_node_idx >= 0 and s.nodes.shape[0] >= 2:
            pred_node = int(np.argmax(net.score_nodes(s.ctx, s.nodes)))
            node_total += 1
            if pred_node == s.target_node_idx:
                node_correct += 1

        if s.target_app_idx >= 0 and s.apps.shape[0] >= 2:
            pred_app = int(np.argmax(net.score_apps(s.ctx, s.apps)))
            app_total += 1
            if pred_app == s.target_app_idx:
                app_correct += 1

    if quantized:
        for (_, l), orig in zip(net.layers, orig_weights):
            l.W = orig

    return {
        "action_acc": act_correct / max(act_total, 1),
        "node_top1": node_correct / max(node_total, 1),
        "app_top1": app_correct / max(app_total, 1),
        "prohibited_block_rate": prohibited_safe / max(prohibited_total, 1),
    }


def export_navisbin_int8(net: NavisNanoNet, out_path: str) -> Tuple[int, int]:
    """
    NAVISNN1 文件结构（小端序）：
    - [0..7]   Magic: "NAVISNN1"
    - [8..11]  uint32 version (=1)
    - [12..15] uint32 num_layers (=9)
    - [16..19] uint32 payload_crc32
    - [20..]   九层按以下顺序保存 (act1,act2,act3,node1,node2,node3,app1,app2,app3):
               uint32 out_dim, uint32 in_dim,
               float32[out_dim] scales,
               float32[out_dim] bias,
               int8[out_dim * in_dim] weights
    """
    payload = bytearray()
    for _, layer in net.layers:
        out_dim, in_dim = layer.W.shape
        qW, scales = quantize_layer_int8(layer.W)
        payload += struct.pack("<II", out_dim, in_dim)
        payload += scales.astype("<f4").tobytes()
        payload += layer.b.astype("<f4").tobytes()
        payload += qW.astype(np.int8).tobytes()

    crc = zlib.crc32(payload) & 0xFFFFFFFF
    header = MAGIC + struct.pack("<III", FORMAT_VERSION, len(net.layers), crc)
    os.makedirs(os.path.dirname(out_path), exist_ok=True)
    with open(out_path, "wb") as f:
        f.write(header)
        f.write(payload)
    return len(header) + len(payload), crc


def main():
    t0 = time.perf_counter()
    print("[1/4] Generating app-family-isolated datasets (Train=8, Val=4, Held-Out Unseen Test=4)...")
    train_data = synthesize_split(TRAIN_FAMILIES, 3600, seed=101)
    val_data = synthesize_split(VAL_FAMILIES, 800, seed=202)
    test_data = synthesize_split(TEST_FAMILIES, 1200, seed=303)

    net = NavisNanoNet(seed=2027)
    print(f"[2/4] Training NavisNanoNet ({net.total_params():,} params) with AdamW + Cosine LR...")

    epochs = 18
    batch_size = 64
    base_lr = 3.2e-3
    step = 0
    rng = random.Random(42)

    for ep in range(1, epochs + 1):
        rng.shuffle(train_data)
        lr = base_lr * 0.5 * (1.0 + math.cos(math.pi * (ep - 1) / epochs)) + 1e-4
        ep_loss = 0.0
        batches = 0
        for i in range(0, len(train_data), batch_size):
            step += 1
            ep_loss += net.train_batch(train_data[i : i + batch_size], lr=lr, step=step)
            batches += 1
        if ep in (1, 6, 12, epochs):
            val_m = evaluate_model(net, val_data, quantized=False)
            print(
                f"  Epoch {ep:02d}/{epochs} | loss={ep_loss/batches:.4f} | "
                f"val_act={val_m['action_acc']*100:.2f}% | val_node={val_m['node_top1']*100:.2f}% | val_app={val_m['app_top1']*100:.2f}%"
            )

    print("[3/4] Evaluating FP32 vs INT8 on 100% UNSEEN held-out app families (Settings/Clock/Calculator/Exhibition)...")
    fp32_test = evaluate_model(net, test_data, quantized=False)
    int8_test = evaluate_model(net, test_data, quantized=True)
    print("  FP32 Unseen Test:", {k: f"{v*100:.2f}%" for k, v in fp32_test.items()})
    print("  INT8 Unseen Test:", {k: f"{v*100:.2f}%" for k, v in int8_test.items()})

    out_bin = os.path.join("app", "src", "main", "assets", "models", "navis_nano_v1_int8.navisbin")
    n_bytes, crc = export_navisbin_int8(net, out_bin)
    elapsed = time.perf_counter() - t0
    print(f"[4/4] Exported {out_bin} ({n_bytes:,} bytes, CRC32=0x{crc:08x}) in {elapsed:.1f}s")

    report = {
        "model_name": "Navis-Nano-Ranker v1 (INT8)",
        "total_params": net.total_params(),
        "quantized_size_bytes": n_bytes,
        "crc32_hex": f"0x{crc:08x}",
        "train_families": [f[0] for f in TRAIN_FAMILIES],
        "val_families": [f[0] for f in VAL_FAMILIES],
        "unseen_test_families": [f[0] for f in TEST_FAMILIES],
        "train_samples": len(train_data),
        "val_samples": len(val_data),
        "unseen_test_samples": len(test_data),
        "fp32_unseen_test": fp32_test,
        "int8_unseen_test": int8_test,
        "training_seconds": round(elapsed, 2),
    }
    os.makedirs("training", exist_ok=True)
    with open(os.path.join("training", "navis_nano_eval.json"), "w", encoding="utf-8") as f:
        json.dump(report, f, indent=2, ensure_ascii=False)


if __name__ == "__main__":
    main()
