package com.rem.screenguard

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * v0.19.12: a reboot is exactly when a killed accessibility service
 * stays dead (OxygenOS does not reliably rebind it). Re-arm the
 * watchdog's periodic work and run one immediate evaluation — the
 * evaluator's boot-aware ageing (Watchdog.evaluate) keeps this from
 * alerting on the boot itself: a failed rebind only alerts once the
 * phone has been up past the staleness threshold with no heartbeat.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                Watchdog.schedule(context)
                // v0.19.13 (review D1): re-arm the charging-
                // constrained power-return work too.
                Watchdog.schedulePowerReturn(context)
                Watchdog.evaluateAndAct(context, "boot")
            }
            // v0.19.13 (vc92 audit fix 6): an app update is another
            // moment the periodic work can be left unarmed — vc91
            // armed it only on next app open or reboot. Re-arm and
            // evaluate immediately after a replace instead.
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                Watchdog.schedule(context)
                Watchdog.schedulePowerReturn(context)
                Watchdog.evaluateAndAct(context, "replaced")
            }
            else -> return
        }
    }
}
