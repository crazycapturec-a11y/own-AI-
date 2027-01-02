// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors (original AirPilot code)
// LUNA fork: new 5-tab neon-green dashboard shell, original functionality preserved

package io.luna.android.ui

import android.Manifest
import android.app.ActivityManager
import android.app.role.RoleManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import io.luna.android.R
import io.luna.android.accessibility.AccessibilityHealth
import io.luna.android.accessibility.AccessibilityState
import io.luna.android.accessibility.SecureSettingsRebinder
import io.luna.android.accessibility.ShizukuRebinder
import io.luna.android.agent.AppLauncher
import io.luna.android.copilot.CopilotContextHolder
import io.luna.android.copilot.CopilotPromptBuilder
import io.luna.android.memory.MemoryDatabase
import io.luna.android.memory.MemoryEngine
import io.luna.android.memory.MemoryFact
import io.luna.android.providers.ProviderConfig
import io.luna.android.providers.ProviderStore
import io.luna.android.providers.ProviderType
import io.luna.android.providers.SessionMode
import io.luna.android.providers.VisionProviderFactory
import io.luna.android.routines.RoutineDatabase
import io.luna.android.scheduler.ScheduledTaskDatabase
import io.luna.android.service.AgentForegroundService
import io.luna.android.service.ControlAccessibilityService
import io.luna.android.service.KeepAliveService
import io.luna.android.update.AppUpdateManager
import io.luna.android.update.UpdateInfo
import io.luna.android.wake.WakeModelManager
import io.luna.android.wake.WakeProfileStore
import io.luna.android.wake.WakeWordService
import io.luna.android.widget.AirPilotWidget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

/**
 * LUNA main activity (forked from AirPilot, UI + branding redesigned):
 * - Pure OLED onboarding (Welcome -> Provider -> Access -> Home)
 * - Home shell with a 5-tab bottom dock: Home, Assistant, Automations, Memory, Settings
 * - All original AirPilot launch, permission, provider, keep-alive and update logic preserved
 * - Live session state (status, speaking, timeline) observed from AgentForegroundService
 */
class MainActivity : ComponentActivity() {
    companion object {
        const val EXTRA_AUTO_START = "auto_start"
        const val EXTRA_STAY_IN_APP = "stay_in_app"
        const val EXTRA_OPEN_VOICE = "open_voice"
        private const val LUNA_GITHUB_URL = "https://github.com/crazycapturec-a11y/own-AI-"
    }

    private enum class Stage { WELCOME, ACCESS, HOME }

    private enum class Tab(val index: Int, val label: String) {
        HOME(0, "Home"),
        ASSISTANT(1, "Assistant"),
        AUTOMATIONS(2, "Automations"),
        MEMORY(3, "Memory"),
        SETTINGS(4, "Settings"),
    }

    private enum class VoiceState { IDLE, CONNECTING, LISTENING, THINKING, SPEAKING }

    private lateinit var store: ProviderStore
    private lateinit var updateManager: AppUpdateManager
    private lateinit var rootFrame: FrameLayout
    private lateinit var stageContainer: FrameLayout
    private val updateScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var updateDialog: MandatoryUpdateDialog? = null

    private var currentStage = Stage.HOME
    private var currentTab = Tab.HOME
    private var triedAccessibility = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private var axCheckStartedAtMs = 0L
    private var pendingStartAfterReconnect = false
    private var pendingStayInApp = false
    private var leavingForExternalFlow = false
    private var lastSelfHealAttemptMs = 0L
    private var selfHealingInFlight = false

