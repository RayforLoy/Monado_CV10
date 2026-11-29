// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

interface ICv10Refresh {
    const int ACCESS_VOLUME_KEYS = 1;
    const int ACCESS_OVERLAY = 2;
    void destroy() = 16777114;
    boolean acquire(String expectedOriginal, IBinder runtimeLife) = 1;
    boolean restore(String recordedOriginal) = 2;
    void relinquish() = 3;
    boolean setPersistent(String expectedOriginal) = 4;
    boolean acquireRate(String expectedOriginal, IBinder runtimeLife, String hz) = 5;
    boolean restoreRate(String recordedOriginal, String hz) = 6;
    boolean persistRate(String expectedOriginal, String hz) = 7;
    int enableSystemAccess() = 8;
}
