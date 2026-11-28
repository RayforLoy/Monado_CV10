// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.openxr_runtime

import android.app.AlertDialog
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

internal object Cv10Updates {
    private const val releases = "https://github.com/RayforLoy/Monado_CV10/releases"
    private val number = Regex("""v?(\d+)\.(\d+)\.(\d+)(?:-rc\.(\d+))?""")
    internal fun version(tag: String): List<Int>? {
        val match = number.matchEntire(tag) ?: return null
        return match.groupValues.drop(1).map { if (it.isEmpty()) Int.MAX_VALUE else it.toIntOrNull() ?: return null }
    }
    private fun compare(a: List<Int>, b: List<Int>): Int {
        for (i in a.indices) if (a[i] != b[i]) return a[i].compareTo(b[i])
        return 0
    }
    private fun compatible(release: JSONObject, preview: Boolean): Boolean {
        val tag = release.getString("tag_name").removePrefix("v")
        if (release.optBoolean("draft") || preview != release.optBoolean("prerelease")) return false
        val assets = release.getJSONArray("assets")
        return (0 until assets.length()).any {
            val file = assets.getJSONObject(it).getString("name")
            Build.SUPPORTED_ABIS.any { abi -> file.equals("Monado-CV10-$tag-$abi.apk",true) } ||
                (file == "Monado-CV10-$tag-universal.apk" && Build.SUPPORTED_ABIS.any { abi -> abi == "arm64-v8a" || abi == "armeabi-v7a" }) ||
                (file == "Monado-CV10-$tag.apk" && when (tag) {
                    "0.1.4-rc.1","0.1.4-rc.2" -> Build.SUPPORTED_ABIS.any { abi -> abi.startsWith("arm") }
                    "0.1.4-rc.3","0.1.4-rc.4" -> "arm64-v8a" in Build.SUPPORTED_ABIS
                    else -> false
                })
        }
    }
    fun check(activity: Cv10HomeActivity) {
        val progress = AlertDialog.Builder(activity).setMessage(R.string.desk_check)
            .setNegativeButton(android.R.string.cancel,null).show()
        Thread({
            val outcome = runCatching {
                var best: JSONObject? = null
                var bestVersion: List<Int>? = null
                var page = 1
                do {
                    val api = URL("https://api.github.com/repos/RayforLoy/Monado_CV10/releases?per_page=100&page=$page").openConnection() as HttpURLConnection
                    val entries = try {
                        api.connectTimeout=6000; api.readTimeout=8000
                        api.setRequestProperty("Accept","application/vnd.github+json")
                        JSONArray(api.inputStream.bufferedReader().use { it.readText() })
                    } finally { api.disconnect() }
                    for (i in 0 until entries.length()) {
                        val entry=entries.getJSONObject(i)
                        val v=version(entry.getString("tag_name")) ?: continue
                        if (compatible(entry,activity.packageName.endsWith(".launcher_preview")) &&
                            (bestVersion == null || compare(v,bestVersion)>0)) { best=entry; bestVersion=v }
                    }
                    page++
                } while (entries.length()==100 && progressActive(activity))
                best
            }
            activity.runOnUiThread {
                if (!progress.isShowing || !progressActive(activity)) return@runOnUiThread
                progress.dismiss()
                val result=outcome.getOrNull()
                val text = when {
                    outcome.isFailure -> R.string.desk_network
                    result == null -> R.string.desk_unavailable
                    compare(version(result.getString("tag_name"))!!, version(BuildConfig.VERSION_NAME)!!) <= 0 -> R.string.desk_latest
                    else -> 0
                }
                if (text!=0) activity.message(activity.getString(text))
                else result?.let {
                    val tag=it.getString("tag_name")
                    AlertDialog.Builder(activity).setTitle(tag).setMessage(it.optString("body").take(4500))
                        .setNegativeButton(android.R.string.cancel,null).setPositiveButton(R.string.desk_release) { _,_ ->
                            activity.link("$releases/tag/$tag")
                        }.show()
                }
            }
        },"cv10-updates").start()
    }
    private fun progressActive(activity: Cv10HomeActivity) = !activity.isFinishing && !activity.isDestroyed
}
