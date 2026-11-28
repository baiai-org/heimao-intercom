package net.openradiolink.app

import java.io.IOException
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PttAudioTransportTest {
    private fun reply(id: Long, tx: Long, sid: Long = 11, ok: Boolean = true) =
        JSONObject().put("sid", sid).put("tx", tx).put("id", id).put("ok", ok)

    @Test fun immediateAckAndDuplicateDuringMicrophoneStartup() = runTest {
        val acks = PttAcknowledgments(11)
        val req = acks.register(1, 4)
        acks.receive(reply(1, 4))
        acks.receive(reply(1, 4, ok = false))
        assertTrue(acks.await(req).getBoolean("ok"))
    }

    @Test fun wrongSessionAndRetiredTransmissionCannotCompleteNewRequest() = runTest {
        val acks = PttAcknowledgments(11)
        val old = acks.register(1, 4)
        acks.discard(old) // Microphone failed to open.
        val next = acks.register(2, 5)
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { acks.await(next) }
        acks.receive(reply(1, 4))
        acks.receive(reply(2, 4))
        acks.receive(reply(2, 5, sid = 12))
        assertFalse(next.result.isCompleted)
        acks.receive(reply(2, 5, ok = false))
        assertFalse(waiting.await().getBoolean("ok"))
    }

    @Test fun boardRejectsOnBeforeAdvancingTxButPreservesThisRequestId() = runTest {
        val acks = PttAcknowledgments(11)
        for ((index, reason) in listOf("tail_pending", "busy", "network_not_ready", "radio_not_ready").withIndex()) {
            val id = index.toLong() + 1
            val req = acks.register(id, 5)
            val rejection = reply(id, 4, ok = false).put("reason", reason)
            acks.receive(rejection)
            val ack = acks.await(req)
            assertEquals(reason, assertThrows(PttRejected::class.java) {
                RadioStateRules.validatePtt(ack, 11, 5, id)
            }.reason)
        }
    }

    @Test fun retainsDisconnectReasonEvenBeforeAwaitAndTimesOutMissingResponse() = runTest {
        val acks = PttAcknowledgments(11)
        val req = acks.register(1, 4)
        val cause = IOException("connection lost")
        acks.failAll(cause)
        val error = runCatching { acks.await(req) }.exceptionOrNull()
        assertTrue(error is IOException)
        assertEquals(cause.message, error?.message)
        val missing = acks.register(2, 5)
        assertTrue(runCatching { acks.await(missing) }.exceptionOrNull() is TimeoutCancellationException)
        assertTrue(missing.result.isCancelled)
    }

    @Test fun releaseSendsEveryQueuedFrameBeforeOff() = runTest {
        val firstStarted = CompletableDeferred<Unit>()
        val received = mutableListOf<Int>()
        val sender = HttpPcmSender(this, { bytes ->
            firstStarted.complete(Unit)
            delay(60)
            received += bytes.map(Byte::toInt)
        }, { throw it })
        assertTrue(sender.offer(byteArrayOf(1)))
        firstStarted.await()
        assertTrue(sender.offer(byteArrayOf(2)))
        assertTrue(sender.offer(byteArrayOf(3)))
        assertTrue(sender.finish())
        assertEquals(listOf(1, 2, 3), received)
        assertFalse(sender.offer(byteArrayOf(4)))
    }

    @Test fun emergencyStopCancelsInFlightAndDropsQueuedOldFrames() = runTest {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val writes = mutableListOf<Int>()
        val sender = HttpPcmSender(this, { bytes ->
            writes += bytes.map(Byte::toInt)
            started.complete(Unit)
            try { awaitCancellation() } finally { cancelled.complete(Unit) }
        }, { throw it })
        sender.offer(byteArrayOf(1))
        started.await()
        sender.offer(byteArrayOf(2))
        sender.abort()
        cancelled.await()
        assertFalse(sender.finish())
        assertEquals(listOf(1), writes)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun drainUsesBoundedGracePeriodAndDoesNotSendDiscardedFrames() = runTest {
        val started = CompletableDeferred<Unit>()
        val writes = mutableListOf<Int>()
        val sender = HttpPcmSender(this, { bytes ->
            writes += bytes.map(Byte::toInt)
            started.complete(Unit)
            awaitCancellation()
        }, { throw it })
        sender.offer(byteArrayOf(1))
        started.await()
        sender.offer(byteArrayOf(2))
        val before = testScheduler.currentTime
        assertFalse(sender.finish())
        assertEquals(400L, testScheduler.currentTime - before)
        assertEquals(listOf(1), writes)
    }

    @Test fun drainDeadlineCancelsActualBoardApiRequestAndNextTransmissionCanSend() = runBlocking {
        val server = MockWebServer()
        server.start()
        val api = BoardApi(AccessPoint(address = server.url("/").toString()))
        val sender = HttpPcmSender(this + Dispatchers.IO, { api.sendPcm(11, 4, it) }, { throw it })
        try {
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            assertTrue(sender.offer(byteArrayOf(1, 0)))
            assertEquals("/api/sdr_tx?sid=11&tx=4", server.takeRequest(3, TimeUnit.SECONDS)?.path)
            assertTrue(sender.offer(byteArrayOf(2, 0)))
            withTimeout(2000) { assertFalse(sender.finish()) }
            server.enqueue(MockResponse().setBody("{}"))
            withTimeout(2000) { api.sendPcm(11, 5, byteArrayOf(3, 0)) }
            assertEquals("/api/sdr_tx?sid=11&tx=5", server.takeRequest(2, TimeUnit.SECONDS)?.path)
            assertEquals(2, server.requestCount)
        } finally {
            sender.abort()
            api.close()
            server.shutdown()
        }
    }

    @Test fun emergencyAbortClosesTheBlockedHttpConnectionOnTheWire() = runBlocking {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val api = BoardApi(AccessPoint(address = "http://127.0.0.1:${server.localPort}/"))
        val bodyReceived = CompletableDeferred<Unit>()
        val peerSawClose = async(Dispatchers.IO) {
            server.soTimeout = 4000
            server.accept().use { connection ->
                connection.soTimeout = 4000
                val input = connection.getInputStream().buffered()
                var lastFourBytes = 0
                while (lastFourBytes != 0x0D0A0D0A) {
                    val next = input.read()
                    check(next >= 0) { "Request ended before its headers" }
                    lastFourBytes = (lastFourBytes shl 8) or next
                }
                val pcm = ByteArray(2)
                DataInputStream(input).readFully(pcm)
                assertArrayEquals(byteArrayOf(1, 0), pcm)
                bodyReceived.complete(Unit)
                // The peer deliberately withholds its HTTP response.
                try { input.read() == -1 } catch (_: SocketException) { true }
            }
        }
        val sender = HttpPcmSender(this + Dispatchers.IO, { api.sendPcm(11, 4, it) }, { throw it })
        try {
            assertTrue(sender.offer(byteArrayOf(1, 0)))
            withTimeout(4000) { bodyReceived.await() }
            sender.abort()
            assertTrue(withTimeout(2000) { peerSawClose.await() })
        } finally {
            sender.abort()
            api.close()
            server.close()
        }
    }
}
