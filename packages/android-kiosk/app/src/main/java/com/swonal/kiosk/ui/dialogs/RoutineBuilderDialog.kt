package com.swonal.kiosk.ui.dialogs

import android.app.AlertDialog
import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.swonal.kiosk.R
import com.swonal.kiosk.model.Accessories
import com.swonal.kiosk.model.AutoAdjust
import com.swonal.kiosk.model.RestTimerSettings
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.theme.SwonalFonts
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID

/**
 * Native Kiosk Routine Builder Dialog (100% offline-first):
 * - Create, Edit, and Delete custom multi-block routines (Straight Set / Superset / Circuit)
 * - 7-day schedule pills, exercise selector with muscle filter, sets/reps/weight/mode controls
 * - Per-exercise accessory pick (Handles / Bar / Rope), or "Default" to follow the lifter's setting
 */
class RoutineBuilderDialog : BaseSwonalDialog() {

    override val maxDialogWidthDp: Int = 660

    var onSaved: (() -> Unit)? = null

    private data class DraftItem(
        var exerciseId: String,
        var sets: Int = 3,
        var targetReps: Int = 10,
        var targetWeightDisplay: Double = 45.0,
        var mode: String = "standard",
        var modifierPct: Int = 0,
        /** HANDLES / BAR / ROPE, or null to follow the lifter's default (then the exercise's own). */
        var accessory: String? = null,
        var autoWeight: Boolean = false
    )

    private data class DraftBlock(
        var blockType: String = "STRAIGHT_SET",
        var restSeconds: Int = 60,
        val items: MutableList<DraftItem> = mutableListOf()
    )

    private var editingTemplateId: String? = null
    private var draftName: String = ""
    private var draftDescription: String = ""
    private val selectedDays = mutableSetOf<Int>()
    private val draftBlocks = mutableListOf<DraftBlock>()

    /**
     * The unit the drafts' weights are in: the active unit when the builder opened (the same unit
     * [saveRoutine] gets). The step labels and the keypad use it, so a lifter switch from the
     * Companion mid-edit doesn't relabel the drafts in another unit.
     */
    private var draftUnit = "LB"

    /**
     * Identifies this instance's drafts to the step keypad. Not saved: a recreated builder rebuilds its
     * drafts, gets a new token, and so refuses (and closes) a keypad opened for the old drafts.
     */
    internal val draftToken: String = UUID.randomUUID().toString()

    /** Set once [closeWithLibraryForWeight] has run, so a second call doesn't toast again. */
    private var closedForWeight = false

    private lateinit var blocksContainer: LinearLayout
    private lateinit var scheduleContainer: LinearLayout

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val ui = repo.uiStateFlow.value
        val unit = ui.activeUnit
        draftUnit = unit
        editingTemplateId = arguments?.getString(ARG_TEMPLATE_ID)?.takeIf { it.isNotBlank() }
        val existing = editingTemplateId?.let { tid -> ui.templates.firstOrNull { it.id == tid } }

        if (existing != null && draftBlocks.isEmpty()) {
            draftName = existing.name
            draftDescription = existing.description.orEmpty()
            selectedDays.addAll(existing.scheduleDays)
            val parsed = existing.blocks.ifEmpty {
                runCatching { SwonalJson.decodeFromString<List<WorkoutBlock>>(existing.blocksJson) }.getOrDefault(emptyList())
            }
            parsed.forEach { blk ->
                draftBlocks += DraftBlock(
                    blockType = blk.blockType,
                    restSeconds = blk.restSeconds,
                    items = blk.items.map { item ->
                        DraftItem(
                            exerciseId = item.exerciseId,
                            sets = item.sets,
                            targetReps = item.targetReps,
                            targetWeightDisplay = Units.formatDisplayWeight(item.targetWeightLb, unit),
                            mode = item.mode,
                            modifierPct = item.modifierPct,
                            accessory = Accessories.normalize(item.accessory),
                            autoWeight = item.autoWeight
                        )
                    }.toMutableList()
                )
            }
        }
        if (draftBlocks.isEmpty()) {
            val firstEx = ui.exercises.firstOrNull()?.id.orEmpty()
            draftBlocks += DraftBlock(
                blockType = "STRAIGHT_SET",
                restSeconds = repo.uiStateFlow.value.restTimerPrefs.defaultSec,
                items = if (firstEx.isNotEmpty()) {
                    mutableListOf(
                        DraftItem(
                            exerciseId = firstEx,
                            targetWeightDisplay = Units.formatDisplayWeight(
                                repo.uiStateFlow.value.weightLimits.clamp(AutoAdjust.FIXED_DEFAULT_WEIGHT_LB), unit
                            ),
                            autoWeight = repo.uiStateFlow.value.autoAdjustWeights
                        )
                    )
                } else {
                    mutableListOf()
                }
            )
        }

