// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.openxr_runtime

import android.app.AlertDialog
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.freedesktop.monado.ipc.Cv10GamepadOutput

internal object Cv10PcPairing {
    fun show(activity: Cv10HomeActivity) {
        val panel=LinearLayout(activity).apply { orientation=1; setPadding(40,16,40,8) }
        panel.addView(TextView(activity).apply { setText(R.string.pc_pair_help) })
        val host=EditText(activity).apply { setSingleLine(); setHint(R.string.pc_address) }
        val key=EditText(activity).apply { setSingleLine(); setHint(R.string.pc_key); inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
        panel.addView(host); panel.addView(key)
        val dialog=AlertDialog.Builder(activity).setTitle(R.string.desk_xbridge).setView(panel)
            .setNegativeButton(android.R.string.cancel,null).setPositiveButton(android.R.string.ok,null)
            .setNeutralButton(if (Cv10GamepadOutput.paired(activity)) R.string.pc_forget else R.string.pc_get) { _,_ ->
                if (Cv10GamepadOutput.paired(activity)) Cv10GamepadOutput.forget(activity)
                else activity.link("https://github.com/RayforLoy/Monado_CV10/releases/tag/v"+BuildConfig.VERSION_NAME)
            }.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            try { Cv10GamepadOutput.pair(activity,host.text.toString().trim(),key.text.toString().trim()); dialog.dismiss() }
            catch (_: java.io.IOException) { key.error=activity.getString(R.string.pc_invalid) }
        }
    }
}
