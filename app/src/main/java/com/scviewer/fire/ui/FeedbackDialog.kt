package com.scviewer.fire.ui

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Toast
import com.scviewer.fire.work.TelemetryManager

/**
 * Dialog condiviso "Segnala un problema / Suggerisci una funzione".
 * Invia la segnalazione a PostHog come evento `feedback_report`
 * (feedback_type: bug|feature, message).
 */
object FeedbackDialog {

    private const val ID_BUG = 1001
    private const val ID_FEATURE = 1002

    fun show(context: Context) {
        val pad = (16 * context.resources.displayMetrics.density).toInt()
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad / 2)
        }
        val group = RadioGroup(context)
        val rbBug = RadioButton(context).apply {
            id = ID_BUG
            text = "Segnala un problema"
            isChecked = true
        }
        val rbIdea = RadioButton(context).apply {
            id = ID_FEATURE
            text = "Suggerisci una funzione"
        }
        group.addView(rbBug)
        group.addView(rbIdea)
        box.addView(group)
        val input = EditText(context).apply {
            hint = "Descrivi il problema o l'idea…"
            minLines = 4
            maxLines = 8
            setInputType(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE)
        }
        box.addView(input)
        AlertDialog.Builder(context)
            .setTitle("Segnala o suggerisci")
            .setView(box)
            .setNegativeButton("Annulla", null)
            .setPositiveButton("Invia") { _, _ ->
                val msg = input.text?.toString().orEmpty().trim()
                if (msg.isBlank()) {
                    Toast.makeText(context, "Scrivi un messaggio", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val kind = if (group.checkedRadioButtonId == ID_FEATURE) "feature" else "bug"
                val sent = TelemetryManager.reportFeedback(context, kind, msg)
                Toast.makeText(
                    context,
                    if (sent) "Grazie! Segnalazione inviata"
                    else "Telemetria non configurata in questa build",
                    Toast.LENGTH_LONG
                ).show()
            }
            .show()
    }
}
