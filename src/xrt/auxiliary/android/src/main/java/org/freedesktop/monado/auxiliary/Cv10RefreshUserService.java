// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

import android.os.IBinder;
import android.os.Process;
import android.os.RemoteException;
import android.util.Log;
import androidx.annotation.Keep;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/** Changes only the Android owner user's minimum refresh rate. */
@Keep
public final class Cv10RefreshUserService extends ICv10Refresh.Stub {
    private static final String RATE = "min_refresh_rate";
    private static final String TARGET = "120.0";
    private String ownedRate = TARGET;
    private IBinder owner;
    private String original;
    private final IBinder.DeathRecipient died = this::finish;

    @Keep public Cv10RefreshUserService() {}

    private String settings(String verb, String value) {
        try {
            if (Process.myUid() != 2000) throw new IllegalStateException("Wireless-debugging Shizuku required");
            ArrayList<String> args = new ArrayList<>(Arrays.asList(
                    "/system/bin/cmd", "settings", "--user", "0", verb, "system", RATE));
            if (value != null) args.add(value);
            java.lang.Process child = new ProcessBuilder(args).redirectErrorStream(true).start();
            try {
                if (!child.waitFor(2, TimeUnit.SECONDS)) throw new IllegalStateException("settings timed out");
                try (BufferedReader r = new BufferedReader(new InputStreamReader(child.getInputStream()))) {
                    String line = r.readLine();
                    if (child.exitValue() != 0 || (line != null && line.contains("Exception")))
                        throw new IllegalStateException("settings " + verb + " failed");
                    return line;
                }
            } finally {
                child.destroyForcibly();
            }
        } catch (Exception e) {
            throw new IllegalStateException("Refresh setting unavailable", e);
        }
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

    @Override public synchronized boolean acquire(String before, IBinder token) throws RemoteException {
        return acquireRate(before, token, TARGET);
    }

    private boolean validRate(String hz) {
        return hz != null && valid(hz) && Double.parseDouble(hz) > 60 && Double.parseDouble(hz) <= 1000;
    }

    @Override public synchronized boolean acquireRate(String before, IBinder token, String hz) throws RemoteException {
        if (!validRate(hz)) return false;
        if (token == null || owner != null || !valid(before) || hz.equals(before)
                || !Objects.equals(before, read())) return false;
        token.linkToDeath(died, 0);
        owner = token;
        original = before;
        ownedRate = hz;
        settings("put", hz);
        return hz.equals(read());
    }

    @Override public synchronized boolean restore(String journal) {
        return restoreRate(journal, TARGET);
    }

    @Override public synchronized boolean restoreRate(String journal, String hz) {
        if (!validRate(hz) || (owner != null && !ownedRate.equals(hz))) return false;
        if (!valid(journal) || (owner != null && !Objects.equals(journal, original))) return false;
        if (hz.equals(read())) {
            settings(journal == null ? "delete" : "put", journal);
            if (!Objects.equals(journal, read())) return false;
        }
        relinquish();
        return true;
    }

    @Override public synchronized boolean setPersistent(String expectedOriginal) {
        return persistRate(expectedOriginal, TARGET);
    }

    @Override public synchronized boolean persistRate(String expectedOriginal, String hz) {
        if (!validRate(hz)) return false;
        if (owner != null || !valid(expectedOriginal) || !Objects.equals(expectedOriginal, read())) return false;
        settings("put", hz);
        return hz.equals(read());
    }

    @Override public synchronized void relinquish() {
        if (owner != null) owner.unlinkToDeath(died, 0);
        owner = null;
        original = null;
    }

    private synchronized void finish() {
        try {
            if (owner != null) restoreRate(original, ownedRate);
        } catch (RuntimeException e) {
            Log.w("Cv10RefreshLease", "UserService exit; runtime journal retained", e);
        }
    }

    @Override public void destroy() {
        finish();
        System.exit(0);
    }
}
