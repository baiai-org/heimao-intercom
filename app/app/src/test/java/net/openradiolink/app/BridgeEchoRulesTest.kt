package net.openradiolink.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BridgeEchoRulesTest {
    @Test fun parsesMillisecondsAndSecondsWithinRange() {
        listOf("0.001" to 1, "0.200" to 200, "1.250" to 1250, "5.000" to 5000).forEach { (s, ms) ->
            assertEquals(ms, BridgeEchoRules.parseMs(s, false))
            assertEquals(s, BridgeEchoRules.format(ms, false))
            assertEquals(ms, BridgeEchoRules.parseMs(ms.toString(), true))
        }
    }

    @Test fun rejectsOutOfRangeAndMalformedInputs() {
        listOf("0", "5001", "-1", "1.5", "", "abc").forEach { s ->
            assertThrows(Exception::class.java) { BridgeEchoRules.parseMs(s, true) }
        }
        listOf("0", "0.0001", "5.001", "-0.1", "1e2").forEach { s ->
            assertThrows(Exception::class.java) { BridgeEchoRules.parseMs(s, false) }
        }
    }

    @Test fun encodesAndReadsIndependentModes() {
        assertEquals("1,200,300", BridgeEchoRules.encode(BridgeEchoRules.Config(true, 200, 300)))
        assertEquals("0,1,5000", BridgeEchoRules.encode(BridgeEchoRules.Config(false, 1, 5000)))
        assertEquals("bridge_echo_p2p", BridgeEchoRules.key(1))
        assertEquals("bridge_echo_relay", BridgeEchoRules.key(2))
        assertThrows(Exception::class.java) { BridgeEchoRules.key(0) }

        assertNull(BridgeEchoRules.read(JSONObject(), 1))
        val status = JSONObject(
            """{"bridge_echo":{"version":1,"state":"idle","remaining_ms":0,"p2p":{"en":1,"delay_ms":1,"dur_ms":5000},"relay":{"en":0,"delay_ms":250,"dur_ms":400}}}"""
        )
        assertEquals(BridgeEchoRules.Config(true, 1, 5000), BridgeEchoRules.read(status, 1))
        assertEquals(BridgeEchoRules.Config(false, 250, 400), BridgeEchoRules.read(status, 2))
        status.getJSONObject("bridge_echo").put("version", 2)
        assertNull(BridgeEchoRules.read(status, 1))
    }

    @Test fun confirmsSavedModeAndFallsBackOnlyWhenAckFieldIsAbsent() {
        val status = JSONObject("""{"bridge_echo":{"version":1,"p2p":{"en":1,"delay_ms":200,"dur_ms":300}}}""")
        val ack = JSONObject("""{"ok":true,"bridge_echo_config":{"mode":1,"en":0,"delay_ms":1000,"dur_ms":2000}}""")
        val stored = BridgeEchoRules.Config(false, 1000, 2000)
        assertEquals(stored, BridgeEchoRules.confirmed(ack, status, 1))
        assertNull(BridgeEchoRules.confirmed(ack, status, 2))
        val updated = BridgeEchoRules.withConfig(status, 1, stored)
        assertEquals(stored, BridgeEchoRules.read(updated, 1))
        val legacyAck = JSONObject().put("ok", true)
        val legacy = BridgeEchoRules.Config(true, 200, 300)
        assertEquals(legacy, BridgeEchoRules.confirmed(legacyAck, status, 1))
        assertNull(BridgeEchoRules.confirmed(legacyAck, null, 1))
        assertNull(BridgeEchoRules.confirmed(legacyAck.put("bridge_echo_config", JSONObject.NULL), status, 1))
    }

    @Test fun formatsPhysicalTimingAndSkipReasonForTheMatchingMode() {
        val status = JSONObject("""{"bridge_echo":{"version":1,"last":{"mode":1,"reason":"completed","actual_delay_ms":350,"actual_duration_ms":200}}}""")
        assertEquals("最近一次伪回波 · 已完成 · 实际延时 350 ms · 实际时长 200 ms", BridgeEchoRules.lastSummary(status, 1))
        assertNull(BridgeEchoRules.lastSummary(status, 2))
        val last = status.getJSONObject("bridge_echo").getJSONObject("last")
        last.put("reason", "rx_guard").put("actual_delay_ms", JSONObject.NULL)
            .put("actual_duration_ms", JSONObject.NULL)
        assertEquals("最近一次伪回波 · 接收保护中，已跳过", BridgeEchoRules.lastSummary(status, 1))
        last.put("reason", "short_rx")
        assertEquals("最近一次伪回波 · 接收时间过短，已跳过", BridgeEchoRules.lastSummary(status, 1))
        last.put("reason", "rx_aborted")
        assertEquals("最近一次伪回波 · 接收话段未正常结束，已跳过", BridgeEchoRules.lastSummary(status, 1))
    }
}
