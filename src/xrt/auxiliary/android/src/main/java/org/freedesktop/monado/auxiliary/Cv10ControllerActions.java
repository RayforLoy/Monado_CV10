// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

/** The phone pad sends a mask for its assigned hand, followed by explicit left and right masks. */
public final class Cv10ControllerActions {
    public static final int TRIGGER = 1, MENU = 2, STICK = 4, A = 8, B = 16, X = 32, Y = 64;
    public static final int GRIP = 128, HOME = 256, GRIP_TOGGLE = 512;
    public static final int BUTTON_MASK = HOME * 2 - 1;
    public static final int LANE_MASK = GRIP_TOGGLE * 2 - 1;
    public static final int LEFT_SHIFT = 10, RIGHT_SHIFT = 20;
    public static final int WIRE_MASK = (1 << 30) - 1;

    private Cv10ControllerActions() {}

    public static int explicit(int action, boolean right) {
        return action << (right ? RIGHT_SHIFT : LEFT_SHIFT);
    }

    public static int forHand(int actions, boolean right, boolean primary) {
        int explicit = (actions >>> (right ? RIGHT_SHIFT : LEFT_SHIFT)) & LANE_MASK;
        return explicit | (primary ? actions & LANE_MASK : 0);
    }
}
