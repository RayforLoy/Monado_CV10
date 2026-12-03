// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public class Cv10PanelRecoveryTest {
    @Test public void waitsForDisconnectBeforeSwitchingBackOn() {
        List<String> events = new ArrayList<>();
        assertEquals(Cv10PanelRecovery.Result.DISPLAY_RETURNED, Cv10PanelRecovery.cycle(
                on -> events.add(on ? "on" : "off"),
                () -> events.add("disconnect"),
                () -> events.add("return")));
        assertEquals(List.of("off", "disconnect", "on", "return"), events);
    }

    @Test public void stillSwitchesOnIfDisconnectIsNotObserved() {
        List<Boolean> commands = new ArrayList<>();
        assertEquals(Cv10PanelRecovery.Result.NO_DISCONNECT, Cv10PanelRecovery.cycle(
                commands::add, () -> false, () -> { fail("No disconnect to verify"); return false; }));
        assertEquals(List.of(false, true), commands);
    }

    @Test public void stillSwitchesOnIfOffIsUnacknowledged() {
        List<Boolean> commands = new ArrayList<>();
        assertEquals(Cv10PanelRecovery.Result.NO_DISCONNECT, Cv10PanelRecovery.cycle(
                on -> { commands.add(on); return on; },
                () -> { fail("No acknowledged off request"); return false; },
                () -> { fail("No disconnect to verify"); return false; }));
        assertEquals(List.of(false, true), commands);
    }

    @Test public void reportsMissingDisplayAndUnconfirmedOnSeparately() {
        assertEquals(Cv10PanelRecovery.Result.DISPLAY_MISSING, Cv10PanelRecovery.cycle(
                on -> true, () -> true, () -> false));
        assertEquals(Cv10PanelRecovery.Result.ON_UNCONFIRMED, Cv10PanelRecovery.cycle(
                on -> !on, () -> true, () -> { fail("No acknowledged on request"); return false; }));
    }
}
