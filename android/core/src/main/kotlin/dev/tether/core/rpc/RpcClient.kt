package dev.tether.core.rpc

import dev.tether.core.model.Issue
import dev.tether.core.model.MAX_LINE_BYTES
import dev.tether.core.model.TetherJson
import dev.tether.core.model.int
import dev.tether.core.model.long
import dev.tether.core.model.obj
import dev.tether.core.model.str
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

sealed class RpcException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** 서버가 명시적으로 거절했다. 요청은 적용되지 않았다. */
    class Remote(val code: Int, message: String, val kind: String, val issues: List<Issue>, val data: JsonObject = JsonObject(emptyMap())) : RpcException(message)
    /** 응답을 받기 전에 끊겼거나 시간이 지났다. 서버에서 실행됐는지 알 수 없다. */
    class OutcomeUnknown(message: String, cause: Throwable? = null) : RpcException(message, cause)
}

class RpcNotification(val method: String, val params: JsonObject)

/**
 * 한 채널 위의 JSON-RPC 2.0 클라이언트. 읽기는 전용 스레드 하나가 맡고, 알림은 [notifications] 로
 * 순서대로 내보낸다. 버퍼가 차면 읽기가 멈춰 SSH 흐름 제어가 걸리므로 메모리가 무한정 늘지 않는다.
 */
class RpcClient(
    private val input: InputStream,
    private val output: OutputStream,
    private val maxLine: Int = MAX_LINE_BYTES,
    private val onClose: () -> Unit = {},
) {
    private val ids = AtomicLong()
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JsonElement>>()
    private val writeLock = Mutex()
    private val closed = AtomicBoolean(false)
    private val closedSignal = CompletableDeferred<Throwable?>()
    val notifications = Channel<RpcNotification>(512)

    fun start(): RpcClient {
        Thread({ readLoop() }, "tether-rpc-reader").apply { isDaemon = true; start() }
        return this
    }

    /** 연결이 끝날 때까지 기다리고 원인을 돌려준다. */
    suspend fun awaitClosed(): Throwable? = closedSignal.await()

    suspend fun request(method: String, params: JsonObject, timeoutMs: Long = 30_000): JsonElement {
        val id = ids.incrementAndGet()
        val line = buildJsonObject {
            put("jsonrpc", "2.0"); put("id", id); put("method", method); put("params", params)
        }.toString().toByteArray(Charsets.UTF_8)
        if (line.size > maxLine) throw RpcException.Remote(-32600, "보낼 내용이 너무 큽니다 (최대 4 MiB).", "invalid_params", emptyList())
        val reply = CompletableDeferred<JsonElement>()
        pending[id] = reply
        try {
            if (closed.get()) throw RpcException.OutcomeUnknown("연결이 끊겼습니다.")
            try {
                writeLock.withLock {
                    withContext(Dispatchers.IO) { output.write(line + '\n'.code.toByte()); output.flush() }
                }
            } catch (e: java.io.IOException) {
                close(e)
                throw RpcException.OutcomeUnknown("요청을 보내는 중에 연결이 끊겼습니다.", e)
            }
            return withTimeout(timeoutMs) { reply.await() }
        } catch (e: TimeoutCancellationException) {
            throw RpcException.OutcomeUnknown("서버가 제때 응답하지 않았습니다. ($method)", e)
        } finally {
            pending.remove(id)
        }
    }

    private fun readLoop() {
        var cause: Throwable? = null
        try {
            val reader = LineReader(input, maxLine)
            var started = false
            var noise = 0
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) continue
                // 로그인 셸 설정 파일이 찍는 인사말은 첫 메시지 전까지만 참아 준다.
                if (!started && !line.startsWith("{")) {
                    if (++noise > 100) throw FramingException("서버 응답이 Tether 프로토콜이 아닙니다.")
                    continue
                }
                val msg = try { TetherJson.parseToJsonElement(line) as? JsonObject } catch (e: Exception) { null }
                    ?: throw FramingException("서버가 올바르지 않은 JSON 을 보냈습니다.")
                started = true
                dispatch(msg)
            }
        } catch (e: Throwable) {
            cause = e
        } finally {
            close(cause)
        }
    }

    private fun dispatch(msg: JsonObject) {
        val method = msg.str("method")
        if (method != null) {
            if ("id" !in msg) runBlocking { runCatching { notifications.send(RpcNotification(method, msg.obj("params"))) } }
            return
        }
        val id = (msg["id"] as? JsonPrimitive)?.content?.toLongOrNull() ?: return
        val waiter = pending.remove(id) ?: return
        val err = msg["error"] as? JsonObject
        if (err != null) waiter.completeExceptionally(remoteError(err)) else waiter.complete(msg["result"] ?: JsonObject(emptyMap()))
    }

    private fun remoteError(err: JsonObject): RpcException.Remote {
        val data = err.obj("data")
        val issues = runCatching { TetherJson.decodeFromJsonElement(ListSerializer(Issue.serializer()), data["issues"]!!) }.getOrDefault(emptyList())
        return RpcException.Remote(err.int("code") ?: err.long("code")?.toInt() ?: 0, err.str("message") ?: "서버 오류", data.str("kind") ?: "internal", issues, data)
    }

    fun close(cause: Throwable? = null) {
        if (!closed.compareAndSet(false, true)) return
        pending.values.toList().forEach { it.completeExceptionally(RpcException.OutcomeUnknown("응답을 받기 전에 연결이 끊겼습니다.", cause)) }
        pending.clear()
        notifications.close()
        closedSignal.complete(cause)
        runCatching { onClose() }
    }
}
