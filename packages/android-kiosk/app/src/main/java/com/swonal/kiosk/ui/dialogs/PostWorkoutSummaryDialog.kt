package com.swonal.kiosk.ui.dialogs

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.swonal.kiosk.heartrate.HeartRateZones
import com.swonal.kiosk.model.PrHit
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.WorkoutSession
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.util.LocalBackupExporter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Post-Workout Summary Modal matching `PostWorkoutSummaryModal.tsx`:
 * - Survives recreation cleanly via `newInstance()` JSON Bundle arguments
 * - Bounded `MaxHeightScrollView` so footer buttons never clip off-screen
 * - Includes CSV & JSON session export buttons alongside Done CTA
 */
class PostWorkoutSummaryDialog : BaseSwonalDialog() {

    override val maxDialogWidthDp: Int = 560

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val session = arguments?.getString(ARG_SESSION_JSON)?.let {
            runCatching { SwonalJson.decodeFromString<WorkoutSession>(it) }.getOrNull()
        }
        val prHits = arguments?.getString(ARG_PRS_JSON)?.let {
            runCatching { SwonalJson.decodeFromString<List<PrHit>>(it) }.getOrNull()
        }.orEmpty()

        val ui = repo.uiStateFlow.value
        val unit = ui.activeUnit
        val p = palette
        val d = resources.displayMetrics.density

        val root = createCardRoot(20)
        root.addView(createDialogHeader("Workout Complete"))

        if (session == null) {
            root.post { if (isAdded) dismissAllowingStateLoss() }
            return root
        }

