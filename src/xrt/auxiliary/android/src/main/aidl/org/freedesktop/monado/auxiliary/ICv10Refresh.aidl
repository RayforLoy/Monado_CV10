// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

interface ICv10Refresh {
    const int ACCESS_VOLUME_KEYS = 1;
    const int ACCESS_OVERLAY = 2;
    void destroy() = 16777114;
    boolean restoreRate(String recordedOriginal, String hz) = 6;
    boolean persistRate(String expectedOriginal, String hz) = 7;
    int enableSystemAccess() = 8;
    boolean restartExternalDisplay(int displayId) = 9;
}
