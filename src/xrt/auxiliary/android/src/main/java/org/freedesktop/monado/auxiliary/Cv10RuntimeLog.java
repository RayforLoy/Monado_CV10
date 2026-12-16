// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.util.Log;
import androidx.core.content.FileProvider;
import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Records the runtime process's own logcat output to a rotating file under
 * the app-specific external files directory (`logs/` subdir), so black
 * screens and session failures on a given system can be diagnosed offline
 * with `adb pull`. Apps can only read their own uid's logs, so this
 * captures the Monado service process (and runtime classes running in it),
 * not the client app's logs.
 */
public final class Cv10RuntimeLog {
    private static final String TAG = "Cv10RuntimeLog";
    private static final String PREFS = "cv10_runtime_log";
    private static final String KEY_ENABLED = "enabled";
    private static Process process;
    private static String currentPath;

    private Cv10RuntimeLog() {}

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static synchronized boolean isRecording() {
        return process != null && process.isAlive();
    }

    public static synchronized String currentPath() {
        return currentPath;
    }

    public static boolean preferred(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, false);
    }

    /** Service-start hook: resume recording if the pref was left on. */
    public static void startIfEnabled(Context context) {
        if (preferred(context)) start(context);
    }

    public static synchronized boolean toggle(Context context) {
        if (isRecording()) {
            stop(context);
            return false;
        }
        return start(context);
    }

    public static synchronized boolean start(Context context) {
        if (isRecording()) return true;
        try {
            File dir = new File(context.getExternalFilesDir(null), "logs");
            if (!dir.exists() && !dir.mkdirs()) {
                Log.w(TAG, "Cannot create log directory " + dir);
                return false;
            }
            String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
            File out = new File(dir, "monado-" + stamp + ".log");
            currentPath = out.getAbsolutePath();
            // Rotation: keep at most 4 files of ~4 MB (-r is in KiB).
            ProcessBuilder builder = new ProcessBuilder(
                    "logcat", "-v", "threadtime", "-f", currentPath, "-r", "4096", "-n", "4", "*:I");
            builder.redirectErrorStream(true);
            process = builder.start();
            prefs(context).edit().putBoolean(KEY_ENABLED, true).apply();
            Log.i(TAG, "Recording runtime log to " + currentPath);
            return true;
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Cannot start runtime log recording", e);
            process = null;
            return false;
        }
    }

    public static synchronized void stop(Context context) {
        if (process != null) {
            process.destroy();
            process = null;
        }
        prefs(context).edit().putBoolean(KEY_ENABLED, false).apply();
        Log.i(TAG, "Runtime log recording stopped");
    }

    /** Recorded log files, newest first (active file first, then rotations). */
    public static List<File> logFiles(Context context) {
        File dir = new File(context.getExternalFilesDir(null), "logs");
        File[] files = dir.listFiles((d, name) -> name.startsWith("monado-") && name.endsWith(".log"));
        if (files == null || files.length == 0) return new ArrayList<>();
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        return Arrays.asList(files);
    }

    /** Opens the system share sheet for all recorded logs. */
    public static boolean share(Context context) {
        return share(context, logFiles(context));
    }

    /** Opens the system share sheet for the selected logs. False when empty or no handler. */
    public static boolean share(Context context, List<File> files) {
        if (files == null || files.isEmpty()) return false;
        try {
            String authority = context.getPackageName() + ".fileprovider";
            ArrayList<Uri> uris = new ArrayList<>();
            for (File file : files) {
                uris.add(FileProvider.getUriForFile(context, authority, file));
            }
            Intent intent = new Intent(Intent.ACTION_SEND_MULTIPLE);
            intent.setType("text/plain");
            intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Intent chooser = Intent.createChooser(intent, null);
            if (!(context instanceof Activity)) {
                chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            context.startActivity(chooser);
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "Cannot share runtime logs", e);
            return false;
        }
    }
}
