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
    private val permission = Shizuku.OnRequestPermissionResultListener { code,result ->
        if (code==9162) {
            val action=next; next=null
            if (result==PackageManager.PERMISSION_GRANTED) action?.invoke() else activity.message(activity.getString(S.desk_shhelp))
        }
    }
    init { prefs.registerOnSharedPreferenceChangeListener(listener); Shizuku.addRequestPermissionResultListener(permission) }
    fun close() { prefs.unregisterOnSharedPreferenceChangeListener(listener); Shizuku.removeRequestPermissionResultListener(permission) }
    private fun setup() {
        val intent=activity.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        if (intent!=null) activity.startActivity(intent) else activity.link("https://shizuku.rikka.app/download/")
    }
    private fun authorized(action: ()->Unit) {
        try {
            if (Shizuku.pingBinder() && Shizuku.getVersion()>=13 && Shizuku.getUid()==2000) {
                if (Shizuku.checkSelfPermission()==PackageManager.PERMISSION_GRANTED) action()
                else if (!Shizuku.shouldShowRequestPermissionRationale()) { next=action; Shizuku.requestPermission(9162) }
                else setup()
                return
            }
        } catch (_: RuntimeException) { }
        AlertDialog.Builder(activity).setMessage(S.desk_shhelp).setNegativeButton(android.R.string.cancel,null)
            .setPositiveButton(S.desk_shizuku) { _,_-> setup() }.show()
    }
    fun content(line:(String)->Unit, button:(String,()->Unit)->Unit) {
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
        line(label(when { trial=="testing" -> S.desk_running; manual==Lease.RESTORING || pending && !enabled -> S.desk_pending; manual.isNotEmpty() -> S.desk_hold; enabled -> S.desk_session; else -> S.desk_auto }))
        if (active && trial!="testing") button(label(S.desk_restore)) {
            prefs.edit().putBoolean(Lease.ENABLED,false).apply()
            Lease.get(activity).setManual(false)
            if (manual.isNotEmpty() || prefs.getBoolean(Lease.PENDING,false)) authorized { Lease.recoverFromHome(activity) }
        }
        if (!active && trial!="testing" && rates.isNotEmpty() && Lease.supportedPhone(activity)) {
            val verified=(Lease.knownPhone() && rate=="120.0" || prefs.getString(Lease.VERIFIED,"")==Lease.configuration(activity,rate)) &&
                rates.any { abs(it-rate.toFloat())<.6f }
            line(label(S.desk_trialhint))
            if (trial=="failed") line(label(S.desk_failed))
            if (verified) {
                line(label(S.desk_verified)+" · "+rate+" Hz")
                button(label(S.desk_session)) { authorized { prefs.edit().putBoolean(Lease.ENABLED,true).apply() } }
                button(label(S.desk_hold)) { AlertDialog.Builder(activity).setMessage(S.desk_restorehelp)
                    .setNegativeButton(android.R.string.cancel,null).setPositiveButton(android.R.string.ok) { _,_-> authorized { Lease.get(activity).setManual(true) } }.show() }
            }
            button(label(S.desk_trial)) {
                val choices=rates.map { "$it Hz" }.toTypedArray()
                AlertDialog.Builder(activity).setTitle(S.desk_trial).setItems(choices) { _,i ->
                    authorized { Lease.get(activity).trial(rates[i].toString()) }
                }.show()
            }
            button(label(S.desk_shizuku),::setup)
        } else if (rates.isEmpty() || !Lease.supportedPhone(activity)) line(label(S.desk_notsupported))
        button(label(S.desk_system),activity::displaySettings)
    }
}
