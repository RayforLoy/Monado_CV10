// SPDX-License-Identifier: BSL-1.0

package org.freedesktop.monado.openxr_runtime

import android.app.Activity
import android.app.AlertDialog
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import org.freedesktop.monado.auxiliary.Cv10ControllerRoles
import android.widget.ListView
import android.widget.SearchView
import android.widget.TextView
import android.widget.Toast

class Cv10LauncherActivity : Activity() {
    private val directLaunch = Cv10DirectLaunch(this)
    private lateinit var search: SearchView
    private lateinit var xrOnly: CheckBox
    private lateinit var adapter: ArrayAdapter<Cv10AppEntry>
    private var apps = emptyList<Cv10AppEntry>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_cv10_launcher)
        findViewById<View>(R.id.cv10_launch_spatial).setOnClickListener {
            startActivity(Intent(this, Cv10SpatialLauncherActivity::class.java))
        }
        findViewById<View>(R.id.cv10_phone_controller).setOnClickListener {
            showPhoneRoles()
        }
        findViewById<View>(R.id.cv10_background_restricted).setOnClickListener {
            openAppInfo(packageName)
        }
        search = findViewById(R.id.cv10_app_search)
        xrOnly = findViewById(R.id.cv10_xr_only)
        adapter = object : ArrayAdapter<Cv10AppEntry>(this, android.R.layout.simple_list_item_2) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = (convertView as? Cv10AppRow) ?: Cv10AppRow(this@Cv10LauncherActivity)
                row.bind(requireNotNull(getItem(position)))
                return row
            }
        }
        findViewById<ListView>(R.id.cv10_apps).apply {
            adapter = this@Cv10LauncherActivity.adapter
            emptyView = this@Cv10LauncherActivity.findViewById<TextView>(R.id.cv10_apps_empty)
            setOnItemClickListener { _, _, position, _ ->
                val activity = this@Cv10LauncherActivity
                val app = activity.adapter.getItem(position) ?: return@setOnItemClickListener
                activity.directLaunch.select(app) { Cv10AppCatalog.launch(activity, app) }
            }
            setOnItemLongClickListener { _, _, position, _ ->
                val activity = this@Cv10LauncherActivity
                val app = activity.adapter.getItem(position) ?: return@setOnItemLongClickListener false
                activity.showPackageDetails(app)
                true
            }
        }
        search.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextChange(newText: String?): Boolean {
                filterApps()
                return true
            }

            override fun onQueryTextSubmit(query: String?): Boolean {
                search.clearFocus()
                return true
            }
        })
        xrOnly.setOnCheckedChangeListener { _, _ -> filterApps() }
    }

    override fun onResume() {
        super.onResume()
        val backgroundRestricted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true
        findViewById<View>(R.id.cv10_background_restricted).visibility =
            if (backgroundRestricted) View.VISIBLE else View.GONE
        apps = Cv10AppCatalog.load(this)
        filterApps()
    }

    override fun onPause() {
        directLaunch.onPause()
        super.onPause()
    }

    override fun onStop() {
        directLaunch.cancel()
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !isFinishing) directLaunch.onWindowFocused()
    }

    private fun openAppInfo(appPackage: String) {
        val info = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", appPackage, null))
        try {
            startActivity(info)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.cv10_app_settings_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun filterApps() {
        val query = search.query.toString().trim()
        val visible = apps.filter {
            (!xrOnly.isChecked || it.isXr) &&
                (it.label.contains(query, ignoreCase = true) || it.component.packageName.contains(query, ignoreCase = true))
        }
        adapter.setNotifyOnChange(false)
        adapter.clear()
        adapter.addAll(visible)
        adapter.notifyDataSetChanged()
    }
}

internal fun Activity.showPhoneRoles() {
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val enabled = CheckBox(this).apply {
            setText(R.string.cv10_phone_show)
            isChecked = Cv10ControllerRoles.enabled(this@showPhoneRoles)
        }
        panel.addView(enabled)
        val roles = RadioGroup(this)
        val modes = listOf(
            Cv10ControllerRoles.AUTO,
            Cv10ControllerRoles.PHONE_ONLY,
            Cv10ControllerRoles.PHONE_ONLY_LEFT,
            Cv10ControllerRoles.SWAPPED
        )
        val choices = listOf(R.string.cv10_role_auto, R.string.cv10_role_phone, R.string.cv10_role_phone_left, R.string.cv10_role_swap)
        val previews = listOf(R.string.cv10_role_preview_auto, R.string.cv10_role_preview_phone, R.string.cv10_role_preview_phone_left, R.string.cv10_role_preview_swap)
        val selected = modes.indexOf(Cv10ControllerRoles.storedMode(this)).coerceAtLeast(0)
        choices.forEachIndexed { index, label ->
            val button = RadioButton(this).apply { id = View.generateViewId(); setText(label) }
            roles.addView(button)
            if (index == selected) roles.check(button.id)
        }
        panel.addView(roles)
        val preview = TextView(this)
        panel.addView(preview)
        fun checkedIndex() = roles.indexOfChild(roles.findViewById(roles.checkedRadioButtonId)).coerceAtLeast(0)
        fun updatePreview() {
            preview.text = getString(R.string.cv10_phone_preview, getString(previews[checkedIndex()]))
        }
        roles.setOnCheckedChangeListener { _, _ -> updatePreview() }
        updatePreview()
        AlertDialog.Builder(this).setTitle(R.string.cv10_phone_start).setView(panel)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.cv10_save) { _, _ ->
                Cv10ControllerRoles.save(this, enabled.isChecked, modes[checkedIndex()])
                Toast.makeText(this, R.string.cv10_phone_saved, Toast.LENGTH_SHORT).show()
                if (enabled.isChecked && !android.provider.Settings.canDrawOverlays(this)) openOverlaySettings()
            }.show()
    }

