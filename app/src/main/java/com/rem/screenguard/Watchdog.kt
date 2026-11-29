package com.rem.screenguard

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * v0.19.12 SILENT-DEATH WATCHDOG (design:
 * hidden_files/silent-death-watchdog-design-2026-11-21.md, Option A —
 * approved by Alejandro 2026-11-23; root cause:
 * hidden_files/vc91-root-cause-audit.md).
 *
 * The defect it closes: OxygenOS can kill the accessibility guard
 * process without either OFF callback (a GAP death in the ledger).
 * Android is not obliged to rebind, and vc90 had NO machinery outside
 * the dying process that could notice — the Nov 19→21 blind window
 * ran 40 h 18 min with zero user-facing signal.
 *
 * Shape: a system-scheduled dead-man's check. WorkManager runs the
 * evaluator every 15 min (its floor), a BOOT_COMPLETED receiver and
 * every MainActivity open run it too. The evaluator reads ONLY the
 * accountability ledger's existing liveness state (svc_state +
 * last_alive_wall / last_alive_elapsed in sgaccount) — no new
 * heartbeat store, no change to the ledger's arithmetic, no change
 * to GuardService at all.
 *
 * Semantics (the design's rules):
 *  - Service disabled in Settings (svc_state "off", or the system no
 *    longer lists it) → SILENT. That state is the user's own act,
 *    already visible, and the ledger records it.
 *  - Enabled + heartbeat fresh (≤ STALE_MS) → ALIVE; any posted
 *    alert is cancelled.
 *  - Enabled + heartbeat stale → post a high-importance alert
 *    deep-linking to the Accessibility settings page (the only
 *    revival screen there is — an accessibility service cannot
 *    rebind itself). Re-alert at most once per REALERT_MS while the
 *    window stays open.
 *  - Phone-off time never counts as blind: ages are computed on the
 *    elapsed-realtime clock (which excludes power-off), and a
 *    heartbeat stamped by a previous boot (elapsed clock reset)
 *    ages from THIS boot's uptime instead — a service that fails to
 *    rebind after a reboot alerts only once the phone has been up
 *    STALE_MS with no heartbeat.
 *
 * Failure isolation: every entry point swallows Throwable. A
 * watchdog failure must never take the guard, the UI, or the boot
 * sequence down with it; the worst case is the pre-vc91 behaviour
 * (silence), never a new crash.
 *
 * v0.19.13 (vc92, audit hidden_files/vc92-audit-2026-11-26.md) —
 * vc91 failed its first field test (super power saving death,
 * 2026-11-26: no notification ever appeared and Home still claimed
 * protection). Fixes, mapped to the audit's fix list:
 *  1/2. The evaluation core is now a pure function
 *       ([evaluatePure]) over explicit stamps, unit-tested in
 *       app/src/test; [evaluateAndAct] RETURNS its verdict so
 *       MainActivity can render the not-running state inline —
 *       the notification is the secondary channel, not the only one.
 *       A separate, much shorter UI liveness threshold
 *       ([UI_STALE_MS] / [livenessPure]) drives Home's status.
 *  3/4. Alert delivery is verified before it is accounted:
 *       [postAlert] checks the POST_NOTIFICATIONS grant and
 *       areNotificationsEnabled() first, and last_alert_wall is
 *       stamped ONLY on a verified-deliverable post. An
 *       undeliverable attempt is logged (DebugLog + sgwatchdog
 *       prefs) and does NOT consume the REALERT_MS slot.
 *  5.   The power-return trigger is a WorkManager one-time work
 *       constrained on requiresCharging ([schedulePowerReturn] /
 *       WatchdogPowerWorker, source "power"), re-armed from app
 *       open, boot / package-replace, service connect and every
 *       periodic worker run — the system itself wakes the app and
 *       evaluates when charging begins, the super-power-saving
 *       exit. (Fix pass 1, review D1: the original manifest
 *       PowerReceiver was dead code — neither POWER_CONNECTED nor
 *       POWER_SAVE_MODE_CHANGED is implicit-broadcast-exempt, so a
 *       targetSdk-36 manifest receiver never receives them.)
 *  6.   The scheduler is re-asserted from GuardService connect and
 *       after a package replace, and [ensureScheduled] verifies on
 *       app open that the unique periodic work actually exists,
 *       re-enqueueing with UPDATE when it is missing/stale.
 */
object Watchdog {

    /** Heartbeat silence beyond this, while enabled, is a death. */
    const val STALE_MS = 30L * 60_000L

    /**
     * v0.19.13 (audit fix 1): Home's truthful-status threshold.
     * The guard stamps its heartbeat about every 15 s, and since
     * the review-D2 fix the stamp lands at the top of every tick —
     * before the quarantine-visible early return that previously
     * could repeat for up to the 600 s quarantine cap and stall
     * the heartbeat on a healthy guard — so a stamp is missed
     * only when the service itself is not ticking. 90 s is six
     * missed heartbeats, far beyond tick jitter, yet two orders
     * of magnitude sooner than the 30-min alert threshold: Home
     * must say NOT RUNNING the moment it is opened over a dead
     * guard, not half an hour later.
     */
    const val UI_STALE_MS = 90_000L

    /** While a death window stays open, re-alert at most this often. */
    const val REALERT_MS = 2L * 60 * 60_000L

    private const val FILE = "sgwatchdog"
    private const val CHANNEL_ID = "sg_watchdog"
    private const val NOTIFICATION_ID = 1202
    private const val WORK_NAME = "sg_watchdog_periodic"

    /** Unique name of the charging-constrained power-return work
     *  (fix 5 as corrected by review D1). */
    private const val POWER_WORK_NAME = "sg_watchdog_power_return"

    enum class State { NEVER_ON, OFF, ALIVE, SILENT }

    /** v0.19.13: Home's live status, from the heartbeat — never
     *  from the Settings listing alone (audit Q4). */
    enum class UiLiveness { NOT_LISTED, LIVE, STALE }

    data class Verdict(val state: State, val silenceMs: Long)

    /**
     * Boot-aware silence age, shared by the evaluator and the UI
     * liveness check: within this boot, now − stamp; a stamp from
     * a previous boot (elapsed clock reset: stamp > now, or no
     * stamp) ages from THIS boot's uptime, so phone-off time is
     * never counted as blind. Pure — unit-tested.
     */
    fun silenceMsPure(lastAliveElapsed: Long, nowElapsed: Long): Long =
        if (lastAliveElapsed in 1..nowElapsed) nowElapsed - lastAliveElapsed else nowElapsed

    /**
     * The pure evaluation core (v0.19.13): every input explicit, no
     * Android calls, so the shipped logic itself is what the JUnit
     * tests in app/src/test exercise. Semantics unchanged from
     * vc91 — including the listed=false ⇒ OFF classification,
     * whose reclassification is Alejandro's open decision (audit
     * fix 7, deliberately NOT changed here).
     */
    fun evaluatePure(
        bootstrapped: Boolean,
        svcState: String?,
        listedEnabled: Boolean,
        lastAliveWall: Long,
        lastAliveElapsed: Long,
        nowElapsed: Long
    ): Verdict {
        if (!bootstrapped) return Verdict(State.NEVER_ON, 0L)
        if (svcState != "on") return Verdict(State.OFF, 0L)
        if (!listedEnabled) return Verdict(State.OFF, 0L)
        if (lastAliveWall <= 0L) return Verdict(State.NEVER_ON, 0L)
        val silence = silenceMsPure(lastAliveElapsed, nowElapsed)
        return if (silence > STALE_MS) Verdict(State.SILENT, silence)
        else Verdict(State.ALIVE, silence)
    }

    /**
     * Pure UI liveness (v0.19.13, audit fix 1): listed + heartbeat
     * age ≤ [UI_STALE_MS] ⇒ LIVE; listed + older (or no stamp, or
     * a previous boot's stamp aged past the threshold on this
     * boot's uptime) ⇒ STALE; not listed ⇒ NOT_LISTED.
     */
    fun livenessPure(
        listedEnabled: Boolean,
        lastAliveWall: Long,
        lastAliveElapsed: Long,
        nowElapsed: Long
    ): UiLiveness {
        if (!listedEnabled) return UiLiveness.NOT_LISTED
        if (lastAliveWall <= 0L) return UiLiveness.STALE
        val age = silenceMsPure(lastAliveElapsed, nowElapsed)
        return if (age <= UI_STALE_MS) UiLiveness.LIVE else UiLiveness.STALE
    }

    /**
     * Pure alert accounting (v0.19.13, audit fixes 3+4): the
     * last_alert_wall stamp after an alert attempt. Only a
     * verified-deliverable post earns the stamp (and with it the
     * REALERT_MS suppression); an undeliverable attempt leaves the
     * previous stamp untouched so the next evaluation retries.
     */
    fun alertStampAfterAttempt(previousStamp: Long, nowWall: Long, deliverable: Boolean): Long =
        if (deliverable) nowWall else previousStamp

    /** Pure read of the ledger's liveness state — the same
     *  dual-clock rules Accountability.reconcile uses. */
    fun evaluate(ctx: Context): Verdict {
        val p = Accountability.prefs(ctx)
        return evaluatePure(
            bootstrapped = p.getBoolean("bootstrapped", false),
            svcState = p.getString("svc_state", ""),
            listedEnabled = Accountability.isServiceEnabled(ctx),
            lastAliveWall = p.getLong("last_alive_wall", 0L),
            lastAliveElapsed = p.getLong("last_alive_elapsed", 0L),
            nowElapsed = SystemClock.elapsedRealtime()
        )
    }

    /** v0.19.13 (audit fix 1): Home's liveness, read live from the
     *  ledger heartbeat + the Settings listing. */
    fun liveness(ctx: Context): UiLiveness {
        val p = Accountability.prefs(ctx)
        return livenessPure(
            listedEnabled = Accountability.isServiceEnabled(ctx),
            lastAliveWall = p.getLong("last_alive_wall", 0L),
            lastAliveElapsed = p.getLong("last_alive_elapsed", 0L),
            nowElapsed = SystemClock.elapsedRealtime()
        )
    }

    /**
     * Evaluate and act: post / re-post / cancel the alert and write
     * the WATCHDOG DebugLog line on every outcome CHANGE (the metric
     * sheet's field evidence). [source] = worker | boot | open |
     * power | replaced. Never throws.
     *
     * v0.19.13 (audit fix 2): RETURNS the verdict (null only if the
     * evaluation itself failed) so MainActivity can render a SILENT
     * verdict inline; the notification is secondary. Fixes 3+4:
     * last_alert_wall is stamped only when [postAlert] verified
     * delivery was possible; an undeliverable attempt is logged
     * and leaves the re-alert slot unconsumed.
     */
    fun evaluateAndAct(ctx: Context, source: String): Verdict? {
        try {
            val v = evaluate(ctx)
            val prefs = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            val prev = prefs.getString("last_state", "") ?: ""
            val now = System.currentTimeMillis()
            when (v.state) {
                State.SILENT -> {
                    val lastAlert = prefs.getLong("last_alert_wall", 0L)
                    if (prev != State.SILENT.name || now - lastAlert >= REALERT_MS) {
                        val deliverable = postAlert(ctx, v.silenceMs)
                        val stamped = alertStampAfterAttempt(lastAlert, now, deliverable)
                        prefs.edit()
                            .putLong("last_alert_wall", stamped)
                            .putLong("last_alert_attempt_wall", now)
                            .putBoolean("last_alert_deliverable", deliverable)
                            .apply()
                        DebugLog.log(
                            ctx,
                            if (deliverable)
                                "WATCHDOG alert posted src=$source silence=${v.silenceMs / 60_000}min"
                            else
                                "WATCHDOG alert UNDELIVERABLE src=$source silence=${v.silenceMs / 60_000}min — not stamped, will retry"
                        )
                    }
                }
                State.ALIVE -> {
                    if (prev == State.SILENT.name) {
                        cancelAlert(ctx)
                        DebugLog.log(ctx, "WATCHDOG alive src=$source — alert cancelled")
                    }
                    prefs.edit().putLong("last_alert_wall", 0L).apply()
                }
                State.OFF, State.NEVER_ON -> {
                    if (prev == State.SILENT.name) {
                        cancelAlert(ctx)
                        DebugLog.log(ctx, "WATCHDOG off src=$source — alert cancelled")
                    }
                    prefs.edit().putLong("last_alert_wall", 0L).apply()
                }
            }
            if (prev != v.state.name) {
                if (v.state != State.SILENT && !(prev == State.SILENT.name && v.state == State.ALIVE)) {
                    DebugLog.log(ctx, "WATCHDOG state ${prev.ifBlank { "-" }} -> ${v.state.name} src=$source")
                }
                prefs.edit().putString("last_state", v.state.name).apply()
            }
            return v
        } catch (t: Throwable) {
            // Failure isolation: a watchdog error is logged if the
            // log itself still works, and never propagated.
            try {
                DebugLog.log(ctx, "WATCHDOG eval failed src=$source ${t.javaClass.simpleName}: ${t.message}")
            } catch (_: Throwable) {
            }
            return null
        }
    }

    /** v0.19.13 (audit fix 3): can a notification actually reach
     *  the user right now? Both the Android 13+ runtime grant and
     *  the manager-level switch must be on; vc91 checked neither
     *  and counted a silently dropped notify() as delivered. */
    fun notificationsDeliverable(ctx: Context): Boolean {
        val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) return false
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return nm.areNotificationsEnabled()
    }

    /**
     * Post the protection-off alert. Returns TRUE only when
     * delivery was verified possible ([notificationsDeliverable])
     * and notify() was issued; an undeliverable attempt is logged
     * (DebugLog + sgwatchdog prefs, by the caller and here) and
     * returns FALSE so it never consumes the re-alert slot.
     */
    private fun postAlert(ctx: Context, silenceMs: Long): Boolean {
        if (!notificationsDeliverable(ctx)) {
            try {
                DebugLog.log(ctx, "WATCHDOG postAlert skipped — notifications not deliverable (grant or manager switch off)")
            } catch (_: Throwable) {
            }
            return false
        }
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, "Protection alerts", NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Warns when the Castitas guard service has stopped."
                }
            )
        }
        val open = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val pi = PendingIntent.getActivity(
            ctx, 0, open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val mins = (silenceMs / 60_000L).coerceAtLeast(1)
        val notif = Notification.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("Protection is off")
            .setContentText(
                "Castitas stopped $mins min ago — the guard service is no longer running. " +
                    "Tap to restore protection."
            )
            .setStyle(
                Notification.BigTextStyle().bigText(
                    "Castitas stopped $mins min ago — the guard service is no longer running. " +
                        "Tap to open Accessibility settings and switch Castitas off and back on. " +
                        "Setting its battery use to Unrestricted helps prevent this."
                )
            )
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIFICATION_ID, notif)
        return true
    }

    private fun cancelAlert(ctx: Context) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIFICATION_ID)
    }

    private fun enqueue(ctx: Context, policy: ExistingPeriodicWorkPolicy) {
        val req = PeriodicWorkRequestBuilder<WatchdogWorker>(15, TimeUnit.MINUTES).build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(WORK_NAME, policy, req)
    }

    /** Arm the 15-min periodic check. Idempotent (KEEP), safe to
     *  call from every entry point. Never throws. */
    fun schedule(ctx: Context) {
        try {
            enqueue(ctx, ExistingPeriodicWorkPolicy.KEEP)
        } catch (t: Throwable) {
            try {
                DebugLog.log(ctx, "WATCHDOG schedule failed ${t.javaClass.simpleName}: ${t.message}")
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * v0.19.13 (audit fix 5, as corrected by review D1): arm the
     * power-return evaluation — a unique one-time work constrained
     * on requiresCharging, so the SYSTEM wakes the app and runs
     * [WatchdogPowerWorker] (source "power") when charging begins:
     * the super-power-saving exit, when the charger goes in and the
     * mode lifts at ~2%. This replaces the original manifest
     * PowerReceiver, which could never fire: neither
     * ACTION_POWER_CONNECTED nor ACTION_POWER_SAVE_MODE_CHANGED is
     * on the implicit-broadcast exemption list, so a targetSdk-36
     * manifest receiver receives neither (review D1). A
     * JobScheduler/WorkManager constraint is the platform-sanctioned
     * mechanism for exactly this trigger.
     *
     * Re-armed (REPLACE) from every entry point that runs while the
     * app is alive — MainActivity open, boot / package-replace,
     * GuardService connect, and every periodic worker run — so a
     * pending trigger is in place before the death it exists for.
     * The power worker itself deliberately does NOT re-arm: its
     * constraint is already satisfied while charging, so a fresh
     * request would fire immediately and loop; the next periodic /
     * open / boot / connect re-arms instead. Failure-isolated like
     * [schedule]: never throws.
     */
    fun schedulePowerReturn(ctx: Context) {
        try {
            val req = OneTimeWorkRequestBuilder<WatchdogPowerWorker>()
                .setConstraints(
                    Constraints.Builder().setRequiresCharging(true).build()
                )
                .build()
            WorkManager.getInstance(ctx)
                .enqueueUniqueWork(POWER_WORK_NAME, ExistingWorkPolicy.REPLACE, req)
        } catch (t: Throwable) {
            try {
                DebugLog.log(ctx, "WATCHDOG power-return schedule failed ${t.javaClass.simpleName}: ${t.message}")
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * v0.19.13 (audit fix 6): verified arming, for app open. vc91
     * blindly KEEP-enqueued, so a stale or vanished unique work
     * request was kept / never noticed forever. Here the unique
     * work is looked up; only when a live (ENQUEUED / RUNNING /
     * BLOCKED) periodic request is actually there do we leave it
     * alone — missing or finished work is re-enqueued with UPDATE.
     * The lookup is asynchronous (no main-thread blocking); the
     * fallback on any failure is the plain KEEP [schedule].
     * Never throws.
     */
    fun ensureScheduled(ctx: Context) {
        try {
            val future = WorkManager.getInstance(ctx).getWorkInfosForUniqueWork(WORK_NAME)
            future.addListener({
                try {
                    val infos = future.get()
                    val live = infos?.any {
                        it.state == WorkInfo.State.ENQUEUED ||
                            it.state == WorkInfo.State.RUNNING ||
                            it.state == WorkInfo.State.BLOCKED
                    } == true
                    if (!live) {
                        enqueue(ctx, ExistingPeriodicWorkPolicy.UPDATE)
                        DebugLog.log(ctx, "WATCHDOG schedule re-asserted (UPDATE) — unique work missing/stale")
                    }
                } catch (t: Throwable) {
                    try {
                        DebugLog.log(ctx, "WATCHDOG ensureScheduled check failed ${t.javaClass.simpleName}: ${t.message}")
                    } catch (_: Throwable) {
                    }
                    schedule(ctx)
                }
            }, ContextCompat.getMainExecutor(ctx))
        } catch (t: Throwable) {
            try {
                DebugLog.log(ctx, "WATCHDOG ensureScheduled failed ${t.javaClass.simpleName}: ${t.message}")
            } catch (_: Throwable) {
            }
            schedule(ctx)
        }
    }
}

/** The WorkManager entry point — deliberately a thin shell over
 *  [Watchdog.evaluateAndAct] so the worker, the boot receiver and
 *  the on-open check all share one code path. */
class WatchdogWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        Watchdog.evaluateAndAct(applicationContext, "worker")
        // v0.19.13 (review D1): every periodic run also re-arms the
        // charging-constrained power-return work, so the trigger is
        // pending again long before any future battery death.
        Watchdog.schedulePowerReturn(applicationContext)
        return Result.success()
    }
}

/** The power-return entry point (v0.19.13, review D1): a thin
 *  shell over [Watchdog.evaluateAndAct] with source "power",
 *  run by WorkManager when charging begins (see
 *  [Watchdog.schedulePowerReturn]). It deliberately does NOT
 *  re-arm its own work — the charging constraint is already
 *  satisfied while it runs, so a fresh request would re-fire
 *  immediately; re-arming belongs to the periodic worker, app
 *  open, boot / package-replace and service connect. */
class WatchdogPowerWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        Watchdog.evaluateAndAct(applicationContext, "power")
        return Result.success()
    }
}
