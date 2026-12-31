package dev.navis.agent.update

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

object Project {
    private const val REPO = "Nyctflora/navis-agent"
    const val URL = "https://github.com/$REPO"
    const val API = "https://api.github.com/repos/$REPO/releases"
    const val LATEST = "$URL/releases/latest/download/update.json"
    const val MAX_APK_BYTES = 64L * 1024 * 1024
}

/** 版本段限定为两位十进制数，避免字符串比较把 1.10 排在 1.9 之前。 */
data class Release(
    val version: String, val code: Int, val size: Long, val sha256: String, val notes: String,
    internal val assetId: Long? = null
) {
    val fileName get() = "Navis-$version-arm64-v8a.apk"
    val url get() = assetId?.let { "${Project.API}/assets/$it" }
        ?: "${Project.URL}/releases/download/v$version/$fileName"

    companion object {
        private val versionPattern = Regex("""(?:0|[1-9][0-9]?)\.(?:0|[1-9][0-9]?)\.(?:0|[1-9][0-9]?)""")
        private val digestPattern = Regex("[a-f0-9]{64}")

        /** 清单只提供版本和摘要；仓库、下载地址与包名均由客户端固定。 */
        fun parse(text: String): Release {
            val fields = Json.parseToJsonElement(text).jsonObject
            val version = fields.getValue("version").jsonPrimitive.content
            return validated(version, fields.getValue("size").jsonPrimitive.long,
                fields.getValue("sha256").jsonPrimitive.content, fields["notes"]?.jsonPrimitive?.content.orEmpty())
        }

        /** 直接下载地址不可用时，读取同一仓库的正式版元数据，忽略响应中的外部链接。 */
        internal fun fromGitHub(text: String): Release {
            val data = Json.parseToJsonElement(text).jsonObject
            val tag = data.getValue("tag_name").jsonPrimitive.content
            require(tag.startsWith('v') && data["draft"]?.jsonPrimitive?.content != "true" &&
                data["prerelease"]?.jsonPrimitive?.content != "true")
            val version = tag.drop(1)
            val apk = data.getValue("assets").jsonArray.map { it.jsonObject }.single {
                it.getValue("name").jsonPrimitive.content == "Navis-$version-arm64-v8a.apk"
            }
            val digest = apk.getValue("digest").jsonPrimitive.content
            val id = apk.getValue("id").jsonPrimitive.long
            require(digest.startsWith("sha256:") && id > 0)
            return validated(version, apk.getValue("size").jsonPrimitive.long, digest.drop(7),
                data["body"]?.jsonPrimitive?.content.orEmpty()).copy(assetId = id)
        }

        private fun validated(version: String, bytes: Long, hash: String, notes: String): Release {
            require(versionPattern.matches(version) && bytes in 1..Project.MAX_APK_BYTES)
            val sha = hash.lowercase()
            require(digestPattern.matches(sha))
            val code = version.split('.').fold(0) { value, segment -> value * 100 + segment.toInt() }
            return Release(version, code, bytes, sha, notes.take(800))
        }
    }
}