    // Live session UI state
    @Volatile
    private var liveStatus: String = ""
    @Volatile
    private var speakingNow: Boolean = false
    private var timelineItems: List<String> = emptyList()

    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == ShizukuRebinder.REQUEST_CODE) {
            runOnUiThread {
                val granted = grantResult == PackageManager.PERMISSION_GRANTED
                if (granted) {
                    store.setShizukuSelfHeal(true)
                    Toast.makeText(this, "Shizuku auto-reconnect enabled", Toast.LENGTH_SHORT).show()
                    if (currentAccessibilityState() == AccessibilityState.KILLED_BY_SYSTEM) {
                        attemptAutoSelfHeal(startAfter = false)
                    } else if (currentStage == Stage.HOME) {
                        refreshHome()
                    }
                } else {
                    store.setShizukuSelfHeal(false)
                    Toast.makeText(this, "Shizuku permission denied", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private val reconnectRecheckRunnable = Runnable {
        if (currentStage == Stage.HOME) {
            refreshHome()
        }
        if (pendingStartAfterReconnect) {
            pendingStartAfterReconnect = false
            if (ControlAccessibilityService.instance != null) {
                beginLiveSession()
            } else {
                showAccessibilityRecoverySheet()
            }
        }
    }

    private val accessibilityListener: () -> Unit = {
        runOnUiThread {
            if (ControlAccessibilityService.instance != null) {
                mainHandler.removeCallbacks(reconnectRecheckRunnable)
                val shouldStart = pendingStartAfterReconnect
                pendingStartAfterReconnect = false
                if (currentStage == Stage.ACCESS) {
                    showStage(finishOnboarding())
                } else if (currentStage == Stage.HOME) {
                    refreshHome()
                }
                if (shouldStart) {
                    beginLiveSession()
                }
            } else if (currentStage == Stage.HOME) {
                axCheckStartedAtMs = SystemClock.elapsedRealtime()
                refreshHome()
            }
        }
    }

    // Shell + tab references
    private var tabHost: FrameLayout? = null
    private var bottomNav: LunaBottomNav? = null

    // Home tab references
    private var homeOrb: LunaOrbView? = null
    private var homeStatus: TextView? = null
    private var homeVoiceBtn: Button? = null
    private var homeProviderPill: LinearLayout? = null
    private var homeProviderDot: View? = null
    private var homeProviderText: TextView? = null
    private var homeWidgetOffer: TextView? = null
    private var homeZeroKeyRow: LinearLayout? = null
    private var homeListenChip: TextView? = null
    private var homeThinkChip: TextView? = null
    private var homeSpeakChip: TextView? = null
    private var homeRecentBox: LinearLayout? = null

    // Assistant tab references
    private var asstVisualizer: LunaVisualizerView? = null
    private var asstStateChip: TextView? = null
    private var asstVoiceBtn: Button? = null
    private var asstMicStatus: TextView? = null
    private var asstProviderLine: TextView? = null
    private var asstVoiceLayer: LinearLayout? = null
    private var asstChatLayer: LinearLayout? = null
    private var asstChatBox: LinearLayout? = null
    private var asstChatScroll: ScrollView? = null
    private var asstComposerInput: EditText? = null
    private var asstVoiceState: TextView? = null
    private var asstLiveTranscript: TextView? = null

    // Ask Anything / chat state
    private var homeAskInput: EditText? = null
    private var assistantLayerVoice = false
    private var chatJob: Job? = null
    private data class ChatMsg(val fromUser: Boolean, val text: String, val pending: Boolean = false)
    private val chatMessages = mutableListOf<ChatMsg>()

    private val assistantRoleLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            Toast.makeText(this, "LUNA is now your default assistant", Toast.LENGTH_SHORT).show()
        }
        refreshCurrentTab()
    }

    private val providerSetupLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (!store.isSetupComplete()) {
            showStage(if (ControlAccessibilityService.instance == null) Stage.ACCESS else finishOnboarding())
        } else {
            refreshHome()
        }
    }

    private val micPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            startCaptureOrLaunch()
        } else {
            Toast.makeText(this, "Microphone permission is required for Gemini Live voice", Toast.LENGTH_LONG).show()
        }
    }

    private val settingsMicLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) {
            Toast.makeText(this, "Microphone permission denied", Toast.LENGTH_SHORT).show()
        }
        refreshCurrentTab()
    }

    private val settingsNotifLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) {
            Toast.makeText(this, "Notification permission denied", Toast.LENGTH_SHORT).show()
        }
        refreshCurrentTab()
    }

    private val screenCaptureLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val data = res.data
        val stayInApp = pendingStayInApp || store.load().stayInCurrentApp
        pendingStayInApp = false
        if (res.resultCode == RESULT_OK && data != null) {
            launchAgentService(projectionData = data, stayInApp = stayInApp)
        } else {
            Toast.makeText(this, "Screen capture permission is required", Toast.LENGTH_SHORT).show()
        }
    }

    private fun launchAgentService(projectionData: Intent?, stayInApp: Boolean) {
        val svc = Intent(this, AgentForegroundService::class.java)
            .putExtra(AgentForegroundService.EXTRA_MODE, SessionMode.GEMINI_LIVE.id)
            .putExtra(AgentForegroundService.EXTRA_TASK, "")
            .putExtra(AgentForegroundService.EXTRA_STAY_IN_APP, stayInApp)
        if (projectionData != null) {
            svc.putExtra(AgentForegroundService.EXTRA_PROJECTION, projectionData)
        }
        startForegroundService(svc)
        if (stayInApp) {
            moveTaskToBack(true)
        } else {
            refreshHome()
        }
    }

    private fun startCaptureOrLaunch() {
        val cfg = store.load()
        val ax = ControlAccessibilityService.instance
        val stayInApp = pendingStayInApp || cfg.stayInCurrentApp
        if (cfg.useZeroPromptCapture && ax != null && ax.canTakeScreenshotNow()) {
            pendingStayInApp = false
            launchAgentService(projectionData = null, stayInApp = stayInApp)
        } else {
            requestScreenCapture()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = ProviderStore(this)
        updateManager = AppUpdateManager(this)

        rootFrame = FrameLayout(this).apply { setBackgroundColor(0xff040907.toInt()) }
        rootFrame.addView(LunaBackgroundView(this), MATCH_PARENT, MATCH_PARENT)
        stageContainer = FrameLayout(this)
        rootFrame.addView(stageContainer, MATCH_PARENT, MATCH_PARENT)
        UiKit.applySystemBarPadding(rootFrame, stageContainer, horizDp = 20, topExtraDp = 10, bottomExtraDp = 10)
        setContentView(rootFrame)

        axCheckStartedAtMs = SystemClock.elapsedRealtime()
        ControlAccessibilityService.addStatusListener(accessibilityListener)
        runCatching { Shizuku.addRequestPermissionResultListener(shizukuPermissionListener) }
        KeepAliveService.sync(this)
        AppLauncher.warmCacheAsync(applicationContext)

        // Observe live session state for the LUNA UI
        uiScope.launch {
            AgentForegroundService.status.collect { s ->
                liveStatus = s
                updateLiveUi()
            }
        }
        uiScope.launch {
            AgentForegroundService.speaking.collect { v ->
                speakingNow = v
                updateLiveUi()
            }
        }
        uiScope.launch {
            AgentForegroundService.timeline.collect { list ->
                timelineItems = list
                renderTimeline()
            }
        }

        val initial = if (!store.isSetupComplete()) Stage.WELCOME else Stage.HOME
        showStage(initial)

        if (handleRoutineImportIntent(intent)) {
            triggerUpdateCheck(force = true)
            return
        }
        val cachedUpdate = updateManager.loadPendingUpdate(AppUpdateManager.installedVersionName(this))
        if (cachedUpdate != null) {
            showMandatoryUpdate(cachedUpdate)
        } else if (intent?.getBooleanExtra(EXTRA_AUTO_START, false) == true && currentStage == Stage.HOME) {
            pendingStayInApp = intent?.getBooleanExtra(EXTRA_STAY_IN_APP, false) == true
            beginLiveSession()
        } else if (intent?.getBooleanExtra(EXTRA_OPEN_VOICE, false) == true && currentStage == Stage.HOME) {
            openVoiceScreen()
        }
        triggerUpdateCheck(force = true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (handleRoutineImportIntent(intent)) return
        val cachedUpdate = updateManager.loadPendingUpdate(AppUpdateManager.installedVersionName(this))
        if (cachedUpdate != null) {
            showMandatoryUpdate(cachedUpdate)
            return
        }
        if (intent.getBooleanExtra(EXTRA_OPEN_VOICE, false)) {
            if (currentStage != Stage.HOME) showStage(Stage.HOME)
            openVoiceScreen()
            return
        }
        if (intent.getBooleanExtra(EXTRA_AUTO_START, false) && currentStage == Stage.HOME) {
            pendingStayInApp = intent.getBooleanExtra(EXTRA_STAY_IN_APP, false)
            beginLiveSession()
        }
    }

    private fun handleRoutineImportIntent(intent: Intent?): Boolean {
        val data = intent?.data ?: return false
        if (data.scheme != "luna" || data.host != "routine") return false
        startActivity(
            Intent(this, RoutinesActivity::class.java)
                .putExtra(RoutinesActivity.EXTRA_IMPORT_RECIPE, data.toString()),
        )
        intent.data = null
        return true
    }

    override fun onResume() {
        super.onResume()
        updateDialog?.resumePendingInstallIfReady()
        val cachedUpdate = updateManager.loadPendingUpdate(AppUpdateManager.installedVersionName(this))
        if (cachedUpdate != null) {
            showMandatoryUpdate(cachedUpdate)
        } else {
            updateDialog?.dismissQuietly()
            updateDialog = null
        }
        triggerUpdateCheck(force = false)
        if (AgentForegroundService.active == null) {
            val wakeStore = WakeProfileStore(this)
            if (wakeStore.isWakeEnabled() &&
                wakeStore.hasEnrolledProfile() &&
                WakeModelManager.isPackReady(this) &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            ) {
                WakeWordService.start(this)
            }
        }

        axCheckStartedAtMs = SystemClock.elapsedRealtime()
        leavingForExternalFlow = false
        syncRecentsShield()
        if (currentStage == Stage.ACCESS) {
            if (ControlAccessibilityService.instance != null) {
                showStage(finishOnboarding())
            } else if (triedAccessibility) {
                showStage(Stage.ACCESS)
            }
        } else if (currentStage == Stage.HOME) {
            // Rebuild data tabs so counts and permission statuses stay fresh after returning.
            if (currentTab == Tab.AUTOMATIONS || currentTab == Tab.MEMORY || currentTab == Tab.SETTINGS) {
                showTab(currentTab, animate = false)
            } else {
                refreshHome()
            }
        }
    }

    override fun onPause() {
        syncRecentsShield()
        super.onPause()
    }

    private fun syncRecentsShield() {
        val exclude = AccessibilityHealth.shouldExcludeFromRecents(
            setupComplete = store.isSetupComplete(),
            isHomeStage = currentStage == Stage.HOME,
            alwaysReadyKeepAlive = store.load().alwaysReadyKeepAlive,
            leavingForExternalFlow = leavingForExternalFlow,
        )
        runCatching {
            getSystemService(ActivityManager::class.java)?.appTasks?.forEach { task ->
                task.setExcludeFromRecents(exclude)
            }
        }
    }

    private fun openProviderSettings(onboarding: Boolean = false) {
        leavingForExternalFlow = true
        syncRecentsShield()
        val intent = Intent(this, ProviderSettingsActivity::class.java)
        if (onboarding) {
            intent.putExtra(ProviderSettingsActivity.EXTRA_ONBOARDING, true)
            providerSetupLauncher.launch(intent)
        } else {
            startActivity(intent)
        }
    }

    override fun onDestroy() {
        updateDialog?.dismissQuietly()
        updateDialog = null
        updateScope.cancel()
        uiScope.cancel()
        mainHandler.removeCallbacks(reconnectRecheckRunnable)
        runCatching { Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener) }
        ControlAccessibilityService.removeStatusListener(accessibilityListener)
        super.onDestroy()
    }

    private fun triggerUpdateCheck(force: Boolean, notifyUpToDate: Boolean = false) {
        // LUNA fork uses its own GitHub release feed.
        if (!AppUpdateManager.FORK_UPDATES_ENABLED) {
            if (notifyUpToDate) {
                Toast.makeText(this, "This LUNA build updates manually", Toast.LENGTH_SHORT).show()
            }
            return
        }
        val currentVersion = AppUpdateManager.installedVersionName(this)
        updateScope.launch {
            val found = updateManager.checkForUpdate(currentVersion = currentVersion, force = force)
            if (isFinishing || isDestroyed) return@launch
            if (found != null) {
                AgentForegroundService.active?.stopSession("Update required")
                showMandatoryUpdate(found)
                updateDialog?.showCheckingFailedOrClearStatus()
            } else {
                updateDialog?.dismissQuietly()
                updateDialog = null
                if (notifyUpToDate) {
                    Toast.makeText(
                        this@MainActivity,
                        getString(R.string.update_up_to_date, currentVersion),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
    }

    private fun showMandatoryUpdate(info: UpdateInfo) {
        if (isFinishing || isDestroyed) return
        val currentVersion = AppUpdateManager.installedVersionName(this)
        val existing = updateDialog
        if (existing != null && existing.isShowing) {
            existing.updateInfo(info)
            return
        }
        val dialog = MandatoryUpdateDialog(
            activity = this,
            updateManager = updateManager,
            scope = updateScope,
            info = info,
            currentVersion = currentVersion,
            onRecheck = { triggerUpdateCheck(force = true) },
        )
        updateDialog = dialog
        dialog.show()
    }

    private fun finishOnboarding(): Stage {
        store.setSetupComplete(true)
        if (AccessibilityHealth.isXiaomiFamily() && !AccessibilityHealth.isIgnoringBatteryOptimizations(this)) {
            val prefs = getSharedPreferences("airpilot_prefs", MODE_PRIVATE)
            if (!prefs.getBoolean("hyperos_keep_alive_shown", false)) {
                prefs.edit().putBoolean("hyperos_keep_alive_shown", true).apply()
                mainHandler.postDelayed({
                    if (!isFinishing && !isDestroyed && updateDialog?.isShowing != true) {
                        showKeepAliveSheet(needsReconnect = false)
                    }
                }, 450L)
            }
        }
        return Stage.HOME
    }

    private fun showStage(stage: Stage) {
        currentStage = stage
        if (stage == Stage.HOME) leavingForExternalFlow = false
        syncRecentsShield()
        stageContainer.removeAllViews()
        val view = when (stage) {
            Stage.WELCOME -> buildWelcomeView()
            Stage.ACCESS -> buildAccessView()
            Stage.HOME -> buildHomeShell()
        }
        view.alpha = 0f
        stageContainer.addView(view, MATCH_PARENT, MATCH_PARENT)
        view.animate().alpha(1f).setDuration(220L).start()
        if (stage == Stage.HOME) refreshHome()
    }

    // ─────────────────── Step 1: Welcome Stage ───────────────────

    private fun buildWelcomeView(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(UiKit.dp(this@MainActivity, 6), 0, UiKit.dp(this@MainActivity, 6), 0)
        }
        col.addView(View(this), LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        val orb = LunaOrbView(this).apply { configureGlider(visible = true, offsetYFraction = -0.10f) }
        col.addView(orb, LinearLayout.LayoutParams(UiKit.dp(this, 220), UiKit.dp(this, 220)))

        col.addView(
            UiKit.pageTitle(this, getString(R.string.welcome_title)).apply {
                gravity = Gravity.CENTER
                textSize = 30f
                letterSpacing = 0.06f
                setPadding(0, UiKit.dp(this@MainActivity, 20), 0, UiKit.dp(this@MainActivity, 10))
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
        )
        col.addView(
            UiKit.caption(this, getString(R.string.welcome_body)).apply {
                gravity = Gravity.CENTER
                textSize = 15.5f
                setPadding(UiKit.dp(this@MainActivity, 12), 0, UiKit.dp(this@MainActivity, 12), 0)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
        )

        col.addView(View(this), LinearLayout.LayoutParams(MATCH_PARENT, 0, 1.2f))

        val startBtn = UiKit.pillButton(this, getString(R.string.get_started), primary = true).apply {
            setOnClickListener {
                openProviderSettings(onboarding = true)
            }
        }
        val skipBtn = TextView(this).apply {
            text = getString(R.string.skip_for_now)
            setTextColor(UiKit.MUTED)
            textSize = 14.5f
            gravity = Gravity.CENTER
            setPadding(0, UiKit.dp(this@MainActivity, 16), 0, UiKit.dp(this@MainActivity, 6))
            setOnClickListener {
                showStage(if (ControlAccessibilityService.instance == null) Stage.ACCESS else finishOnboarding())
            }
        }
        col.addView(startBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        col.addView(skipBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return col
    }

    // ─────────────────── Step 3: Access / Orbit Stage ───────────────────

    private fun buildAccessView(): View {
        val isSamsung = Build.MANUFACTURER.equals("samsung", ignoreCase = true)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(
            UiKit.backButton(this) { showStage(Stage.WELCOME) },
            LinearLayout.LayoutParams(UiKit.dp(this, 42), UiKit.dp(this, 42)),
        )
        col.addView(topRow)

        val showRestrictedGuide = triedAccessibility && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        val headingText = getString(if (showRestrictedGuide) R.string.setup_restricted_title else R.string.setup_access_title)
        col.addView(
            UiKit.pageTitle(this, headingText).apply {
                setPadding(0, UiKit.dp(this@MainActivity, 14), 0, 0)
            },
        )

        val stageArt: View = if (showRestrictedGuide) RestrictedSettingsGuideView(this) else AppOrbitView(this)
        col.addView(
            stageArt,
            LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply {
                topMargin = UiKit.dp(this@MainActivity, 12)
                bottomMargin = UiKit.dp(this@MainActivity, 12)
            },
        )

        val controlsName = getString(R.string.controls_name)
        val bodyText = when {
            showRestrictedGuide && isSamsung -> getString(R.string.setup_galaxy_body, controlsName)
            showRestrictedGuide -> getString(R.string.setup_restricted_body, controlsName)
            else -> getString(R.string.setup_access_body)
        }
        col.addView(
            UiKit.caption(this, bodyText).apply {
                textSize = 14.5f
                setPadding(0, 0, 0, UiKit.dp(this@MainActivity, 18))
            },
        )

        val primaryBtn: Button = if (showRestrictedGuide) {
            UiKit.pillButton(this, getString(R.string.open_app_info), primary = true).apply {
                setOnClickListener { openAppInfo() }
            }
        } else {
            UiKit.pillButton(this, getString(R.string.open_accessibility), primary = true).apply {
                setOnClickListener {
                    triedAccessibility = true
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            }
        }
        col.addView(primaryBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val secondaryBtn = UiKit.pillButton(
            this,
            if (showRestrictedGuide) getString(R.string.open_accessibility) else getString(R.string.skip_for_now),
            primary = false,
        ).apply {
            setOnClickListener {
                if (showRestrictedGuide) {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } else {
                    showStage(finishOnboarding())
                }
            }
        }
        col.addView(
            secondaryBtn,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = UiKit.dp(this@MainActivity, 10)
            },
        )
        return col
    }

    // ─────────────────── Step 4: Home Shell with 5-Tab Dock ───────────────────

    private fun buildHomeShell(): View {
        val shell = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val host = FrameLayout(this)
        tabHost = host

        val nav = LunaBottomNav(this) { index ->
            val tab = Tab.entries.firstOrNull { it.index == index } ?: Tab.HOME
            showTab(tab)
        }
        bottomNav = nav

        shell.addView(host, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        shell.addView(
            nav,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = UiKit.dp(this@MainActivity, 8)
            },
        )
        currentTab = Tab.HOME
        showTab(Tab.HOME, animate = false)
        return shell
    }

    private fun showTab(tab: Tab, animate: Boolean = true) {
        currentTab = tab
        val host = tabHost ?: return
        host.removeAllViews()
        clearTabRefs()
        bottomNav?.setSelected(tab.index)
        val view: View = when (tab) {
            Tab.HOME -> buildTabHomeView()
            Tab.ASSISTANT -> buildTabAssistantView()
            Tab.AUTOMATIONS -> buildTabAutomationsView()
            Tab.MEMORY -> buildTabMemoryView()
            Tab.SETTINGS -> buildTabSettingsView()
        }
        if (animate) {
            view.alpha = 0f
            view.translationY = UiKit.dp(this, 10).toFloat()
            host.addView(view, MATCH_PARENT, MATCH_PARENT)
            view.animate().alpha(1f).translationY(0f).setDuration(200L).start()
        } else {
            host.addView(view, MATCH_PARENT, MATCH_PARENT)
        }
        refreshHome()
        updateLiveUi()
    }

    private fun refreshCurrentTab() {
        if (currentStage != Stage.HOME) return
        if (currentTab == Tab.AUTOMATIONS || currentTab == Tab.MEMORY || currentTab == Tab.SETTINGS) {
            showTab(currentTab, animate = false)
        } else {
            refreshHome()
        }
    }

    private fun clearTabRefs() {
        homeOrb = null
        homeStatus = null
        homeVoiceBtn = null
        homeProviderPill = null
        homeProviderDot = null
        homeProviderText = null
        homeWidgetOffer = null
        homeZeroKeyRow = null
        homeListenChip = null
        homeThinkChip = null
        homeSpeakChip = null
        homeRecentBox = null
        homeAskInput = null
        asstVisualizer = null
        asstStateChip = null
        asstVoiceBtn = null
        asstMicStatus = null
        asstProviderLine = null
        asstVoiceLayer = null
        asstChatLayer = null
        asstChatBox = null
        asstChatScroll = null
        asstComposerInput = null
        asstVoiceState = null
        asstLiveTranscript = null
    }

    // ───────── Tab 1: Home Dashboard ─────────

    private fun buildTabHomeView(): View {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, UiKit.dp(this@MainActivity, 8))
        }

        // Header: LUNA avatar + greeting + overflow
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val avatar = FrameLayout(this).apply {
            background = UiKit.roundedBg(this@MainActivity, 0xff0c2a1b.toInt(), 999, 0x5539ff14)
            isClickable = true
            isFocusable = true
            contentDescription = getString(R.string.more_options)
            setOnClickListener { showOverflowMenu() }
        }
        avatar.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_luna_mark)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            FrameLayout.LayoutParams(UiKit.dp(this@MainActivity, 22), UiKit.dp(this@MainActivity, 22)).apply {
                gravity = Gravity.CENTER
            },
        )
        header.addView(avatar, LinearLayout.LayoutParams(UiKit.dp(this, 42), UiKit.dp(this, 42)))
        val greetCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiKit.dp(this@MainActivity, 11), 0, 0, 0)
        }
        greetCol.addView(
            TextView(this).apply {
                text = "LUNA"
                setTextColor(UiKit.ACCENT)
                textSize = 15f
                letterSpacing = 0.16f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            },
        )
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        val greeting = when (hour) {
            in 5..11 -> "Good morning"
            in 12..16 -> "Good afternoon"
            else -> "Good evening"
        }
        greetCol.addView(
            TextView(this).apply {
                text = "$greeting · Ready to get things done?"
                setTextColor(UiKit.MUTED)
                textSize = 12f
            },
        )
        header.addView(greetCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val more = ImageButton(this).apply {
            setImageResource(R.drawable.ic_more)
            contentDescription = getString(R.string.more_options)
            background = UiKit.roundedBg(this@MainActivity, 0xb30c1a12.toInt(), 999, 0x3339ff14)
            imageTintList = ColorStateList.valueOf(UiKit.TEXT)
            setPadding(UiKit.dp(this@MainActivity, 10), UiKit.dp(this@MainActivity, 10), UiKit.dp(this@MainActivity, 10), UiKit.dp(this@MainActivity, 10))
            setOnClickListener { showOverflowMenu() }
        }
        header.addView(more, LinearLayout.LayoutParams(UiKit.dp(this, 40), UiKit.dp(this, 40)))
        col.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = UiKit.dp(this@MainActivity, 16) })

        // Hero heading + live status
        col.addView(
            TextView(this).apply {
                text = "You're on a wave of productivity"
                setTextColor(UiKit.TEXT)
                textSize = 27f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setLineSpacing(0f, 1.0f)
            },
        )
        val status = UiKit.caption(this, "").apply {
            textSize = 14f
            setPadding(0, UiKit.dp(this@MainActivity, 8), 0, 0)
        }
        homeStatus = status
        col.addView(status, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Quick action chips
        val chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
        }
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiKit.dp(this@MainActivity, 14), 0, 0)
        }
        chipRow.addView(
            actionChip("Voice session", R.drawable.ic_mic, accent = true) { handleOrbTap() },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = UiKit.dp(this@MainActivity, 8) },
        )
        chipRow.addView(
            actionChip("Screen LUNA", R.drawable.ic_spark, accent = false) { openCopilot() },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = UiKit.dp(this@MainActivity, 8) },
        )
        chipRow.addView(
            actionChip("Routines", R.drawable.ic_menu_routines, accent = false) {
                startActivity(Intent(this@MainActivity, RoutinesActivity::class.java))
            },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = UiKit.dp(this@MainActivity, 8) },
        )
        chipRow.addView(
            actionChip("Schedules", R.drawable.ic_menu_schedule, accent = false) {
                startActivity(Intent(this@MainActivity, ScheduledTasksActivity::class.java))
            },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT),
        )
        chipScroll.addView(chipRow, WRAP_CONTENT, WRAP_CONTENT)
        col.addView(chipScroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Provider connection pill
        val provPill = buildProviderPill()
        homeProviderPill = provPill
        col.addView(
            provPill,
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = UiKit.dp(this@MainActivity, 10)
            },
        )

        // Zero-key row
        val zeroKeyRow = buildZeroKeyRow()
        homeZeroKeyRow = zeroKeyRow
        col.addView(
            zeroKeyRow,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = UiKit.dp(this@MainActivity, 8)
            },
        )

        // Widget offer
        val widgetOffer = TextView(this).apply {
            text = getString(R.string.add_widget)
            setTextColor(UiKit.ACCENT)
            textSize = 13f
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(0, UiKit.dp(this@MainActivity, 10), 0, 0)
            setOnClickListener {
                AirPilotWidget.requestPin(this@MainActivity)
                visibility = View.GONE
            }
        }
        homeWidgetOffer = widgetOffer
        col.addView(widgetOffer, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Suggestions for you
        col.addView(sectionHeader("Suggestions for you"))
        val heroCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = UiKit.roundedBg(this@MainActivity, 0xa60a2016.toInt(), 26, 0x3339ff14)
            setPadding(UiKit.dp(this@MainActivity, 16), UiKit.dp(this@MainActivity, 16), UiKit.dp(this@MainActivity, 16), UiKit.dp(this@MainActivity, 16))
        }
        val orb = LunaOrbView(this).apply {
            configureGlider(visible = true, offsetYFraction = 0f)
            isClickable = true
            isFocusable = true
            contentDescription = "LUNA assistant"
            setOnClickListener { handleOrbTap() }
        }
        homeOrb = orb
        heroCard.addView(orb, LinearLayout.LayoutParams(UiKit.dp(this, 116), UiKit.dp(this, 116)))
        heroCard.addView(
            TextView(this).apply {
                text = "Discover something new\nwith your voice."
                setTextColor(UiKit.TEXT)
                textSize = 18f
                gravity = Gravity.CENTER
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setPadding(0, UiKit.dp(this@MainActivity, 6), 0, 0)
            },
        )
        heroCard.addView(
            UiKit.caption(this, "Ask anything, control your phone, or just talk.").apply {
                gravity = Gravity.CENTER
                textSize = 12.5f
                setPadding(UiKit.dp(this@MainActivity, 8), UiKit.dp(this@MainActivity, 4), UiKit.dp(this@MainActivity, 8), 0)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
        )
        val voiceBtn = UiKit.pillButton(this, "Let's Talk", primary = true).apply {
            setOnClickListener { handleOrbTap() }
        }
        homeVoiceBtn = voiceBtn
        heroCard.addView(
            voiceBtn,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = UiKit.dp(this@MainActivity, 14) },
        )
        col.addView(heroCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Suggestion cards row
        val sugScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
        }
        val sugRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, UiKit.dp(this@MainActivity, 10), 0, 0)
        }
        sugRow.addView(
            suggestionCard(R.drawable.ic_spark, "Smart translation", "Screen LUNA") { openCopilot() },
            LinearLayout.LayoutParams(UiKit.dp(this, 140), WRAP_CONTENT).apply { marginEnd = UiKit.dp(this@MainActivity, 10) },
        )
        sugRow.addView(
            suggestionCard(R.drawable.ic_menu_replay, "Quick chat", "Ask anything") { openAssistantChat() },
            LinearLayout.LayoutParams(UiKit.dp(this, 140), WRAP_CONTENT).apply { marginEnd = UiKit.dp(this@MainActivity, 10) },
        )
        sugRow.addView(
            suggestionCard(R.drawable.ic_menu_routines, "Routines", "0-token macros") {
                startActivity(Intent(this@MainActivity, RoutinesActivity::class.java))
            },
            LinearLayout.LayoutParams(UiKit.dp(this, 140), WRAP_CONTENT).apply { marginEnd = UiKit.dp(this@MainActivity, 10) },
        )
        sugRow.addView(
            suggestionCard(R.drawable.ic_mic, "Wake word", "Hands-free") {
                startActivity(Intent(this@MainActivity, WakeWordSetupActivity::class.java))
            },
            LinearLayout.LayoutParams(UiKit.dp(this, 140), WRAP_CONTENT),
        )
        sugScroll.addView(sugRow, WRAP_CONTENT, WRAP_CONTENT)
        col.addView(sugScroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Recent activities
        col.addView(sectionHeader("Recent activities"))
        val recentCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.roundedBg(this@MainActivity, 0x990a140f.toInt(), 22, 0x22ffffff)
            setPadding(UiKit.dp(this@MainActivity, 14), UiKit.dp(this@MainActivity, 10), UiKit.dp(this@MainActivity, 14), UiKit.dp(this@MainActivity, 10))
        }
        val recentBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        homeRecentBox = recentBox
        recentCard.addView(recentBox, MATCH_PARENT, WRAP_CONTENT)
        col.addView(recentCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Quick access chips
        col.addView(sectionHeader("Quick access"))
        val quickScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
        }
        val quickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        quickRow.addView(
            actionChip("Keep alive", R.drawable.ic_menu_shield, accent = false) {
                showKeepAliveSheet(needsReconnect = currentAccessibilityState() != AccessibilityState.CONNECTED)
            },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = UiKit.dp(this@MainActivity, 8) },
        )
        quickRow.addView(
            actionChip("Widget", R.drawable.ic_menu_widget, accent = false) {
                if (!AirPilotWidget.requestPin(this@MainActivity)) {
                    Toast.makeText(this@MainActivity, "Pin widgets from your launcher's widget drawer", Toast.LENGTH_SHORT).show()
                }
            },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = UiKit.dp(this@MainActivity, 8) },
        )
        quickRow.addView(
            actionChip("Memory", R.drawable.ic_menu_memory, accent = false) { showTab(Tab.MEMORY) },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = UiKit.dp(this@MainActivity, 8) },
        )
        quickRow.addView(
            actionChip("Updates", R.drawable.ic_menu_update, accent = false) {
                triggerUpdateCheck(force = true, notifyUpToDate = true)
            },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT),
        )
        quickScroll.addView(quickRow, WRAP_CONTENT, WRAP_CONTENT)
        col.addView(quickScroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        col.addView(
            UiKit.caption(this, getString(R.string.home_credit)).apply {
                textSize = 11.5f
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = UiKit.dp(this@MainActivity, 14) },
        )

        scroll.addView(col, MATCH_PARENT, WRAP_CONTENT)
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        // Docked Ask Anything composer
        val (composer, input) = buildAskComposer(
            hint = "Ask Anything",
            onSend = { prompt -> submitHomeAsk(prompt) },
            onMic = { openVoiceScreen() },
        )
        homeAskInput = input
        root.addView(composer)
        return root
    }

    private fun sectionHeader(label: String): TextView =
        TextView(this).apply {
            text = label
            setTextColor(UiKit.TEXT)
            textSize = 16f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(UiKit.dp(this@MainActivity, 2), UiKit.dp(this@MainActivity, 18), 0, UiKit.dp(this@MainActivity, 8))
        }

    /** Glass action chip with leading icon; [accent] uses the solid neon-green fill. */
    private fun actionChip(label: String, iconRes: Int, accent: Boolean, onClick: () -> Unit): LinearLayout {
        val fill = if (accent) 0xff39ff14.toInt() else 0xb30c1a12.toInt()
        val ink = if (accent) 0xff04140b.toInt() else UiKit.TEXT
        val tint = if (accent) 0xff04140b.toInt() else UiKit.ACCENT
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            background = UiKit.roundedBg(this@MainActivity, fill, 999, if (accent) 0 else 0x3339ff14)
            setPadding(UiKit.dp(this@MainActivity, 14), UiKit.dp(this@MainActivity, 9), UiKit.dp(this@MainActivity, 16), UiKit.dp(this@MainActivity, 9))
            setOnClickListener { onClick() }
            addView(
                ImageView(this@MainActivity).apply {
                    setImageResource(iconRes)
                    imageTintList = ColorStateList.valueOf(tint)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(UiKit.dp(this@MainActivity, 16), UiKit.dp(this@MainActivity, 16)).apply {
                    marginEnd = UiKit.dp(this@MainActivity, 6)
                },
            )
            addView(
                TextView(this@MainActivity).apply {
                    text = label
                    setTextColor(ink)
                    textSize = 13f
                    maxLines = 1
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                },
            )
        }
    }

    private fun suggestionCard(iconRes: Int, title: String, subtitle: String, onClick: () -> Unit): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isFocusable = true
            background = UiKit.roundedBg(this@MainActivity, 0x990a1a12.toInt(), 20, 0x26ffffff)
            setPadding(UiKit.dp(this@MainActivity, 14), UiKit.dp(this@MainActivity, 12), UiKit.dp(this@MainActivity, 14), UiKit.dp(this@MainActivity, 12))
            setOnClickListener { onClick() }
        }
        val iconWrap = FrameLayout(this).apply {
            background = UiKit.roundedBg(this@MainActivity, 0x2639ff14, 12, 0x3339ff14)
        }
        iconWrap.addView(
            ImageView(this).apply {
                setImageResource(iconRes)
                imageTintList = ColorStateList.valueOf(UiKit.ACCENT)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            FrameLayout.LayoutParams(UiKit.dp(this@MainActivity, 18), UiKit.dp(this@MainActivity, 18)).apply {
                gravity = Gravity.CENTER
            },
        )
        card.addView(iconWrap, LinearLayout.LayoutParams(UiKit.dp(this@MainActivity, 36), UiKit.dp(this@MainActivity, 36)))
        card.addView(
            TextView(this).apply {
                text = title
                setTextColor(UiKit.TEXT)
                textSize = 13.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setPadding(0, UiKit.dp(this@MainActivity, 10), 0, 0)
            },
        )
        card.addView(
            TextView(this).apply {
                text = subtitle
                setTextColor(UiKit.MUTED)
                textSize = 11.5f
                setPadding(0, UiKit.dp(this@MainActivity, 2), 0, 0)
            },
        )
        return card
    }

    /** Glass "Ask Anything" composer with mic + round green send button. */
    private fun buildAskComposer(
        hint: String,
        onSend: (String) -> Unit,
        onMic: () -> Unit,
    ): Pair<LinearLayout, EditText> {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiKit.roundedBg(this@MainActivity, 0xe60b1711.toInt(), 28, 0x3339ff14)
            minimumHeight = UiKit.dp(this@MainActivity, 54)
            setPaddingRelative(UiKit.dp(this@MainActivity, 18), UiKit.dp(this@MainActivity, 6), UiKit.dp(this@MainActivity, 6), UiKit.dp(this@MainActivity, 6))
        }
        val input = EditText(this).apply {
            this.hint = hint
            setHintTextColor(0xff7f8f85.toInt())
            setTextColor(UiKit.TEXT)
            textSize = 15f
            background = null
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPaddingRelative(0, UiKit.dp(this@MainActivity, 8), UiKit.dp(this@MainActivity, 8), UiKit.dp(this@MainActivity, 8))
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                    val text = text?.toString().orEmpty().trim()
                    if (text.isNotEmpty()) {
                        setText("")
                        onSend(text)
                    }
                    true
                } else false
            }
        }
        val micBtn = ImageButton(this).apply {
            setImageResource(R.drawable.ic_mic)
            imageTintList = ColorStateList.valueOf(UiKit.TEXT)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            contentDescription = "Start voice session"
            background = UiKit.roundedBg(this@MainActivity, 0x2639ff14, 999, 0x3339ff14)
            setPadding(UiKit.dp(this@MainActivity, 9), UiKit.dp(this@MainActivity, 9), UiKit.dp(this@MainActivity, 9), UiKit.dp(this@MainActivity, 9))
            setOnClickListener { onMic() }
        }
        val sendBtn = TextView(this).apply {
            text = "↑"
            setTextColor(0xff04140b.toInt())
            textSize = 20f
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = UiKit.roundedBg(this@MainActivity, 0xff39ff14.toInt(), 999, 0)
            contentDescription = "Send"
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val text = input.text?.toString().orEmpty().trim()
                if (text.isNotEmpty()) {
                    input.setText("")
                    onSend(text)
                }
            }
        }
        container.addView(input, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        container.addView(
            micBtn,
            LinearLayout.LayoutParams(UiKit.dp(this@MainActivity, 38), UiKit.dp(this@MainActivity, 38)).apply {
                marginEnd = UiKit.dp(this@MainActivity, 6)
            },
        )
        container.addView(sendBtn, LinearLayout.LayoutParams(UiKit.dp(this@MainActivity, 40), UiKit.dp(this@MainActivity, 40)))
        return container to input
    }

    private fun submitHomeAsk(prompt: String) {
        homeAskInput?.setText("")
        showTab(Tab.ASSISTANT, animate = false)
        askLuna(prompt)
    }

    private fun openVoiceScreen() {
        assistantLayerVoice = true
        showTab(Tab.ASSISTANT, animate = false)
        if (AgentForegroundService.active == null) {
            handleOrbTap()
        } else {
            applyAssistantLayer()
        }
    }

    private fun openAssistantChat() {
        assistantLayerVoice = false
        showTab(Tab.ASSISTANT, animate = false)
        applyAssistantLayer()
        val input = asstComposerInput ?: return
        input.requestFocus()
        getSystemService(InputMethodManager::class.java)?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun applyAssistantLayer() {
        val voice = asstVoiceLayer ?: return
        val chat = asstChatLayer ?: return
        voice.visibility = if (assistantLayerVoice) View.VISIBLE else View.GONE
        chat.visibility = if (assistantLayerVoice) View.GONE else View.VISIBLE
        if (!assistantLayerVoice) {
            asstChatScroll?.post { asstChatScroll?.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun askLuna(rawPrompt: String) {
        val prompt = rawPrompt.trim()
        if (prompt.isEmpty()) return
        chatJob?.cancel()
        chatMessages.removeAll { it.pending }
        chatMessages += ChatMsg(fromUser = true, text = prompt)
        chatMessages += ChatMsg(fromUser = false, text = "Thinking…", pending = true)
        renderChat()
        val cfg = store.load()
        val error = cfg.validateForMode(SessionMode.SMART_VISION)
        if (error != null) {
            chatMessages[chatMessages.size - 1] = ChatMsg(fromUser = false, text = "$error Add a free key in Settings → AI Provider & Models.")
            renderChat()
            return
        }
        val history = chatMessages.dropLast(1).dropLast(1).takeLast(8)
        chatJob = uiScope.launch {
            try {
                val sys = "You are LUNA, a fast, helpful AI assistant on Android. Reply in the language of the user's latest message. Default to English unless the user writes in another language. Be concise, warm and practical. Plain text only, no markdown symbols."
                val userPrompt = buildString {
                    if (history.isNotEmpty()) {
                        appendLine("Conversation so far:")
                        history.forEach { appendLine((if (it.fromUser) "User: " else "LUNA: ") + it.text) }
                        appendLine()
                    }
                    append("User: $prompt")
                }
                val reply = withContext(Dispatchers.IO) {
                    VisionProviderFactory.createResilient(cfg).generateText(
                        systemPrompt = sys,
                        userPrompt = userPrompt,
                        screenshotJpeg = null,
                        maxOutputTokens = 1024,
                    )
                }
                if (isFinishing || isDestroyed) return@launch
                val clean = CopilotPromptBuilder.cleanDisplayText(reply).ifBlank { "I could not generate a reply. Try again." }
                chatMessages[chatMessages.size - 1] = ChatMsg(fromUser = false, text = clean)
                renderChat()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isFinishing || isDestroyed) return@launch
                chatMessages[chatMessages.size - 1] = ChatMsg(fromUser = false, text = "Request failed: " + (e.message?.take(160) ?: "unknown error"))
                renderChat()
            }
        }
    }

    private fun renderChat() {
        val box = asstChatBox ?: return
        box.removeAllViews()
        if (chatMessages.isEmpty()) {
            box.addView(
                TextView(this).apply {
                    text = "Hey there 👋"
                    setTextColor(UiKit.TEXT)
                    textSize = 24f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setPadding(0, UiKit.dp(this@MainActivity, 8), 0, UiKit.dp(this@MainActivity, 2))
                },
            )
            box.addView(
                UiKit.caption(this, "Ready to get things done today? Ask me anything below or tap the mic.").apply {
                    textSize = 14f
                    setPadding(0, 0, 0, UiKit.dp(this@MainActivity, 16))
                },
            )
            val chips = listOf(
                "Productivity tips" to "Give me 3 quick productivity tips for today.",
                "Draft a reply" to "Write a short, polite reply saying I will join the meeting 10 minutes late.",
                "Brainstorm ideas" to "Brainstorm 5 creative ideas for a weekend project.",
                "Explain a topic" to "Explain how black holes work in simple words.",
            )
            chips.chunked(2).forEach { pair ->
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                pair.forEachIndexed { idx, (label, prompt) ->
                    row.addView(
                        actionChip(label, R.drawable.ic_spark, accent = false) { askLuna(prompt) },
                        LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                            if (idx > 0) marginStart = UiKit.dp(this@MainActivity, 8)
                        },
                    )
                }
                box.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    bottomMargin = UiKit.dp(this@MainActivity, 10)
                })
            }
            return
        }
        chatMessages.forEach { msg ->
            if (msg.fromUser) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                }
                row.addView(
                    TextView(this).apply {
                        text = msg.text
                        setTextColor(UiKit.TEXT)
                        textSize = 14.5f
                        setLineSpacing(UiKit.dp(this@MainActivity, 2).toFloat(), 1f)
                        maxWidth = (resources.displayMetrics.widthPixels * 0.82f).toInt()
                        background = UiKit.roundedBg(this@MainActivity, 0xff1b2a22.toInt(), 18, 0x22ffffff)
                        setPadding(UiKit.dp(this@MainActivity, 14), UiKit.dp(this@MainActivity, 10), UiKit.dp(this@MainActivity, 14), UiKit.dp(this@MainActivity, 10))
                    },
                    LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT),
                )
                box.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    topMargin = UiKit.dp(this@MainActivity, 10)
                })
            } else {
                val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                col.addView(
                    TextView(this).apply {
                        text = msg.text
                        setTextColor(if (msg.pending) UiKit.MUTED else UiKit.TEXT)
                        textSize = 15f
                        setLineSpacing(UiKit.dp(this@MainActivity, 3).toFloat(), 1f)
                    },
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
                )
                if (!msg.pending) {
                    col.addView(
                        TextView(this).apply {
                            text = "Copy"
                            setTextColor(UiKit.ACCENT)
                            textSize = 12f
                            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                            setPadding(0, UiKit.dp(this@MainActivity, 6), UiKit.dp(this@MainActivity, 10), 0)
                            setOnClickListener {
                                getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("LUNA reply", msg.text))
                                Toast.makeText(this@MainActivity, "Copied", Toast.LENGTH_SHORT).show()
                            }
                        },
                    )
                }
                box.addView(col, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    topMargin = UiKit.dp(this@MainActivity, 10)
                })
            }
        }
        asstChatScroll?.post { asstChatScroll?.fullScroll(View.FOCUS_DOWN) }
    }

    private fun buildProviderPill(): LinearLayout {
        val provPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            background = UiKit.roundedBg(this@MainActivity, 0xff0c120d.toInt(), 999, 0xff1e2a21.toInt())
            setPadding(UiKit.dp(this@MainActivity, 14), UiKit.dp(this@MainActivity, 9), UiKit.dp(this@MainActivity, 10), UiKit.dp(this@MainActivity, 9))
            setOnClickListener { showConnectedProvidersSheet() }
        }
        val dot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(UiKit.GREEN)
            }
        }
        homeProviderDot = dot
        val provLabel = TextView(this).apply {
            setTextColor(UiKit.TEXT)
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        homeProviderText = provLabel
        provPill.addView(dot, LinearLayout.LayoutParams(UiKit.dp(this, 8), UiKit.dp(this, 8)).apply {
            marginEnd = UiKit.dp(this@MainActivity, 8)
        })
        provPill.addView(provLabel)
        provPill.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_chevron_down)
                imageTintList = ColorStateList.valueOf(UiKit.MUTED)
                contentDescription = "Switch provider"
            },
            LinearLayout.LayoutParams(UiKit.dp(this, 18), UiKit.dp(this, 18)).apply {
                marginStart = UiKit.dp(this@MainActivity, 6)
            },
        )
        return provPill
    }

    private fun buildZeroKeyRow(): LinearLayout {
        val zeroKeyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        val offlineBtn = UiKit.pillButton(
            this,
            getString(R.string.home_zero_key_routines),
            primary = false,
            fill = 0x1a39ff14,
            ink = UiKit.ACCENT,
            strokeColor = 0x5539ff14,
        ).apply {
            textSize = 12f
            minHeight = UiKit.dp(this@MainActivity, 38)
            setPadding(UiKit.dp(this@MainActivity, 13), 0, UiKit.dp(this@MainActivity, 13), 0)
            setOnClickListener { startActivity(Intent(this@MainActivity, RoutinesActivity::class.java)) }
        }
        val connectBtn = UiKit.pillButton(
            this,
            getString(R.string.home_zero_key_connect),
            primary = false,
            fill = 0x1a39ff14,
            ink = UiKit.CYAN,
            strokeColor = 0x3339ff14,
        ).apply {
            textSize = 12f
            minHeight = UiKit.dp(this@MainActivity, 38)
            setPadding(UiKit.dp(this@MainActivity, 13), 0, UiKit.dp(this@MainActivity, 13), 0)
            setOnClickListener { openProviderSettings() }
        }
        zeroKeyRow.addView(
            offlineBtn,
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                marginEnd = UiKit.dp(this@MainActivity, 8)
            },
        )
        zeroKeyRow.addView(connectBtn)
        return zeroKeyRow
    }

    private fun sectionLabel(label: String): TextView =
        TextView(this).apply {
            text = label.uppercase()
            setTextColor(UiKit.MUTED)
            textSize = 10.5f
            letterSpacing = 0.16f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(UiKit.dp(this@MainActivity, 2), UiKit.dp(this@MainActivity, 16), 0, UiKit.dp(this@MainActivity, 8))
        }

    private fun quickCard(iconRes: Int, title: String, subtitle: String, onClick: () -> Unit): LinearLayout {
        val card = UiKit.card(this, 20).apply {
            isClickable = true
            isFocusable = true
            setPadding(UiKit.dp(this@MainActivity, 14), UiKit.dp(this@MainActivity, 12), UiKit.dp(this@MainActivity, 14), UiKit.dp(this@MainActivity, 12))
            setOnClickListener { onClick() }
        }
        val iconWrap = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            background = UiKit.roundedBg(this@MainActivity, UiKit.NEON_SOFT, 12, 0x5539ff14)
            addView(
                ImageView(this@MainActivity).apply {
                    setImageResource(iconRes)
                    imageTintList = ColorStateList.valueOf(UiKit.ACCENT)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(UiKit.dp(this@MainActivity, 18), UiKit.dp(this@MainActivity, 18)),
            )
        }
        card.addView(iconWrap, LinearLayout.LayoutParams(UiKit.dp(this@MainActivity, 36), UiKit.dp(this@MainActivity, 36)))
        card.addView(
            UiKit.sectionTitle(this, title).apply {
                textSize = 13.5f
                setPadding(0, UiKit.dp(this@MainActivity, 8), 0, 0)
            },
        )
        card.addView(
            UiKit.caption(this, subtitle).apply {
                textSize = 11.5f
                setPadding(0, UiKit.dp(this@MainActivity, 2), 0, 0)
            },
        )
        return card
    }

    private fun hubRow(
        iconRes: Int,
        title: String,
        subtitle: String,
        badge: String? = null,
        badgeOk: Boolean = true,
        onClick: () -> Unit,
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            background = UiKit.roundedBg(this@MainActivity, UiKit.SURFACE, 18, UiKit.BORDER)
            setPadding(UiKit.dp(this@MainActivity, 12), UiKit.dp(this@MainActivity, 12), UiKit.dp(this@MainActivity, 12), UiKit.dp(this@MainActivity, 12))
            setOnClickListener { onClick() }
        }
        val iconWrap = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            background = UiKit.roundedBg(this@MainActivity, UiKit.NEON_SOFT, 12, 0x3339ff14)
            addView(
                ImageView(this@MainActivity).apply {
                    setImageResource(iconRes)
                    imageTintList = ColorStateList.valueOf(UiKit.ACCENT)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(UiKit.dp(this@MainActivity, 18), UiKit.dp(this@MainActivity, 18)),
            )
        }
        row.addView(
            iconWrap,
            LinearLayout.LayoutParams(UiKit.dp(this@MainActivity, 38), UiKit.dp(this@MainActivity, 38)).apply {
                marginEnd = UiKit.dp(this@MainActivity, 12)
            },
        )
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(
            UiKit.sectionTitle(this@MainActivity, title).apply {
                textSize = 14.5f
                setPadding(0, 0, 0, 0)
            },
        )
        texts.addView(
            UiKit.caption(this@MainActivity, subtitle).apply {
                textSize = 12f
                setPadding(0, UiKit.dp(this@MainActivity, 2), 0, 0)
            },
        )
        row.addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        if (!badge.isNullOrBlank()) {
            val bg = if (badgeOk) 0x2639ff14 else 0x26d9a11a
            val ink = if (badgeOk) UiKit.ACCENT else UiKit.AMBER
            row.addView(
                UiKit.badge(this, badge, bg, ink).apply { textSize = 10.5f },
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    marginStart = UiKit.dp(this@MainActivity, 6)
                },
            )
        }
        row.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_chevron_down)
                imageTintList = ColorStateList.valueOf(UiKit.MUTED)
                rotation = -90f
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(UiKit.dp(this@MainActivity, 18), UiKit.dp(this@MainActivity, 18)).apply {
                marginStart = UiKit.dp(this@MainActivity, 4)
            },
        )
        return row
    }

    private fun addHubRow(col: LinearLayout, row: LinearLayout) {
        col.addView(
            row,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = UiKit.dp(this@MainActivity, 8)
            },
        )
    }

    private fun chipButton(label: String, onClick: () -> Unit): Button =
        UiKit.pillButton(this, label, primary = false).apply {
            textSize = 12.5f
            minHeight = UiKit.dp(this@MainActivity, 38)
            setPadding(UiKit.dp(this@MainActivity, 14), 0, UiKit.dp(this@MainActivity, 14), 0)
            setOnClickListener { onClick() }
        }

    private fun makeStateChip(label: String): TextView =
        TextView(this).apply {
            text = label
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(UiKit.dp(this@MainActivity, 11), UiKit.dp(this@MainActivity, 6), UiKit.dp(this@MainActivity, 11), UiKit.dp(this@MainActivity, 6))
        }

    private fun styleStateChip(tv: TextView?, active: Boolean) {
        if (tv == null) return
        tv.setTextColor(if (active) UiKit.ACCENT else UiKit.MUTED)
        tv.background = UiKit.roundedBg(
            this,
            if (active) UiKit.NEON_SOFT else UiKit.SURFACE_ALT,
            999,
            if (active) 0xff39ff14.toInt() else UiKit.BORDER,
        )
    }

    // ───────── Tab 2: Voice Assistant ─────────

    private fun buildTabAssistantView(): View {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Top bar: menu | state pill | new chat
        val top = FrameLayout(this)
        val menuBtn = ImageButton(this).apply {
            setImageResource(R.drawable.ic_more)
            contentDescription = getString(R.string.more_options)
            background = UiKit.roundedBg(this@MainActivity, 0xb30c1a12.toInt(), 999, 0x3339ff14)
            imageTintList = ColorStateList.valueOf(UiKit.TEXT)
            setPadding(UiKit.dp(this@MainActivity, 10), UiKit.dp(this@MainActivity, 10), UiKit.dp(this@MainActivity, 10), UiKit.dp(this@MainActivity, 10))
            setOnClickListener { showOverflowMenu() }
        }
        top.addView(
            menuBtn,
            FrameLayout.LayoutParams(UiKit.dp(this, 40), UiKit.dp(this, 40)).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
            },
        )
        val stateChip = TextView(this).apply {
            setTextColor(0xff04140b.toInt())
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            background = UiKit.roundedBg(this@MainActivity, 0xff39ff14.toInt(), 999, 0)
            setPadding(UiKit.dp(this@MainActivity, 16), UiKit.dp(this@MainActivity, 8), UiKit.dp(this@MainActivity, 16), UiKit.dp(this@MainActivity, 8))
        }
        asstStateChip = stateChip
        top.addView(
            stateChip,
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { gravity = Gravity.CENTER },
        )
        val newChat = ImageButton(this).apply {
            setImageResource(R.drawable.ic_plus)
            contentDescription = "New chat"
            background = UiKit.roundedBg(this@MainActivity, 0xb30c1a12.toInt(), 999, 0x3339ff14)
            imageTintList = ColorStateList.valueOf(UiKit.TEXT)
            setPadding(UiKit.dp(this@MainActivity, 10), UiKit.dp(this@MainActivity, 10), UiKit.dp(this@MainActivity, 10), UiKit.dp(this@MainActivity, 10))
            setOnClickListener {
                chatJob?.cancel()
                chatMessages.clear()
                assistantLayerVoice = false
                applyAssistantLayer()
                renderChat()
            }
        }
        top.addView(
            newChat,
            FrameLayout.LayoutParams(UiKit.dp(this, 40), UiKit.dp(this, 40)).apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
            },
        )
        root.addView(
            top,
            LinearLayout.LayoutParams(MATCH_PARENT, UiKit.dp(this, 44)).apply {
                bottomMargin = UiKit.dp(this@MainActivity, 8)
            },
        )

        val body = FrameLayout(this)
        root.addView(body, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        // ── Voice layer: orb + live transcript + round controls ──
        val voiceLayer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, UiKit.dp(this@MainActivity, 4), 0, 0)
        }
        asstVoiceLayer = voiceLayer
        val voiceState = TextView(this).apply {
            text = "Tap the mic to start"
            setTextColor(UiKit.MUTED)
            textSize = 15f
            gravity = Gravity.CENTER
            letterSpacing = 0.02f
        }
        asstVoiceState = voiceState
        voiceLayer.addView(voiceState, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val viz = LunaVisualizerView(this)
        asstVisualizer = viz
        voiceLayer.addView(
            viz,
            LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply {
                topMargin = UiKit.dp(this@MainActivity, 6)
                bottomMargin = UiKit.dp(this@MainActivity, 6)
            },
        )
        val liveTranscript = TextView(this).apply {
            text = "Tap the mic and talk to LUNA."
            setTextColor(UiKit.MUTED)
            textSize = 18f
            gravity = Gravity.CENTER
            maxLines = 4
            ellipsize = android.text.TextUtils.TruncateAt.END
            setLineSpacing(UiKit.dp(this@MainActivity, 3).toFloat(), 1f)
            setPadding(UiKit.dp(this@MainActivity, 14), UiKit.dp(this@MainActivity, 8), UiKit.dp(this@MainActivity, 14), UiKit.dp(this@MainActivity, 6))
        }
        asstLiveTranscript = liveTranscript
        voiceLayer.addView(liveTranscript, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        val providerLine = UiKit.caption(this, "").apply {
            gravity = Gravity.CENTER
            textSize = 12f
            setPadding(0, 0, 0, UiKit.dp(this@MainActivity, 8))
        }
        asstProviderLine = providerLine
        voiceLayer.addView(providerLine, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(UiKit.dp(this@MainActivity, 18), UiKit.dp(this@MainActivity, 6), UiKit.dp(this@MainActivity, 18), UiKit.dp(this@MainActivity, 16))
        }
        fun roundControl(text: String, fill: Int, ink: Int, stroke: Int, desc: String, onClick: () -> Unit): TextView =
            TextView(this).apply {
                this.text = text
                setTextColor(ink)
                textSize = 19f
                gravity = Gravity.CENTER
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                background = UiKit.roundedBg(this@MainActivity, fill, 999, stroke)
                contentDescription = desc
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
        val keyboardBtn = roundControl("⌨", 0xb30c1a12.toInt(), UiKit.TEXT, 0x3339ff14, "Type instead") {
            assistantLayerVoice = false
            applyAssistantLayer()
            val input = asstComposerInput ?: return@roundControl
            input.requestFocus()
            getSystemService(InputMethodManager::class.java)?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
        controls.addView(keyboardBtn, LinearLayout.LayoutParams(UiKit.dp(this, 44), UiKit.dp(this, 44)))
        controls.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        val voiceBtn = ImageButton(this).apply {
            setImageResource(R.drawable.ic_mic)
            imageTintList = ColorStateList.valueOf(0xff04140b.toInt())
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            contentDescription = "Start or stop voice"
            background = UiKit.roundedBg(this@MainActivity, 0xff39ff14.toInt(), 999, 0)
            setPadding(UiKit.dp(this@MainActivity, 16), UiKit.dp(this@MainActivity, 16), UiKit.dp(this@MainActivity, 16), UiKit.dp(this@MainActivity, 16))
            setOnClickListener { handleOrbTap() }
        }
        controls.addView(voiceBtn, LinearLayout.LayoutParams(UiKit.dp(this, 68), UiKit.dp(this, 68)))
        controls.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        val closeBtn = roundControl("✕", 0xb30c1a12.toInt(), UiKit.TEXT, 0x3339ff14, "Close voice") {
            val svc = AgentForegroundService.active
            if (svc != null) svc.stopSession("Stopped by user")
            assistantLayerVoice = false
            applyAssistantLayer()
            refreshHome()
        }
        controls.addView(closeBtn, LinearLayout.LayoutParams(UiKit.dp(this, 44), UiKit.dp(this, 44)))
        voiceLayer.addView(controls, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        body.addView(voiceLayer, MATCH_PARENT, MATCH_PARENT)

        // ── Chat layer: bubbles + Ask Anything composer ──
        val chatLayer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        asstChatLayer = chatLayer
        val convScroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
        asstChatScroll = convScroll
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiKit.dp(this@MainActivity, 2), UiKit.dp(this@MainActivity, 4), UiKit.dp(this@MainActivity, 2), UiKit.dp(this@MainActivity, 8))
        }
        asstChatBox = box
        convScroll.addView(box, MATCH_PARENT, WRAP_CONTENT)
        chatLayer.addView(convScroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        val (composer, chatInput) = buildAskComposer(
            hint = "Ask Anything",
            onSend = { prompt -> askLuna(prompt) },
            onMic = { openVoiceScreen() },
        )
        asstComposerInput = chatInput
        chatLayer.addView(composer)
        body.addView(chatLayer, MATCH_PARENT, MATCH_PARENT)

        applyAssistantLayer()
        renderChat()
        return root
    }

    // ───────── Tab 3: Automation Center ─────────

    private fun buildTabAutomationsView(): View {
        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, UiKit.dp(this@MainActivity, 8))
        }
        col.addView(UiKit.pageTitle(this, "Automations").apply { textSize = 24f })
        col.addView(
            UiKit.caption(this, "Offline routines, schedules, triggers and screen actions.").apply {
                setPadding(0, UiKit.dp(this@MainActivity, 2), 0, UiKit.dp(this@MainActivity, 12))
            },
        )

        val routinesCount = runCatching { RoutineDatabase(this).listAll().size }.getOrDefault(0)
        val tasksCount = runCatching { ScheduledTaskDatabase(this).listAll().size }.getOrDefault(0)
        val wakeStore = WakeProfileStore(this)
        val wakeOn = runCatching { wakeStore.isWakeEnabled() }.getOrDefault(false)
        val wakeEnrolled = runCatching { wakeStore.hasEnrolledProfile() }.getOrDefault(false)

        addHubRow(
            col,
            hubRow(
                R.drawable.ic_menu_routines,
                "Saved Routines",
                "$routinesCount saved · 0 tokens offline",
                badge = if (routinesCount > 0) "READY" else null,
                badgeOk = true,
            ) { startActivity(Intent(this, RoutinesActivity::class.java)) },
        )
        addHubRow(
            col,
            hubRow(
                R.drawable.ic_menu_schedule,
                "Scheduled Tasks",
                "$tasksCount tasks · time, interval & event triggers",
                badge = if (tasksCount > 0) "ACTIVE" else null,
                badgeOk = true,
            ) { startActivity(Intent(this, ScheduledTasksActivity::class.java)) },
        )
        addHubRow(
            col,
            hubRow(
                R.drawable.ic_mic,
                "Wake Word",
                if (wakeOn) "On · \"${wakeStore.phraseName()}\"" else "Off · custom offline phrase",
                badge = if (wakeOn && wakeEnrolled) "READY" else "OFF",
                badgeOk = wakeOn && wakeEnrolled,
            ) { startActivity(Intent(this, WakeWordSetupActivity::class.java)) },
        )
        addHubRow(
            col,
            hubRow(
                R.drawable.ic_spark,
                "Screen LUNA",
                "Spotlight bar over any app · summarize, translate, reply",
                badge = "ON DEMAND",
                badgeOk = true,
            ) { openCopilot() },
        )
        addHubRow(
            col,
            hubRow(
                R.drawable.ic_menu_shield,
                "Event Triggers & Notification Copilot",
                "Bluetooth, Wi-Fi, charger & notification keyword triggers",
                badge = "EVENTS",
                badgeOk = true,
            ) { startActivity(Intent(this, ScheduledTasksActivity::class.java)) },
        )
        addHubRow(
            col,
            hubRow(
                R.drawable.ic_menu_memory,
                "Record by Demonstration",
                "Show LUNA once, replay offline with AI self-healing",
                badge = "0 TOKENS",
                badgeOk = true,
            ) { startActivity(Intent(this, RoutinesActivity::class.java)) },
        )
        addHubRow(
            col,
            hubRow(
                R.drawable.ic_menu_update,
                "Keep-alive rules",
                "Shield LUNA Control from battery savers & task cleaners",
            ) { showKeepAliveSheet(needsReconnect = currentAccessibilityState() != AccessibilityState.CONNECTED) },
        )
        return scroll.also { it.addView(col, MATCH_PARENT, WRAP_CONTENT) }
    }

    // ───────── Tab 4: Memory Center ─────────

    private fun buildTabMemoryView(): View {
        val cfg = store.load()
        val memory = MemoryEngine(MemoryDatabase(this))
        val snap = runCatching { memory.snapshot() }.getOrNull()

        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, UiKit.dp(this@MainActivity, 8))
        }
        col.addView(UiKit.pageTitle(this, "Memory").apply { textSize = 24f })
        col.addView(
            UiKit.caption(this, "Private on-device memory. Facts, playbooks and history stay on this phone.").apply {
                setPadding(0, UiKit.dp(this@MainActivity, 2), 0, UiKit.dp(this@MainActivity, 12))
            },
        )

        val toggleCard = UiKit.card(this, 20)
        val memSwitch = Switch(this).apply {
            text = "Enable on-device memory & learning"
            setTextColor(UiKit.TEXT)
            textSize = 14.5f
            isChecked = cfg.memoryEnabled
            setOnCheckedChangeListener { _, checked ->
                store.save(store.load().copy(memoryEnabled = checked))
            }
        }
        toggleCard.addView(memSwitch)
        col.addView(toggleCard)

        val summaryCard = UiKit.card(this, 20)
        summaryCard.addView(UiKit.sectionTitle(this, "Overview").apply { textSize = 14.5f })
        val statsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiKit.dp(this@MainActivity, 10), 0, 0)
        }
        fun stat(label: String, value: Int): LinearLayout =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                addView(
                    TextView(this@MainActivity).apply {
                        text = value.toString()
                        setTextColor(UiKit.ACCENT)
                        textSize = 21f
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        gravity = Gravity.CENTER
                    },
                )
                addView(
                    TextView(this@MainActivity).apply {
                        text = label
                        setTextColor(UiKit.MUTED)
                        textSize = 10f
                        letterSpacing = 0.06f
                        gravity = Gravity.CENTER
                    },
                )
            }
        statsRow.addView(stat("FACTS", snap?.facts?.size ?: 0), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        statsRow.addView(stat("PLAYBOOKS", snap?.playbooks?.size ?: 0), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        statsRow.addView(stat("EPISODES", snap?.episodes?.size ?: 0), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        statsRow.addView(stat("APPS", snap?.preferredApps?.size ?: 0), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        summaryCard.addView(statsRow, MATCH_PARENT, WRAP_CONTENT)
        col.addView(summaryCard)

        val factsCard = UiKit.card(this, 20)
        factsCard.addView(UiKit.sectionTitle(this, "Saved facts").apply { textSize = 14.5f })
        val facts: List<MemoryFact> = snap?.facts.orEmpty()
        if (facts.isEmpty()) {
            factsCard.addView(
                UiKit.caption(this, "No facts saved yet. Ask LUNA to remember something by voice.").apply {
                    setPadding(0, UiKit.dp(this@MainActivity, 6), 0, 0)
                },
            )
        } else {
            facts.take(6).forEach { f ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, UiKit.dp(this@MainActivity, 8), 0, 0)
                }
                row.addView(
                    TextView(this).apply {
                        text = if (f.pinned) "★" else "•"
                        setTextColor(UiKit.ACCENT)
                        textSize = 13f
                    },
                    LinearLayout.LayoutParams(UiKit.dp(this@MainActivity, 20), WRAP_CONTENT),
                )
                row.addView(
                    UiKit.caption(this, f.text).apply {
                        setTextColor(UiKit.TEXT)
                        textSize = 13.5f
                    },
                    LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
                )
                factsCard.addView(row, MATCH_PARENT, WRAP_CONTENT)
            }
            if (facts.size > 6) {
                factsCard.addView(
                    UiKit.caption(this, "+ ${facts.size - 6} more in Memory Center").apply {
                        setPadding(0, UiKit.dp(this@MainActivity, 8), 0, 0)
                    },
                )
            }
        }
        col.addView(factsCard)

        val openBtn = UiKit.pillButton(this, "Open Memory Center", primary = true).apply {
            setOnClickListener { startActivity(Intent(this@MainActivity, MemoryActivity::class.java)) }
        }
        col.addView(
            openBtn,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = UiKit.dp(this@MainActivity, 4) },
        )
        col.addView(
            UiKit.caption(this, "Add, pin, edit, delete or clear facts, app playbooks and task history inside Memory Center.").apply {
                gravity = Gravity.CENTER
                textSize = 12f
                setPadding(0, UiKit.dp(this@MainActivity, 10), 0, 0)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
        )
        scroll.addView(col, MATCH_PARENT, WRAP_CONTENT)
        return scroll
    }

    // ───────── Tab 5: Settings Hub ─────────

    private fun buildTabSettingsView(): View {
        val cfg = store.load()
        val connected = runCatching { store.connectedProviders() }.getOrDefault(emptyList())
        val axState = currentAccessibilityState()
        val micOk = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val notifOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true
        val batteryOk = AccessibilityHealth.isIgnoringBatteryOptimizations(this)
        val routinesCount = runCatching { RoutineDatabase(this).listAll().size }.getOrDefault(0)
        val tasksCount = runCatching { ScheduledTaskDatabase(this).listAll().size }.getOrDefault(0)

        val scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, UiKit.dp(this@MainActivity, 8))
        }
        col.addView(UiKit.pageTitle(this, "Settings").apply { textSize = 24f })
        col.addView(
            UiKit.caption(this, "AI, voice, permissions and system.").apply {
                setPadding(0, UiKit.dp(this@MainActivity, 2), 0, 0)
            },
        )

        col.addView(sectionLabel("AI & Voice"))
        addHubRow(
            col,
            hubRow(
                R.drawable.ic_key,
                "AI Provider & Models",
                "${cfg.providerType.displayName.substringBefore(" (")} · ${cfg.geminiLiveModel}",
                badge = if (connected.isNotEmpty()) "CONNECTED" else "SETUP",
                badgeOk = connected.isNotEmpty(),
            ) { openProviderSettings() },
        )
        addHubRow(
            col,
            hubRow(
                R.drawable.ic_mic,
                "Wake Word & Voice Match",
                "Offline custom phrase · ONNX engine",
            ) { startActivity(Intent(this, WakeWordSetupActivity::class.java)) },
        )
        addHubRow(
            col,
            hubRow(
                R.drawable.ic_spark,
                "Screen LUNA (Spotlight)",
                "Assistant gesture & floating screen bar",
            ) { openCopilot() },
        )
        val isDefaultAssistant = getSystemService(RoleManager::class.java)
            ?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true
        addHubRow(
            col,
            hubRow(
                R.drawable.ic_nav_assistant,
                "Default Assistant",
                if (isDefaultAssistant) "LUNA is your default digital assistant" else "Set LUNA as default digital assistant",
                badge = if (isDefaultAssistant) "ON" else "SET",
                badgeOk = isDefaultAssistant,
            ) { requestDefaultAssistantRole() },
        )
        addHubRow(
            col,
            hubRow(
                R.drawable.ic_menu_memory,
                "Memory & Learning",
                "Facts, playbooks, history, master toggle",
            ) { startActivity(Intent(this, MemoryActivity::class.java)) },
        )

        col.addView(sectionLabel("Automations"))
        addHubRow(
            col,
            hubRow(
                R.drawable.ic_menu_routines,
                "Saved Routines",
                "$routinesCount routines · import / share",
            ) { startActivity(Intent(this, RoutinesActivity::class.java)) },
        )
        addHubRow(
            col,
            hubRow(
                R.drawable.ic_menu_schedule,
                "Scheduled Tasks & Event Triggers",
                "$tasksCount tasks · notifications & triggers",
            ) { startActivity(Intent(this, ScheduledTasksActivity::class.java)) },
        )
        addHubRow(
            col,
            hubRow(
                R.drawable.ic_menu_shield,
                "Keep LUNA Control alive",
                "Battery, autostart & self-heal checklist",
            ) { showKeepAliveSheet(needsReconnect = axState != AccessibilityState.CONNECTED) },
        )

        col.addView(sectionLabel("Permissions"))
        addHubRow(
            col,
            hubRow(
                R.drawable.ic_menu_shield,
                "LUNA Control (Accessibility)",
                if (axState == AccessibilityState.CONNECTED) "Connected and ready" else "Needed to tap, type and read screens",
                badge = if (axState == AccessibilityState.CONNECTED) "ON" else "FIX",
                badgeOk = axState == AccessibilityState.CONNECTED,
            ) {
                when (axState) {
                    AccessibilityState.CONNECTED, AccessibilityState.RECONNECTING ->
                        runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                    AccessibilityState.KILLED_BY_SYSTEM -> showAccessibilityRecoverySheet()
                    AccessibilityState.DISABLED -> runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                }
            },
        )
        addHubRow(
            col,
            hubRow(
                R.drawable.ic_mic,
                "Microphone",
                if (micOk) "Allowed for live voice" else "Required for Gemini Live voice",
                badge = if (micOk) "ON" else "GRANT",
                badgeOk = micOk,
            ) {
                settingsMicLauncher.launch(Manifest.permission.RECORD_AUDIO)
            },
        )
        addHubRow(
            col,
            hubRow(
                R.drawable.ic_menu_update,
                "Notifications",
                if (notifOk) "Allowed for session & task alerts" else "Needed for session & task alerts",
                badge = if (notifOk) "ON" else "GRANT",
                badgeOk = notifOk,
            ) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    settingsNotifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    openNotificationSettings()
                }
            },
        )
        addHubRow(
            col,
            hubRow(
                R.drawable.ic_menu_shield,
                "Battery: No restrictions",
                if (batteryOk) "LUNA can run without sleep limits" else "Tap to allow background running",
                badge = if (batteryOk) "ON" else "FIX",
                badgeOk = batteryOk,
            ) {
                runCatching { startActivity(AccessibilityHealth.buildBatteryUnrestrictedIntent(this)) }
                    .onFailure { openAppInfo() }
            },
        )

        col.addView(sectionLabel("About"))
        col.addView(buildStarCard())
        addHubRow(
            col,
            hubRow(
                R.drawable.ic_menu_widget,
                "Home Screen Widget",
                "1×1 LUNA half-moon launcher",
            ) {
                if (!AirPilotWidget.requestPin(this)) {
                    Toast.makeText(this, "Pin widgets from your launcher's widget drawer", Toast.LENGTH_SHORT).show()
                }
            },
        )
        addHubRow(
            col,
            hubRow(
                R.drawable.ic_menu_update,
                "Updates",
                "v${AppUpdateManager.installedVersionName(this)} · checks LUNA GitHub Releases",
            ) { triggerUpdateCheck(force = true, notifyUpToDate = true) },
        )
        addHubRow(
            col,
            hubRow(
                R.drawable.ic_menu_code,
                "About & Credits",
                "Based on AirPilot (Apache 2.0) · LUNA redesign",
            ) { showAboutSheet() },
        )
        addHubRow(
            col,
            hubRow(
                R.drawable.ic_menu_replay,
                "Replay setup",
                "Show the onboarding steps again",
            ) {
                triedAccessibility = false
                showStage(Stage.WELCOME)
            },
        )
        return scroll.also { it.addView(col, MATCH_PARENT, WRAP_CONTENT) }
    }

    /** Play Store style "rate us" card, pointing to the LUNA GitHub repository star button. */
    private fun buildStarCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isFocusable = true
            background = UiKit.roundedBg(this@MainActivity, 0xff0b1a10.toInt(), 20, 0x5539ff14)
            setPadding(UiKit.dp(this@MainActivity, 16), UiKit.dp(this@MainActivity, 14), UiKit.dp(this@MainActivity, 16), UiKit.dp(this@MainActivity, 14))
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = UiKit.dp(this@MainActivity, 12)
            }
            setOnClickListener { openLunaOnGitHub() }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_star)
                imageTintList = ColorStateList.valueOf(UiKit.ACCENT)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(UiKit.dp(this@MainActivity, 24), UiKit.dp(this@MainActivity, 24)).apply {
                marginEnd = UiKit.dp(this@MainActivity, 10)
            },
        )
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(
            UiKit.sectionTitle(this@MainActivity, getString(R.string.star_luna_title)).apply {
                textSize = 15.5f
                setPadding(0, 0, 0, 0)
            },
        )
        texts.addView(
            UiKit.caption(this@MainActivity, getString(R.string.star_luna_sub)).apply {
                textSize = 12f
                setPadding(0, UiKit.dp(this@MainActivity, 2), 0, 0)
            },
        )
        header.addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        card.addView(header, MATCH_PARENT, WRAP_CONTENT)

        val stars = TextView(this).apply {
            text = "★ ★ ★ ★ ★"
            setTextColor(UiKit.ACCENT)
            textSize = 20f
            letterSpacing = 0.08f
            includeFontPadding = false
            setPadding(0, UiKit.dp(this@MainActivity, 10), 0, UiKit.dp(this@MainActivity, 8))
        }
        card.addView(stars, MATCH_PARENT, WRAP_CONTENT)

        val button = UiKit.pillButton(this, getString(R.string.star_luna_button), primary = true).apply {
            textSize = 14f
            minHeight = UiKit.dp(this@MainActivity, 46)
            setOnClickListener { openLunaOnGitHub() }
        }
        card.addView(button, MATCH_PARENT, WRAP_CONTENT)
        return card
    }

    private fun openLunaOnGitHub() {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(LUNA_GITHUB_URL)))
        }.onFailure {
            Toast.makeText(this, LUNA_GITHUB_URL, Toast.LENGTH_LONG).show()
        }
    }

    // ─────────────────── Live status helpers ───────────────────

    private fun currentVoiceState(): VoiceState {
        if (AgentForegroundService.active == null) return VoiceState.IDLE
        if (speakingNow) return VoiceState.SPEAKING
        val s = liveStatus
        return when {
            s == getString(R.string.listening) -> VoiceState.LISTENING
            s == getString(R.string.connecting) || s.startsWith("Connecting") -> VoiceState.CONNECTING
            else -> VoiceState.THINKING
        }
    }

    private fun updateLiveUi() {
        val state = currentVoiceState()
        val running = AgentForegroundService.active != null
        styleStateChip(homeListenChip, state == VoiceState.LISTENING)
        styleStateChip(homeThinkChip, state == VoiceState.THINKING || state == VoiceState.CONNECTING)
        styleStateChip(homeSpeakChip, state == VoiceState.SPEAKING)

        asstVisualizer?.setMode(
            when (state) {
                VoiceState.IDLE -> LunaVisualizerView.Mode.IDLE
                VoiceState.LISTENING -> LunaVisualizerView.Mode.LISTENING
                VoiceState.SPEAKING -> LunaVisualizerView.Mode.SPEAKING
                VoiceState.THINKING, VoiceState.CONNECTING -> LunaVisualizerView.Mode.THINKING
            },
        )
        asstStateChip?.text = when (state) {
            VoiceState.LISTENING -> "Listening…"
            VoiceState.THINKING -> "Thinking…"
            VoiceState.SPEAKING -> "Speaking…"
            VoiceState.CONNECTING -> "Connecting…"
            VoiceState.IDLE -> "LUNA · Ready"
        }
        asstVoiceState?.text = when (state) {
            VoiceState.LISTENING -> "Listening…"
            VoiceState.THINKING -> "Thinking…"
            VoiceState.SPEAKING -> "Speaking…"
            VoiceState.CONNECTING -> "Connecting…"
            VoiceState.IDLE -> "Tap the mic to start"
        }
        asstVoiceState?.setTextColor(if (running) UiKit.ACCENT else UiKit.MUTED)
        val cfg = store.load()
        asstProviderLine?.text = if (running) liveStatus else "Gemini Live · ${cfg.geminiLiveModel}"

        if (running && asstVoiceLayer != null && !assistantLayerVoice) {
            assistantLayerVoice = true
            applyAssistantLayer()
        }
        homeVoiceBtn?.text = if (running) "Stop session" else "Let's Talk"
        renderTimeline()
    }

    private fun renderTimeline() {
        // Home: recent activities
        homeRecentBox?.let { box ->
            box.removeAllViews()
            if (timelineItems.isEmpty()) {
                box.addView(
                    UiKit.caption(this, "No recent activity yet. Tap Let's Talk or ask anything.").apply {
                        textSize = 13f
                        setPadding(0, UiKit.dp(this@MainActivity, 4), 0, UiKit.dp(this@MainActivity, 4))
                    },
                )
            } else {
                timelineItems.takeLast(5).reversed().forEach { line ->
                    box.addView(
                        timelineRow(line),
                        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                            topMargin = UiKit.dp(this@MainActivity, 3)
                            bottomMargin = UiKit.dp(this@MainActivity, 3)
                        },
                    )
                }
            }
        }
        // Voice screen: live transcript
        asstLiveTranscript?.let { tv ->
            val latest = timelineItems.lastOrNull().orEmpty()
            val running = AgentForegroundService.active != null
            tv.text = when {
                latest.isNotEmpty() -> latest.removePrefix("LUNA · ").ifBlank { latest }
                running -> "Listening… speak now."
                else -> "Tap the mic and talk to LUNA."
            }
            tv.setTextColor(if (latest.isNotEmpty() || running) UiKit.TEXT else UiKit.MUTED)
        }
    }

    private fun timelineRow(line: String): LinearLayout {
        val isYou = line.startsWith("You ·")
        val isSys = line.startsWith("Session ended") || line.startsWith("Session")
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }
        val dot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (isYou) UiKit.MUTED else if (isSys) UiKit.AMBER else UiKit.ACCENT)
            }
        }
        row.addView(
            dot,
            LinearLayout.LayoutParams(UiKit.dp(this, 6), UiKit.dp(this, 6)).apply {
                topMargin = UiKit.dp(this@MainActivity, 6)
                marginEnd = UiKit.dp(this@MainActivity, 8)
            },
        )
        row.addView(
            UiKit.caption(this, line).apply {
                setTextColor(if (isSys) UiKit.MUTED else UiKit.TEXT)
                textSize = 13f
                maxLines = 3
                ellipsize = android.text.TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
        )
        return row
    }

    // ─────────────────── Original AirPilot logic (unchanged) ───────────────────

    private fun currentAccessibilityState(): AccessibilityState {
        val elapsed = (SystemClock.elapsedRealtime() - axCheckStartedAtMs).coerceAtLeast(0L)
        return AccessibilityHealth.currentState(this, elapsed)
    }

    private fun scheduleReconnectRecheckIfNeeded(state: AccessibilityState) {
        mainHandler.removeCallbacks(reconnectRecheckRunnable)
        if (state == AccessibilityState.RECONNECTING) {
            val elapsed = (SystemClock.elapsedRealtime() - axCheckStartedAtMs).coerceAtLeast(0L)
            val remaining = (AccessibilityHealth.RECONNECT_GRACE_MS - elapsed).coerceAtLeast(100L)
            mainHandler.postDelayed(reconnectRecheckRunnable, remaining)
        }
    }

    private fun refreshHome() {
        val cfg = store.load()
        val running = AgentForegroundService.active != null
        val axState = currentAccessibilityState()
        if (!running && axState == AccessibilityState.KILLED_BY_SYSTEM && canAutoSelfHeal(cfg)) {
            attemptAutoSelfHeal(startAfter = false)
        }
        scheduleReconnectRecheckIfNeeded(axState)
        val hasLiveKey = cfg.effectiveGeminiLiveKey().isNotBlank()
        val connected = store.connectedProviders()

        homeOrb?.setLive(running)

        homeStatus?.text = when {
            running -> AgentForegroundService.status.value
            selfHealingInFlight -> getString(R.string.home_auto_healing)
            axState == AccessibilityState.RECONNECTING -> getString(R.string.home_reconnecting_accessibility)
            axState == AccessibilityState.KILLED_BY_SYSTEM -> getString(R.string.home_accessibility_killed)
            axState == AccessibilityState.DISABLED -> getString(R.string.home_enable_accessibility)
            !hasLiveKey -> getString(R.string.home_connect_gemini_key)
            else -> "Gemini Live · ${cfg.geminiLiveModel}"
        }
        homeStatus?.setTextColor(
            when {
                running || selfHealingInFlight || axState == AccessibilityState.RECONNECTING -> UiKit.ACCENT
                axState != AccessibilityState.CONNECTED || !hasLiveKey -> UiKit.AMBER
                else -> UiKit.MUTED
            },
        )

        if (!running && connected.size > 1) {
            val activeShort = shortProviderName(cfg.providerType)
            homeProviderText?.text = "$activeShort · ${connected.size} keys"
            (homeProviderDot?.background as? GradientDrawable)?.setColor(providerColor(cfg.providerType))
            homeProviderPill?.visibility = View.VISIBLE
        } else {
            homeProviderPill?.visibility = View.GONE
        }

        homeZeroKeyRow?.visibility = if (!running && !hasLiveKey && connected.isEmpty()) View.VISIBLE else View.GONE
        homeWidgetOffer?.visibility = if (!running && AirPilotWidget.shouldOfferWidget(this)) View.VISIBLE else View.GONE
        updateLiveUi()
    }

    private fun showConnectedProvidersSheet() {
        val connected = store.connectedProviders()
        val active = store.load().providerType
        val options = connected.map { type ->
            val masked = store.maskedKeyFor(type)
            val model = store.loadModelFor(type)
            val role = if (type == ProviderType.GEMINI) "Live Voice" else "Saved key"
            val sub = buildString {
                if (masked.isNotEmpty()) append(masked) else append("Local endpoint")
                if (model.isNotBlank()) append(" · $model")
            }
            DarkSheets.SheetOption(
                id = type.id,
                title = type.displayName.substringBefore(" ("),
                subtitle = sub,
                badge = role,
                badgeColor = if (type == ProviderType.GEMINI) UiKit.CYAN else UiKit.GREEN,
                badgeBg = if (type == ProviderType.GEMINI) 0x26b6ff9e else 0x2639ff14,
            )
        } + DarkSheets.SheetOption(
            id = "__manage__",
            title = "Manage providers & keys",
            subtitle = "Connect, replace, or remove API keys",
        )
        DarkSheets.showPickerSheet(
            context = this,
            title = "Connected providers",
            subtitle = "Gemini Live uses your Google AI Studio key by default.",
            options = options,
            selectedId = active.id,
            searchable = false,
        ) { chosen ->
            if (chosen.id == "__manage__") {
                openProviderSettings()
            } else {
                store.setActiveProvider(ProviderType.fromId(chosen.id))
                refreshHome()
                Toast.makeText(this, "Active provider: ${chosen.title}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun handleOrbTap() {
        val running = AgentForegroundService.active
        if (running != null) {
            running.stopSession("Stopped by user")
            refreshHome()
            return
        }
        beginLiveSession()
    }

    private fun openCopilot() {
        CopilotContextHolder.captureBeforeLaunch(this, ControlAccessibilityService.instance)
        startActivity(Intent(this, SpotlightCopilotActivity::class.java))
    }

    private fun openNotificationSettings() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
            )
        }.onFailure { openAppInfo() }
    }

    private fun showAboutSheet() {
        DarkSheets.showConfirmSheet(
            context = this,
            title = "About LUNA",
            message = "LUNA is an independent fork of AirPilot (Apache License 2.0) by Peter Adel, " +
                "redesigned with a new LUNA interface, branding and navigation.\n\n" +
                "LUNA on GitHub: github.com/crazycapturec-a11y/own-AI-\n" +
                "Original project: github.com/0PeterAdel/airpilot\n" +
                "License: Apache 2.0 — see the NOTICE file for attribution.\n\n" +
                "All original AI, voice, vision, automation, memory, wake-word and accessibility " +
                "features are preserved.",
            confirmLabel = "Open LUNA on GitHub",
            cancelLabel = "Close",
            onConfirm = { openLunaOnGitHub() },
        )
    }

    private fun showOverflowMenu() {
        val currentVer = AppUpdateManager.installedVersionName(this)
        val hero = DarkSheets.GridOption(
            id = "providers",
            iconRes = R.drawable.ic_key,
            title = getString(R.string.menu_providers),
            subtitle = "Keys, OAuth & models",
            accentColor = UiKit.CYAN,
        )
        val secondaryHero = DarkSheets.GridOption(
            id = "wake",
            iconRes = R.drawable.ic_mic,
            title = getString(R.string.menu_wake_word),
            subtitle = "Offline custom phrase & Voice Match",
            accentColor = UiKit.ACCENT,
        )
        val gridItems = listOf(
            DarkSheets.GridOption("copilot", R.drawable.ic_spark, getString(R.string.menu_copilot), "Silent bar", UiKit.ACCENT),
            DarkSheets.GridOption("routines", R.drawable.ic_menu_routines, getString(R.string.menu_routines), "AI & Record", UiKit.GREEN),
            DarkSheets.GridOption("tasks", R.drawable.ic_menu_schedule, getString(R.string.menu_scheduled_tasks), "Auto schedule", UiKit.AMBER),
            DarkSheets.GridOption("memory", R.drawable.ic_menu_memory, getString(R.string.menu_memory), "Playbooks", 0xffb6ff9e.toInt()),
            DarkSheets.GridOption("keep_alive", R.drawable.ic_menu_shield, getString(R.string.menu_keep_alive), "Stay active", UiKit.GREEN),
            DarkSheets.GridOption("mcp", R.drawable.ic_menu_mcp, getString(R.string.menu_mcp), "SOON", 0xff858585.toInt()),
            DarkSheets.GridOption("widget", R.drawable.ic_menu_widget, getString(R.string.menu_widget), "1×1 launcher", 0xff858585.toInt()),
            DarkSheets.GridOption("replay", R.drawable.ic_menu_replay, getString(R.string.menu_replay_setup), "Setup guide", 0xff858585.toInt()),
        )
        val footerItems = listOf(
            DarkSheets.GridOption("check_update", R.drawable.ic_menu_update, "v$currentVer"),
            DarkSheets.GridOption("github", R.drawable.ic_star, getString(R.string.menu_github)),
        )
        DarkSheets.showGridMenuSheet(
            this,
            getString(R.string.app_name),
            hero,
            gridItems,
            footerItems,
            secondaryHero = secondaryHero,
        ) { id ->
            when (id) {
                "providers" -> openProviderSettings()
                "copilot" -> openCopilot()
                "wake" -> startActivity(Intent(this, WakeWordSetupActivity::class.java))
                "tasks" -> startActivity(Intent(this, ScheduledTasksActivity::class.java))
                "routines" -> startActivity(Intent(this, RoutinesActivity::class.java))
                "memory" -> startActivity(Intent(this, MemoryActivity::class.java))
                "mcp" -> Toast.makeText(this, getString(R.string.menu_mcp_soon_toast), Toast.LENGTH_SHORT).show()
                "keep_alive" -> showKeepAliveSheet(needsReconnect = currentAccessibilityState() != AccessibilityState.CONNECTED)
                "check_update" -> {
                    Toast.makeText(this, getString(R.string.update_checking), Toast.LENGTH_SHORT).show()
                    triggerUpdateCheck(force = true, notifyUpToDate = true)
                }
                "widget" -> {
                    if (!AirPilotWidget.requestPin(this)) {
                        Toast.makeText(this, "Pin widgets from your launcher's widget drawer", Toast.LENGTH_SHORT).show()
                    }
                }
                "replay" -> {
                    triedAccessibility = false
                    showStage(Stage.WELCOME)
                }
                "github" -> openLunaOnGitHub()
            }
        }
    }

    private fun openAppInfo() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.fromParts("package", packageName, null))
        startActivity(intent)
    }

    private fun showAccessibilityRecoverySheet() {
        showKeepAliveSheet(needsReconnect = true)
    }

    private fun canAutoSelfHeal(cfg: ProviderConfig): Boolean {
        if (selfHealingInFlight) return false
        val now = SystemClock.elapsedRealtime()
        if (lastSelfHealAttemptMs != 0L && now - lastSelfHealAttemptMs < 15_000L) return false
        return SecureSettingsRebinder.hasPermission(this) ||
            (cfg.shizukuSelfHeal && ShizukuRebinder.hasPermission())
    }

    private fun attemptAutoSelfHeal(startAfter: Boolean) {
        if (selfHealingInFlight) return
        val useSecureSettings = SecureSettingsRebinder.hasPermission(this)
        val useShizuku = store.load().shizukuSelfHeal && ShizukuRebinder.hasPermission()
        if (!useSecureSettings && !useShizuku) {
            if (startAfter) showAccessibilityRecoverySheet()
            return
        }
        lastSelfHealAttemptMs = SystemClock.elapsedRealtime()
        selfHealingInFlight = true
        if (startAfter) pendingStartAfterReconnect = true
        homeStatus?.text = getString(if (useSecureSettings) R.string.home_auto_healing else R.string.home_shizuku_healing)
        homeStatus?.setTextColor(UiKit.ACCENT)
        updateScope.launch {
            val ok = when {
                useSecureSettings -> runCatching { SecureSettingsRebinder.rebindControls(this@MainActivity) }.getOrDefault(false)
                else -> runCatching { ShizukuRebinder.rebindControls(this@MainActivity) }.getOrDefault(false)
            }
            selfHealingInFlight = false
            if (isFinishing || isDestroyed) return@launch
            if (ok) {
                axCheckStartedAtMs = SystemClock.elapsedRealtime()
                scheduleReconnectRecheckIfNeeded(AccessibilityState.RECONNECTING)
                if (currentStage == Stage.HOME) refreshHome()
            } else {
                val shouldShowSheet = pendingStartAfterReconnect
                pendingStartAfterReconnect = false
                if (currentStage == Stage.HOME) refreshHome()
                if (shouldShowSheet) showAccessibilityRecoverySheet()
            }
        }
    }

    private fun showKeepAliveSheet(needsReconnect: Boolean) {
        val cfg = store.load()
        val standbyOn = cfg.alwaysReadyKeepAlive
        val standbyActive = standbyOn && KeepAliveService.isRunning
        val secureHealGranted = SecureSettingsRebinder.hasPermission(this)
        val unusedOff = AccessibilityHealth.isUnusedAppRestrictionsDisabled(this)
        val shizukuRunning = ShizukuRebinder.isShizukuRunning()
        val shizukuReady = ShizukuRebinder.hasPermission()
        val batteryOk = AccessibilityHealth.isIgnoringBatteryOptimizations(this)
        val autostartIntent = AccessibilityHealth.buildXiaomiAutostartIntent(this)
        val isXiaomi = AccessibilityHealth.isXiaomiFamily() || autostartIntent != null
        val controlsName = getString(R.string.controls_name)

        val options = buildList {
            if (needsReconnect || currentAccessibilityState() != AccessibilityState.CONNECTED) {
                add(
                    DarkSheets.SheetOption(
                        id = "reconnect",
                        title = getString(R.string.keep_alive_reconnect_title),
                        subtitle = getString(R.string.keep_alive_reconnect_sub, controlsName),
                        badge = getString(R.string.badge_fix_now),
                        badgeColor = UiKit.AMBER,
                        badgeBg = 0x26d9a11a,
                    ),
                )
            }
            add(
                DarkSheets.SheetOption(
                    id = "standby",
                    title = getString(R.string.keep_alive_standby_title),
                    subtitle = getString(R.string.keep_alive_standby_sub),
                    badge = getString(
                        when {
                            standbyActive -> R.string.badge_active
                            standbyOn -> R.string.badge_enabled
                            else -> R.string.badge_recommended
                        },
                    ),
                    badgeColor = if (standbyOn) UiKit.GREEN else UiKit.CYAN,
                    badgeBg = if (standbyOn) 0x2639ff14 else 0x26b6ff9e,
                ),
            )
            add(
                DarkSheets.SheetOption(
                    id = "secure_heal",
                    title = getString(R.string.keep_alive_secure_heal_title),
                    subtitle = getString(
                        if (secureHealGranted) R.string.keep_alive_secure_heal_active_sub else R.string.keep_alive_secure_heal_sub,
                    ),
                    badge = getString(if (secureHealGranted) R.string.badge_active else R.string.badge_optional_adb),
                    badgeColor = if (secureHealGranted) UiKit.GREEN else UiKit.CYAN,
                    badgeBg = if (secureHealGranted) 0x2639ff14 else 0x26b6ff9e,
                ),
            )
            if (shizukuRunning || cfg.shizukuSelfHeal) {
                add(
                    DarkSheets.SheetOption(
                        id = "shizuku",
                        title = getString(R.string.keep_alive_shizuku_title),
                        subtitle = getString(R.string.keep_alive_shizuku_sub),
                        badge = getString(if (shizukuReady && cfg.shizukuSelfHeal) R.string.badge_active else R.string.badge_fix_now),
                        badgeColor = if (shizukuReady && cfg.shizukuSelfHeal) UiKit.GREEN else UiKit.CYAN,
                        badgeBg = if (shizukuReady && cfg.shizukuSelfHeal) 0x2639ff14 else 0x26b6ff9e,
                    ),
                )
            }
            add(
                DarkSheets.SheetOption(
                    id = "battery",
                    title = getString(R.string.keep_alive_battery_title),
                    subtitle = getString(R.string.keep_alive_battery_sub),
                    badge = getString(if (batteryOk) R.string.badge_enabled else R.string.badge_fix_now),
                    badgeColor = if (batteryOk) UiKit.GREEN else UiKit.AMBER,
                    badgeBg = if (batteryOk) 0x2639ff14 else 0x26d9a11a,
                ),
            )
            add(
                DarkSheets.SheetOption(
                    id = "app_info",
                    title = getString(R.string.keep_alive_unused_title),
                    subtitle = getString(if (unusedOff) R.string.keep_alive_unused_ok_sub else R.string.keep_alive_unused_sub),
                    badge = getString(if (unusedOff) R.string.badge_enabled else R.string.badge_fix_now),
                    badgeColor = if (unusedOff) UiKit.GREEN else UiKit.AMBER,
                    badgeBg = if (unusedOff) 0x2639ff14 else 0x26d9a11a,
                ),
            )
            if (isXiaomi) {
                add(
                    DarkSheets.SheetOption(
                        id = "autostart",
                        title = getString(R.string.keep_alive_autostart_title),
                        subtitle = getString(R.string.keep_alive_autostart_sub),
                        badge = "HyperOS",
                        badgeColor = UiKit.CYAN,
                        badgeBg = 0x26b6ff9e,
                    ),
                )
                add(
                    DarkSheets.SheetOption(
                        id = "recents_lock",
                        title = getString(R.string.keep_alive_lock_title),
                        subtitle = getString(R.string.keep_alive_lock_sub),
                        badge = getString(R.string.badge_tip),
                        badgeColor = UiKit.CYAN,
                        badgeBg = 0x26b6ff9e,
                    ),
                )
            }
        }

        val subtitle = getString(if (needsReconnect) R.string.keep_alive_killed_subtitle else R.string.keep_alive_subtitle)
        DarkSheets.showPickerSheet(
            context = this,
            title = getString(R.string.keep_alive_title),
            subtitle = subtitle,
            options = options,
            selectedId = null,
            searchable = false,
        ) { chosen ->
            when (chosen.id) {
                "reconnect" -> runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                "standby" -> {
                    val next = !store.load().alwaysReadyKeepAlive
                    store.setAlwaysReadyKeepAlive(next)
                    KeepAliveService.sync(this)
                    syncRecentsShield()
                    Toast.makeText(
                        this,
                        if (next) "Always-Ready Standby enabled" else "Always-Ready Standby paused",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                "secure_heal" -> {
                    if (SecureSettingsRebinder.hasPermission(this)) {
                        if (needsReconnect) {
                            attemptAutoSelfHeal(startAfter = false)
                        } else {
                            Toast.makeText(this, "Instant Auto-Heal is already active", Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        val cmd = SecureSettingsRebinder.adbGrantCommand(packageName)
                        val cm = getSystemService(ClipboardManager::class.java)
                        cm?.setPrimaryClip(ClipData.newPlainText("LUNA ADB grant", cmd))
                        Toast.makeText(this, "Copied ADB command to clipboard", Toast.LENGTH_LONG).show()
                    }
                }
                "shizuku" -> {
                    if (!ShizukuRebinder.isShizukuRunning()) {
                        Toast.makeText(this, "Start Shizuku first to enable auto-reconnect", Toast.LENGTH_SHORT).show()
                    } else if (!ShizukuRebinder.hasPermission()) {
                        ShizukuRebinder.requestPermission()
                    } else {
                        val enable = !cfg.shizukuSelfHeal || needsReconnect
                        store.setShizukuSelfHeal(enable)
                        if (needsReconnect && enable) {
                            attemptAutoSelfHeal(startAfter = false)
                        } else {
                            Toast.makeText(
                                this,
                                if (enable) "Shizuku auto-reconnect enabled" else "Shizuku auto-reconnect disabled",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    }
                }
                "battery" -> runCatching { startActivity(AccessibilityHealth.buildBatteryUnrestrictedIntent(this)) }
                    .onFailure { openAppInfo() }
                "autostart" -> runCatching {
                    startActivity(autostartIntent ?: AccessibilityHealth.buildKeepAliveIntent(this))
                }.onFailure { openAppInfo() }
                "recents_lock", "app_info" -> openAppInfo()
            }
        }
    }

    private fun requestDefaultAssistantRole() {
        val roleManager = getSystemService(RoleManager::class.java)
        if (roleManager != null && roleManager.isRoleAvailable(RoleManager.ROLE_ASSISTANT)) {
            if (roleManager.isRoleHeld(RoleManager.ROLE_ASSISTANT)) {
                Toast.makeText(this, "LUNA is already your default assistant", Toast.LENGTH_SHORT).show()
                return
            }
            runCatching {
                assistantRoleLauncher.launch(roleManager.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT))
            }.onFailure { openAssistantSettingsFallback() }
        } else {
            openAssistantSettingsFallback()
        }
    }

    private fun openAssistantSettingsFallback() {
        val opened = runCatching { startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }.isSuccess ||
            runCatching { startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) }.isSuccess
        if (opened) {
            Toast.makeText(this, "Choose LUNA in Digital assistant app", Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(this, "Open Settings → Default apps → Digital assistant app", Toast.LENGTH_LONG).show()
        }
    }

    private fun beginLiveSession() {
        val pendingUpdate = updateManager.loadPendingUpdate(AppUpdateManager.installedVersionName(this))
        if (pendingUpdate != null && AppUpdateManager.FORK_UPDATES_ENABLED) {
            showMandatoryUpdate(pendingUpdate)
            return
        }
        when (val axState = currentAccessibilityState()) {
            AccessibilityState.CONNECTED -> Unit
            AccessibilityState.RECONNECTING -> {
                pendingStartAfterReconnect = true
                scheduleReconnectRecheckIfNeeded(axState)
                Toast.makeText(this, getString(R.string.home_reconnecting_accessibility), Toast.LENGTH_SHORT).show()
                return
            }
            AccessibilityState.KILLED_BY_SYSTEM -> {
                if (canAutoSelfHeal(store.load())) {
                    attemptAutoSelfHeal(startAfter = true)
                    return
                }
                showAccessibilityRecoverySheet()
                return
            }
            AccessibilityState.DISABLED -> {
                DarkSheets.showConfirmSheet(
                    context = this,
                    title = getString(R.string.setup_access_title),
                    message = getString(R.string.setup_access_body),
                    confirmLabel = getString(R.string.open_accessibility),
                ) {
                    triedAccessibility = true
                    showStage(Stage.ACCESS)
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
                return
            }
        }
        val cfg: ProviderConfig = store.load()
        val error = cfg.validateForMode(SessionMode.GEMINI_LIVE)
        if (error != null) {
            Toast.makeText(this, error, Toast.LENGTH_LONG).show()
            openProviderSettings()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        startCaptureOrLaunch()
    }

    private fun requestScreenCapture() {
        val mgr = getSystemService(MediaProjectionManager::class.java)
        screenCaptureLauncher.launch(mgr.createScreenCaptureIntent())
    }

    private fun shortProviderName(type: ProviderType): String = when (type) {
        ProviderType.GEMINI -> "Gemini"
        ProviderType.OPENROUTER -> "OpenRouter"
        ProviderType.GROQ -> "Groq"
        ProviderType.OLLAMA -> "Ollama"
        ProviderType.OPENAI_COMPATIBLE -> "Custom"
    }

    private fun providerColor(type: ProviderType): Int = when (type) {
        ProviderType.GEMINI -> UiKit.ACCENT
        ProviderType.OPENROUTER -> UiKit.CYAN
        ProviderType.GROQ -> UiKit.AMBER
        ProviderType.OLLAMA -> UiKit.GREEN
        ProviderType.OPENAI_COMPATIBLE -> UiKit.ACCENT
    }
}
