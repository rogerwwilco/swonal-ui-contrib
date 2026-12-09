package com.swonal.kiosk.ui.dialogs

import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.swonal.kiosk.model.AccessoryCatalog
import com.swonal.kiosk.model.ArmPositionSets
import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.RoutineCopy
import com.swonal.kiosk.model.RoutineListOrder
import com.swonal.kiosk.model.RoutineSort
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.UnknownExerciseException
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.theme.SwonalFonts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Native Routines & Exercises Workout Library Dialog matching `KioskView.tsx`:
 * - Supports filtering routines by Active Lifter, All Lifters, or any individual household member
 * - Uses `elevatedPillDrawable` cards for crisp Light Mode contrast and matched row heights
 * - Sorts routines (Newest, Recently done, Name A-Z; remembered on this device) and archives them:
 *   archived routines leave the main list for the Archived view, where they can still be started
 *   or restored (their history is untouched)
 * - Copies a routine to another lifter, or duplicates it for its own lifter, from an inline panel:
 *   the steps and weights as they are, without the schedule or history
 */
class WorkoutLibraryDialog : BaseSwonalDialog() {

    override val maxDialogWidthDp: Int = 680

    private var selectedTab = 0 // 0 = Routines, 1 = Exercises
    private var selectedLifterFilter: String = "ACTIVE" // "ACTIVE", "ALL", or specific userId
    private var showArchived = false
    private var searchQuery = ""
    private var selectedMuscle = "ALL"
    private var selectedAccessory = "ALL"
    private val expandedGroups = mutableSetOf<String>()
    /** The routine whose copy panel shows in the Routines tab; null = the routine list. */
    private var copySourceId: String? = null
    /** A copy is being written: further copy taps are ignored until it finishes. */
    private var copyInFlight = false

    private lateinit var tabRoutines: TextView
    private lateinit var tabExercises: TextView
    private lateinit var contentContainer: LinearLayout

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val ui = repo.uiStateFlow.value
        val root = createCardRoot(18)
        root.addView(createDialogHeader("Workout Library"))

