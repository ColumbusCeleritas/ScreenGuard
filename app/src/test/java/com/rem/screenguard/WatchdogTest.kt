package com.rem.screenguard

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * v0.19.13 (vc92, new DevOps rule): unit tests for the SHIPPED
 * watchdog logic — Watchdog.evaluatePure / livenessPure /
 * alertStampAfterAttempt / silenceMsPure are the actual pure
 * functions Watchdog.evaluate, Watchdog.liveness and
 * Watchdog.evaluateAndAct call, not a re-implementation (the vc91
 * Python bench tested a replica and could not see the Q2/Q4
 * wiring defects the 2026-11-26 audit confirmed).
 *
 * JUnit 4 only, no Android dependencies: every input is explicit.
 *
 * STATUS: UNRUN — written 2026-11-26 when no build machine was
 * available (laptop ALIZU08 off, SSH not yet re-established).
 * They must be run by the ship gate before vc92 is called built,
 * let alone done; the field kill-test (audit fix 8) remains the
 * acceptance gate on top of these.
 */
class WatchdogTest {

    private val min = 60_000L

    // ---------- evaluatePure: the 30-min alert evaluator ----------

    @Test
    fun freshHeartbeatIsAlive() {
        val v = Watchdog.evaluatePure(
            bootstrapped = true, svcState = "on", listedEnabled = true,
            lastAliveWall = 1_000_000L, lastAliveElapsed = 100_000L,
            nowElapsed = 100_000L + 15_000L // one heartbeat later
        )
        assertEquals(Watchdog.State.ALIVE, v.state)
        assertEquals(15_000L, v.silenceMs)
    }

    @Test
    fun staleOverThirtyMinutesIsSilent() {
        val v = Watchdog.evaluatePure(
            bootstrapped = true, svcState = "on", listedEnabled = true,
            lastAliveWall = 1_000_000L, lastAliveElapsed = 100_000L,
            nowElapsed = 100_000L + 31 * min
        )
        assertEquals(Watchdog.State.SILENT, v.state)
        assertEquals(31 * min, v.silenceMs)
    }

    @Test
    fun exactlyThirtyMinutesIsStillAlive() {
        // The vc91 rule is silence > STALE_MS, not >=.
        val v = Watchdog.evaluatePure(
            bootstrapped = true, svcState = "on", listedEnabled = true,
            lastAliveWall = 1_000_000L, lastAliveElapsed = 100_000L,
            nowElapsed = 100_000L + Watchdog.STALE_MS
        )
        assertEquals(Watchdog.State.ALIVE, v.state)
    }

    @Test
    fun previousBootStampAgesFromThisBootsUptime() {
        // Stamp from a previous boot: elapsed clock has reset, so
        // lastAliveElapsed > nowElapsed. Phone-off time must not
        // count as blind: at 10 min uptime the verdict is ALIVE
        // even though the wall-clock gap could be hours…
        val young = Watchdog.evaluatePure(
            bootstrapped = true, svcState = "on", listedEnabled = true,
            lastAliveWall = 1_000_000L, lastAliveElapsed = 9_999_999L,
            nowElapsed = 10 * min
        )
        assertEquals(Watchdog.State.ALIVE, young.state)
        assertEquals(10 * min, young.silenceMs)
        // …and only once THIS boot has been up past STALE_MS with
        // no new heartbeat does the failed rebind become SILENT.
        val old = Watchdog.evaluatePure(
            bootstrapped = true, svcState = "on", listedEnabled = true,
            lastAliveWall = 1_000_000L, lastAliveElapsed = 9_999_999L,
            nowElapsed = 31 * min
        )
        assertEquals(Watchdog.State.SILENT, old.state)
        assertEquals(31 * min, old.silenceMs)
    }

    @Test
    fun notListedIsOffAsCurrentlyClassified() {
        // Audit fix 7 is Alejandro's open decision and is NOT
        // changed in vc92: svc_state "on" in the ledger but the
        // system no longer listing the service classifies OFF.
        // This test pins the CURRENT classification so a future
        // change is a deliberate diff, not an accident.
        val v = Watchdog.evaluatePure(
            bootstrapped = true, svcState = "on", listedEnabled = false,
            lastAliveWall = 1_000_000L, lastAliveElapsed = 100_000L,
            nowElapsed = 100_000L + 60 * min
        )
        assertEquals(Watchdog.State.OFF, v.state)
    }

