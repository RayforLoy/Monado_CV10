// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import java.util.ArrayDeque;

/** Holds gesture-sized undo steps for the lifetime of the editor. */
final class ControlPointDraft {
    private static final int UNDO_LIMIT = 20;
    private final ArrayDeque<ControlPointCalibration> undo = new ArrayDeque<>();
    private ControlPointCalibration field;

    ControlPointDraft(ControlPointCalibration starting) { field = starting; }

    ControlPointCalibration field() { return field; }
    boolean canUndo() { return !undo.isEmpty(); }
    void preview(ControlPointCalibration next) { field = next; }

    void commit(ControlPointCalibration before) {
        if (before.equals(field)) return;
        if (undo.size() == UNDO_LIMIT) undo.removeFirst();
        undo.addLast(before);
    }

    ControlPointCalibration undo() {
        if (canUndo()) field = undo.removeLast();
        return field;
    }
}
