// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

/** Server-side touch and sensor ownership. The opaque token identifies one XR client. */
public interface Cv10PhonePadHost {
    int EXIT_CURRENT_APP_TRANSACTION = android.os.IBinder.FIRST_CALL_TRANSACTION + 42;

    boolean activate(Object client, int portraitRotation);
    void release(Object client);
    void buttons(Object client, int buttons);
    void touch(Object client, boolean active, float x, float y);
    void recenter(Object client);
    void setVolume(Object client, float fraction);
}