        val tabRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        tabRoutines = makePillButton(routinesTabLabel(), active = true) {
            selectedTab = 0
            copySourceId = null
            renderContent()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(8) }
        }
        tabExercises = makePillButton("Free Lift Catalog (${ui.exercises.size})", active = false) {
            selectedTab = 1
            copySourceId = null
            renderContent()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f)
        }
        tabRow.addView(tabRoutines)
        tabRow.addView(tabExercises)
        root.addView(tabRow)

        contentContainer = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        root.addView(wrapScrollable(contentContainer, 520))

        renderContent()
        return root
    }

    private fun renderContent() {
        val p = palette
        val d = resources.displayMetrics.density
        tabRoutines.text = routinesTabLabel()
        tabRoutines.background = if (selectedTab == 0) p.accentPillDrawable(d, 10f) else p.elevatedPillDrawable(d, 10f)
        tabRoutines.setTextColor(if (selectedTab == 0) p.accentTextColor else p.textPrimary)
        tabExercises.background = if (selectedTab == 1) p.accentPillDrawable(d, 10f) else p.elevatedPillDrawable(d, 10f)
        tabExercises.setTextColor(if (selectedTab == 1) p.accentTextColor else p.textPrimary)

        contentContainer.removeAllViews()
        if (selectedTab == 0) renderRoutinesTab() else renderExercisesTab()
    }

    private fun routinesTabLabel(): String =
        "Saved Routines (${repo.uiStateFlow.value.templates.count { it.archivedAt == null }})"

    /** Sort chips (remembered on this device) and the Archived toggle, under the lifter filter. */
    private fun buildSortRow(archivedCount: Int): LinearLayout {
        val row = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        val current = repo.prefs.routineSort
        RoutineSort.values().forEach { option ->
            row.addView(makePillButton(option.label, active = current == option) {
                repo.prefs.routineSort = option
                renderContent()
            }.apply {
                textSize = 11.5f
                contentDescription = "Sort routines: ${option.label}"
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply {
                    marginEnd = dp(6)
                }
            })
        }
        row.addView(View(requireContext()).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        row.addView(makePillButton(if (showArchived) "Back to Saved" else "Archived ($archivedCount)", active = showArchived) {
            showArchived = !showArchived
            renderContent()
        }.apply {
            textSize = 11.5f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48))
        })
        return row
    }

    /** Archive or restore, then refresh the list. History, schedule and blocks are kept either way. */
    private fun setArchived(tpl: WorkoutTemplate, archived: Boolean) {
        // Read now: once the write suspends, the dialog may be closed, and `repo` (requireActivity())
        // would throw then.
        val r = repo
        viewLifecycleOwner.lifecycleScope.launch {
            // Not cancelled by closing the dialog: the write commits either way, and the list and
            // sync have to follow it.
            val updated = withContext(NonCancellable) {
                val result = runCatching { r.localEngine.setTemplateArchived(tpl.id, archived) }.getOrNull()
                r.refreshAppState()
                r.notifyDirtySync()
                r.emitLocalBroadcast("templates_updated")
                result
            }
            if (!isAdded) return@launch
            val msg = when {
                updated == null -> if (archived) "Could not archive \"${tpl.name}\"" else "Could not restore \"${tpl.name}\""
                archived -> "Archived \"${tpl.name}\". Find it under Archived."
                else -> "Restored \"${tpl.name}\" to Saved Routines."
            }
            Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
            renderContent()
        }
    }

    /**
     * Copies [tpl] to [target] (a duplicate for its own lifter), then refreshes the list and sync. The
     * steps are copied as they are (`LocalWorkoutEngine.copyTemplate`); the active lifter and the
     * current workout don't change.
     */
    private fun copyRoutine(tpl: WorkoutTemplate, target: RoutineCopy.Target) {
        if (copyInFlight || repo.uiStateFlow.value.authRequired) return
        copyInFlight = true
        // Read now: once the write suspends, the dialog may be closed, and `repo` (requireActivity())
        // would throw then.
        val r = repo
        renderContent()
        viewLifecycleOwner.lifecycleScope.launch {
            val msg = try {
                // Not cancelled by closing the dialog: the write commits either way, and the list and
                // sync have to follow it.
                withContext(NonCancellable) {
                    val copy = r.localEngine.copyTemplate(tpl.id, target.userId)
                    if (copy != null) {
                        try {
                            r.refreshAppState()
                            r.notifyDirtySync()
                            r.emitLocalBroadcast("templates_updated")
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // Defensive (refreshAppState handles its own errors today): the copy is
                            // committed, so it is still reported as copied.
                        }
                    }
                    when {
                        copy == null -> "Could not copy \"${tpl.name}\": the routine or lifter no longer exists."
                        target.duplicate -> "Duplicated \"${tpl.name}\" for ${target.name} as \"${copy.name}\"."
                        // The copy's name differs (shortened past the sync limit, or renamed meanwhile).
                        copy.name != tpl.name -> "Copied \"${tpl.name}\" to ${target.name} as \"${copy.name}\"."
                        else -> "Copied \"${tpl.name}\" to ${target.name}."
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: UnknownExerciseException) {
                // Its message lists exercise ids, which mean nothing on the kiosk screen.
                "Could not copy \"${tpl.name}\": some of its exercises are missing or deleted. Edit the routine first."
            } catch (e: IllegalArgumentException) {
                "Could not copy \"${tpl.name}\": it has no steps."
            } catch (e: Exception) {
                "Could not copy \"${tpl.name}\"."
            } finally {
                copyInFlight = false
            }
            if (!isAdded) return@launch
            // Closes this routine's panel; one opened for another routine meanwhile stays open.
            if (copySourceId == tpl.id) copySourceId = null
            Toast.makeText(requireContext(), msg, Toast.LENGTH_LONG).show()
            renderContent()
        }
    }

    /**
     * The lifter picker for copying [tpl], inline in the Routines tab (no new modal): other lifters
     * first, then a duplicate for its own lifter, with the weight warning and Cancel.
     */
    private fun renderCopyPanel(tpl: WorkoutTemplate) {
        val ui = repo.uiStateFlow.value
        val p = palette
        val owner = ui.users.firstOrNull { it.id == tpl.userId }

        contentContainer.addView(TextView(requireContext()).apply {
            text = "Copy \"${tpl.name}\""
            textSize = 16f
            typeface = SwonalFonts.interExtraBold(requireContext())
            setTextColor(p.textPrimary)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        contentContainer.addView(TextView(requireContext()).apply {
            text = if (owner != null) {
                "Weights are copied from ${owner.name}'s routine — review them before lifting. The schedule and history aren't copied."
            } else {
                "Weights are copied as they are — review them before lifting. The schedule and history aren't copied."
            }
            textSize = 13f
            setTextColor(p.textMuted)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
                bottomMargin = dp(12)
            }
        })

        val targets = RoutineCopy.targets(ui.users, tpl.userId)
        if (targets.isEmpty()) {
            contentContainer.addView(TextView(requireContext()).apply {
                text = "No lifters to copy to."
                textSize = 13f
                setTextColor(p.textMuted)
                setPadding(0, dp(4), 0, dp(12))
            })
        }
        targets.forEach { target ->
            val label = if (target.duplicate) "Duplicate for ${target.name}" else "Copy to ${target.name}"
            contentContainer.addView(makePillButton(label) {
                copyRoutine(tpl, target)
            }.apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                contentDescription = "$label \"${tpl.name}\""
                isEnabled = !copyInFlight
                alpha = if (copyInFlight) 0.45f else 1f
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                    bottomMargin = dp(8)
                }
            })
        }

        contentContainer.addView(makePillButton("Cancel") {
            copySourceId = null
            renderContent()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply {
                topMargin = dp(4)
            }
        })
    }

    private fun renderRoutinesTab() {
        val ui = repo.uiStateFlow.value
        val activeUserId = ui.activeUser?.id
        val d = resources.displayMetrics.density
        val p = palette

        // The copy panel replaces the list while it's open; a routine deleted meanwhile closes it.
        copySourceId?.let { id ->
            val source = ui.templates.firstOrNull { it.id == id }
            if (source != null) {
                renderCopyPanel(source)
                return
            }
            copySourceId = null
        }

        val topControls = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        // Horizontal filter chips: Active Lifter, All Lifters, plus individual household profiles
        val filterScroll = HorizontalScrollView(requireContext()).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
            ).apply { marginEnd = dp(8) }
        }
        val filterRow = LinearLayout(requireContext()).apply { orientation = LinearLayout.HORIZONTAL }
        val filters = mutableListOf("ACTIVE" to "Active Lifter", "ALL" to "All Lifters")
        ui.users.forEach { u -> filters += u.id to u.name }

        filters.forEach { (key, label) ->
            filterRow.addView(makePillButton(label, active = selectedLifterFilter == key) {
                selectedLifterFilter = key
                renderContent()
            }.apply {
                textSize = 11.5f
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply {
                    marginEnd = dp(6)
                }
            })
        }
        filterScroll.addView(filterRow)
        topControls.addView(filterScroll)
        topControls.addView(makeAccentButton("+ New Routine") {
            val fm = parentFragmentManager
            if (!fm.isStateSaved && fm.findFragmentByTag("routine_builder") == null) {
                RoutineBuilderDialog.newInstance(null) { renderContent() }.show(fm, "routine_builder")
            }
        }.apply {
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36))
        })
        contentContainer.addView(topControls)

        val lifterTemplates = ui.templates.filter { tpl ->
            when (selectedLifterFilter) {
                "ALL" -> true
                "ACTIVE" -> activeUserId == null || tpl.userId == activeUserId
                else -> tpl.userId == selectedLifterFilter
            }
        }
        contentContainer.addView(buildSortRow(lifterTemplates.count { it.archivedAt != null }))
        val filtered = RoutineListOrder.visible(lifterTemplates, showArchived, repo.prefs.routineSort)

        if (filtered.isEmpty()) {
            contentContainer.addView(TextView(requireContext()).apply {
                text = if (showArchived) {
                    "No archived routines. Archive one-off workouts you've done to keep the saved list short; they keep their history and can be restored."
                } else {
                    "No saved routines found. Tap '+ New Routine' to create one directly on Tonal!"
                }
                setTextColor(p.textMuted)
                textSize = 13f
                setPadding(dp(8), dp(20), dp(8), dp(20))
            })
            return
        }

        // Today's scheduled routines stay on top in the main list; the chosen sort orders the rest
        // (sortedByDescending is stable).
        val todayDow = java.util.Calendar.getInstance().get(java.util.Calendar.DAY_OF_WEEK) - 1 // 0=Sun..6=Sat
        val sortedFiltered = if (showArchived) filtered else filtered.sortedByDescending { tpl -> todayDow in tpl.scheduleDays }

        sortedFiltered.chunked(2).forEach { pair ->
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            }
            pair.forEachIndexed { idx, tpl ->
                row.addView(buildRoutineCard(tpl, d).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                        if (idx == 0 && pair.size == 2) marginEnd = dp(10)
                    }
                })
            }
            if (pair.size == 1) {
                // The filler must also be MATCH_PARENT: a WRAP_CONTENT LinearLayout
                // only sizes to its tallest child when every child is MATCH_PARENT,
                // otherwise it uses the fixed-height children and a lone tile collapses.
                row.addView(Space(requireContext()).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                })
            }
            contentContainer.addView(row)
        }
    }

    private fun buildRoutineCard(tpl: WorkoutTemplate, d: Float): LinearLayout {
        val ui = repo.uiStateFlow.value
        val p = palette
        val owner = ui.users.firstOrNull { it.id == tpl.userId }
        val blocks = tpl.blocks.ifEmpty {
            runCatching { SwonalJson.decodeFromString<List<WorkoutBlock>>(tpl.blocksJson) }.getOrDefault(emptyList())
        }
        val totalSets = blocks.sumOf { blk -> blk.items.sumOf { it.sets } }
        val todayDow = java.util.Calendar.getInstance().get(java.util.Calendar.DAY_OF_WEEK) - 1
        val isArchived = tpl.archivedAt != null
        // An archived routine keeps its schedule (for when it's restored) but isn't today's.
        val isScheduledToday = !isArchived && todayDow in tpl.scheduleDays

        return LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            background = p.elevatedPillDrawable(d, 14f, interactive = false)
            setPadding(dp(14), dp(14), dp(14), dp(14))

            val meta = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            if (owner != null) {
                val ownerColor = ColorMath.parseHexColor(owner.accentColor)
                meta.addView(TextView(requireContext()).apply {
                    text = owner.name
                    textSize = 10.5f
                    typeface = SwonalFonts.interBold(requireContext())
                    setTextColor(ColorMath.getContrastTextColor(ownerColor))
                    background = GradientDrawable().apply {
                        setColor(ownerColor)
                        cornerRadius = dpf(8f)
                    }
                    setPadding(dp(8), dp(2), dp(8), dp(2))
                })
            }
            if (isArchived) {
                meta.addView(TextView(requireContext()).apply {
                    text = "ARCHIVED"
                    textSize = 9.5f
                    typeface = SwonalFonts.interExtraBold(requireContext())
                    setTextColor(p.textMuted)
                    background = p.elevatedPillDrawable(d, 7f, interactive = false)
                    setPadding(dp(6), dp(2), dp(6), dp(2))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = dp(6) }
                })
            }
            if (isScheduledToday) {
                meta.addView(TextView(requireContext()).apply {
                    text = "TODAY"
                    textSize = 9.5f
                    typeface = SwonalFonts.interExtraBold(requireContext())
                    setTextColor(p.successText)
                    background = p.successPillDrawable(d, 7f, interactive = false)
                    setPadding(dp(6), dp(2), dp(6), dp(2))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = dp(6) }
                })
            }
            meta.addView(TextView(requireContext()).apply {
                text = "${blocks.size} blocks • $totalSets sets"
                textSize = 11f
                typeface = SwonalFonts.monoBold(requireContext())
                fontFeatureSettings = "tnum"
                setTextColor(p.textMuted)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8) }
            })
            addView(meta)

            val nameRow = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }
            nameRow.addView(TextView(requireContext()).apply {
                text = tpl.name
                textSize = 15f
                typeface = SwonalFonts.interExtraBold(requireContext())
                setTextColor(p.textPrimary)
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            // In the name row: the action row below has no room for a fourth button.
            nameRow.addView(makePillButton("Copy") {
                if (repo.uiStateFlow.value.authRequired) return@makePillButton
                copySourceId = tpl.id
                renderContent()
            }.apply {
                textSize = 12f
                contentDescription = "Copy ${tpl.name} to a lifter"
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply {
                    marginStart = dp(8)
                }
            })
            addView(nameRow)

            if (!tpl.description.isNullOrBlank()) {
                addView(TextView(requireContext()).apply {
                    text = tpl.description
                    textSize = 12f
                    setTextColor(p.textMuted)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(4) }
                })
            }

            if (blocks.isNotEmpty()) {
                val summary = blocks.joinToString(" • ") { blk ->
                    "${blk.blockType.replace('_', ' ')} (${blk.items.size})"
                }
                addView(TextView(requireContext()).apply {
                    text = summary
                    textSize = 10f
                    typeface = SwonalFonts.monoBold(requireContext())
                    setTextColor(p.accentInk)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(8) }
                })
            }

            // Interactive 7-day schedule pill selector (0=Sun..6=Sat)
            val dayLabels = listOf("S", "M", "T", "W", "T", "F", "S")
            val scheduleRow = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
            }
            dayLabels.forEachIndexed { dayIdx, letter ->
                val active = dayIdx in tpl.scheduleDays
                scheduleRow.addView(TextView(requireContext()).apply {
                    text = letter
                    textSize = 10.5f
                    gravity = Gravity.CENTER
                    typeface = SwonalFonts.monoBold(requireContext())
                    setTextColor(if (active) p.accentTextColor else p.textMuted)
                    background = if (active) p.accentPillDrawable(d, 8f) else p.elevatedPillDrawable(d, 8f)
                    layoutParams = LinearLayout.LayoutParams(0, dp(28), 1f).apply {
                        if (dayIdx < dayLabels.lastIndex) marginEnd = dp(4)
                    }
                    setOnClickListener {
                        val next = if (active) tpl.scheduleDays - dayIdx else (tpl.scheduleDays + dayIdx).sorted()
                        repo.updateTemplateSchedule(tpl, next)
                        renderContent()
                    }
                })
            }
            addView(scheduleRow)

            addView(View(requireContext()).apply {
                layoutParams = LinearLayout.LayoutParams(1, 0, 1f)
            })

            val actionRow = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
            }
            actionRow.addView(makePillButton("Edit") {
                val fm = parentFragmentManager
                if (!fm.isStateSaved && fm.findFragmentByTag("routine_builder") == null) {
                    RoutineBuilderDialog.newInstance(tpl.id) { renderContent() }.show(fm, "routine_builder")
                }
            }.apply {
                textSize = 12f
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(48)
                ).apply { marginEnd = dp(8) }
            })
            actionRow.addView(makePillButton(if (isArchived) "Restore" else "Archive") {
                setArchived(tpl, archived = !isArchived)
            }.apply {
                textSize = 12f
                contentDescription = if (isArchived) "Restore ${tpl.name} to saved routines" else "Archive ${tpl.name}"
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(48)
                ).apply { marginEnd = dp(8) }
            })
            // "Start Today" (not "Start Today's Routine") so the label fits beside Edit and Archive.
            actionRow.addView(makeAccentButton(if (isScheduledToday) "Start Today" else "Start Routine") {
                repo.startWorkoutTemplate(tpl)
                dismiss()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
            })
            addView(actionRow)
        }
    }

    private fun renderExercisesTab() {
        val ui = repo.uiStateFlow.value
        val d = resources.displayMetrics.density
        val allMuscles = listOf("ALL") + ui.exercises.map { it.muscleGroup }.distinct().sorted()
        val accessories = listOf("ALL") + AccessoryCatalog.ALL

        val searchRow = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val searchBox = makeInput("Search movements...", searchQuery).apply {
            layoutParams = LinearLayout.LayoutParams(
                0,
                dp(42),
                1f
            ).apply { marginEnd = dp(8) }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    searchQuery = s?.toString().orEmpty()
                    renderExerciseListOnly()
                }
            })
        }
        val diceBtn = makePillButton("🎲", active = true) {
            val currentUi = repo.uiStateFlow.value
            val q = searchQuery.trim().lowercase()
            val pool = currentUi.exercises.filter { ex ->
                (selectedMuscle == "ALL" || ex.muscleGroup == selectedMuscle) &&
                    (selectedAccessory == "ALL" || ex.accessory == selectedAccessory) &&
                    (q.isEmpty() || ex.name.lowercase().contains(q) || ex.muscleGroup.lowercase().contains(q))
            }.ifEmpty { currentUi.exercises }
            if (pool.isNotEmpty()) {
                val currentId = currentUi.activeExercise?.id
                val candidates = pool.filter { it.id != currentId }.ifEmpty { pool }
                val picked = candidates.random()
                repo.selectFreeExercise(picked)
                dismiss()
            }
        }.apply {
            textSize = 18f
            contentDescription = "Random workout"
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(42))
        }
        searchRow.addView(searchBox)
        searchRow.addView(diceBtn)
        contentContainer.addView(searchRow)

        // Scrolls like the muscle row so the accessory chips never clip on a narrow dialog.
        val accScroll = HorizontalScrollView(requireContext()).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val accRow = LinearLayout(requireContext()).apply { orientation = LinearLayout.HORIZONTAL }
        accessories.forEach { acc ->
            accRow.addView(makePillButton(AccessoryCatalog.label(acc), active = selectedAccessory == acc, mono = true) {
                selectedAccessory = acc
                renderContent()
            }.apply {
                textSize = 10.5f
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(32)
                ).apply { marginEnd = dp(6) }
            })
        }
        accScroll.addView(accRow)
        contentContainer.addView(accScroll)

        val muscleScroll = HorizontalScrollView(requireContext()).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        val muscleRow = LinearLayout(requireContext()).apply { orientation = LinearLayout.HORIZONTAL }
        allMuscles.forEach { m ->
            muscleRow.addView(makePillButton(m, active = selectedMuscle == m) {
                selectedMuscle = m
                renderContent()
            }.apply {
                textSize = 11f
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(32)
                ).apply { marginEnd = dp(6) }
            })
        }
        muscleScroll.addView(muscleRow)
        contentContainer.addView(muscleScroll)

        val listHost = LinearLayout(requireContext()).apply {
            tag = "exercise_list_host"
            orientation = LinearLayout.VERTICAL
        }
        contentContainer.addView(listHost)
        populateExerciseGroups(listHost, d)
    }

    private fun renderExerciseListOnly() {
        val host = contentContainer.findViewWithTag<LinearLayout>("exercise_list_host") ?: return
        host.removeAllViews()
        populateExerciseGroups(host, resources.displayMetrics.density)
    }

    private fun populateExerciseGroups(host: LinearLayout, d: Float) {
        val ui = repo.uiStateFlow.value
        val p = palette
        val q = searchQuery.trim().lowercase()
        val prByEx = ui.prs.associateBy { it.exerciseId }

        val filtered = ui.exercises.filter { ex ->
            (selectedMuscle == "ALL" || ex.muscleGroup.equals(selectedMuscle, ignoreCase = true)) &&
                (selectedAccessory == "ALL" || ex.accessory.equals(selectedAccessory, ignoreCase = true)) &&
                (q.isEmpty() || ex.name.lowercase().contains(q) || ex.muscleGroup.lowercase().contains(q))
        }

        val grouped = filtered.groupBy { it.muscleGroup }.toSortedMap()
        val forceExpand = q.isNotEmpty() || selectedMuscle != "ALL" || selectedAccessory != "ALL"

        if (grouped.isEmpty()) {
            host.addView(TextView(requireContext()).apply {
                text = "No matching exercises."
                setTextColor(p.textMuted)
                setPadding(dp(8), dp(16), dp(8), dp(16))
            })
            return
        }

        grouped.forEach { (muscle, list) ->
            val isExpanded = forceExpand || expandedGroups.contains(muscle) || grouped.size == 1
            val header = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = p.elevatedPillDrawable(d, 10f)
                setPadding(dp(12), dp(9), dp(12), dp(9))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (expandedGroups.contains(muscle)) expandedGroups.remove(muscle)
                    else expandedGroups.add(muscle)
                    renderExerciseListOnly()
                }
                addView(TextView(requireContext()).apply {
                    text = "$muscle (${list.size})"
                    textSize = 13f
                    typeface = SwonalFonts.interBold(requireContext())
                    setTextColor(p.textPrimary)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(TextView(requireContext()).apply {
                    text = if (isExpanded) "▾" else "▸"
                    textSize = 14f
                    setTextColor(p.accentInk)
                })
            }
            host.addView(header)

            if (isExpanded) {
                list.chunked(2).forEach { pair ->
                    val row = LinearLayout(requireContext()).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(6) }
                    }
                    pair.forEachIndexed { idx, ex ->
                        row.addView(buildExerciseTile(ex, prByEx[ex.id]?.oneRepMaxEst, ui.activeUnit, d).apply {
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                                if (idx == 0 && pair.size == 2) marginEnd = dp(6)
                            }
                        })
                    }
                    if (pair.size == 1) {
                        // MATCH_PARENT filler keeps a lone tile visible (see renderRoutinesTab).
                        row.addView(Space(requireContext()).apply {
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                        })
                    }
                    host.addView(row)
                }
            }
        }
    }

    private fun buildExerciseTile(ex: Exercise, oneRmLb: Double?, unit: String, d: Float): LinearLayout {
        val p = palette
        return LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            background = p.elevatedPillDrawable(d, 12f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                repo.selectFreeExercise(ex)
                dismiss()
            }

            addView(TextView(requireContext()).apply {
                text = ex.name
                textSize = 13f
                typeface = SwonalFonts.interBold(requireContext())
                setTextColor(p.textPrimary)
            })

            val metaText = buildString {
                append("${ex.accessory} • ${ArmPositionSets.targetCoords(ex)}")
                if (oneRmLb != null && oneRmLb > 0) {
                    append(" • 1RM ${Units.formatCompactWeight(oneRmLb, unit)} $unit")
                }
            }
            addView(TextView(requireContext()).apply {
                text = metaText
                textSize = 10.5f
                typeface = SwonalFonts.monoBold(requireContext())
                fontFeatureSettings = "tnum"
                setTextColor(p.accentInk)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
            })
        }
    }
}
