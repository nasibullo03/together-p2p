package dev.together.p2p.location

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackingModeControllerTest {

    @Test
    fun stationaryBalancedModeSchedulesDutyCycleSleepAndWakesOnMotion() {
        val ctrl = TrackingModeController(initialNowMs = 0L)
        ctrl.setMode(TrackingMode.BALANCED_BACKGROUND, nowUtcMs = 0L)

        // Initially moving
        val moving = ctrl.evaluate(nowUtcMs = 60_000L)
        assertFalse(moving.isStationary)
        assertTrue(moving.torAwake)
        assertEquals(15_000L, moving.locationPollIntervalMs)
        assertEquals(15f, moving.minDistanceMeters)

        // After 6 minutes without significant displacement -> enters stationary GPS slowdown, Tor stays WARM!
        val stationary = ctrl.evaluate(nowUtcMs = 6 * 60_000L)
        assertTrue(stationary.isStationary)
        assertTrue("Warm Tor must remain awake when parked", stationary.torAwake)
        assertEquals(TorCycleAction.STAY_AWAKE, stationary.cycleAction)
        assertEquals(180_000L, stationary.locationPollIntervalMs)
        assertEquals(60f, stationary.minDistanceMeters)

        // When Doze keepalive check-in window arrives -> still STAY_AWAKE (no Tor sleep)
        val wakeTick = ctrl.evaluate(nowUtcMs = 13 * 60_000L)
        assertEquals(TorCycleAction.STAY_AWAKE, wakeTick.cycleAction)

        // Significant motion speeds GPS polling right back up
        ctrl.onSignificantMotion(nowUtcMs = 14 * 60_000L)
        val wokenByMotion = ctrl.evaluate(nowUtcMs = 14 * 60_000L)
        assertFalse(wokenByMotion.isStationary)
        assertTrue(wokenByMotion.torAwake)
        assertEquals(15_000L, wokenByMotion.locationPollIntervalMs)
        assertEquals(TorCycleAction.STAY_AWAKE, wokenByMotion.cycleAction)
    }

    @Test
    fun liveModeKeepsTunnelWarmAtShortIntervals() {
        val ctrl = TrackingModeController(initialNowMs = 0L)
        ctrl.setMode(TrackingMode.LIVE, nowUtcMs = 1_000L)

        val live = ctrl.evaluate(nowUtcMs = 10 * 60_000L)
        assertTrue(live.torAwake)
        assertTrue(live.locationPollIntervalMs in 4_000L..10_000L)
        assertEquals(5f, live.minDistanceMeters)
        assertEquals(TorCycleAction.STAY_AWAKE, live.cycleAction)
    }

    @Test
    fun pauseModeEmitsPausedPacketAndStopsService() {
        val ctrl = TrackingModeController(initialNowMs = 0L)
        ctrl.setMode(TrackingMode.BALANCED_BACKGROUND, nowUtcMs = 0L)
        val decision = ctrl.setMode(TrackingMode.PAUSED, nowUtcMs = 5_000L)

        assertTrue(decision.shouldStopService)
        assertFalse(decision.torAwake)
        assertEquals(TorCycleAction.SLEEP, decision.cycleAction)

        val pausedPacket = ctrl.buildPausedLocationPacket(seqId = 77L, nowUtcMs = 5_000L, batteryPct = 80, isCharging = false)
        assertTrue(pausedPacket.isPaused)
        assertEquals(77L, pausedPacket.seqId)
    }
}
