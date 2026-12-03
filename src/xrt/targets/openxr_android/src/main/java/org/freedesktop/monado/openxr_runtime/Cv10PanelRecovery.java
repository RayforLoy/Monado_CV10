// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.util.function.BooleanSupplier;

/** An explicit, single recovery attempt while the caller owns the headset's PCUI interface. */
final class Cv10PanelRecovery {
    enum Result { DISPLAY_RETURNED, DISPLAY_MISSING, NO_DISCONNECT, ON_UNCONFIRMED, UNAVAILABLE, BUSY }

    interface ScreenSwitch {
        boolean setOn(boolean on);
    }

    private Cv10PanelRecovery() {}

    static Result cycle(ScreenSwitch screen, BooleanSupplier awaitDisconnect, BooleanSupplier awaitReturn) {
        boolean disconnected = false;
        boolean onConfirmed;
        try {
            if (screen.setOn(false)) disconnected = awaitDisconnect.getAsBoolean();
        } finally {
            // Even an unacknowledged OFF command may already have reached the headset.
            onConfirmed = screen.setOn(true);
        }
        if (!onConfirmed) return Result.ON_UNCONFIRMED;
        if (!disconnected) return Result.NO_DISCONNECT;
        return awaitReturn.getAsBoolean() ? Result.DISPLAY_RETURNED : Result.DISPLAY_MISSING;
    }
}
