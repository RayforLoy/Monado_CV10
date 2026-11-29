// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.content.Context;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;

/** Locates optional OEM resources included by the local APK build. */
final class Cv10KitAssets {
    private static final String DIRECTORY = "cv10-kit-sdk/";

    private Cv10KitAssets() {}

    static boolean available(Context context, File stored) {
        if (stored.isFile()) return true;
        try (InputStream asset = open(context, stored.getName())) {
            return true;
        } catch (IOException missing) {
            return false;
        }
    }

    static InputStream open(Context context, String name) throws IOException {
        return context.getAssets().open(DIRECTORY + name);
    }
}
