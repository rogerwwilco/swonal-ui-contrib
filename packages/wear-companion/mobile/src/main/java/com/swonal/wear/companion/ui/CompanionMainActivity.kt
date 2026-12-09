package com.swonal.wear.companion.ui

import android.os.Bundle
import android.view.HapticFeedbackConstants
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.health.connect.client.PermissionController
import com.swonal.wear.companion.health.HealthConnectManager
import com.swonal.wear.companion.net.MobileCompanionClient
import com.swonal.wear.companion.net.MobileNsdDiscovery
import com.swonal.wear.companion.sync.MobileSecureStore
import com.swonal.wear.companion.sync.PhoneConfigSync
import com.swonal.wear.companion.sync.SyncedWorkoutLogEntry
import com.swonal.wear.companion.update.MobileAppUpdateManager
import com.swonal.wear.companion.update.MobileUpdateCheckResult
import com.swonal.wear.companion.update.MobileUpdateInfo
import com.swonal.wear.companion.update.MobileUpdateInstallResult
import com.swonal.wear.companion.update.WearApkDownloadResult
import com.swonal.wear.shared.DEFAULT_MAX_HR_BPM
import com.swonal.wear.shared.SwonalPersonalRecord
import com.swonal.wear.shared.SwonalWorkoutSession
import com.swonal.wear.shared.WearConnectionConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

private enum class NativeCompanionTab(val label: String) {
    LIFT("Lift"),
    WORKOUTS("Workouts"),
    HISTORY("History"),
    WATCH("Watch")
}

class CompanionMainActivity : ComponentActivity() {

    private lateinit var healthConnect: HealthConnectManager
    private lateinit var store: MobileSecureStore
    private lateinit var configSync: PhoneConfigSync
    private lateinit var nsdDiscovery: MobileNsdDiscovery
    private val companionClient = MobileCompanionClient()

    private var hcGrantedState = mutableStateOf(false)

