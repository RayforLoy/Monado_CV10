// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

interface ICv10AudioRoute {
    String planUsbHeadset(int headsetDeviceId) = 1;
    boolean apply(String plan) = 2;
    boolean restore(String plan) = 3;
    void destroy() = 16777114;
}
