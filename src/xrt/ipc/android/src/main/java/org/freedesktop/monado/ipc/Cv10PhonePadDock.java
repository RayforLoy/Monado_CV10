// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.ipc;

import android.content.Context;
import android.view.HapticFeedbackConstants;
import android.widget.Button;
import android.widget.LinearLayout;

final class Cv10PhonePadDock extends LinearLayout {
    private final Cv10PhonePadVolume volume;
    Cv10PhonePadDock(Context context, String volumeLabel, String menuLabel, Cv10PhonePadView.Input input, Runnable openMenu) {
        super(context);
        setOrientation(HORIZONTAL);
        volume = new Cv10PhonePadVolume(context, volumeLabel, input);
        addView(volume, new LayoutParams(0,-1,2f));
        Button menu = new Button(context);
        menu.setAllCaps(false);
        menu.setText(menuLabel);
        Cv10PhonePadSkin.style(menu);
        menu.setOnLongClickListener(v -> { v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); openMenu.run(); return true; });
        menu.setOnClickListener(v -> {
            if (menu.isAccessibilityFocused() || !menu.isInTouchMode()) openMenu.run();
            else android.widget.Toast.makeText(context,menuLabel,android.widget.Toast.LENGTH_SHORT).show();
        });
        addView(menu, new LayoutParams(0,-1,1f));
    }
    void refreshVolume() { volume.refreshVolume(); }
}