        val root = createCardRoot(18)
        root.addView(createDialogHeader(if (existing != null) "Edit Routine" else "New Routine"))

        val body = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }

        body.addView(makeSectionLabel("Routine Details"))
        val nameInput = makeInput("Routine Name (e.g. Push Power)", draftName).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)).apply {
                bottomMargin = dp(8)
            }
            addTextChangedListener(simpleWatcher { draftName = it })
        }
        val descInput = makeInput("Notes / Focus (optional)", draftDescription).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)).apply {
                bottomMargin = dp(8)
            }
            addTextChangedListener(simpleWatcher { draftDescription = it })
        }
        body.addView(nameInput)
        body.addView(descInput)

        body.addView(makeSectionLabel("Weekly Schedule"))
        scheduleContainer = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        }
        body.addView(scheduleContainer)
        renderScheduleRow()

        val blockHeader = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            }
        }
        blockHeader.addView(TextView(requireContext()).apply {
            text = "WORKOUT BLOCKS (${unit})"
            textSize = 11f
            letterSpacing = 0.08f
            typeface = SwonalFonts.interExtraBold(requireContext())
            setTextColor(palette.textMuted)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        blockHeader.addView(makePillButton("+ Add Block", active = true) {
            val defaultEx = repo.uiStateFlow.value.exercises.firstOrNull()?.id.orEmpty()
            draftBlocks += DraftBlock(
                blockType = "STRAIGHT_SET",
                restSeconds = repo.uiStateFlow.value.restTimerPrefs.defaultSec,
                items = if (defaultEx.isNotEmpty()) {
                    mutableListOf(
                        DraftItem(
                            exerciseId = defaultEx,
                            targetWeightDisplay = Units.formatDisplayWeight(
                                repo.uiStateFlow.value.weightLimits.clamp(AutoAdjust.FIXED_DEFAULT_WEIGHT_LB), unit
                            ),
                            autoWeight = repo.uiStateFlow.value.autoAdjustWeights
                        )
                    )
                } else {
                    mutableListOf()
                }
            )
            renderBlocks()
        }.apply {
            textSize = 11.5f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34))
        })
        body.addView(blockHeader)

        blocksContainer = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
        body.addView(blocksContainer)
        renderBlocks()

        root.addView(wrapScrollable(body, 480))

        val footer = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            }
        }
        if (existing != null) {
            footer.addView(makePillButton("Delete") {
                AlertDialog.Builder(requireContext())
                    .setTitle("Delete '${existing.name}'?")
                    .setMessage("This removes the saved routine from your library. To only hide it from the list, use Archive in the Workout Library instead.")
                    .setPositiveButton("Delete") { _, _ ->
                        viewLifecycleOwner.lifecycleScope.launch {
                            repo.localEngine.deleteTemplate(existing.id)
                            repo.refreshAppState()
                            repo.notifyDirtySync()
                            onSaved?.invoke()
                            dismiss()
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }.apply {
                setTextColor(palette.criticalText)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42)).apply {
                    marginEnd = dp(8)
                }
            })
        }
        footer.addView(makeAccentButton(if (existing != null) "Save Changes" else "Create Routine") {
            saveRoutine(unit)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f)
        })
        root.addView(footer)

        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // The step keypad is a child dialog; its result is applied while this view lives.
        childFragmentManager.setFragmentResultListener(RoutineStepKeypadDialog.REQUEST_KEY, viewLifecycleOwner) { _, result ->
            applyKeypadResult(result)
        }
    }

    private fun renderScheduleRow() {
        val p = palette
        val d = resources.displayMetrics.density
        val labels = listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")
        scheduleContainer.removeAllViews()
        labels.forEachIndexed { dayIdx, label ->
            val active = dayIdx in selectedDays
            scheduleContainer.addView(TextView(requireContext()).apply {
                text = label
                textSize = 11f
                gravity = Gravity.CENTER
                typeface = SwonalFonts.monoBold(requireContext())
                setTextColor(if (active) p.accentTextColor else p.textMuted)
                background = if (active) p.accentPillDrawable(d, 8f) else p.elevatedPillDrawable(d, 8f)
                layoutParams = LinearLayout.LayoutParams(0, dp(32), 1f).apply {
                    if (dayIdx < labels.lastIndex) marginEnd = dp(4)
                }
                setOnClickListener {
                    if (active) selectedDays.remove(dayIdx) else selectedDays.add(dayIdx)
                    renderScheduleRow()
                }
            })
        }
    }

    private fun renderBlocks() {
        if (!isAdded) return
        val p = palette
        val d = resources.displayMetrics.density
        val ui = repo.uiStateFlow.value
        val unit = draftUnit
        val exMap = ui.exercises.associateBy { it.id }

        blocksContainer.removeAllViews()
        draftBlocks.forEachIndexed { bIdx, blk ->
            val card = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.VERTICAL
                background = p.elevatedPillDrawable(d, 12f, interactive = false)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
            }

            val topRow = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
            }
            topRow.addView(TextView(requireContext()).apply {
                text = "Block ${bIdx + 1}"
                textSize = 12.5f
                typeface = SwonalFonts.interBold(requireContext())
                setTextColor(p.textPrimary)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            val blockTypes = listOf("STRAIGHT_SET", "SUPERSET", "CIRCUIT")
            topRow.addView(makePillButton(blk.blockType.replace('_', ' '), mono = true) {
                val cur = blockTypes.indexOf(blk.blockType)
                blk.blockType = blockTypes[(cur + 1) % blockTypes.size]
                renderBlocks()
            }.apply {
                textSize = 10.5f
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply {
                    marginEnd = dp(6)
                }
            })
            topRow.addView(makePillButton(RestTimerSettings.builderLabel(blk.restSeconds), mono = true) {
                // Off (0) / 30 / 45 / 60 / 75 / 90 / 120 / 180, then back to Off
                blk.restSeconds = RestTimerSettings.nextBuilderRest(blk.restSeconds)
                renderBlocks()
            }.apply {
                textSize = 10.5f
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply {
                    marginEnd = dp(6)
                }
            })
            topRow.addView(makePillButton("Copy", mono = true) {
                duplicateBlock(bIdx)
            }.apply {
                textSize = 10.5f
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply {
                    if (draftBlocks.size > 1) marginEnd = dp(6)
                }
            })
            if (draftBlocks.size > 1) {
                topRow.addView(makePillButton("✕") {
                    draftBlocks.removeAt(bIdx)
                    renderBlocks()
                }.apply {
                    textSize = 11f
                    setTextColor(p.criticalText)
                    layoutParams = LinearLayout.LayoutParams(dp(32), dp(30))
                })
            }
            card.addView(topRow)

            blk.items.forEachIndexed { iIdx, item ->
                val exName = exMap[item.exerciseId]?.name ?: "Pick Exercise"
                val itemRow = LinearLayout(requireContext()).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(8), dp(6), dp(8), dp(8))
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(6)
                    }
                }

                val nameRow = LinearLayout(requireContext()).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(4)
                    }
                }
                nameRow.addView(makePillButton(exName) {
                    pickExercise { chosenId ->
                        item.exerciseId = chosenId
                        renderBlocks()
                    }
                }.apply {
                    textSize = 12f
                    layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f).apply { marginEnd = dp(6) }
                })
                val itemEx = exMap[item.exerciseId]
                // Bodyweight moves take no attachment, so they get no picker (unless one was already saved).
                if (itemEx != null && (!itemEx.accessory.equals(Accessories.BODYWEIGHT, ignoreCase = true) || item.accessory != null)) {
                    nameRow.addView(makeAccessoryPill(item, itemEx.accessory, routineOwnerDefault()).apply {
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)).apply {
                            if (blk.items.size > 1) marginEnd = dp(6)
                        }
                    })
                }
                if (blk.items.size > 1) {
                    nameRow.addView(makePillButton("Remove") {
                        blk.items.removeAt(iIdx)
                        renderBlocks()
                    }.apply {
                        textSize = 10.5f
                        setTextColor(p.criticalText)
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34))
                    })
                }
                itemRow.addView(nameRow)

                // Sets, reps and weight open a keypad; mode and % cycle on each tap. All 48dp tall, the
                // kiosk's touch-target minimum.
                val paramHeight = dp(48)
                val paramsRow = LinearLayout(requireContext()).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                paramsRow.addView(makeStepperButton("${item.sets} sets", typeNumberDescription("Sets", "${item.sets}")) {
                    openStepKeypad(bIdx, iIdx, item, RoutineStepField.SETS, exName)
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(0, paramHeight, 1f).apply { marginEnd = dp(4) }
                })
                paramsRow.addView(makeStepperButton("${item.targetReps} reps", typeNumberDescription("Reps", "${item.targetReps}")) {
                    openStepKeypad(bIdx, iIdx, item, RoutineStepField.REPS, exName)
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(0, paramHeight, 1f).apply { marginEnd = dp(4) }
                })
                val weightLabel =
                    if (item.autoWeight) "AUTO" else "${RoutineStepKeypad.formatDisplay(item.targetWeightDisplay)} $unit"
                paramsRow.addView(makeStepperButton(weightLabel, typeNumberDescription("Weight", weightLabel)) {
                    openStepKeypad(bIdx, iIdx, item, RoutineStepField.WEIGHT, exName)
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(0, paramHeight, 1.2f).apply { marginEnd = dp(4) }
                })
                val baseModes = listOf("standard", "chains", "eccentric", "spotter", "burnout", "smart_flex")
                val modes = if (ui.experimentalModesEnabled) {
                    baseModes + listOf(
                        "bell_eccentric",
                        "reverse_chains_eccentric",
                        "chains_eccentric",
                        "quadratic_eccentric",
                        "perturbation",
                        "reverse_chains",
                        "eccentric_reduction"
                    )
                } else {
                    baseModes
                }
                val modeLower = item.mode.lowercase(Locale.US)
                val supportsModifierPct = Units.modeSupportsModifier(modeLower)
                paramsRow.addView(makeStepperButton(item.mode.replace('_', ' ').uppercase(Locale.US)) {
                    val curIdx = modes.indexOf(modeLower)
                    val nextIdx = if (curIdx < 0) 0 else (curIdx + 1) % modes.size
                    val nextMode = modes[nextIdx]
                    item.mode = nextMode
                    if (Units.modeSupportsModifier(nextMode)) {
                        if (item.modifierPct <= 0) item.modifierPct = Units.dynamicModeDefaultPct(nextMode)
                    } else {
                        item.modifierPct = 0
                    }
                    renderBlocks()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(0, paramHeight, 1.2f).apply {
                        if (supportsModifierPct) marginEnd = dp(4)
                    }
                })
                if (supportsModifierPct) {
                    paramsRow.addView(makeStepperButton("+${item.modifierPct}%") {
                        val pctSteps = listOf(10, 15, 20, 25, 30, 35, 40, 50)
                        item.modifierPct = pctSteps.firstOrNull { it > item.modifierPct } ?: pctSteps.first()
                        renderBlocks()
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(0, paramHeight, 0.9f)
                    })
                }
                itemRow.addView(paramsRow)
                card.addView(itemRow)
            }

            card.addView(makePillButton("+ Add Exercise to Block") {
                val defaultEx = ui.exercises.firstOrNull()?.id.orEmpty()
                if (defaultEx.isNotEmpty()) {
                    pickExercise { chosenId ->
                        blk.items += DraftItem(
                            exerciseId = chosenId,
                            targetWeightDisplay = Units.formatDisplayWeight(
                                repo.uiStateFlow.value.weightLimits.clamp(AutoAdjust.FIXED_DEFAULT_WEIGHT_LB), unit
                            ),
                            autoWeight = repo.uiStateFlow.value.autoAdjustWeights
                        )
                        renderBlocks()
                    }
                }
            }.apply {
                textSize = 11f
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(32)).apply {
                    topMargin = dp(2)
                }
            })

            blocksContainer.addView(card)
        }
    }

    /** Inserts a deep copy of the block directly below the original, so it can be tweaked in place. */
    private fun duplicateBlock(bIdx: Int) {
        val src = draftBlocks.getOrNull(bIdx) ?: return
        draftBlocks.add(
            bIdx + 1,
            src.copy(items = src.items.map { it.copy() }.toMutableList())
        )
        renderBlocks()
        Toast.makeText(requireContext(), "Copied as Block ${bIdx + 2}", Toast.LENGTH_SHORT).show()
    }

    private fun makeStepperButton(label: String, description: String? = null, onClick: () -> Unit): TextView =
        makePillButton(label, mono = true, onClick = onClick).apply {
            textSize = 10.5f
            if (description != null) contentDescription = description
        }

    /** Spoken label of a step button that opens the keypad, e.g. "Sets: 3. Tap to type a number." */
    private fun typeNumberDescription(name: String, value: String): String = "$name: $value. Tap to type a number."

    /**
     * Opens the keypad for [field] of the step [item] (block [bIdx], position [iIdx]). Not while weight
     * is engaged (the keypad would cover WEIGHT OFF), and only one at a time.
     */
    private fun openStepKeypad(bIdx: Int, iIdx: Int, item: DraftItem, field: RoutineStepField, exerciseName: String) {
        if (!isAdded) return
        if (repo.isWeightCurrentlyEngaged()) {
            Toast.makeText(requireContext(), RoutineStepKeypad.weightOnMessage(field), Toast.LENGTH_SHORT).show()
            return
        }
        val fm = childFragmentManager
        if (fm.isStateSaved || fm.findFragmentByTag(RoutineStepKeypadDialog.TAG) != null) return
        RoutineStepKeypadDialog.newInstance(
            draftToken = draftToken,
            field = field,
            blockIndex = bIdx,
            itemIndex = iIdx,
            exerciseId = item.exerciseId,
            exerciseName = exerciseName,
            unit = draftUnit,
            value = when (field) {
                RoutineStepField.WEIGHT -> item.targetWeightDisplay
                RoutineStepField.SETS -> item.sets.toDouble()
                RoutineStepField.REPS -> item.targetReps.toDouble()
            },
            auto = item.autoWeight,
            offerAuto = repo.uiStateFlow.value.autoAdjustWeights
        ).showNow(fm, RoutineStepKeypadDialog.TAG)
    }

    /**
     * Puts a keypad value into the step it was opened for. Refused (and the lifter told) if it was
     * opened for drafts this builder no longer has ([draftToken]), that step is gone, now holds another
     * exercise, or the drafts are in another unit than the value.
     */
    private fun applyKeypadResult(bundle: Bundle) {
        if (!isAdded) return
        val result = RoutineStepKeypadDialog.readResult(bundle) ?: return
        val item = draftBlocks.getOrNull(result.blockIndex)?.items?.getOrNull(result.itemIndex)
        if (!RoutineStepKeypad.isSameDraft(result.draftToken, draftToken) || item == null ||
            item.exerciseId != result.exerciseId || result.unit != draftUnit
        ) {
            Toast.makeText(requireContext(), "That step changed, so the new value wasn't used", Toast.LENGTH_SHORT).show()
            return
        }
        when (result.field) {
            RoutineStepField.SETS -> item.sets = result.value.toInt()
            RoutineStepField.REPS -> item.targetReps = result.value.toInt()
            RoutineStepField.WEIGHT -> if (result.auto) {
                item.autoWeight = true
            } else {
                item.autoWeight = false
                item.targetWeightDisplay = result.value
            }
        }
        renderBlocks()
    }

    /**
     * Weight engaged while the step keypad was open: closes this builder and the Workout Library under
     * it (same fragment manager), so WEIGHT OFF is exposed. Unsaved edits are lost; a toast says so.
     */
    internal fun closeWithLibraryForWeight() {
        if (closedForWeight || !isAdded || isRemoving) return
        closedForWeight = true
        val fm = parentFragmentManager
        val appContext = requireContext().applicationContext
        dismissAllowingStateLoss()
        fm.fragments.filterIsInstance<WorkoutLibraryDialog>()
            .filter { it.isAdded && !it.isRemoving }
            .forEach { it.dismissAllowingStateLoss() }
        Toast.makeText(appContext, "Weight turned on, so the routine builder closed without saving", Toast.LENGTH_LONG).show()
    }

    /**
     * Tapping cycles Default -> HANDLES -> BAR -> ROPE -> Default. "Default" shows what the item will
     * use right now (the lifter's default, else the exercise's own), so the choice is never hidden.
     */
    /**
     * The default a "Default" pick resolves to when this routine runs: its owner's (a routine runs
     * for the lifter it belongs to), or the active lifter's for a new routine, which saves as theirs.
     */
    private fun routineOwnerDefault(): String? {
        val ui = repo.uiStateFlow.value
        val owner = editingTemplateId?.let { tid -> ui.templates.firstOrNull { it.id == tid }?.userId } ?: ui.activeUser?.id
        return owner?.let { ui.preferredAccessories[it] }
    }

    private fun makeAccessoryPill(item: DraftItem, exerciseAccessory: String, userDefault: String?): TextView {
        val picked = Accessories.normalize(item.accessory)
        val label = picked ?: "Default · ${Accessories.resolve(exerciseAccessory, null, userDefault)}"
        return makePillButton(label, active = picked != null, mono = true) {
            item.accessory = Accessories.cycle(item.accessory)
            renderBlocks()
        }.apply {
            textSize = 10.5f
            contentDescription = "Accessory: $label. Tap to change."
        }
    }

    private fun pickExercise(onChosen: (String) -> Unit) {
        val exercises = repo.uiStateFlow.value.exercises
        if (exercises.isEmpty()) return
        val names = exercises.map { "${it.name} (${it.muscleGroup})" }.toTypedArray()
        val builder = AlertDialog.Builder(requireContext())
        var picker: AlertDialog? = null
        builder
            .setCustomTitle(makePickerTitle(builder, "Select Exercise") { picker?.dismiss() })
            .setItems(names) { _, which ->
                exercises.getOrNull(which)?.let { onChosen(it.id) }
            }
        picker = builder.show()
    }

    /**
     * Title row for a system AlertDialog with an X close button on the right.
     * Colors come from the AlertDialog's own theme so the title and X match the
     * dialog's light/dark background.
     */
    private fun makePickerTitle(builder: AlertDialog.Builder, title: String, onClose: () -> Unit): View {
        val ctx = builder.context
        val attrs = ctx.obtainStyledAttributes(
            intArrayOf(android.R.attr.textColorPrimary, android.R.attr.selectableItemBackgroundBorderless)
        )
        val textColor = attrs.getColor(0, Color.BLACK)
        val closeBackground = attrs.getDrawable(1)
        attrs.recycle()

        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), dp(14), dp(12), dp(4))
            addView(TextView(ctx).apply {
                text = title
                textSize = 20f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(textColor)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(ImageView(ctx).apply {
                setImageResource(R.drawable.ic_close)
                setColorFilter(textColor)
                background = closeBackground
                contentDescription = "Close"
                isClickable = true
                isFocusable = true
                setPadding(dp(10), dp(10), dp(10), dp(10))
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
                setOnClickListener { onClose() }
            })
        }
    }

    private fun saveRoutine(unit: String) {
        val cleanName = draftName.trim()
        if (cleanName.isEmpty()) {
            Toast.makeText(requireContext(), "Enter a routine name", Toast.LENGTH_SHORT).show()
            return
        }
        val uid = repo.uiStateFlow.value.activeUser?.id ?: return
        val blocks = draftBlocks.mapNotNull { blk ->
            val validItems = blk.items.filter { it.exerciseId.isNotBlank() }.map { item ->
                WorkoutBlockItem(
                    exerciseId = item.exerciseId,
                    sets = item.sets.coerceIn(1, 20),
                    targetReps = item.targetReps.coerceIn(1, 200),
                    mode = item.mode,
                    modifierPct = Units.routineItemModifierPct(item.mode, item.modifierPct),
                    // AUTO items store 45 lb as the first-time weight for lifters with Auto-Adjust OFF
                    // (and for clients that don't know the flag); converted to canonical lb on save.
                    targetWeightLb = if (item.autoWeight) {
                        Units.formatDisplayWeight(AutoAdjust.FIXED_DEFAULT_WEIGHT_LB, unit, exact = true)
                    } else {
                        item.targetWeightDisplay
                    },
                    accessory = Accessories.normalize(item.accessory),
                    autoWeight = item.autoWeight
                )
            }
            if (validItems.isEmpty()) null else WorkoutBlock(blk.blockType, blk.restSeconds, validItems)
        }
        if (blocks.isEmpty()) {
            Toast.makeText(requireContext(), "Add at least one exercise", Toast.LENGTH_SHORT).show()
            return
        }

        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                val tid = editingTemplateId
                if (tid != null) {
                    repo.localEngine.updateTemplate(
                        templateId = tid,
                        name = cleanName,
                        description = draftDescription.trim().ifEmpty { null },
                        blocks = blocks,
                        unit = unit,
                        scheduleDays = selectedDays.sorted()
                    )
                } else {
                    repo.localEngine.createTemplate(
                        userId = uid,
                        name = cleanName,
                        description = draftDescription.trim().ifEmpty { null },
                        blocks = blocks,
                        unit = unit,
                        scheduleDays = selectedDays.sorted()
                    )
                }
            }.onSuccess {
                repo.refreshAppState()
                repo.notifyDirtySync()
                Toast.makeText(requireContext(), "Routine '$cleanName' saved", Toast.LENGTH_SHORT).show()
                onSaved?.invoke()
                dismiss()
            }.onFailure { err ->
                Toast.makeText(requireContext(), err.message ?: "Failed to save routine", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun simpleWatcher(onUpdate: (String) -> Unit): TextWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) {
            onUpdate(s?.toString().orEmpty())
        }
    }

    companion object {
        private const val ARG_TEMPLATE_ID = "template_id"

        fun newInstance(templateId: String? = null, onSaved: (() -> Unit)? = null): RoutineBuilderDialog {
            return RoutineBuilderDialog().apply {
                this.onSaved = onSaved
                arguments = Bundle().apply {
                    if (!templateId.isNullOrBlank()) putString(ARG_TEMPLATE_ID, templateId)
                }
            }
        }
    }
}
