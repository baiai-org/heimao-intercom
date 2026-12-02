package net.openradiolink.app

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HomeCardActivityTest {
    @Test fun continuousRfP2pAndMqttKeepReceiveAcrossShortGaps() = runTest {
        for (mode in 0..2) {
            val raw = MutableStateFlow(RadioActivity.IDLE)
            val rendered = mutableListOf<RadioActivity>()
            val job = launch { RadioStateRules.homeCardActivity(raw).collect { rendered.add(it) } }
            runCurrent()
            var timeline = RadioActivityState()
            var stamp = 0L
            fun onBoard(receiving: Boolean) {
                val sample = RadioActivitySample("01234567", ++stamp, false, receiving, mode, true)
                timeline = timeline.accept(sample, testScheduler.currentTime)
                raw.value = RadioStateRules.activity(true, false, JSONObject(), timeline.sample)
            }
            onBoard(true)
            runCurrent()
            repeat(60) {
                advanceTimeBy(820)
                onBoard(false)
                runCurrent()
                advanceTimeBy(180)
                onBoard(true)
                runCurrent()
            }
            assertEquals(listOf(RadioActivity.IDLE, RadioActivity.RECEIVE), rendered)
            onBoard(false)
            runCurrent()
            advanceTimeBy(299)
            runCurrent()
            assertEquals(RadioActivity.RECEIVE, rendered.last())
            advanceTimeBy(1)
            runCurrent()
            assertEquals(RadioActivity.IDLE, rendered.last())
            job.cancel()
        }
    }

    @Test fun transmitCancelsPendingIdleAndARecreatedSessionStartsClean() = runTest {
        val raw = MutableStateFlow(RadioActivity.RECEIVE)
        val rendered = mutableListOf<RadioActivity>()
        val job = launch { RadioStateRules.homeCardActivity(raw).collect { rendered.add(it) } }
        runCurrent()
        raw.value = RadioActivity.IDLE
        runCurrent()
        advanceTimeBy(100)
        raw.value = RadioActivity.TRANSMIT
        runCurrent()
        assertEquals(listOf(RadioActivity.RECEIVE, RadioActivity.TRANSMIT), rendered)
        job.cancel()
        raw.value = RadioActivity.IDLE
        val restarted = mutableListOf<RadioActivity>()
        val second = launch { RadioStateRules.homeCardActivity(raw).collect { restarted.add(it) } }
        runCurrent()
        assertEquals(listOf(RadioActivity.IDLE), restarted)
        second.cancel()
    }
}
