package com.swonal.kiosk.ui.history

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup

/**
 * Confirms deleting a past set or a whole workout (design §13). The History screen does the delete
 * and then offers Undo. Everything it needs comes from its arguments.
 */
class HistoryDeleteDialog : HistoryModalDialog() {

    override val maxDialogWidthDp: Int = 440

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val args = requireArguments()
        val kind = HistoryEditKind.valueOf(args.getString(ARG_KIND) ?: HistoryEditKind.DELETE_SET.name)
        val root = createCardRoot(22)
        root.addView(createDialogHeader(if (kind == HistoryEditKind.DELETE_WORKOUT) "Delete workout?" else "Delete set?"))
        root.addView(bodyText(args.getString(ARG_DETAIL).orEmpty()).apply {
            setTextColor(palette.textPrimary)
        })
        root.addView(bodyText("Totals, PRs and awards are recalculated. You can undo for a few seconds."))
        root.addView(actionRow("Delete", destructive = true) {
            confirm(Bundle().apply {
                putString(HistoryEditor.KEY_KIND, kind.name)
                putString(HistoryEditor.KEY_ID, args.getString(ARG_ID))
            })
        }.first)
        return root
    }

    companion object {
        const val TAG = "history_delete"
        private const val ARG_KIND = "kind"
        private const val ARG_ID = "id"
        private const val ARG_DETAIL = "detail"

        fun forSet(setId: String, detail: String) = create(HistoryEditKind.DELETE_SET, setId, detail)

        fun forWorkout(sessionId: String, detail: String) = create(HistoryEditKind.DELETE_WORKOUT, sessionId, detail)

        private fun create(kind: HistoryEditKind, id: String, detail: String) = HistoryDeleteDialog().apply {
            arguments = Bundle().apply {
                putString(ARG_KIND, kind.name)
                putString(ARG_ID, id)
                putString(ARG_DETAIL, detail)
            }
        }
    }
}
