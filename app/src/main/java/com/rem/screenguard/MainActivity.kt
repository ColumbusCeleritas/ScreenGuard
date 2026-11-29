package com.rem.screenguard

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Home — the hub.
 * UI-polish Run 1 (Oct 28, 2026): presentation rebuilt on the SgUi
 * tokens — hero protection card, segmented presets, grouped cards.
 * v0.19.8 MENU RESTRUCTURE (menu-battery-sus-design-2026-11-14,
 * Alejandro's order: "the app is now just too long — divide the
 * views and have a menu"): Home keeps the header, the disclosure
 * card (Play requires it in the Home flow), the protection-status
 * hero, the protection-level card and the Setup checklist — plus a
 * Menu card whose rows open the separate screens everything else
 * moved to (Protection / How ScreenGuard works / Accountability /
 * Activity & battery / Event log / Settings). Every element that
 * left Home exists exactly once in its new screen; the placement
 * map in the design doc is the audit basis. The settings-lock
 * freeze still applies here to the gated views Home hosts (the
 * level buttons and the Setup step-1 button); SettingsActivity
 * freezes its own gated set with the same rule.
 * v0.19.9 UI FLATTENING (Alejandro's order: "Settings should not
 * exist — the menu is the settings list; everything in Settings
 * goes up a level"): the Settings screen is abolished and each of
 * its sections is now a top-level menu row (Appearance / Settings
 * lock / Diagnostics / Privacy); the level card moves into
 * Protection, which also gains the Enforce + Block-incognito
 * toggles. Home now hosts only the header, the disclosure card,
 * the hero, the Setup checklist and the nine-row Menu. The
 * settings-lock freeze still applies here to the one gated view
 * Home still hosts (the Setup step-1 button); every other gated
 * view freezes on the screen that now hosts it, same rule.
 */
class MainActivity : Activity() {

    private lateinit var statusTv: TextView
    // v0.19.11 hero visuals (paradigms 3 + 10).
    private lateinit var heroRings: RingsView
    private lateinit var checksTodayTv: TextView
    private lateinit var heroDots: ScoreDotsView
    // v0.12.1: the notifications row of the Setup checklist (label
    // re-written by refreshUi as the grant lands — see notifAllowed).
    private lateinit var notifBtn: Button
    private val gatedViews = mutableListOf<View>()
    // v0.19.0 (play-iap): the theme this instance was built with
    // (onResume recreates if the picker changed it underneath us,
    // so the new palette applies). The Appearance card itself moved
    // to SettingsActivity in v0.19.8 and on to its own
    // AppearanceActivity in v0.19.9.
    private var createdTheme: String = ""
    // v0.19.7 accountability (D1 + design §6): the Setup step-1
    // shortcut, hidden once accessibility is granted and replaced
    // by the ON row + the recording hint.
    private lateinit var accBtn: Button
    private lateinit var accOnTv: TextView
    private lateinit var accOffHintTv: TextView
    // Play prominent disclosure (priority 5): the Home card that
    // re-triggers DisclosureActivity until consent is recorded.
    private lateinit var disclosureCard: LinearLayout
    // v0.19.13 (vc92 audit fix 2): the verdict of the on-open
    // watchdog evaluation in onResume. refreshUi renders a SILENT
    // verdict inline (not-running state) — the notification is no
    // longer the only surface a death gets.
    private var openVerdict: Watchdog.Verdict? = null
    companion object {
        // Auto-open the disclosure at most once per process, so a
        // decline returns to Home instead of looping back into it;
        // Home's card and Setup step 1 remain the re-trigger paths.
        private var disclosureAutoShown = false
    }
    private val REQ_NOTIF = 1201 // v0.12.1: POST_NOTIFICATIONS request code
    private val ui = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() { refreshUi(); ui.postDelayed(this, 1500) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SgUi.applyMotion(this)
        createdTheme = Prefs.themeKey(this)
        // v0.19.0: Supporter Pack entitlement is re-queried from Play
        // on every app start. Themes only — a billing failure changes
        // nothing else (see BillingRepository's isolation note).
        BillingRepository.refresh(this)
        val p = SgUi.palette(this)

        window.statusBarColor = p.bg
        window.navigationBarColor = p.bg
        if (!SgUi.isDark(this)) {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.bg)
            setPadding(SgUi.dp(this@MainActivity, 20), SgUi.dp(this@MainActivity, 26),
                SgUi.dp(this@MainActivity, 20), SgUi.dp(this@MainActivity, 28))
        }
        fun dp(v: Int) = SgUi.dp(this, v)

        // ---- Header: real versionName (was the stale hardcoded v0.11.0) ----
        val versionName = try {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (_: Exception) { "" }
        root.addView(SgUi.displayTitle(this, "Castitas"))
        root.addView(SgUi.body(this,
            "v$versionName  ·  On-device guard · No internet permission", 13.5f).apply {
            setPadding(0, dp(4), 0, 0)
        })
        root.addView(SgUi.hint(this,
            "Screenshots are never saved; only time, app and score are logged."))

        // ---- Play prominent disclosure card (priority 5) ----
        // In the normal Home flow (not a menu/settings page); visible
        // only until consent is recorded (refreshUi toggles it). The
        // full disclosure itself lives in DisclosureActivity, kept
        // separate from every other disclosure as Play requires.
        disclosureCard = SgUi.card(this, topMarginDp = 18)
        disclosureCard.addView(SgUi.cardTitle(this, "Before you turn on protection"))
        disclosureCard.addView(SgUi.body(this,
            "Castitas uses Android's Accessibility Service to take " +
                "screenshots of your screen and check them on this phone " +
                "for adult content. Please read the full disclosure and " +
                "agree before enabling it."))
        disclosureCard.addView(SgUi.primaryButton(this,
            "Read the accessibility disclosure") {
            startActivity(Intent(this@MainActivity, DisclosureActivity::class.java))
        })
        root.addView(disclosureCard)

        // ---- Hero: protection status (statusTv contract unchanged) ----
        // v0.19.11 (paradigms 3 + 10): the living hero — the
        // shield-rings motif (pulsing while armed), the live
        // checks-today counter and the score dots ride ABOVE the
        // status text, which stays byte-identical below them.
        val hero = SgUi.card(this, topMarginDp = 18)
        hero.addView(SgUi.cardTitle(this, "Protection status"))
        val heroRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        heroRings = RingsView(this).apply {
            ringColor = p.accent
            centerFill = p.accent
            centerMark = p.accentText
            layoutParams = LinearLayout.LayoutParams(dp(84), dp(84)).apply {
                rightMargin = dp(16)
            }
        }
        heroRow.addView(heroRings)
        val heroCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        checksTodayTv = SgUi.text(this, "0", 28f, p.text, bold = true)
        heroCol.addView(checksTodayTv)
        heroCol.addView(SgUi.text(this, "checks today", SgUi.SP_CAPTION, p.muted))
        heroCol.addView(SgUi.text(this, "live score dots", SgUi.SP_CAPTION, p.muted).apply {
            setPadding(0, dp(8), 0, dp(2))
        })
        heroDots = ScoreDotsView(this)
        heroCol.addView(heroDots)
        heroRow.addView(heroCol)
        hero.addView(heroRow)
        statusTv = SgUi.text(this, "", 15f, p.text).apply { setLineSpacing(0f, 1.35f) }
        hero.addView(statusTv)
        root.addView(hero)

        // v0.19.9: the protection-level card (benchmark + segmented
        // presets + chosen-vs-effective line) moved into
        // ProtectionActivity — choosing a level lives with the
        // Protection screen now; Home keeps Setup + the menu.

        // ---- Setup checklist ----
        val setupCard = SgUi.card(this)
        setupCard.addView(SgUi.cardTitle(this, "Setup"))
        setupCard.addView(SgUi.body(this, "Three system steps keep Castitas running, plus an optional benchmark."))
        accBtn = SgUi.primaryButton(this,
            "1 ·  Enable Castitas accessibility") {
            openAccessibilityOrDisclosure()
        }
        setupCard.addView(accBtn)
        // v0.19.7 (D1, B1 folded in): the shortcut joins the settings-
        // lock freeze, and once accessibility is granted refreshUi
        // hides it entirely — the one-tap jump to the very settings
        // screen that can silence the guard disappears, replaced by
        // this status row. Turning the guard off stays possible, just
        // deliberate: Android Settings, by hand (see the hint under
        // this card). DisclosureActivity's consent path is untouched.
        gatedViews.add(accBtn)
        accOnTv = SgUi.text(this, "Accessibility: ON", 15.5f, p.success, bold = true)
        setupCard.addView(accOnTv)
        setupCard.addView(SgUi.secondaryButton(this,
            "2 ·  Exclude from battery optimisation") {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        })
        setupCard.addView(SgUi.hint(this, "Step 2 keeps the guard alive in the background."))
        // v0.12.1, step 3: the status-bar shield needs Android 13+
        // POST_NOTIFICATIONS. Same in-place pattern as steps 1–2:
        // the row requests the grant; its label flips when granted
        // (refreshUi).
        // v0.19.13 (vc92 audit fix 3): the vc91 wording — "optional,
        // protection works without it" — was wrong in a way that
        // cost a field failure: since v0.19.12 this grant is also
        // what the silent-death watchdog's "Protection is off"
        // alert is delivered through, and an ungranted alert is
        // silently dropped by Android. The copy now says so.
        notifBtn = SgUi.secondaryButton(this, "") { requestNotifPermission() }
        setupCard.addView(notifBtn)
        setupCard.addView(SgUi.hint(this, "Needed for the protection-off alert if Castitas is ever stopped — and shows the shield icon while protection is on."))
        // v0.13.0, step 4 (capability design §3): the benchmark, as a
        // Setup step after notifications — "a phone gets benchmarked
        // when it is set up". Optional and never forced: without a
        // benchmark there is no cap, and the governor remains the
        // backstop for a phone that struggles.
        setupCard.addView(SgUi.secondaryButton(this,
            "4 ·  Benchmark this phone (~2 minutes)") {
            startBenchmark()
        })
        setupCard.addView(SgUi.hint(this, "Finds the fastest protection level this phone can sustain. Optional — the guard adapts on its own if a phone struggles."))
        root.addView(setupCard)
        // v0.19.7 (D1): the honest hint, shown once granted — the way
        // out is named, and so is the fact that it is recorded.
        // v0.19.8: the tail now points at the Accountability SCREEN
        // (the card moved behind the menu below).
        accOffHintTv = SgUi.hint(this,
            "To turn Castitas off, use Android Settings → Accessibility. Every off and on is recorded — see Accountability in the menu below.")
        root.addView(accOffHintTv)

        // ---- Menu ----
        // v0.19.8: everything that used to stack below Setup on
        // Home lives behind these rows, one screen each.
        // v0.19.9 (UI flattening, Alejandro's order): there is no
        // Settings screen — the menu IS the settings list. Every
        // former Settings section is a top-level row here, and the
        // order is Alejandro's: Protection · Accountability ·
        // Activity & battery · Appearance · Settings lock · Event
        // log · Diagnostics · How ScreenGuard works · Privacy.
        val menuCard = SgUi.card(this)
        menuCard.addView(SgUi.cardTitle(this, "Menu"))
        // v0.19.11 (paradigm 6): drawn-icon menu rows — the nine
        // destinations and their order are unchanged from v0.19.9;
        // the old hint lines became the rows' subtitles, verbatim.
        menuCard.addView(SgUi.menuRow(this, SgIcon.SHIELD, "Protection",
            "Levels, protection switches, and custom fine-tuning.") {
            startActivity(Intent(this@MainActivity, ProtectionActivity::class.java))
        })
        menuCard.addView(SgUi.menuRow(this, SgIcon.BOOK, "Accountability",
            "The on-device record: installs, off/on times, blocks.") {
            startActivity(Intent(this@MainActivity, AccountabilityActivity::class.java))
        })
        menuCard.addView(SgUi.menuRow(this, SgIcon.CHART, "Activity & battery",
            "Captures, checks and suspicion time per day.") {
            startActivity(Intent(this@MainActivity, ActivityStatsActivity::class.java))
        })
        menuCard.addView(SgUi.menuRow(this, SgIcon.PALETTE, "Appearance",
            "Accent themes for these screens.") {
            startActivity(Intent(this@MainActivity, AppearanceActivity::class.java))
        })
        menuCard.addView(SgUi.menuRow(this, SgIcon.LOCK, "Settings lock",
            "Freeze settings behind the unlock ritual: prayer + wait.") {
            startActivity(Intent(this@MainActivity, LockActivity::class.java))
        })
        menuCard.addView(SgUi.menuRow(this, SgIcon.LIST, "Event log",
            "Warnings and blocks, latest first.") {
            startActivity(Intent(this@MainActivity, EventLogActivity::class.java))
        })
        menuCard.addView(SgUi.menuRow(this, SgIcon.SLIDERS, "Diagnostics",
            "Debug log switches, test block, log export.") {
            startActivity(Intent(this@MainActivity, DiagnosticsActivity::class.java))
        })
        menuCard.addView(SgUi.menuRow(this, SgIcon.INFO, "How Castitas works",
            "Check frequency, suspicion mode, and what a block does.") {
            startActivity(Intent(this@MainActivity, InfoActivity::class.java))
        })
        menuCard.addView(SgUi.menuRow(this, SgIcon.EYE_OFF, "Privacy",
            "Privacy policy and open-source licences.") {
            startActivity(Intent(this@MainActivity, PrivacyActivity::class.java))
        })
        root.addView(menuCard)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(p.bg)
            addView(root)
        }
        setContentView(scroll)

        // First-run flow: opening the app presents the disclosure
        // until it is accepted (once per process — see the companion
        // flag — so declining lands back on Home, not in a loop).
        if (!Prefs.disclosureAccepted(this) && !disclosureAutoShown) {
            disclosureAutoShown = true
            startActivity(Intent(this, DisclosureActivity::class.java))
        }
    }

    /** Consent gate for every path that would open the accessibility
     *  settings: without recorded disclosure consent, show the
     *  disclosure instead; with it, go straight to the settings. */
    private fun openAccessibilityOrDisclosure() {
        if (Prefs.disclosureAccepted(this)) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } else {
            DebugLog.log(this, "DISCLOSURE re-triggered (consent missing)")
            startActivity(Intent(this, DisclosureActivity::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        // v0.19.7: reconcile the accountability ledger against the
        // live accessibility state (catches callback-less deaths and
        // settings changes made while Home was away).
        Accountability.reconcile(this, false)
        // v0.19.12: silent-death watchdog — keep the periodic check
        // armed and surface a stale death the moment Home opens,
        // instead of waiting for the next worker run.
        // v0.19.13 (vc92 audit fixes 2+6): verify the unique periodic
        // work actually exists (re-enqueue with UPDATE if missing —
        // not a blind KEEP), and KEEP the evaluation's verdict:
        // refreshUi renders a SILENT verdict as the not-running
        // state inline, with the Setup step-1 button as the one-tap
        // route back to Accessibility settings.
        Watchdog.ensureScheduled(this)
        // v0.19.13 (review D1): re-arm the charging-constrained
        // power-return evaluation on every open as well.
        Watchdog.schedulePowerReturn(this)
        openVerdict = Watchdog.evaluateAndAct(this, "open")
        // v0.19.0: the palette was read at onCreate; if the theme
        // changed while Home sat under the picker, rebuild with it.
        if (Prefs.themeKey(this) != createdTheme) { recreate(); return }
        ui.post(refresh)
    }
    override fun onPause() { super.onPause(); ui.removeCallbacks(refresh) }

    private fun isServiceEnabled(): Boolean {
        val expected = ComponentName(this, GuardService::class.java).flattenToString()
        val enabled = Settings.Secure.getString(
            contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabled)
        return splitter.any { it.equals(expected, ignoreCase = true) }
    }

    /** v0.12.1: true when the status-bar shield notification may be posted.
     *  Before Android 13 there is no runtime grant to ask for. */
    private fun notifAllowed(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /**
     * v0.13.0: arm + open the benchmark. Needs the accessibility
     * service (the benchmark IS the guard's own capture path); with
     * it off, route to Setup step 1 instead (capability design §3).
     * The service's bench machine picks the request up from prefs.
     */
    private fun startBenchmark() {
        if (!isServiceEnabled()) {
            DebugLog.log(this, "BENCH requested but accessibility is off — routing to Setup step 1")
            openAccessibilityOrDisclosure()
            return
        }
        if (!Prefs.get(this).getBoolean("bench_active", false)) {
            Prefs.get(this).edit()
                .putBoolean("bench_run", true)
                .putBoolean("bench_cancel", false)
                .putBoolean("capbench", true)
                .apply()
            DebugLog.log(this, "BENCH requested from Home")
        }
        startActivity(Intent(this, BenchmarkActivity::class.java))
    }

    private fun requestNotifPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notifAllowed()) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            DebugLog.log(this, "UI notifications permission requested (protection alerts + shield icon)")
        } else {
            refreshUi()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIF) refreshUi()
    }

    private fun refreshUi() {
        if (::disclosureCard.isInitialized) {
            disclosureCard.visibility =
                if (Prefs.disclosureAccepted(this)) View.GONE else View.VISIBLE
        }
        if (::notifBtn.isInitialized) {
            notifBtn.text = if (notifAllowed())
                "3 ·  Notifications allowed — protection alerts on"
            else
                "3 ·  Allow notifications (protection alerts)"
        }
        // v0.19.7: one read of the live accessibility state drives
        // the hero line (text unchanged) and the D1 shortcut swap.
        val svcOn = isServiceEnabled()
        // v0.19.13 (vc92 audit fixes 1+2): TRUTHFUL status. The
        // Settings listing alone (svcOn) only says the service is
        // switched on — a callback-less / super-power-saving death
        // leaves it listed while the guard is dead (audit Q4).
        // Liveness therefore comes from the ledger heartbeat:
        // listed + fresh heartbeat ⇒ running; listed + stale
        // heartbeat (or a SILENT on-open verdict) ⇒ NOT RUNNING,
        // rendered as its own state below with the rings stopped
        // and the step-1 button restored as the one-tap route to
        // Accessibility settings (the only revival there is).
        val liveness = Watchdog.liveness(this)
        // v0.19.13 (review D3): a SILENT openVerdict pins NOT RUNNING
        // only while liveness has not recovered — if the guard
        // revives while Home stays resumed, LIVE wins and the stale
        // verdict is dropped instead of holding the not-running
        // state until the next pause/resume. (At evaluation time
        // SILENT already implied STALE, so nothing is lost.)
        if (liveness == Watchdog.UiLiveness.LIVE) openVerdict = null
        val svcNotRunning = svcOn &&
            (liveness == Watchdog.UiLiveness.STALE ||
                openVerdict?.state == Watchdog.State.SILENT)
        val svcRunning = svcOn && !svcNotRunning
        if (::accBtn.isInitialized) {
            accBtn.visibility = if (svcRunning) View.GONE else View.VISIBLE
            accOnTv.visibility = if (svcRunning) View.VISIBLE else View.GONE
            accOffHintTv.visibility = if (svcOn) View.VISIBLE else View.GONE
        }
        val p = Prefs.get(this)
        val sb = StringBuilder()
        sb.append("Accessibility service: ").append(
            when {
                svcNotRunning -> "ON in Settings but NOT RUNNING — protection is off (switch Castitas off and back on in Accessibility settings, Setup step 1)"
                svcOn -> "ON"
                else -> "OFF (turn it on in Setup, step 1)"
            }
        ).append("\n")
        sb.append("Model loaded: ").append(if (p.getBoolean("model_ok", false)) "yes (Falconsai)" else "not yet / failed").append("\n")
        // v0.11.0: the FAL latch state on Home (the v0.10.3 FP pattern) —
        // a latched-off model must be visible here, not only in a log
        // that can be cleared before export.
        val vc = try {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionCode
        } catch (_: Exception) {
            -1
        }
        if (vc >= 0 && Prefs.falLatchedVersion(this) == vc) {
            sb.append("FAL state: LATCHED OFF (")
                .append(Prefs.falFailStage(this)).append(": ").append(Prefs.falFailDetail(this))
                .append(")\n")
        } else {
            sb.append("FAL state: ARMED\n")
        }
        // v0.11.6: the tripwire classifier's state, mirroring the
        // FAL line — written by the service at load/run time. An
        // unavailable tripwire is not an error state for the guard
        // (Falconsai-only is exactly v0.11.5), but it is stated,
        // never silent.
        val clsState = p.getString("cls_state", null)
        sb.append("CLS state: ").append(clsState ?: "— (service not started yet)").append("\n")
        // v0.13.0 (capability design §2): the hero carries the
        // capability state in plain words while it is in force — a
        // governor de-rate, and at FLOOR the honest banner.
        if (Prefs.govRung(this) >= 0) {
            sb.append("Mode reduced for this phone — captures were failing\n")
        }
        if (p.getBoolean("gov_floor_banner", false)) {
            sb.append("This phone cannot sustain Castitas's checks.\n")
        }
        sb.append("Frames analysed: ").append(p.getInt("checks", 0))
            .append("   Blocks: ").append(p.getInt("blocks", 0))
            .append("   Incognito blocks: ").append(p.getInt("secure_blocks", 0)).append("\n")
        sb.append("Loop: ticks ").append(p.getInt("ticks", 0))
            .append(" · captures ok ").append(p.getInt("cap_ok", 0))
            .append(" / fail ").append(p.getInt("cap_fail", 0))
            .append(" · diff-skips ").append(p.getInt("diff_skip", 0))
            .append(" · busy-skips ").append(p.getInt("skip_busy", 0))
            .append(" · pkg-skips ").append(p.getInt("skip_pkg", 0)).append("\n")
        val lastMs = p.getLong("last_check_ms", 0)
        if (lastMs > 0) {
            sb.append("Last scene-model score: ").append("%.2f".format(p.getFloat("last_top_score", 0f)))
                .append("   (inference ").append(p.getLong("last_latency_ms", -1)).append(" ms)\n")
        }
        // Run 3: same text, styled — muted "Label:" prefixes and the
        // service/FAL state token coloured (see SgUi.styleStatus).
        statusTv.text = SgUi.styleStatus(this, sb.toString())
        // v0.19.11 hero visuals (paradigm 3): checks today from
        // the sgstats ledger; the score dots from the counters
        // the service persists at its ~15 s heartbeat; the rings
        // pulse only while the guard is armed.
        if (::heroRings.isInitialized) {
            val todayKey = Accountability.dayKey(System.currentTimeMillis())
            val todayRow = ActivityStats.recentDays(this)
                .firstOrNull { it.dayKey == todayKey }
            checksTodayTv.text = (todayRow?.analyses ?: 0).toString()
            heroDots.strikes = p.getInt("hero_strikes", 0)
            heroDots.points = p.getInt("hero_points", 0)
            heroDots.invalidate()
            // v0.19.13 (audit fix 1): the rings pulse only while
            // the guard is actually RUNNING (listed + fresh
            // heartbeat) — vc91 pulsed them over a dead guard
            // whenever Settings still listed the service.
            heroRings.pulsing = svcRunning &&
                !(vc >= 0 && Prefs.falLatchedVersion(this) == vc)
        }
        // v0.19.9: the level line, benchmark recommendation and
        // chosen-vs-effective line moved with the level card into
        // ProtectionActivity's refreshUi.
        refreshLockUi()
    }

    /** v0.5.0: the settings-lock freeze for the gated views Home
     *  hosts (the Setup step-1 shortcut — the level buttons moved
     *  to Protection in v0.19.9). The lock card itself — status
     *  line, switch, unlock/cancel — moved to SettingsActivity in
     *  v0.19.8 and on to LockActivity in v0.19.9; every screen that
     *  hosts gated views runs this same rule over its own set; the
     *  state machine (Prefs) is one. */
    private fun refreshLockUi() {
        val state = Prefs.lockState(this)
        val editable = state == Prefs.LOCK_UNLOCKED || state == Prefs.LOCK_OPEN
        gatedViews.forEach { it.isEnabled = editable }
    }

}