    @Test
    fun svcStateOffAndNeverOnClassifyAsBefore() {
        assertEquals(
            Watchdog.State.OFF,
            Watchdog.evaluatePure(
                bootstrapped = true, svcState = "off", listedEnabled = true,
                lastAliveWall = 1_000_000L, lastAliveElapsed = 100_000L,
                nowElapsed = 100_000L + 60 * min
            ).state
        )
        assertEquals(
            Watchdog.State.NEVER_ON,
            Watchdog.evaluatePure(
                bootstrapped = false, svcState = "", listedEnabled = false,
                lastAliveWall = 0L, lastAliveElapsed = 0L, nowElapsed = 0L
            ).state
        )
        assertEquals(
            Watchdog.State.NEVER_ON,
            Watchdog.evaluatePure(
                bootstrapped = true, svcState = "on", listedEnabled = true,
                lastAliveWall = 0L, lastAliveElapsed = 0L, nowElapsed = 60 * min
            ).state
        )
    }

    // ---------- alert accounting: delivery honesty (fixes 3+4) ----

    @Test
    fun undeliverableAlertAttemptDoesNotStampLastAlert() {
        // The vc91 field failure in one assertion: an alert that
        // could not be delivered (no POST_NOTIFICATIONS grant /
        // notifications disabled) must NOT earn the last_alert_wall
        // stamp — otherwise the 2 h re-alert suppression swallows
        // every later, deliverable attempt.
        val previous = 0L
        val after = Watchdog.alertStampAfterAttempt(
            previousStamp = previous, nowWall = 5_000_000L, deliverable = false
        )
        assertEquals(previous, after)
    }

    @Test
    fun deliverableAlertAttemptStampsLastAlert() {
        val after = Watchdog.alertStampAfterAttempt(
            previousStamp = 0L, nowWall = 5_000_000L, deliverable = true
        )
        assertEquals(5_000_000L, after)
    }

    // ---------- livenessPure: Home's truthful status (fix 1) ------

    @Test
    fun uiLivenessFreshVsStaleAtTheUiConstant() {
        // Fresh: one heartbeat ago, well inside UI_STALE_MS.
        assertEquals(
            Watchdog.UiLiveness.LIVE,
            Watchdog.livenessPure(
                listedEnabled = true,
                lastAliveWall = 1_000_000L, lastAliveElapsed = 100_000L,
                nowElapsed = 100_000L + 15_000L
            )
        )
        // Exactly at the constant: still LIVE (age <= UI_STALE_MS).
        assertEquals(
            Watchdog.UiLiveness.LIVE,
            Watchdog.livenessPure(
                listedEnabled = true,
                lastAliveWall = 1_000_000L, lastAliveElapsed = 100_000L,
                nowElapsed = 100_000L + Watchdog.UI_STALE_MS
            )
        )
        // One millisecond past it: STALE — Home must show
        // NOT RUNNING, rings stopped, even though the 30-min
        // alert evaluator still calls this ALIVE.
        assertEquals(
            Watchdog.UiLiveness.STALE,
            Watchdog.livenessPure(
                listedEnabled = true,
                lastAliveWall = 1_000_000L, lastAliveElapsed = 100_000L,
                nowElapsed = 100_000L + Watchdog.UI_STALE_MS + 1L
            )
        )
    }

    @Test
    fun uiLivenessNotListedAndNeverStamped() {
        assertEquals(
            Watchdog.UiLiveness.NOT_LISTED,
            Watchdog.livenessPure(
                listedEnabled = false,
                lastAliveWall = 1_000_000L, lastAliveElapsed = 100_000L,
                nowElapsed = 100_000L
            )
        )
        // Listed but no heartbeat was ever stamped: not LIVE.
        assertEquals(
            Watchdog.UiLiveness.STALE,
            Watchdog.livenessPure(
                listedEnabled = true,
                lastAliveWall = 0L, lastAliveElapsed = 0L,
                nowElapsed = 100_000L
            )
        )
    }

    @Test
    fun uiLivenessPreviousBootStampUsesUptimeAgeing() {
        // Previous boot's stamp, phone up 1 min: LIVE for the UI
        // (the service gets its chance to rebind; uptime is the age).
        assertEquals(
            Watchdog.UiLiveness.LIVE,
            Watchdog.livenessPure(
                listedEnabled = true,
                lastAliveWall = 1_000_000L, lastAliveElapsed = 9_999_999L,
                nowElapsed = 1 * min
            )
        )
        // Phone up 5 min with still no new heartbeat: STALE on the
        // UI threshold, long before the 30-min alert threshold.
        assertEquals(
            Watchdog.UiLiveness.STALE,
            Watchdog.livenessPure(
                listedEnabled = true,
                lastAliveWall = 1_000_000L, lastAliveElapsed = 9_999_999L,
                nowElapsed = 5 * min
            )
        )
    }

    @Test
    fun uiThresholdIsNinetySeconds() {
        // Pins the chosen constant (audit fix 1: pick one value in
        // 60–120 s and justify it — six ~15 s heartbeats; see the
        // UI_STALE_MS comment in Watchdog.kt). Changing the
        // constant must change this test deliberately.
        assertEquals(90_000L, Watchdog.UI_STALE_MS)
    }
}