        val content = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }

        content.addView(TextView(requireContext()).apply {
            text = session.template?.name ?: "Free Lift Session"
            textSize = 18f
            typeface = SwonalFonts.interExtraBold(requireContext())
            setTextColor(p.accentInk)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        })

        // Compute KPIs (preferring server-computed volumeLb when present). Partner mode: only the
        // starter's own sets (a set with no lifter came from an older peer and counts as theirs).
        val ownSets = session.setLogs.filter { it.userId.isEmpty() || it.userId == session.userId }
        val totalSets = ownSets.size
        val totalReps = ownSets.sumOf { it.repsCompleted }
        val totalVolLb = if (session.totalVolume > 0 && ownSets.size == session.setLogs.size) {
            session.totalVolume
        } else {
            ownSets.sumOf { it.volumeLb ?: (it.weightLb * it.repsCompleted) }
        }
        val durationSec = computeDurationSec(session.startedAt, session.completedAt)
        val rpeValues = ownSets.mapNotNull { it.rpe }
        val avgRpe = if (rpeValues.isNotEmpty()) String.format(Locale.US, "%.1f", rpeValues.average()) else "—"

        val kpis = listOf(
            "TOTAL VOLUME" to "${Units.formatCompactWeight(totalVolLb, unit, exact = true)} $unit",
            "SETS & REPS" to "$totalSets sets • $totalReps reps",
            "DURATION" to Units.formatDurationHuman(durationSec),
            "AVG RPE" to avgRpe
        )
        kpis.chunked(2).forEach { pair ->
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }
            pair.forEachIndexed { idx, (label, value) ->
                row.addView(LinearLayout(requireContext()).apply {
                    orientation = LinearLayout.VERTICAL
                    background = p.elevatedPillDrawable(d, 12f, interactive = false)
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx == 0) marginEnd = dp(8)
                    }
                    addView(TextView(requireContext()).apply {
                        text = label
                        textSize = 10f
                        typeface = SwonalFonts.interExtraBold(requireContext())
                        setTextColor(p.textMuted)
                    })
                    addView(TextView(requireContext()).apply {
                        text = value
                        textSize = 18f
                        typeface = SwonalFonts.monoExtraBold(requireContext())
                        fontFeatureSettings = "tnum"
                        setTextColor(p.textPrimary)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = dp(4) }
                    })
                })
            }
            content.addView(row)
        }

        if (prHits.isNotEmpty()) {
            val prCard = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.VERTICAL
                background = p.accentMutedDrawable(d, 14f, 1.5f, interactive = false)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(6)
                    bottomMargin = dp(10)
                }
            }
            prCard.addView(TextView(requireContext()).apply {
                text = "PERSONAL RECORDS BROKEN (${prHits.size})"
                textSize = 11.5f
                typeface = SwonalFonts.interExtraBold(requireContext())
                setTextColor(p.accentInk)
            })
            prHits.forEach { hit ->
                prCard.addView(TextView(requireContext()).apply {
                    text = "${hit.exerciseName} — Est 1RM ${Units.formatCompactWeight(hit.oneRepMaxEst, unit)} $unit (${Units.formatCompactWeight(hit.weightLb, unit)} × ${hit.reps})"
                    textSize = 12.5f
                    typeface = SwonalFonts.monoBold(requireContext())
                    fontFeatureSettings = "tnum"
                    setTextColor(p.textPrimary)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(5) }
                })
            }
            content.addView(prCard)
        }
        AwardsSummaryCard.attach(this, content, session, repo, p)

        session.heartRateSummary?.let { hr ->
            val hrCard = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.VERTICAL
                background = p.elevatedPillDrawable(d, 14f, interactive = false)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(4)
                    bottomMargin = dp(10)
                }
            }
            hrCard.addView(TextView(requireContext()).apply {
                text = "HEART RATE SUMMARY"
                textSize = 11f
                typeface = SwonalFonts.interExtraBold(requireContext())
                setTextColor(p.textMuted)
            })
            val monitoredSec = (hr.monitoredMs / 1000L).coerceAtLeast(0L)
            hrCard.addView(TextView(requireContext()).apply {
                text = "♥ Avg ${hr.averageBpm} BPM  •  Peak ${hr.peakBpm} BPM  •  ${Units.formatDurationHuman(monitoredSec)}"
                textSize = 14f
                typeface = SwonalFonts.monoExtraBold(requireContext())
                fontFeatureSettings = "tnum"
                setTextColor(p.textPrimary)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
            })
            val totalZoneMs = hr.zoneMs.sum().coerceAtLeast(1L)
            val zoneParts = hr.zoneMs.mapIndexedNotNull { idx, ms ->
                if (ms <= 0L) null else "Z${idx + 1} ${Units.formatDurationHuman(ms / 1000L)} (${((ms * 100.0) / totalZoneMs).roundToInt()}%)"
            }
            if (zoneParts.isNotEmpty()) {
                hrCard.addView(TextView(requireContext()).apply {
                    text = zoneParts.joinToString("  •  ")
                    textSize = 11.5f
                    typeface = SwonalFonts.monoBold(requireContext())
                    setTextColor(p.textMuted)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(6) }
                })
                // Visual 5-zone proportion bar
                val bar = LinearLayout(requireContext()).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(8)
                    ).apply { topMargin = dp(8) }
                }
                hr.zoneMs.forEachIndexed { idx, ms ->
                    if (ms > 0L) {
                        bar.addView(View(requireContext()).apply {
                            background = GradientDrawable().apply {
                                cornerRadius = 4f * d
                                setColor(Color.parseColor(HeartRateZones.zoneColorHex(idx + 1)))
                            }
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, ms.toFloat()).apply {
                                if (idx < 4) marginEnd = dp(2)
                            }
                        })
                    }
                }
                hrCard.addView(bar)
            }
            content.addView(hrCard)
        }

        val muscleVols = ownSets
            .groupBy { it.exercise?.muscleGroup ?: "Other" }
            .mapValues { (_, logs) ->
                logs.size to logs.sumOf { it.volumeLb ?: (it.weightLb * it.repsCompleted) }
            }
            .entries
            .sortedByDescending { it.value.second }

        if (muscleVols.isNotEmpty()) {
            content.addView(makeSectionLabel("Muscle Group Breakdown"))
            val grandVol = max(1.0, muscleVols.sumOf { it.value.second })
            muscleVols.forEach { (muscle, pair) ->
                val (setsCount, vol) = pair
                val pct = ((vol / grandVol) * 100.0).roundToInt().coerceIn(4, 100)
                val row = LinearLayout(requireContext()).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                }
                val labelRow = LinearLayout(requireContext()).apply { orientation = LinearLayout.HORIZONTAL }
                labelRow.addView(TextView(requireContext()).apply {
                    text = "$muscle ($setsCount sets)"
                    textSize = 12f
                    typeface = SwonalFonts.interBold(requireContext())
                    setTextColor(p.textPrimary)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                labelRow.addView(TextView(requireContext()).apply {
                    text = "${Units.formatCompactWeight(vol, unit)} $unit ($pct%)"
                    textSize = 11.5f
                    typeface = SwonalFonts.monoBold(requireContext())
                    fontFeatureSettings = "tnum"
                    setTextColor(p.textMuted)
                })
                row.addView(labelRow)

                val track = LinearLayout(requireContext()).apply {
                    orientation = LinearLayout.HORIZONTAL
                    background = p.elevatedPillDrawable(d, 4f, interactive = false)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(8)
                    ).apply { topMargin = dp(4) }
                }
                track.addView(View(requireContext()).apply {
                    background = GradientDrawable().apply {
                        setColor(if (p.isDark) p.accentPrimary else p.accentInk)
                        cornerRadius = dpf(4f)
                    }
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, pct.toFloat())
                })
                if (pct < 100) {
                    track.addView(View(requireContext()).apply {
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, (100 - pct).toFloat())
                    })
                }
                row.addView(track)
                content.addView(row)
            }
        }

        root.addView(wrapScrollable(content, 460))

        // Footer: CSV & JSON Export + Done CTA
        val appContext = requireContext().applicationContext
        val footerRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        fun addExportButton(label: String, ext: String, fetchContent: suspend () -> String) {
            lateinit var btn: TextView
            btn = makePillButton(label) {
                if (!btn.isEnabled) return@makePillButton
                btn.isEnabled = false
                btn.alpha = 0.55f
                viewLifecycleOwner.lifecycleScope.launch {
                    val result = try {
                        val content = withContext(Dispatchers.IO) { fetchContent() }
                        LocalBackupExporter.saveTextExport(appContext, "swonal-workouts", ext, content)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Result.failure(t)
                    }
                    if (!isAdded) return@launch
                    btn.isEnabled = true
                    btn.alpha = 1f
                    result.onSuccess { file ->
                        val size = LocalBackupExporter.formatFileSize(file.length())
                        Toast.makeText(
                            requireContext(),
                            "Saved ${file.name} ($size) to ${file.parent}",
                            Toast.LENGTH_LONG
                        ).show()
                    }.onFailure { err ->
                        Toast.makeText(
                            requireContext(),
                            "Export $label failed: ${err.message ?: "unknown error"}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(46)).apply {
                    marginEnd = dp(8)
                }
            }
            footerRow.addView(btn)
        }
        addExportButton("CSV", "csv") { repo.localEngine.exportSessionsCsv(session.userId) }
        addExportButton("JSON", "json") { repo.localEngine.exportSessionsJson(session.userId) }
        footerRow.addView(makeAccentButton("Done — Return to Ready") {
            dismiss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f)
        })
        root.addView(footerRow)

        return root
    }

    private fun computeDurationSec(startedAt: String, completedAt: String?): Long {
        if (startedAt.isBlank() || completedAt.isNullOrBlank()) return 0L
        fun parseIsoMs(iso: String): Long? {
            val patterns = listOf("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", "yyyy-MM-dd'T'HH:mm:ss'Z'")
            for (pat in patterns) {
                val ms = runCatching {
                    SimpleDateFormat(pat, Locale.US).apply {
                        timeZone = TimeZone.getTimeZone("UTC")
                    }.parse(iso)?.time
                }.getOrNull()
                if (ms != null) return ms
            }
            return null
        }
        val s = parseIsoMs(startedAt) ?: return 0L
        val e = parseIsoMs(completedAt) ?: return 0L
        return max(0L, (e - s) / 1000L)
    }

    companion object {
        private const val ARG_SESSION_JSON = "session_json"
        private const val ARG_PRS_JSON = "prs_json"

        fun newInstance(session: WorkoutSession, prHits: List<PrHit>): PostWorkoutSummaryDialog {
            return PostWorkoutSummaryDialog().apply {
                arguments = Bundle().apply {
                    putString(ARG_SESSION_JSON, SwonalJson.encodeToString(session))
                    putString(ARG_PRS_JSON, SwonalJson.encodeToString(prHits))
                }
            }
        }
    }
}
