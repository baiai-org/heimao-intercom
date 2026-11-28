package net.openradiolink.app

import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal class PttAcknowledgments(private val sid: Long) {
    data class Pending(val id: Long, val tx: Long, val result: CompletableDeferred<JSONObject>)
    private val pending = ConcurrentHashMap<Long, Pending>()

    fun register(id: Long, tx: Long) = Pending(id, tx, CompletableDeferred()).also { pending[id] = it }

    fun receive(reply: JSONObject) {
        val request = pending[reply.optLong("id")] ?: return
        if (!RadioStateRules.matchesPtt(reply, sid, request.tx, request.id)) return
        if (pending.remove(request.id, request)) request.result.complete(reply)
    }

    suspend fun await(request: Pending): JSONObject {
        try {
            // Reception retires the ID. The caller holds the result even when a
            // fast ACK arrived while AudioRecord was still starting.
            return withTimeout(3000) { request.result.await() }
        } finally {
            discard(request)
        }
    }

    fun discard(request: Pending) {
        pending.remove(request.id, request)
        request.result.cancel()
    }

    fun failAll(cause: Throwable) {
        pending.forEach { (id, request) ->
            if (pending.remove(id, request)) request.result.completeExceptionally(cause)
        }
    }
}

/** One bounded queue and one HTTP sender per transmission. */
internal class HttpPcmSender(
    scope: CoroutineScope,
    send: suspend (ByteArray) -> Unit,
    onFailure: (Exception) -> Unit,
) {
    private val frames = Channel<ByteArray>(16)
    @Volatile private var failed = false
    private val job = scope.launch {
        try {
            for (first in frames) {
                val body = ByteArrayOutputStream(8192)
                body.write(first)
                while (body.size() + 640 <= 8192) body.write(frames.tryReceive().getOrNull() ?: break)
                send(body.toByteArray())
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            failed = true
            onFailure(error)
        }
    }

    fun offer(frame: ByteArray) = frames.trySend(frame).isSuccess

    fun abort() {
        job.cancel()
        frames.cancel()
    }

    suspend fun finish(): Boolean {
        frames.close()
        return try {
            // 16 queued 20 ms frames plus one network turn. A stalled transport
            // must not delay the board's OFF until its own speech watchdog.
            withTimeoutOrNull(400) { job.join(); !failed && !job.isCancelled } ?: false
        } finally {
            abort() // Also cancels a suspended BoardApi.sendPcm and its OkHttp call.
            job.join()
        }
    }
}
