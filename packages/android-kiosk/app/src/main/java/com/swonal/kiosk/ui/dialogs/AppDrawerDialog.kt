package com.swonal.kiosk.ui.dialogs

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.ui.PressFeedback

/**
 * Developer Tools dialog (only exposed in Quick Preferences when Developer Mode is enabled):
 * - Android Settings
 * - Termux
 * - Magisk
 */
class AppDrawerDialog : BaseSwonalDialog() {

    override val maxDialogWidthDp: Int = 440

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val ui = repo.uiStateFlow.value
        val p = palette
        val d = resources.displayMetrics.density

        val root = createCardRoot(20)
        root.addView(createDialogHeader("Developer Tools"))

        if (ui.authRequired) {
            root.addView(TextView(requireContext()).apply {
                text = "Unlock Swonal before accessing developer tools."
                textSize = 13f
                setTextColor(p.warningText)
                setPadding(dp(4), dp(12), dp(4), dp(12))
            })
            return root
        }

        if (!ui.developerMode) {
            root.addView(TextView(requireContext()).apply {
                text = "Enable Developer Mode in Application Settings to access device utilities."
                textSize = 13f
                setTextColor(p.textMuted)
                setPadding(dp(4), dp(12), dp(4), dp(12))
            })
            return root
        }

        root.addView(makeMenuCard("Android Settings", "Open system settings on the Tonal tablet", d) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
            dismiss()
        })
        root.addView(makeMenuCard("Termux", "Open local shell & tonal-daemon environment", d) {
            launchPackage("com.termux", "Termux")
        })
        root.addView(makeMenuCard("Magisk", "Manage root permissions and boot modules", d) {
            launchPackage("com.topjohnwu.magisk", "Magisk")
        })

        // App Version Footer
        root.addView(TextView(requireContext()).apply {
            text = "Swonal Kiosk v${com.swonal.kiosk.BuildConfig.VERSION_NAME} (code ${com.swonal.kiosk.BuildConfig.VERSION_CODE})"
            textSize = 11f
            typeface = SwonalFonts.monoBold(requireContext())
            setTextColor(p.textMuted)
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        })

        return root
    }

    private fun makeMenuCard(
        title: String,
        subtitle: String,
        d: Float,
        onClick: () -> Unit
    ): LinearLayout {
        val p = palette
        return LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            minimumHeight = dp(52)
            gravity = android.view.Gravity.CENTER_VERTICAL
            background = p.elevatedPillDrawable(d, 12f)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            addView(TextView(requireContext()).apply {
                text = title
                textSize = 14f
                typeface = SwonalFonts.interBold(requireContext())
                setTextColor(p.textPrimary)
            })
            addView(TextView(requireContext()).apply {
                text = subtitle
                textSize = 11.5f
                setTextColor(p.textMuted)
            })
        }.also { PressFeedback.attachSingle(it) }
    }

    private fun launchPackage(pkgName: String, label: String) {
        val intent = requireContext().packageManager.getLaunchIntentForPackage(pkgName)
        if (intent != null) {
            startActivity(intent)
            dismiss()
        } else {
            Toast.makeText(requireContext(), "$label is not installed", Toast.LENGTH_SHORT).show()
        }
    }
}
