// SPDX-License-Identifier: BSL-1.0

package org.freedesktop.monado.openxr_runtime

import android.app.Activity
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog

internal fun showCv10AimSettings(activity: Activity) {
    val preferences = Cv10SimulationSettings.preferences(activity)
    val padding = (24 * activity.resources.displayMetrics.density).toInt()
    val content = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(padding, padding / 2, padding, 0)
        addView(TextView(activity).apply { setText(R.string.cv10_aim_pitch_description) })
    }

    fun addField(label: Int, key: String): EditText {
        val field = EditText(activity).apply {
            id = View.generateViewId()
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED or
                InputType.TYPE_NUMBER_FLAG_DECIMAL
            setSingleLine()
            setText(Cv10SimulationSettings.aimPitch(preferences, key).toString())
        }
        content.addView(TextView(activity).apply {
            setText(label)
            labelFor = field.id
        })
        content.addView(field)
        return field
    }

    val cf20 = addField(R.string.cv10_aim_pitch_cf20, Cv10SimulationSettings.CF20_AIM_PITCH)
    val phone = addField(R.string.cv10_aim_pitch_phone, Cv10SimulationSettings.PHONE_AIM_PITCH)
    val dialog = AlertDialog.Builder(activity)
        .setTitle(R.string.cv10_aim_pitch_title)
        .setView(ScrollView(activity).apply { addView(content) })
        .setNegativeButton(android.R.string.cancel, null)
        .setPositiveButton(android.R.string.ok, null)
        .show()
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        fun read(field: EditText): Float? {
            val degrees = field.text.toString().trim().replace(',', '.').toFloatOrNull()
            if (degrees != null && Cv10SimulationSettings.validAimPitch(degrees)) return degrees
            field.error = activity.getString(R.string.cv10_aim_pitch_error)
            return null
        }
        val cf20Pitch = read(cf20)
        val phonePitch = read(phone)
        if (cf20Pitch == null || phonePitch == null) return@setOnClickListener
        preferences.edit()
            .putFloat(Cv10SimulationSettings.CF20_AIM_PITCH, cf20Pitch)
            .putFloat(Cv10SimulationSettings.PHONE_AIM_PITCH, phonePitch)
            .apply()
        dialog.dismiss()
    }
}
