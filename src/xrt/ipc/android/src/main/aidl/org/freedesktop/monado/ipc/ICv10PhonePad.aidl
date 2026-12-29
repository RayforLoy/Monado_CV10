// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.ipc;

/** Per-client input capability, valid only for the process that opened the XR connection. */
interface ICv10PhonePad {
    const int INACTIVE = 0;
    const int DECOR = 1;
    const int OVERLAY = 2;

    const int TRIGGER = 1;
    const int MENU = 2;
    const int PAD_CLICK = 4;

    boolean activate(int portraitRotation);
    void hide();
    void buttons(int buttons);
    void recenter();
    void close();
    void touch(boolean active, float x, float y);
    int activateForWindow(int portraitRotation, boolean preferOverlay);
    int[] getLayout();
    void setVolume(float fraction);
    boolean setSuspended(boolean suspended);
    boolean isSuspended();
    void screenshot();
    void gamepad(int mode, in int[] state);
    int gamepadMode();
    boolean pairedPc();
    // Appended last to keep transaction codes stable for older clients.
    void swapHands();
    int currentPhoneHand();
    void switchPhone(int hand);
}
