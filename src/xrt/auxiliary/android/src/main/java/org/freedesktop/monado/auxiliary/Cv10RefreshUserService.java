// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

import android.content.ComponentName;
import android.content.Context;
import android.os.Binder;
import android.os.Process;
import android.util.Log;
import androidx.annotation.Keep;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.concurrent.TimeUnit;

/** Executes one-shot system settings operations. The runtime owns the restore journal. */
@Keep
public final class Cv10RefreshUserService extends ICv10Refresh.Stub {
    private static final String RATE = "min_refresh_rate";
    private static final String ENABLED_SERVICES = "enabled_accessibility_services";
    private static final String VOLUME_SERVICE = "org.freedesktop.monado.openxr_runtime.Cv10PhoneVolumeKeyService";
    private static final String OVERLAY = "SYSTEM_ALERT_WINDOW";
    private final String packageName;
    private final int runtimeUid;

    @Keep public Cv10RefreshUserService() { this(null); }

    @Keep public Cv10RefreshUserService(Context context) {
        packageName = context == null ? null : context.getPackageName();
        runtimeUid = context == null ? -1 : context.getApplicationInfo().uid;
    }

    private String command(String... args) {
        try {
            if (Process.myUid() != 2000) throw new IllegalStateException("Wireless-debugging Shizuku required");
            java.lang.Process child = new ProcessBuilder(args).redirectErrorStream(true).start();
            try {
                if (!child.waitFor(2, TimeUnit.SECONDS)) throw new IllegalStateException("System command timed out");
                try (BufferedReader r = new BufferedReader(new InputStreamReader(child.getInputStream()))) {
                    StringBuilder output = new StringBuilder();
                    for (String line = r.readLine(); line != null; line = r.readLine()) {
                        if (output.length() != 0) output.append('\n');
                        output.append(line);
                    }
                    if (child.exitValue() != 0 || output.indexOf("Exception") >= 0)
                        throw new IllegalStateException("System command failed");
                    return output.toString();
                }
            } finally {
                child.destroyForcibly();
            }
        } catch (Exception e) {
            throw new IllegalStateException("Android system access unavailable", e);
        }
    }

    private String settings(String area, String key, String verb, String value) {
        ArrayList<String> args = new ArrayList<>(Arrays.asList(
                "/system/bin/cmd", "settings", "--user", "0", verb, area, key));
        if (value != null) args.add(value);
        return command(args.toArray(new String[0]));
    }

    private String settings(String verb, String value) {
        return settings("system", RATE, verb, value);
    }

    private static boolean containsService(String list, ComponentName service) {
        for (String entry : list.split(":")) {
            if (service.equals(ComponentName.unflattenFromString(entry))) return true;
        }
        return false;
    }

    private void verifyCaller() {
        if (Process.myUid() != Process.SHELL_UID || Binder.getCallingUid() != runtimeUid) {
            throw new SecurityException("System access is restricted to the owning Monado CV10 runtime");
        }
    }

    @Override public synchronized int enableSystemAccess() {
        verifyCaller();
        if (Binder.getCallingUid() != runtimeUid ||
                (!"org.cv10.monado.out_of_process".equals(packageName)
                 && !"org.cv10.monado.out_of_process.launcher_preview".equals(packageName))) {
            throw new SecurityException("System access is restricted to the owning Monado CV10 runtime");
        }
        int enabled = 0;
        try {
            ComponentName service = new ComponentName(packageName, VOLUME_SERVICE);
            String services = settings("secure", ENABLED_SERVICES, "get", null);
            if (!containsService(services, service)) {
                if ("null".equals(services)) services = "";
                String separator = services.isEmpty() || services.endsWith(":") ? "" : ":";
                settings("secure", ENABLED_SERVICES, "put", services + separator + service.flattenToString());
            }
            if (!"1".equals(settings("secure", "accessibility_enabled", "get", null))) {
                settings("secure", "accessibility_enabled", "put", "1");
            }
            if (containsService(settings("secure", ENABLED_SERVICES, "get", null), service)
                    && "1".equals(settings("secure", "accessibility_enabled", "get", null))) {
                enabled |= ACCESS_VOLUME_KEYS;
            }
        } catch (RuntimeException error) {
            Log.w("Cv10SystemAccess", "Could not enable the volume key service", error);
        }
        try {
            command("/system/bin/cmd", "appops", "set", "--user", "0", packageName, OVERLAY, "allow");
            String result = command("/system/bin/cmd", "appops", "get", "--user", "0", packageName, OVERLAY);
            if (Pattern.compile("(?m)^" + OVERLAY + ": allow\\b").matcher(result).find()) enabled |= ACCESS_OVERLAY;
        } catch (RuntimeException error) {
            Log.w("Cv10SystemAccess", "Could not enable the application overlay", error);
        }
        return enabled;
    }

    private String read() {
        String value = settings("get", null);
        return "null".equals(value) ? null : value;
    }

    private boolean valid(String value) {
        if (value == null) return true;
        if (value.length() > 32 || !value.matches("[+]?[0-9]+(\\.[0-9]+)?")) return false;
        double hz = Double.parseDouble(value);
        return hz >= 0 && hz <= 1000;
    }

    private boolean validRate(String hz) {
        return hz != null && valid(hz) && Double.parseDouble(hz) > 60 && Double.parseDouble(hz) <= 1000;
    }

    @Override public synchronized boolean restoreRate(String journal, String hz) {
        verifyCaller();
        if (!validRate(hz) || !valid(journal)) return false;
        if (hz.equals(read())) {
            settings(journal == null ? "delete" : "put", journal);
            if (!Objects.equals(journal, read())) return false;
        }
        return true;
    }

    @Override public synchronized boolean persistRate(String expectedOriginal, String hz) {
        verifyCaller();
        if (!validRate(hz)) return false;
        if (!valid(expectedOriginal) || !Objects.equals(expectedOriginal, read())) return false;
        settings("put", hz);
        return hz.equals(read());
    }

    @Override public void destroy() {
        if (Process.myUid() == Process.SHELL_UID) System.exit(0);
    }
}
