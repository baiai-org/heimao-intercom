package net.openradiolink.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PortSettingsTest {
    @Test
    fun validatesPortBoundsAndConflicts() {
        assertEquals(Triple(8080, 8443, 55000), PortRules.validate("8080", "8443", "55000"))
        assertThrows(IllegalArgumentException::class.java) { PortRules.validate("0", "443", "54321") }
        assertThrows(IllegalArgumentException::class.java) { PortRules.validate("80", "80", "54321") }
        assertThrows(IllegalArgumentException::class.java) { PortRules.validate("80", "65536", "54321") }
        assertThrows(IllegalArgumentException::class.java) { PortRules.validate("80", "443", "1023") }
    }

    @Test
    fun parsesStatusAndReply() {
        val status = JSONObject(
            """{"ports":{"http":8080,"https":8443,"p2p":55001,"active_http":80,"active_https":443,"ap_fallback":true}}"""
        )
        val parsed = PortRules.fromStatus(status)
        assertEquals(8080, parsed.http)
        assertEquals(8443, parsed.https)
        assertEquals(55001, parsed.p2p)
        assertEquals(80, parsed.activeHttp)
        assertEquals(443, parsed.activeHttps)
        assertTrue(parsed.apFallback)

        val reply = JSONObject(
            """{"ok":true,"http":8080,"https":8443,"p2p":55001,"active_http":8080,"active_https":8443,"ap_fallback":false,"restarting":true,"p2p_restarted":true}"""
        )
        val applied = PortRules.fromReply(reply)
        assertTrue(applied.restarting)
        assertTrue(applied.p2pRestarted)
        assertEquals(8080, applied.ports.activeHttp)
    }

    @Test
    fun migratesLanAndHotspotEndpointsAndProtectsPublicProxyAndSetup() {
        val prev = BoardPorts(http = 80, https = 443, p2p = 54321, activeHttp = 80, activeHttps = 443)
        val next = BoardPorts(http = 8080, https = 8443, p2p = 54321, activeHttp = 8080, activeHttps = 8443)

        val lanHttp = AccessPoint(label = "局域网", address = "http://10.10.1.198/", mode = "LAN")
        val migratedHttp = PortRules.migrateEndpoint(lanHttp, prev, next)
        assertNotNull(migratedHttp)
        assertEquals("http://10.10.1.198:8080/", migratedHttp!!.address)

        val lanHttps = AccessPoint(label = "局域网", address = "https://10.10.1.198/", mode = "LAN")
        val migratedHttps = PortRules.migrateEndpoint(lanHttps, prev, next)
        assertNotNull(migratedHttps)
        assertEquals("https://10.10.1.198:8443/", migratedHttps!!.address)

        val setup = AccessPoint(label = "配网热点", address = "https://192.168.4.1/", mode = "SETUP")
        assertNull(PortRules.migrateEndpoint(setup, prev, next))

        val publicProxy = AccessPoint(label = "公网", address = "https://radio.example.com:9443/board/", mode = "PUBLIC")
        assertNull(PortRules.migrateEndpoint(publicProxy, prev, next))

        val publicDirect = AccessPoint(label = "公网直连", address = "https://radio.example.com/", mode = "PUBLIC")
        val migratedDirect = PortRules.migrateEndpoint(publicDirect, prev, next)
        assertNotNull(migratedDirect)
        assertEquals("https://radio.example.com:8443/", migratedDirect!!.address)
    }

    @Test
    fun formatsWebPanelUrlWithCustomHttpsPort() {
        assertEquals(
            "https://10.10.1.198/",
            PortRules.webPanelUrl("http://10.10.1.198:8080/", BoardPorts(http = 8080, https = 443))
        )
        assertEquals(
            "https://10.10.1.198:8443/",
            PortRules.webPanelUrl("http://10.10.1.198:8080/", BoardPorts(http = 8080, https = 8443))
        )
    }
}
