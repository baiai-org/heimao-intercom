package net.openradiolink.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TailSettingsTest {
    @Test fun parsesGainDbAndSupportsOldFirmware() {
        val oldStatus = JSONObject("""{"tail":{"id":2,"modes":7,"mode":0,"enabled":true,"custom_s":0.0}}""")
        val oldParsed = TailSettings.parse(oldStatus)
        assertNotNull(oldParsed)
        assertNull(oldParsed!!.gainDb)

        val newStatus = JSONObject("""{"tail":{"id":2,"modes":7,"mode":0,"enabled":true,"custom_s":0.0,"gain_db":-12}}""")
        val newParsed = TailSettings.parse(newStatus)
        assertNotNull(newParsed)
        assertEquals(-12, newParsed!!.gainDb)

        val maxStatus = JSONObject("""{"tail":{"id":1,"modes":1,"mode":0,"enabled":true,"custom_s":0.0,"gain_db":6}}""")
        assertEquals(6, TailSettings.parse(maxStatus)!!.gainDb)

        val minStatus = JSONObject("""{"tail":{"id":1,"modes":1,"mode":0,"enabled":true,"custom_s":0.0,"gain_db":-24}}""")
        assertEquals(-24, TailSettings.parse(minStatus)!!.gainDb)

        // Out-of-range gain_db safely ignored as null rather than breaking tail parsing
        val badGain = JSONObject("""{"tail":{"id":1,"modes":1,"mode":0,"enabled":true,"custom_s":0.0,"gain_db":7}}""")
        assertNull(TailSettings.parse(badGain)!!.gainDb)
    }

    @Test fun formatsGainStrings() {
        assertEquals("+6 dB", TailSettings.formatGain(6))
        assertEquals("0 dB", TailSettings.formatGain(0))
        assertEquals("-24 dB", TailSettings.formatGain(-24))
    }
}