internal fun android.app.Activity.openOverlaySettings() {
    val action = android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION
    try {
        startActivity(android.content.Intent(action, android.net.Uri.parse("package:" + packageName)))
    } catch (_: android.content.ActivityNotFoundException) {
        try { startActivity(android.content.Intent(action)) }
        catch (_: android.content.ActivityNotFoundException) {
            android.widget.Toast.makeText(this, R.string.desk_overlay_manual, android.widget.Toast.LENGTH_LONG).show()
        }
    }
}

internal class Cv10AppRow(context: android.content.Context) : LinearLayout(context) {
    private val title = TextView(context)
    private val pkg = TextView(context)
    init {
        orientation = VERTICAL
        val density = resources.displayMetrics.density
        setPadding((16*density).toInt(),(10*density).toInt(),(16*density).toInt(),(10*density).toInt())
        minimumHeight = (56*density).toInt()
        val style = android.util.TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackground,style,true)
        if (style.resourceId != 0) setBackgroundResource(style.resourceId)
        title.textSize = 17f
        title.maxLines = 2
        title.ellipsize = android.text.TextUtils.TruncateAt.END
        pkg.textSize = 14f
        pkg.setSingleLine(true)
        pkg.ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        addView(title); addView(pkg)
    }
    fun bind(app: Cv10AppEntry) {
        title.text = app.label
        pkg.text = app.component.packageName
        contentDescription = app.label + ", " + app.component.packageName
    }
}

internal fun Activity.showPackageDetails(app: Cv10AppEntry) {
    val name = app.component.packageName
    AlertDialog.Builder(this).setTitle(app.label).setMessage(name)
        .setPositiveButton(R.string.desk_copy_package) { _,_ ->
            getSystemService(android.content.ClipboardManager::class.java)
                .setPrimaryClip(android.content.ClipData.newPlainText(app.label,name))
        }.setNeutralButton(R.string.desk_app_details) { _,_ ->
            try { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.fromParts("package",name,null))) }
            catch (_: ActivityNotFoundException) { Toast.makeText(this,name,Toast.LENGTH_LONG).show() }
        }.setNegativeButton(android.R.string.cancel,null).show()
}
