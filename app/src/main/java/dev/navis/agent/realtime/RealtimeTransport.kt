package dev.navis.agent.realtime

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

interface RealtimeTransportListener {
    fun onConnected()
    fun onTextMessage(text: String)
    fun onBinaryMessage(bytes: ByteArray)
    fun onDisconnected(code: Int, reason: String, failure: Throwable?)
}

interface RealtimeSessionTransport {
    fun connect(wsUrl: String, apiKey: String, listener: RealtimeTransportListener)
    fun sendText(text: String): Boolean
    fun sendBinary(bytes: ByteArray, isDroppableVideo: Boolean = false): Boolean
    fun close(code: Int = 1000, reason: String = "client_close")
    val droppedFramesCount: Long
}

data class RealtimeProbeResult(
    val ok: Boolean,
    val elapsedMs: Long,
    val sessionId: String? = null,
    val delegationMode: String? = null,
    val model: String? = null,
    val detail: String
)

/** 通过 WebSocket 传输控制事件与媒体帧，发送队列拥塞时优先丢弃视频。 */
class OkHttpMossLiveTransport(
    private val baseClient: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(4, 5, TimeUnit.MINUTES))
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // 长连接
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
) : RealtimeSessionTransport {

    companion object {
        private const val MAX_VIDEO_QUEUE_BYTES = 512_000L
        private const val MAX_AUDIO_QUEUE_BYTES = 1_536_000L
    }

    @Volatile
    private var activeSocket: WebSocket? = null
    private val droppedVideo = AtomicLong(0L)

    override val droppedFramesCount: Long
        get() = droppedVideo.get()

    override fun connect(wsUrl: String, apiKey: String, listener: RealtimeTransportListener) {
        close(1000, "reconnect")
        val request = Request.Builder()
            .url(wsUrl.trim())
            .header("Authorization", "Bearer ${apiKey.trim()}")
            .build()

        activeSocket = baseClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (activeSocket === webSocket) {
                        listener.onConnected()
                    }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (activeSocket === webSocket) {
                        listener.onTextMessage(text)
                    }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    if (activeSocket === webSocket) {
                        listener.onBinaryMessage(bytes.toByteArray())
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (activeSocket === webSocket) {
                        activeSocket = null
                        listener.onDisconnected(code, reason, null)
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (activeSocket === webSocket) {
                        activeSocket = null
                        val httpInfo = response?.let { "HTTP ${it.code} ${it.message}" }.orEmpty()
                        val reason = listOf(httpInfo, t.message.orEmpty()).filter { it.isNotBlank() }.joinToString(" · ")
                        listener.onDisconnected(response?.code ?: -1, reason.ifBlank { "network_failure" }, t)
                    }
                }
            }
        )
    }

    override fun sendText(text: String): Boolean {
        val ws = activeSocket ?: return false
        return ws.send(text)
    }

    override fun sendBinary(bytes: ByteArray, isDroppableVideo: Boolean): Boolean {
        val ws = activeSocket ?: return false
        val qSize = ws.queueSize()
        if (isDroppableVideo && qSize > MAX_VIDEO_QUEUE_BYTES) {
            droppedVideo.incrementAndGet()
            return false
        }
        if (!isDroppableVideo && qSize > MAX_AUDIO_QUEUE_BYTES) {
            droppedVideo.incrementAndGet()
            return false
        }
        return ws.send(bytes.toByteString(0, bytes.size))
    }

    override fun close(code: Int, reason: String) {
        val ws = activeSocket
        activeSocket = null
        ws?.close(code, reason)
    }

    /** 使用独立连接验证握手和关闭流程，不占用正在运行的会话。 */
    suspend fun probeSession(
        wsUrl: String,
        apiKey: String,
        timeoutSeconds: Int = 15
    ): RealtimeProbeResult {
        if (wsUrl.isBlank() || apiKey.isBlank()) {
            return RealtimeProbeResult(ok = false, elapsedMs = 0L, detail = "缺少实时端点 URL 或 API Key")
        }
        val started = System.currentTimeMillis()
        val deferred = CompletableDeferred<RealtimeProbeResult>()
        val closed = AtomicBoolean(false)

        val request = Request.Builder()
            .url(wsUrl.trim())
            .header("Authorization", "Bearer ${apiKey.trim()}")
            .build()

        var socketRef: WebSocket? = null
        socketRef = baseClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(MossLiveProtocol.attachSession(sessionId = null, delegationType = "client"))
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    when (val ev = MossLiveProtocol.parseServerEvent(text)) {
                        is MossServerEvent.SessionAttached -> {
                            val elapsed = System.currentTimeMillis() - started
                            if (closed.compareAndSet(false, true)) {
                                webSocket.send(MossLiveProtocol.sessionClose())
                                webSocket.close(1000, "probe_done")
                            }
                            deferred.complete(
                                RealtimeProbeResult(
                                    ok = true,
                                    elapsedMs = elapsed,
                                    sessionId = ev.sessionId,
                                    delegationMode = ev.delegationMode,
                                    model = ev.model.ifBlank { "moss-live-1.1" },
                                    detail = "通过 · ${elapsed} ms · delegation=${ev.delegationMode} · ${ev.model.ifBlank { "moss-live-1.1" }}"
                                )
                            )
                        }
                        is MossServerEvent.ProtocolError -> {
                            val elapsed = System.currentTimeMillis() - started
                            webSocket.close(1000, "probe_error")
                            deferred.complete(
                                RealtimeProbeResult(
                                    ok = false,
                                    elapsedMs = elapsed,
                                    detail = "协议错误 (${ev.code})：${ev.message}"
                                )
                            )
                        }
                        else -> Unit
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val elapsed = System.currentTimeMillis() - started
                    val msg = when (response?.code) {
                        401, 403 -> "鉴权失败 (HTTP ${response.code})，请检查 MOSS API Key"
                        429 -> "限流 (HTTP 429)，请稍后再试"
                        else -> response?.let { "HTTP ${it.code} ${it.message}" } ?: (t.message ?: "网络连接失败")
                    }
                    deferred.complete(RealtimeProbeResult(ok = false, elapsedMs = elapsed, detail = msg))
                }
            }
        )

        val result = withTimeoutOrNull(timeoutSeconds.coerceIn(5, 30) * 1000L) {
            deferred.await()
        }
        if (result == null) {
            socketRef.cancel()
            return RealtimeProbeResult(
                ok = false,
                elapsedMs = System.currentTimeMillis() - started,
                detail = "实时会话探测超时 (${timeoutSeconds}s)"
            )
        }
        return result
    }
}
