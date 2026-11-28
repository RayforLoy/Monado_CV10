// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.openxr_runtime;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

/** Filters only remapped volume keys while an XR session owns the Monado phone pad. */
public final class Cv10PhoneVolumeKeyService extends AccessibilityService {
    private final boolean[] captured = new boolean[2];

    @Override protected boolean onKeyEvent(KeyEvent event) {
        int index;
        switch (event.getKeyCode()) {
            case KeyEvent.KEYCODE_VOLUME_UP: index = 0; break;
            case KeyEvent.KEYCODE_VOLUME_DOWN: index = 1; break;
            default: return false;
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (event.getRepeatCount() == 0) {
                captured[index] = Cv10PhoneControllerService.volumeKey(index, true);
            }
            return captured[index];
        }
        if (event.getAction() == KeyEvent.ACTION_UP && captured[index]) {
            captured[index] = false;
            Cv10PhoneControllerService.volumeKey(index, false);
            return true;
        }
        return false;
    }

    private void clearKeys() {
        captured[0] = captured[1] = false;
        Cv10PhoneControllerService.releaseVolumeKeys();
    }

    @Override public boolean onUnbind(Intent intent) {
        clearKeys();
        return super.onUnbind(intent);
    }
    @Override public void onDestroy() { clearKeys(); super.onDestroy(); }
    @Override public void onAccessibilityEvent(AccessibilityEvent event) {}
    @Override public void onInterrupt() { clearKeys(); }
}
