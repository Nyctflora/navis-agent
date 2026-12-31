#!/usr/bin/env python3
"""独立的 Colab QLoRA 实验。输入为脱敏交互轨迹，目标为结构化的单步动作。

使用 --dry_run 可在无显卡环境检查家族与轨迹划分。此脚本的输出不打包进应用。
"""

import argparse
import json
import os
from pathlib import Path


def split_by_app_family(records, val_families, test_families):
    """先按应用家族分组，提供轨迹编号时一并检查跨集合泄漏。"""
    if set(val_families) & set(test_families):
        raise ValueError("Validation and test families overlap")
    buckets = ([], [], [])
    trajectories = {}
    for rec in records:
        family = rec.get("app_family")
        if not isinstance(family, str) or not family.strip() or family != family.strip():
            raise ValueError("Missing or invalid app_family")
        split = 2 if family in test_families else 1 if family in val_families else 0
        trajectory = rec.get("trajectory_id")
        if trajectory is not None and trajectories.setdefault(trajectory, split) != split:
            raise ValueError("A trajectory spans multiple splits")
        buckets[split].append(rec)
    return buckets


def format_action_protocol_example(rec):
    system = (
        "You are Navis offline mobile agent. Output strictly ONE JSON object conforming to "
        "Action Protocol v1 (OPEN_APP, CLICK, SET_TEXT, SCROLL_TO_FIND, SCROLL, BACK, FINISH, REQUEST_TAKEOVER). "
        "Never click Send/Pay/Delete when allowSubmit=false."
    )
    user = (
        f"GOAL: {rec['instruction']}\n"
        f"ALLOWED_APPS: {', '.join(rec.get('allowed_packages', []))}\n"
        f"TREE:\n{rec['compressed_tree']}"
    )
    assistant = json.dumps(rec["target_action_json"], ensure_ascii=False)
    return {"messages": [{"role": "system", "content": system}, {"role": "user", "content": user}, {"role": "assistant", "content": assistant}]}


def main():
    parser = argparse.ArgumentParser(description="Colab T4 QLoRA trainer for Navis 0.6B offline planner")
    parser.add_argument("--dataset_jsonl", type=str, required=True, help="Unified trajectory JSONL with app_family field")
    parser.add_argument("--base_model", type=str, default="Qwen/Qwen2.5-0.5B-Instruct")
    parser.add_argument("--output_dir", type=str, default="./outputs/navis-0.6b-lora")
    parser.add_argument("--epochs", type=int, default=3)
    parser.add_argument("--batch_size", type=int, default=2)
    parser.add_argument("--grad_accum", type=int, default=8)
    parser.add_argument("--lr", type=float, default=2e-4)
    parser.add_argument("--dry_run", action="store_true", help="Verify split integrity without GPU")
    args = parser.parse_args()

    raw_records = [json.loads(line) for line in Path(args.dataset_jsonl).read_text(encoding="utf-8").splitlines() if line.strip()]
    val_fams = {"weather", "files", "news", "compass"}
    test_fams = {"settings", "deskclock", "calculator", "exhibition"}
    train_recs, val_recs, test_recs = split_by_app_family(raw_records, val_fams, test_fams)

    if not all((train_recs, val_recs, test_recs)):
        raise ValueError("Training, validation and test sets must all contain records")
    print(f"Split verified: train={len(train_recs)}, val={len(val_recs)}, unseen_test={len(test_recs)}")

    if args.dry_run:
        return

    import torch
    from datasets import Dataset
    from peft import LoraConfig, get_peft_model, prepare_model_for_kbit_training
    from transformers import AutoModelForCausalLM, AutoTokenizer, BitsAndBytesConfig, TrainingArguments
    from trl import SFTTrainer

    bnb_cfg = BitsAndBytesConfig(load_in_4bit=True, bnb_4bit_quant_type="nf4", bnb_4bit_compute_dtype=torch.float16)
    tokenizer = AutoTokenizer.from_pretrained(args.base_model)
    if tokenizer.pad_token is None:
        tokenizer.pad_token = tokenizer.eos_token

    model = AutoModelForCausalLM.from_pretrained(args.base_model, quantization_config=bnb_cfg, device_map="auto")
    model = prepare_model_for_kbit_training(model)
    lora_cfg = LoraConfig(r=16, lora_alpha=32, lora_dropout=0.05, target_modules=["q_proj", "k_proj", "v_proj", "o_proj", "gate_proj", "up_proj", "down_proj"], task_type="CAUSAL_LM")
    model = get_peft_model(model, lora_cfg)

    train_ds = Dataset.from_list([format_action_protocol_example(r) for r in train_recs])
    val_ds = Dataset.from_list([format_action_protocol_example(r) for r in val_recs])

    t_args = TrainingArguments(
        output_dir=args.output_dir,
        num_train_epochs=args.epochs,
        per_device_train_batch_size=args.batch_size,
        gradient_accumulation_steps=args.grad_accum,
        learning_rate=args.lr,
        fp16=True,
        logging_steps=10,
        eval_strategy="epoch",
        save_strategy="epoch",
        save_total_limit=2,
        report_to="none",
    )

    trainer = SFTTrainer(model=model, args=t_args, train_dataset=train_ds, eval_dataset=val_ds, tokenizer=tokenizer, max_seq_length=1024)
    resume = any(Path(args.output_dir).glob("checkpoint-*")) if Path(args.output_dir).exists() else False
    trainer.train(resume_from_checkpoint=resume)
    merged_dir = os.path.join(args.output_dir, "merged_fp16")
    model.merge_and_unload().save_pretrained(merged_dir)
    tokenizer.save_pretrained(merged_dir)
    print(f"Saved merged model to {merged_dir}. Convert to GGUF Q4_K_M with llama.cpp:")
    print(f"  python convert_hf_to_gguf.py {merged_dir} --outfile navis-0.6b-f16.gguf")
    print("  ./llama-quantize navis-0.6b-f16.gguf navis-0.6b-q4_k_m.gguf Q4_K_M")


if __name__ == "__main__":
    main()
