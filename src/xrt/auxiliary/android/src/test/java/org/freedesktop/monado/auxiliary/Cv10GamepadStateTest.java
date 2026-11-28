// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

import static org.junit.Assert.*;
import org.junit.Test;

public class Cv10GamepadStateTest {
    @Test public void localAndStreamingReportsAreExclusiveAndReleasedByTheirOwner() {
        Object first = new Object(), second = new Object();
        int[] buttons = {4096 | 16384 | 256, 32767, -32767, 0, 16384, 255, 127};
        int[] local = new int[7];
        float[] hands = new float[32];
        Cv10GamepadState.submit(first, false, buttons);
        long time = Cv10GamepadState.read(local);
        assertTrue(time != 0);
        assertArrayEquals(buttons, local);
        Cv10GamepadState.submit(first, false, buttons);
        assertEquals(time, Cv10GamepadState.read(local));
        Cv10GamepadState.hand(hands, true, true);
        assertEquals(0f, hands[23], 0f);

        Cv10GamepadState.submit(second, true, buttons);
        Cv10GamepadState.release(first);
        assertEquals(0L, Cv10GamepadState.read(local));
        Cv10GamepadState.hand(hands, true, true);
        assertEquals(1f, hands[22], 0f);
        assertEquals(1f, hands[23], 0f);
        assertEquals(-1f, hands[25], 0f);
        assertEquals(1f, hands[28], 0f);
        assertEquals(127f/255f, hands[29], 0f);
        assertEquals(Cv10ControllerActions.X | Cv10ControllerActions.GRIP, (int)hands[30]);
        assertEquals(Cv10ControllerActions.A, (int)hands[31]);
        Cv10GamepadState.release(second);
        Cv10GamepadState.hand(hands, true, true);
        assertEquals(0f, hands[23], 0f);
        assertEquals(0L, Cv10GamepadState.read(local));
    }
}
