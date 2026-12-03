package net.openradiolink.app

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RadioUiRulesTest {
    @Test fun frequencyAcceptsExactStepsAndBandEdges() {
        assertEquals("145.0125",RadioUiRules.frequency("145.0125","134","174"))
        assertEquals("400.0000",RadioUiRules.frequency("400","400","480"))
        assertEquals("480.0000",RadioUiRules.frequency("480","400","480"))
        listOf("399.9875","480.0125","433.1234","NaN","").forEach{input->assertThrows(Exception::class.java){RadioUiRules.frequency(input,"400","480")}}
        assertThrows(Exception::class.java){RadioUiRules.frequency("145","","")}
    }
    @Test fun unknownFrequencyDoesNotLookLikeARealTuning() {
        assertEquals("—.————",RadioUiRules.displayFrequency("0"))
        assertEquals("—.————",RadioUiRules.displayFrequency(""))
        assertEquals("145.5000",RadioUiRules.displayFrequency("145.5"))
    }
    @Test fun negotiatedFineStepsPreserveRequestedValuesAndRejectSixPointTwoFive() {
        assertEquals(12500,RadioUiRules.frequencyGridHz(JSONObject()))
        assertEquals(12500,RadioUiRules.frequencyGridHz(JSONObject().put("freq_grid_hz",1)))
        assertEquals(500,RadioUiRules.frequencyGridHz(JSONObject().put("freq_grid_hz",500)))
        for((hz,expected) in listOf(1000 to "145.0010",2500 to "145.0025",5000 to "145.0050")){
            assertEquals(expected,RadioUiRules.stepFrequency("145.0000",hz,"134","174",500))
            assertEquals("145.0000",RadioUiRules.stepFrequency(expected,-hz,"134","174",500))
        }
        assertEquals("438.5025",RadioUiRules.frequency("438.5025","400","480",500))
        listOf("145.00625","145.0062","145.0063","145.0001","145.00624","1.45e2").forEach{
            assertThrows(Exception::class.java){RadioUiRules.frequency(it,"134","174",500)}
        }
        assertThrows(Exception::class.java){RadioUiRules.frequency("145.00625","134","174")}
        assertThrows(Exception::class.java){RadioUiRules.stepFrequency("174.0000",1000,"134","174",500)}
    }
    @Test fun channelNamesUseFirmwareByteLimit() {
        assertNull(RadioUiRules.nameError("测试信道12345678901"))
        assertNotNull(RadioUiRules.nameError("测试信道123456789012"))
        assertNotNull(RadioUiRules.nameError("   "))
    }
    @Test fun favoritesSurviveIndexChangesAndDistinguishTones() {
        val c=JSONObject().put("i",4).put("name","本地").put("rx",433.5).put("tx",433.5).put("txt","0000")
        val key=RadioUiRules.channelKey(c)
        assertEquals(key,RadioUiRules.channelKey(JSONObject(c.toString()).put("i",1)))
        assertNotEquals(key,RadioUiRules.channelKey(JSONObject(c.toString()).put("txt","0067")))
    }
    @Test fun numericValidationUsesFirmwareLimits() {
        assertNull(RadioUiRules.parameterError("gain","255"))
        assertNotNull(RadioUiRules.parameterError("gain","0"))
        assertNull(RadioUiRules.parameterError("micgain","7"))
        assertNotNull(RadioUiRules.parameterError("sq","9"))
        assertNotNull(RadioUiRules.parameterError("eq_mic_air","6.1"))
    }
    @Test fun transmitLimitUsesIntegralSeconds() {
        listOf("5", "180", "600").forEach {
            assertNull(RadioUiRules.parameterError("tx_timeout_s", it))
        }
        listOf("", "4", "601", "5.0", "5e1", "+5", " 5").forEach {
            assertNotNull(RadioUiRules.parameterError("tx_timeout_s", it))
        }
        listOf(5, 180, 600).forEach {
            assertEquals(it, RadioUiRules.txTimeoutSeconds(JSONObject().put("tx_timeout_s", it)))
        }
        listOf(4, 601, 5.5, "180").forEach {
            assertNull(RadioUiRules.txTimeoutSeconds(JSONObject().put("tx_timeout_s", it)))
        }
        assertNull(RadioUiRules.txTimeoutSeconds(JSONObject()))
    }
    @Test fun gainDbConversionMatchesPanelAndSupportsOff() {
        assertEquals("0 dB", RadioUiRules.displayGainDb("txgain", "16"))
        assertEquals("+16 dB", RadioUiRules.displayGainDb("gain", "96"))
        assertEquals("+24 dB", RadioUiRules.displayGainDb("ntxgain", "254"))
        assertEquals("关闭", RadioUiRules.displayGainDb("bgtx", "0"))
        assertEquals("+12 dB", RadioUiRules.displayGainDb("bgtx", "64"))
        assertEquals("关闭", RadioUiRules.displayGainDb("rxnetgain", "0"))
        assertEquals("+12 dB", RadioUiRules.displayGainDb("rxnetgain", "64"))
        assertEquals("+24 dB", RadioUiRules.displayGainDb("micgain", "4"))
        assertEquals("0 dB", RadioUiRules.displayGainDb("micgain", "0"))

        assertEquals(16, RadioUiRules.gainDbToRaw("txgain", 0))
        assertEquals(64, RadioUiRules.gainDbToRaw("rxnetgain", 12))
        assertEquals(0, RadioUiRules.gainDbToRaw("bgtx", null))
        assertEquals(1, RadioUiRules.gainDbToRaw("txgain", -24))
        assertEquals(254, RadioUiRules.gainDbToRaw("txgain", 24))

        assertEquals(true to 12, RadioUiRules.parseGainDbInput("txgain", "+12 dB"))
        assertEquals(true to -6, RadioUiRules.parseGainDbInput("txgain", "-6"))
        assertEquals(true to null, RadioUiRules.parseGainDbInput("bgtx", "关闭"))
        assertEquals(false to null, RadioUiRules.parseGainDbInput("txgain", "关闭"))
        assertNull(RadioUiRules.parameterError("rxnetgain", "0"))
        assertNull(RadioUiRules.parameterError("rxnetgain", "255"))
        assertNotNull(RadioUiRules.parameterError("rxnetgain", "256"))
    }
    @Test fun rfMeterUsesBoardEstimateWithLegacyFallbackAndTxOverride() {
        val legacy = RfSignalSample.parse(JSONObject().put("rssi", 52))
        val current = RfSignalSample.parse(JSONObject("""{"rssi":52,"rf_rx_dbm":-90,"rssi_age_ms":35}"""))
        assertEquals("≈ -85 dBm", RadioUiRules.formatRfDbm(legacy, false))
        assertEquals("≈ -90 dBm", RadioUiRules.formatRfDbm(current, false))
        assertEquals("TX", RadioUiRules.formatRfDbm(current, true))
        val unavailable = RfSignalSample.parse(JSONObject("""{"rssi":52,"rf_rx_dbm":null,"rssi_age_ms":null}"""))
        assertEquals("-- dBm", RadioUiRules.formatRfDbm(unavailable, false))
        assertEquals("-- dBm", RadioUiRules.formatRfDbm(null, false))
        assertEquals(0.5f, RadioUiRules.rfMeterFraction(60, false), 0.001f)
        assertEquals(0f, RadioUiRules.rfMeterFraction(60, true), 0.001f)
        assertEquals(1f, RadioUiRules.rfMeterFraction(150, false), 0.001f)
    }

    @Test fun boardSampleExpiresUsingReportedAgeAndTimeSinceReceipt() {
        val sample = RfSignalSample.parse(JSONObject("""{"rssi":0,"rf_rx_dbm":-142,"rssi_age_ms":1400}"""))!!
        val reading = TimedRfSignal(sample, 1000)
        assertEquals(0, reading.current(1100)?.rssi)
        assertEquals("≈ -142 dBm", RadioUiRules.formatRfDbm(reading.current(1100), false))
        assertNull(reading.current(1101))
        assertNull(TimedRfSignal(sample.copy(ageMs=1501), 1000).current(1000))
        assertNull(TimedRfSignal(sample.copy(ageMs=null), 1000).current(1000))
        assertNull(RadioUiRules.effectiveRfSignal(false, RadioActivityState(), reading))
        assertEquals(reading, RadioUiRules.effectiveRfSignal(true, RadioActivityState(), reading))
    }
}
