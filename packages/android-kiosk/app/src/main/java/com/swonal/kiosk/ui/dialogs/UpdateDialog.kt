package com.swonal.kiosk.ui.dialogs

import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.swonal.kiosk.BuildConfig
import com.swonal.kiosk.net.AppUpdateInfo
import com.swonal.kiosk.net.AppUpdateManager
import com.swonal.kiosk.net.UpdateInstallResult
import com.swonal.kiosk.theme.SwonalFonts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Native In-App Update Dialog:
 * - Shows current -> target version and a short, human-readable "What's New" changelog
 * - Blocks installation while weight is engaged for physical motor safety
 * - Downloads APK with live progress and performs silent root install on rooted Tonal V1
 */
class UpdateDialog : BaseSwonalDialog() {

    override val maxDialogWidthDp: Int = 520

    private var installing = false
    private var installJob: Job? = null

    private fun resolveUpdateInfo(): AppUpdateInfo? {
        val args = arguments
        val versionName = args?.getString(ARG_VERSION_NAME)
        val apkUrl = args?.getString(ARG_APK_URL)
        if (!versionName.isNullOrBlank() && !apkUrl.isNullOrBlank()) {
            return AppUpdateInfo(
                versionName = versionName,
                tagName = args.getString(ARG_TAG_NAME).orEmpty().ifBlank { "v$versionName" },
                title = args.getString(ARG_TITLE).orEmpty().ifBlank { "Swonal v$versionName" },
                changelogBullets = args.getStringArrayList(ARG_CHANGELOG)?.toList().orEmpty(),
                apkDownloadUrl = apkUrl,
                apkSizeBytes = args.getLong(ARG_APK_SIZE, 0L),
                publishedAt = args.getString(ARG_PUBLISHED_AT).orEmpty(),
                deltaDownloadUrl = args.getString(ARG_DELTA_URL),
                deltaSizeBytes = args.getLong(ARG_DELTA_SIZE, 0L),
                deltaFromVersion = args.getString(ARG_DELTA_FROM_VERSION),
                deltaAssetName = args.getString(ARG_DELTA_ASSET_NAME),
                checksumManifestUrl = args.getString(ARG_CHECKSUM_URL),
                daemonDownloadUrl = args.getString(ARG_DAEMON_URL),
                daemonSizeBytes = args.getLong(ARG_DAEMON_SIZE, 0L)
            )
        }
        return AppUpdateManager.latestAvailableUpdate
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val info = resolveUpdateInfo()
        val p = palette
        val d = resources.displayMetrics.density
        val root = createCardRoot(20)
        // Hide header close (X) so dismissal always goes through the guarded Later button
        root.addView(createDialogHeader("Swonal Update Available", showClose = false))

        if (info == null) {
            root.addView(TextView(requireContext()).apply {
                text = "You are running the latest version (v${BuildConfig.VERSION_NAME})."
                textSize = 13.5f
                setTextColor(p.textPrimary)
                setPadding(0, dp(8), 0, dp(12))
            })
            root.addView(makePillButton("Close") { dismiss() }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40))
            })
            return root
        }

        // Version transition badge row
        val verRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        verRow.addView(TextView(requireContext()).apply {
            text = "v${BuildConfig.VERSION_NAME}  →  v${info.versionName}"
            textSize = 13f
            typeface = SwonalFonts.monoBold(requireContext())
            setTextColor(p.accentInk)
            background = p.elevatedPillDrawable(d, 10f, interactive = false)
            setPadding(dp(12), dp(6), dp(12), dp(6))
        })
        if (info.hasDeltaForCurrentVersion) {
            val deltaMb = info.deltaSizeBytes / (1024.0 * 1024.0)
            val label = if (info.apkSizeBytes > 0L) {
                val fullMb = info.apkSizeBytes / (1024.0 * 1024.0)
                String.format(java.util.Locale.US, "%.1f MB delta (%.1f MB full)", deltaMb, fullMb)
            } else {
                String.format(java.util.Locale.US, "%.1f MB delta", deltaMb)
            }
            verRow.addView(TextView(requireContext()).apply {
                text = label
                textSize = 11.5f
                typeface = SwonalFonts.monoBold(requireContext())
                setTextColor(p.accentInk)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(10) }
            })
        } else if (info.apkSizeBytes > 0L) {
            val sizeMb = info.apkSizeBytes / (1024.0 * 1024.0)
            verRow.addView(TextView(requireContext()).apply {
                text = String.format(java.util.Locale.US, "%.1f MB", sizeMb)
                textSize = 11.5f
                typeface = SwonalFonts.monoBold(requireContext())
                setTextColor(p.textMuted)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(10) }
            })
        }
        root.addView(verRow)

        // Human-readable "What's New" card
        root.addView(makeSectionLabel("What's New"))
        val notesContainer = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            background = p.elevatedPillDrawable(d, 12f, interactive = false)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        info.changelogBullets.forEachIndexed { idx, bullet ->
            val line = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (idx > 0) topMargin = dp(7)
                }
            }
            line.addView(TextView(requireContext()).apply {
                text = "•"
                textSize = 13f
                typeface = SwonalFonts.interBold(requireContext())
                setTextColor(p.accentInk)
                layoutParams = LinearLayout.LayoutParams(dp(16), ViewGroup.LayoutParams.WRAP_CONTENT)
            })
            line.addView(TextView(requireContext()).apply {
                text = bullet
                textSize = 12.5f
                setTextColor(p.textPrimary)
                setLineSpacing(dpf(2f), 1f)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            notesContainer.addView(line)
        }
        root.addView(wrapScrollable(notesContainer, 280))

        // Progress UI (shown during download & install)
        val statusText = TextView(requireContext()).apply {
            textSize = 12f
            typeface = SwonalFonts.monoBold(requireContext())
            setTextColor(p.accentInk)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4); bottomMargin = dp(6) }
        }
        val progressBar = ProgressBar(requireContext(), null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(8)
            ).apply { bottomMargin = dp(12) }
        }
        root.addView(statusText)
        root.addView(progressBar)

        // Always-reachable emergency WEIGHT OFF control shown while the dialog is non-cancelable
        // during installation (works unconditionally even when telemetry is stale or disconnected).
        val emergencyWeightOffBtn = makePillButton("WEIGHT OFF") {
            repo.disableWeight()
            dismissForSafety()
        }.apply {
            textSize = 14f
            typeface = SwonalFonts.interExtraBold(requireContext())
            setTextColor(p.criticalText)
            background = p.criticalBannerDrawable(d, 12f, interactive = true)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(48)
            ).apply { topMargin = dp(10) }
        }

        // Action Buttons
        val btnRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        val laterBtn = makePillButton("Later") {
            if (!installing) {
                AppUpdateManager.dismissedVersionInSession = info.versionName
                dismiss()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) }
        }

        lateinit var installBtn: TextView
        installBtn = makeAccentButton("Install Update") {
            if (installing) return@makeAccentButton
            if (repo.isWeightCurrentlyEngaged()) {
                Toast.makeText(
                    requireContext(),
                    "Disengage weight before installing updates",
                    Toast.LENGTH_LONG
                ).show()
                dismissForSafety()
                return@makeAccentButton
            }
            installing = true
            isCancelable = false
            laterBtn.isEnabled = false
            laterBtn.alpha = 0.45f
            installBtn.isEnabled = false
            installBtn.text = "Updating..."
            statusText.visibility = View.VISIBLE
            progressBar.visibility = View.VISIBLE
            emergencyWeightOffBtn.visibility = View.VISIBLE

            installJob = viewLifecycleOwner.lifecycleScope.launch {
                val result = AppUpdateManager.downloadAndInstall(
                    context = requireContext().applicationContext,
                    update = info,
                    localDaemonUrl = repo.uiStateFlow.value.localDaemonUrl,
                    isWeightEngaged = { repo.isWeightCurrentlyEngaged() },
                    onProgress = { pct, msg ->
                        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {
                            if (!isAdded) return@launch
                            progressBar.progress = pct
                            statusText.text = msg
                        }
                    }
                )
                withContext(Dispatchers.Main) {
                    if (!isAdded) return@withContext
                    when (result) {
                        is UpdateInstallResult.InstalledAndRelaunching -> {
                            statusText.text = "Installed! Relaunching Swonal..."
                        }
                        is UpdateInstallResult.FallbackInstallerLaunched -> {
                            installing = false
                            isCancelable = true
                            emergencyWeightOffBtn.visibility = View.GONE
                            dismiss()
                        }
                        is UpdateInstallResult.Failed -> {
                            installing = false
                            isCancelable = true
                            emergencyWeightOffBtn.visibility = View.GONE
                            laterBtn.isEnabled = true
                            laterBtn.alpha = 1f
                            installBtn.isEnabled = true
                            installBtn.text = "Retry Install"
                            statusText.setTextColor(p.criticalText)
                            statusText.text = result.message
                        }
                    }
                }
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1.4f)
        }

        btnRow.addView(laterBtn)
        btnRow.addView(installBtn)
        root.addView(btnRow)
        root.addView(emergencyWeightOffBtn)
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        if (dismissIfWeightEngaged()) return

        // Hardware safety invariant: observe both UI telemetry and direct local daemon telemetry
        // so UpdateDialog (even while non-cancelable during install) never obscures WEIGHT OFF.
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    repo.telemetryFlow.collect { frame ->
                        if (frame.weightEnabled || repo.isWeightCurrentlyEngaged()) {
                            dismissIfWeightEngaged(force = true)
                        }
                    }
                }
                launch {
                    repo.localDaemon.localTelemetry.collect { frame ->
                        if (frame.weightEnabled || repo.isWeightCurrentlyEngaged()) {
                            dismissIfWeightEngaged(force = true)
                        }
                    }
                }
                // Re-evaluate periodically even when telemetry streams go silent (e.g. >500ms stale)
                // so a fail-closed engagement state still auto-dismisses the dialog promptly.
                launch {
                    while (true) {
                        delay(250L)
                        if (dismissIfWeightEngaged()) break
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        dismissIfWeightEngaged()
    }

    private fun dismissIfWeightEngaged(force: Boolean = false): Boolean {
        if (!force && !repo.isWeightCurrentlyEngaged()) return false
        if (isAdded) {
            Toast.makeText(
                requireContext(),
                "Disengage weight before installing updates",
                Toast.LENGTH_SHORT
            ).show()
        }
        dismissForSafety()
        return true
    }

    private fun dismissForSafety() {
        installJob?.cancel()
        installJob = null
        installing = false
        isCancelable = true
        if (isAdded) {
            if (parentFragmentManager.fragments.any { it is AppSettingsDialog }) {
                parentFragmentManager.setFragmentResult(RESULT_KEY_SAFETY_DISMISSED, Bundle.EMPTY)
            }
            dismissAllowingStateLoss()
        }
    }

    companion object {
        const val RESULT_KEY_SAFETY_DISMISSED = "update_dialog_safety_dismissed"
        private const val ARG_VERSION_NAME = "version_name"
        private const val ARG_TAG_NAME = "tag_name"
        private const val ARG_TITLE = "title"
        private const val ARG_CHANGELOG = "changelog"
        private const val ARG_APK_URL = "apk_url"
        private const val ARG_APK_SIZE = "apk_size"
        private const val ARG_PUBLISHED_AT = "published_at"
        private const val ARG_DELTA_URL = "delta_url"
        private const val ARG_DELTA_SIZE = "delta_size"
        private const val ARG_DELTA_FROM_VERSION = "delta_from_version"
        private const val ARG_DELTA_ASSET_NAME = "delta_asset_name"
        private const val ARG_CHECKSUM_URL = "checksum_url"
        private const val ARG_DAEMON_URL = "daemon_url"
        private const val ARG_DAEMON_SIZE = "daemon_size"

        fun newInstance(info: AppUpdateInfo? = null): UpdateDialog {
            return UpdateDialog().apply {
                if (info != null) {
                    arguments = Bundle().apply {
                        putString(ARG_VERSION_NAME, info.versionName)
                        putString(ARG_TAG_NAME, info.tagName)
                        putString(ARG_TITLE, info.title)
                        putStringArrayList(ARG_CHANGELOG, ArrayList(info.changelogBullets))
                        putString(ARG_APK_URL, info.apkDownloadUrl)
                        putLong(ARG_APK_SIZE, info.apkSizeBytes)
                        putString(ARG_PUBLISHED_AT, info.publishedAt)
                        putString(ARG_DELTA_URL, info.deltaDownloadUrl)
                        putLong(ARG_DELTA_SIZE, info.deltaSizeBytes)
                        putString(ARG_DELTA_FROM_VERSION, info.deltaFromVersion)
                        putString(ARG_DELTA_ASSET_NAME, info.deltaAssetName)
                        putString(ARG_CHECKSUM_URL, info.checksumManifestUrl)
                        putString(ARG_DAEMON_URL, info.daemonDownloadUrl)
                        putLong(ARG_DAEMON_SIZE, info.daemonSizeBytes)
                    }
                }
            }
        }
    }
}
