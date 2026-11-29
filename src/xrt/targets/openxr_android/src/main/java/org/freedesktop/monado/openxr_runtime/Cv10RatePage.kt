// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.openxr_runtime

import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.view.Display
import org.freedesktop.monado.auxiliary.Cv10RefreshLease as Lease
import org.freedesktop.monado.auxiliary.MonadoView
import org.freedesktop.monado.openxr_runtime.R.string as S
import rikka.shizuku.Shizuku
import kotlin.math.abs

internal class Cv10RatePage(private val activity: Cv10HomeActivity, private val redraw: ()->Unit) {
    private val prefs=activity.getSharedPreferences(Lease.PREFS,Context.MODE_PRIVATE)
    private val listener=SharedPreferences.OnSharedPreferenceChangeListener { _,_ -> activity.runOnUiThread(redraw) }
    private var next: (() -> Unit)? = null
    private var afterSetup: (() -> Unit)? = null
    private val permission = Shizuku.OnRequestPermissionResultListener { code,result ->
        if (code==9162) {
            val action=next; next=null
            if (result==PackageManager.PERMISSION_GRANTED) action?.invoke()
            else if (action != null) android.widget.Toast.makeText(activity,S.desk_shhelp,
                android.widget.Toast.LENGTH_LONG).show()
        }
    }
    init { prefs.registerOnSharedPreferenceChangeListener(listener); Shizuku.addRequestPermissionResultListener(permission) }
    fun close() { prefs.unregisterOnSharedPreferenceChangeListener(listener); Shizuku.removeRequestPermissionResultListener(permission) }
    private fun setup() {
        val intent=activity.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        if (intent != null) {
            try { activity.startActivity(intent); return }
            catch (_: android.content.ActivityNotFoundException) { }
        }
        activity.link("https://shizuku.rikka.app/download/")
    }
    fun runAuthorized(action: ()->Unit) {
        try {
            if (Shizuku.pingBinder() && Shizuku.getVersion()>=13 && Shizuku.getUid()==2000) {
                if (Shizuku.checkSelfPermission()==PackageManager.PERMISSION_GRANTED) {
                    afterSetup = null
                    action()
                    return
                }
                if (!Shizuku.shouldShowRequestPermissionRationale()) {
                    afterSetup = null
                    next = action
                    Shizuku.requestPermission(9162)
                    return
                }
            }
        } catch (_: RuntimeException) { }
        afterSetup = action
        setup()
    }

    fun resume() {
        val action = afterSetup ?: return
        try {
            if (!Shizuku.pingBinder() || Shizuku.getVersion()<13 || Shizuku.getUid()!=2000) return
            if (Shizuku.checkSelfPermission()==PackageManager.PERMISSION_GRANTED) {
                afterSetup = null
                action()
            }
            else if (!Shizuku.shouldShowRequestPermissionRationale()) {
                afterSetup = null
                next = action
                Shizuku.requestPermission(9162)
            }
        } catch (_: RuntimeException) { }
    }

    fun enablePersistentFromSetup(): Boolean {
        val lease = Lease.get(activity)
        if (!lease.canEnablePersistent() || prefs.getString(Lease.MANUAL, "") == Lease.RESTORING) return false
        lease.setManual(true)
        return true
    }

    fun summary(): String {
        val mode = when {
            prefs.getString(Lease.TRIAL,"") == "testing" -> S.desk_running
            prefs.getString(Lease.MANUAL,"") == Lease.RESTORING -> S.desk_pending
            prefs.getString(Lease.MANUAL,"") == Lease.HELD -> S.desk_hold
            !prefs.getString(Lease.MANUAL,"").isNullOrEmpty() -> S.desk_rate_applying
            prefs.getBoolean(Lease.ENABLED,false) -> S.desk_session
            prefs.getBoolean(Lease.PENDING,false) -> S.desk_pending
            else -> S.desk_auto
        }
        return activity.getString(mode)
    }

