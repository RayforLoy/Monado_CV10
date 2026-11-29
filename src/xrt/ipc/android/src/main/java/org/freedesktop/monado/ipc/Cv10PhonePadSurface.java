// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.ipc;

import androidx.annotation.Nullable;

/** A same-package XR activity that provides its own phone touch surface. */
public interface Cv10PhonePadSurface {
    interface Input {
        void select();
        void recenter();
    }

    /** Called on the UI thread. A null input detaches the surface from the XR session. */
    void setPhonePadInput(@Nullable Input input);
}