    private val requestHealthPermissions = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) { granted ->
        hcGrantedState.value = granted.containsAll(HealthConnectManager.REQUIRED_PERMISSIONS)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        healthConnect = HealthConnectManager(this)
        store = MobileSecureStore(this)
        configSync = PhoneConfigSync(this)
        nsdDiscovery = MobileNsdDiscovery(this)

        setContent {
            MaterialTheme(colorScheme = SwonalMobileDarkScheme) {
                NativeCompanionRoot()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        nsdDiscovery.startDiscovery()
        companionClient.ensureConnected()
    }

    override fun onStop() {
        nsdDiscovery.stopDiscovery()
        super.onStop()
    }

    override fun onDestroy() {
        companionClient.close()
        super.onDestroy()
    }

    @Composable
    private fun NativeCompanionRoot() {
        val scope = rememberCoroutineScope()
        val view = LocalView.current
        val liveState by companionClient.liveState.collectAsState()
        val discoveredKiosks by nsdDiscovery.kiosks.collectAsState()

        var activeTab by remember { mutableStateOf(NativeCompanionTab.LIFT) }
        var baseUrl by remember { mutableStateOf("") }
        var apiToken by remember { mutableStateOf("") }
        var maxHrText by remember { mutableStateOf(DEFAULT_MAX_HR_BPM.toString()) }
        var autoStart by remember { mutableStateOf(true) }
        var statusMessage by remember { mutableStateOf<String?>(null) }
        var statusIsError by remember { mutableStateOf(false) }
        var liftFeedback by remember { mutableStateOf<String?>(null) }
        var weightOffError by remember { mutableStateOf<String?>(null) }
        var syncHistory by remember { mutableStateOf<List<SyncedWorkoutLogEntry>>(emptyList()) }
        var sessions by remember { mutableStateOf<List<SwonalWorkoutSession>>(emptyList()) }
        var prs by remember { mutableStateOf<List<SwonalPersonalRecord>>(emptyList()) }
        var historyLoading by remember { mutableStateOf(false) }

        // Mobile app auto-update state (delta diffs + full fallback)
        var availableUpdate by remember { mutableStateOf<MobileUpdateInfo?>(null) }
        var showUpdateDialog by remember { mutableStateOf(false) }
        var isCheckingUpdate by remember { mutableStateOf(false) }
        var isInstallingUpdate by remember { mutableStateOf(false) }
        var updateProgressPct by remember { mutableIntStateOf(0) }
        var updateStatusMessage by remember { mutableStateOf<String?>(null) }
        var updateStatusIsError by remember { mutableStateOf(false) }

        // Matching-version Wear OS APK download & watch push state
        var isDownloadingWearApk by remember { mutableStateOf(false) }
        var isPushingWearApk by remember { mutableStateOf(false) }
        var wearProgressPct by remember { mutableIntStateOf(0) }
        var downloadedWearApk by remember { mutableStateOf<File?>(null) }
        var downloadedWearVersion by remember { mutableStateOf<String?>(null) }
        var wearStatusMessage by remember { mutableStateOf<String?>(null) }
        var wearStatusIsError by remember { mutableStateOf(false) }

        val hcAvailability = remember { healthConnect.availability() }
        val hcGranted by hcGrantedState

        fun currentConfig(): WearConnectionConfig = WearConnectionConfig(
            baseUrl = baseUrl,
            apiToken = apiToken,
            maxHrBpm = (maxHrText.toIntOrNull() ?: DEFAULT_MAX_HR_BPM).coerceIn(110, 230),
            autoStartWithKiosk = autoStart
        )

        fun refreshHistory() {
            val cfg = currentConfig()
            if (!cfg.isConfigured()) return
            val uid = liveState.activeUserId.ifBlank { liveState.users.firstOrNull()?.id.orEmpty() }
            scope.launch {
                historyLoading = true
                companionClient.fetchSessions(cfg.baseUrl, cfg.apiToken, uid.takeIf { it.isNotBlank() })
                    .onSuccess { sessions = it }
                if (uid.isNotBlank()) {
                    companionClient.fetchPrs(cfg.baseUrl, cfg.apiToken, uid)
                        .onSuccess { prs = it }
                }
                historyLoading = false
            }
        }

        // Load saved config & connect WebSocket on startup
        LaunchedEffect(Unit) {
            val (loadedConfig, loadedHistory) = withContext(Dispatchers.IO) {
                store.loadConfig() to store.loadSyncHistory()
            }
            baseUrl = loadedConfig.baseUrl
            apiToken = loadedConfig.apiToken
            maxHrText = loadedConfig.maxHrBpm.toString()
            autoStart = loadedConfig.autoStartWithKiosk
            syncHistory = loadedHistory
            hcGrantedState.value = healthConnect.hasAllPermissions()
            if (loadedConfig.isConfigured()) {
                companionClient.connect(loadedConfig)
            } else {
                activeTab = NativeCompanionTab.WATCH
            }

            // Silently check GitHub Releases for a newer mobile companion APK (just like Kiosk).
            when (val check = MobileAppUpdateManager.checkForUpdate()) {
                is MobileUpdateCheckResult.UpdateAvailable -> {
                    availableUpdate = check.info
                    if (!liveState.weightEnabled) {
                        showUpdateDialog = true
                    }
                }
                is MobileUpdateCheckResult.UpToDate -> Unit
                is MobileUpdateCheckResult.Error -> Unit
            }
        }

        // Hardware Safety Invariant: never let update modal obstruct emergency WEIGHT OFF
        LaunchedEffect(liveState.weightEnabled) {
            if (liveState.weightEnabled) {
                showUpdateDialog = false
            } else {
                weightOffError = null
            }
        }

        val startMobileUpdateInstall: (MobileUpdateInfo) -> Unit = { info ->
            if (!isInstallingUpdate) {
                scope.launch {
                    isInstallingUpdate = true
                    updateStatusIsError = false
                    updateProgressPct = 0
                    updateStatusMessage = "Preparing update…"
                    val res = MobileAppUpdateManager.downloadAndInstallMobileUpdate(
                        context = this@CompanionMainActivity,
                        update = info
                    ) { pct, msg ->
                        updateProgressPct = pct
                        updateStatusMessage = msg
                    }
                    isInstallingUpdate = false
                    when (res) {
                        is MobileUpdateInstallResult.InstallerLaunched -> {
                            updateStatusIsError = false
                            updateStatusMessage = if (res.usedDelta) {
                                "Delta patch applied — confirm install in Android prompt."
                            } else {
                                "APK downloaded — confirm install in Android prompt."
                            }
                            showUpdateDialog = false
                        }
                        is MobileUpdateInstallResult.PermissionRequired -> {
                            updateStatusIsError = true
                            updateStatusMessage = res.message
                        }
                        is MobileUpdateInstallResult.Failed -> {
                            updateStatusIsError = true
                            updateStatusMessage = res.message
                        }
                    }
                }
            }
        }

        if (showUpdateDialog && !liveState.weightEnabled && availableUpdate != null) {
            val info = availableUpdate!!
            MobileUpdateDialog(
                info = info,
                isInstalling = isInstallingUpdate,
                progressPct = updateProgressPct,
                statusMessage = updateStatusMessage,
                statusIsError = updateStatusIsError,
                onInstall = { startMobileUpdateInstall(info) },
                onDismiss = {
                    if (!isInstallingUpdate) showUpdateDialog = false
                }
            )
        }

        // Refresh history when opening the History tab or switching profiles
        LaunchedEffect(activeTab, liveState.activeUserId) {
            if (activeTab == NativeCompanionTab.HISTORY) {
                refreshHistory()
            }
        }

        val exerciseNamesById = remember(liveState.exercises) {
            liveState.exercises.associate { it.id to it.name }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(SwonalMobileColors.Canvas)
        ) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when (activeTab) {
                    NativeCompanionTab.LIFT -> LiftScreen(
                        liveState = liveState,
                        isConfigured = currentConfig().isConfigured(),
                        actionFeedback = liftFeedback,
                        onOpenSetup = { activeTab = NativeCompanionTab.WATCH },
                        onReconnect = {
                            val cfg = currentConfig()
                            if (cfg.isConfigured()) companionClient.connect(cfg)
                        },
                        onSwitchUser = { uid ->
                            companionClient.switchUser(uid)
                        },
                        onAdjustWeight = { target ->
                            companionClient.setWeight(target, liveState.profileMode, liveState.modifierPct)
                        },
                        onSelectMode = { mode ->
                            val mod = if (mode == "standard") 0 else liveState.modifierPct.coerceAtLeast(15)
                            companionClient.setWeight(liveState.targetWeightLb.coerceAtLeast(5.0), mode, mod)
                        },
                        onAdjustModifier = { mod ->
                            companionClient.setWeight(liveState.targetWeightLb.coerceAtLeast(5.0), liveState.profileMode, mod)
                        },
                        onSelectAccessory = { acc ->
                            companionClient.setAccessory(acc)
                        },
                        onLogSet = {
                            val cfg = currentConfig()
                            val uid = liveState.activeUserId.ifBlank { liveState.users.firstOrNull()?.id.orEmpty() }
                            val exId = liveState.activeExerciseId
                                ?: liveState.exercises.firstOrNull()?.id.orEmpty()
                            if (uid.isBlank() || exId.isBlank()) {
                                liftFeedback = "Select a profile and exercise on Kiosk first"
                            } else {
                                scope.launch {
                                    companionClient.logSet(
                                        baseUrl = cfg.baseUrl,
                                        apiToken = cfg.apiToken,
                                        sessionId = liveState.activeSessionId,
                                        userId = uid,
                                        exerciseId = exId,
                                        mode = liveState.profileMode,
                                        modifierPct = liveState.modifierPct,
                                        weightLb = liveState.targetWeightLb.coerceAtLeast(5.0),
                                        repsCompleted = liveState.repCount.coerceAtLeast(1)
                                    ).onSuccess {
                                        liftFeedback = "Set logged (${liveState.targetWeightLb.toInt()} lb × ${liveState.repCount.coerceAtLeast(1)})"
                                    }.onFailure { err ->
                                        liftFeedback = "Log failed: ${err.message}"
                                    }
                                }
                            }
                        },
                        onResetReps = {
                            companionClient.resetReps()
                            liftFeedback = "Reps reset"
                        },
                        onFinishWorkout = {
                            val sid = liveState.activeSessionId ?: return@LiftScreen
                            val cfg = currentConfig()
                            scope.launch {
                                companionClient.completeSession(cfg.baseUrl, cfg.apiToken, sid)
                                    .onSuccess {
                                        liftFeedback = "Workout completed & saved"
                                        refreshHistory()
                                    }
                                    .onFailure { err ->
                                        liftFeedback = err.message ?: "Unable to finish workout"
                                    }
                            }
                        },
                        onStartRest = { secs -> companionClient.startRestTimer(secs) },
                        onSkipRest = { companionClient.skipRestTimer() }
                    )

                    NativeCompanionTab.WORKOUTS -> WorkoutsScreen(
                        liveState = liveState,
                        feedback = liftFeedback,
                        onStartRoutine = { templateId, name ->
                            val cfg = currentConfig()
                            val uid = liveState.activeUserId.ifBlank { liveState.users.firstOrNull()?.id.orEmpty() }
                            if (uid.isBlank()) {
                                liftFeedback = "Connect to Kiosk before starting a routine"
                            } else {
                                scope.launch {
                                    companionClient.startSession(cfg.baseUrl, cfg.apiToken, uid, templateId)
                                        .onSuccess {
                                            liftFeedback = "Started \"$name\" on Kiosk"
                                            activeTab = NativeCompanionTab.LIFT
                                        }
                                        .onFailure { err ->
                                            liftFeedback = err.message ?: "Unable to start routine"
                                        }
                                }
                            }
                        }
                    )

                    NativeCompanionTab.HISTORY -> HistoryScreen(
                        sessions = sessions,
                        prs = prs,
                        exerciseNamesById = exerciseNamesById,
                        isLoading = historyLoading,
                        onRefresh = { refreshHistory() }
                    )

                    NativeCompanionTab.WATCH -> WatchHealthScreen(
                        baseUrl = baseUrl,
                        onBaseUrlChange = { baseUrl = it },
                        apiToken = apiToken,
                        onApiTokenChange = { apiToken = it },
                        maxHrText = maxHrText,
                        onMaxHrChange = { maxHrText = it },
                        autoStart = autoStart,
                        onAutoStartChange = { autoStart = it },
                        discoveredKiosks = discoveredKiosks,
                        onRescanLan = { nsdDiscovery.restartDiscovery() },
                        onSelectDiscoveredKiosk = { kiosk ->
                            baseUrl = kiosk.baseUrl
                            val cfg = currentConfig().copy(baseUrl = kiosk.baseUrl)
                            scope.launch {
                                withContext(Dispatchers.IO) { store.saveConfig(cfg) }
                                statusIsError = false
                                statusMessage = "Connecting to ${kiosk.serviceName} (${kiosk.baseUrl})…"
                                companionClient.connect(cfg)
                                companionClient.checkHealth(cfg.baseUrl, cfg.apiToken)
                                    .onSuccess { h ->
                                        statusIsError = false
                                        statusMessage = "Connected to ${kiosk.serviceName} (status=${h.status}, daemon=${h.daemonConnected})"
                                    }
                                    .onFailure { err ->
                                        statusIsError = true
                                        statusMessage = "Could not reach ${kiosk.serviceName} (${kiosk.baseUrl}): ${err.message}"
                                    }
                            }
                        },
                        statusMessage = statusMessage,
                        statusIsError = statusIsError,
                        syncHistory = syncHistory,
                        hcAvailability = hcAvailability,
                        hcGranted = hcGranted,
                        onRequestHealthPermissions = {
                            requestHealthPermissions.launch(HealthConnectManager.REQUIRED_PERMISSIONS)
                        },
                        onConnectAndTest = {
                            val cfg = currentConfig()
                            scope.launch {
                                withContext(Dispatchers.IO) { store.saveConfig(cfg) }
                                statusIsError = false
                                statusMessage = "Connecting to Kiosk…"
                                companionClient.connect(cfg)
                                companionClient.checkHealth(cfg.baseUrl, cfg.apiToken)
                                    .onSuccess { h ->
                                        statusIsError = false
                                        statusMessage = "Connected (status=${h.status}, daemon=${h.daemonConnected})"
                                    }
                                    .onFailure { err ->
                                        statusIsError = true
                                        statusMessage = "Connection failed: ${err.message}"
                                    }
                            }
                        },
                        onPushToWatch = {
                            val cfg = currentConfig()
                            scope.launch {
                                withContext(Dispatchers.IO) { store.saveConfig(cfg) }
                                companionClient.connect(cfg)
                                statusIsError = false
                                statusMessage = "Pushing config to Pixel Watch…"
                                configSync.pushConfigToWatch(cfg)
                                    .onSuccess { count ->
                                        statusIsError = false
                                        statusMessage = "Synced Kiosk config to $count Pixel Watch device(s)"
                                    }
                                    .onFailure { err ->
                                        statusIsError = true
                                        statusMessage = "Watch push failed: ${err.message}"
                                    }
                            }
                        },
                        availableUpdate = availableUpdate,
                        isCheckingUpdate = isCheckingUpdate,
                        isInstallingUpdate = isInstallingUpdate,
                        updateProgressPct = updateProgressPct,
                        updateStatusMessage = updateStatusMessage,
                        updateStatusIsError = updateStatusIsError,
                        onCheckForUpdate = {
                            if (!isCheckingUpdate && !isInstallingUpdate) {
                                scope.launch {
                                    isCheckingUpdate = true
                                    updateStatusIsError = false
                                    updateStatusMessage = "Checking GitHub Releases…"
                                    when (val check = MobileAppUpdateManager.checkForUpdate()) {
                                        is MobileUpdateCheckResult.UpdateAvailable -> {
                                            availableUpdate = check.info
                                            updateStatusIsError = false
                                            updateStatusMessage = if (check.info.hasDeltaForCurrentVersion) {
                                                "v${check.info.versionName} available (delta saves ${check.info.deltaSavingsPercent}%)"
                                            } else {
                                                "v${check.info.versionName} available"
                                            }
                                            if (!liveState.weightEnabled) {
                                                showUpdateDialog = true
                                            }
                                        }
                                        is MobileUpdateCheckResult.UpToDate -> {
                                            availableUpdate = null
                                            updateStatusIsError = false
                                            updateStatusMessage = "Up to date (v${check.currentVersion})"
                                        }
                                        is MobileUpdateCheckResult.Error -> {
                                            updateStatusIsError = true
                                            updateStatusMessage = check.message
                                        }
                                    }
                                    isCheckingUpdate = false
                                }
                            }
                        },
                        onInstallUpdate = { info -> startMobileUpdateInstall(info) },
                        isDownloadingWearApk = isDownloadingWearApk,
                        isPushingWearApk = isPushingWearApk,
                        wearProgressPct = wearProgressPct,
                        downloadedWearApk = downloadedWearApk,
                        downloadedWearVersion = downloadedWearVersion,
                        wearStatusMessage = wearStatusMessage,
                        wearStatusIsError = wearStatusIsError,
                        onDownloadWearApk = {
                            if (!isDownloadingWearApk && !isPushingWearApk) {
                                scope.launch {
                                    isDownloadingWearApk = true
                                    wearStatusIsError = false
                                    wearProgressPct = 0
                                    wearStatusMessage = "Fetching matching Wear OS APK…"
                                    val res = MobileAppUpdateManager.downloadMatchingWearApk(
                                        context = this@CompanionMainActivity
                                    ) { pct, msg ->
                                        wearProgressPct = pct
                                        wearStatusMessage = msg
                                    }
                                    isDownloadingWearApk = false
                                    when (res) {
                                        is WearApkDownloadResult.Ready -> {
                                            downloadedWearApk = res.file
                                            downloadedWearVersion = res.versionName
                                            wearStatusIsError = false
                                            val matchNote = if (res.matchedExactVersion) {
                                                "Exact match v${res.versionName}"
                                            } else {
                                                "Latest release v${res.versionName}"
                                            }
                                            val dlNote = if (res.savedToDownloads) " · saved to Downloads" else ""
                                            wearStatusMessage = "$matchNote ready$dlNote"
                                        }
                                        is WearApkDownloadResult.Failed -> {
                                            wearStatusIsError = true
                                            wearStatusMessage = res.message
                                        }
                                    }
                                }
                            }
                        },
                        onPushWearApkToWatch = { file ->
                            if (!isPushingWearApk && !isDownloadingWearApk) {
                                scope.launch {
                                    isPushingWearApk = true
                                    wearStatusIsError = false
                                    wearProgressPct = 0
                                    wearStatusMessage = "Connecting to Pixel Watch…"
                                    MobileAppUpdateManager.pushWearApkToWatch(
                                        context = this@CompanionMainActivity,
                                        apkFile = file
                                    ) { pct, msg ->
                                        wearProgressPct = pct
                                        wearStatusMessage = msg
                                    }.onSuccess { count ->
                                        wearStatusIsError = false
                                        wearStatusMessage = "Sent APK to $count Pixel Watch(es) — confirm install on watch (or use Share / Sideload for first-time installs)"
                                    }.onFailure { err ->
                                        wearStatusIsError = true
                                        wearStatusMessage = "Direct push failed: ${err.message}"
                                    }
                                    isPushingWearApk = false
                                }
                            }
                        },
                        onShareWearApk = { file ->
                            runCatching {
                                startActivity(MobileAppUpdateManager.createShareWearApkIntent(this@CompanionMainActivity, file))
                            }.onFailure { err ->
                                wearStatusIsError = true
                                wearStatusMessage = "Could not open share sheet: ${err.message}"
                            }
                        }
                    )
                }
            }

            // Hardware Safety Invariant: Pinned, unobstructed emergency WEIGHT OFF across ALL 4 tabs
            if (liveState.weightEnabled || weightOffError != null) {
                MobileEmergencyWeightOffBar(
                    appliedLb = liveState.appliedResistanceLb.takeIf { it > 0.0 } ?: liveState.targetWeightLb,
                    errorMessage = weightOffError,
                    onEmergencyWeightOff = {
                        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        val sent = companionClient.sendDisableWeight()
                        weightOffError = if (sent) null else "Phone offline — tap WEIGHT OFF on Tonal Kiosk!"
                    }
                )
            }

            // 4-Tab Swonal Native Bottom Navigation Bar
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(SwonalMobileColors.NavBar)
                    .navigationBarsPadding()
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(SwonalMobileColors.Border)
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    NativeCompanionTab.entries.forEach { tab ->
                        val selected = activeTab == tab
                        val shape = RoundedCornerShape(12.dp)
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(shape)
                                .background(
                                    if (selected) SwonalMobileColors.Cyan.copy(alpha = 0.14f) else Color.Transparent
                                )
                                .border(
                                    1.dp,
                                    if (selected) SwonalMobileColors.Cyan.copy(alpha = 0.50f) else Color.Transparent,
                                    shape
                                )
                                .clickable { activeTab = tab }
                                .padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = tab.label,
                                color = if (selected) SwonalMobileColors.Cyan else SwonalMobileColors.TextMuted,
                                fontSize = 11.5.sp,
                                fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.SemiBold,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MobileUpdateDialog(
    info: MobileUpdateInfo,
    isInstalling: Boolean,
    progressPct: Int,
    statusMessage: String?,
    statusIsError: Boolean,
    onInstall: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SwonalMobileColors.CardTop,
        titleContentColor = SwonalMobileColors.TextPrimary,
        textContentColor = SwonalMobileColors.TextMuted,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "Update Available — v${info.versionName}",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = SwonalMobileColors.TextPrimary
                )
                val sizeSummary = if (info.hasDeltaForCurrentVersion) {
                    val deltaMb = info.deltaSizeBytes / (1024.0 * 1024.0)
                    val fullMb = info.apkSizeBytes / (1024.0 * 1024.0)
                    String.format(
                        Locale.US,
                        "Delta patch: %.1f MB (saves %d%% vs %.1f MB full)",
                        deltaMb,
                        info.deltaSavingsPercent,
                        fullMb
                    )
                } else if (info.apkSizeBytes > 0L) {
                    String.format(Locale.US, "Full APK: %.1f MB", info.apkSizeBytes / (1024.0 * 1024.0))
                } else {
                    "New Swonal Companion release"
                }
                Text(
                    text = sizeSummary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = SwonalMobileColors.Cyan
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                info.changelogBullets.take(5).forEach { bullet ->
                    Text(
                        text = "• $bullet",
                        fontSize = 12.5.sp,
                        color = SwonalMobileColors.TextPrimary,
                        lineHeight = 18.sp
                    )
                }
                if (isInstalling) {
                    Spacer(modifier = Modifier.height(4.dp))
                    LinearProgressIndicator(
                        progress = { (progressPct / 100f).coerceIn(0f, 1f) },
                        color = SwonalMobileColors.Cyan,
                        trackColor = SwonalMobileColors.FieldBg,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                statusMessage?.let { msg ->
                    Text(
                        text = msg,
                        fontSize = 12.sp,
                        color = if (statusIsError) SwonalMobileColors.Amber else SwonalMobileColors.Emerald
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onInstall,
                enabled = !isInstalling,
                colors = ButtonDefaults.buttonColors(
                    containerColor = SwonalMobileColors.Cyan,
                    contentColor = Color(0xFF020617)
                )
            ) {
                Text(
                    text = if (isInstalling) "Updating…" else "Update Now",
                    fontWeight = FontWeight.ExtraBold
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !isInstalling
            ) {
                Text("Later", color = SwonalMobileColors.TextMuted)
            }
        }
    )
}