    fun choose() {
        val readings = mutableListOf<String>()
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        content({ readings.add(it) }, { title, action -> labels.add(title); actions.add(action) })
        val list = android.widget.LinearLayout(activity).apply { orientation = android.widget.LinearLayout.VERTICAL }
        val pad = (20 * activity.resources.displayMetrics.density).toInt()
        list.setPadding(pad,pad / 2,pad,pad)
        val scroll = android.widget.ScrollView(activity).apply { addView(list) }
        val dialog = AlertDialog.Builder(activity).setTitle(S.desk_refresh).setView(scroll)
            .setNegativeButton(android.R.string.cancel,null).create()
        list.addView(android.widget.TextView(activity).apply { text = readings.joinToString("\n") })
        labels.forEachIndexed { index, title ->
            list.addView(android.widget.Button(activity).apply {
                text = title; isAllCaps = false; setOnClickListener { dialog.dismiss(); actions[index]() }
            })
        }
        dialog.show()
    }

    private fun content(line:(String)->Unit, button:(String,()->Unit)->Unit) {
        fun label(r:Int) = activity.getString(r)
        val phone=activity.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY) ?: return
        val mode=phone.mode
        line(label(S.desk_phonemode)+" · "+mode.refreshRate.toString()+" Hz")
        line(label(S.desk_panel)+" · "+(MonadoView.findCv10(activity)?.mode?.refreshRate?.let { "$it Hz" } ?: label(S.desk_absent)))
        val rates=phone.supportedModes.filter { it.physicalWidth==mode.physicalWidth && it.physicalHeight==mode.physicalHeight && it.refreshRate>60.5f }
            .map { it.refreshRate }.distinct().sortedDescending()
        val manual=prefs.getString(Lease.MANUAL,"").orEmpty()
        val trial=prefs.getString(Lease.TRIAL,"")
        val enabled=prefs.getBoolean(Lease.ENABLED,false)
        val rate=prefs.getString(Lease.RATE_CHOICE,"120.0")!!
        val pending=prefs.getBoolean(Lease.PENDING,false)
        val active=manual.isNotEmpty() || enabled || pending
        line(summary())
        if (rates.isNotEmpty() && Lease.supportedPhone(activity)) line(label(S.desk_rate_scope))
        if (active && trial!="testing") button(label(S.desk_restore)) {
            prefs.edit().putBoolean(Lease.ENABLED,false).apply()
            Lease.get(activity).setManual(false)
            if (manual.isNotEmpty() || prefs.getBoolean(Lease.PENDING,false)) runAuthorized { Lease.recoverFromHome(activity) }
        }
        if (!active && trial!="testing" && rates.isNotEmpty() && Lease.supportedPhone(activity)) {
            val verified=(Lease.knownPhone() && rate=="120.0" || prefs.getString(Lease.VERIFIED,"")==Lease.configuration(activity,rate)) &&
                rates.any { abs(it-rate.toFloat())<.6f }
            line(label(S.desk_trialhint))
            if (trial=="failed") line(label(S.desk_failed))
            if (verified) {
                line(label(S.desk_verified)+" · "+rate+" Hz")
                button(label(S.desk_session)) { runAuthorized { prefs.edit().putBoolean(Lease.ENABLED,true).apply() } }
                button(label(S.desk_hold)) { AlertDialog.Builder(activity).setMessage(S.desk_restorehelp)
                    .setNegativeButton(android.R.string.cancel,null).setPositiveButton(android.R.string.ok) { _,_-> runAuthorized { Lease.get(activity).setManual(true) } }.show() }
            }
            button(label(S.desk_trial)) {
                val choices=rates.map { "$it Hz" }.toTypedArray()
                AlertDialog.Builder(activity).setTitle(S.desk_trial).setItems(choices) { _,i ->
                    runAuthorized { Lease.get(activity).trial(rates[i].toString()) }
                }.show()
            }
            button(label(S.desk_shizuku),::setup)
        } else if (rates.isEmpty() || !Lease.supportedPhone(activity)) line(label(S.desk_notsupported))
        button(label(S.desk_system),activity::displaySettings)
    }
}
