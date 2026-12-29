// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.ipc;

import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.View;
import android.widget.Button;

final class Cv10PhonePadSkin {
    static final int BACKGROUND = 0xff0d1016, TEXT = 0xffeef2f9, HINT = 0xffb8c2d2;

    private Cv10PhonePadSkin() {}

    static int dp(View v, int dp) {
        return Math.round(v.getResources().getDisplayMetrics().density * dp);
    }

    static GradientDrawable shell(View v, int fill, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setOrientation(GradientDrawable.Orientation.TOP_BOTTOM);
        int light = android.graphics.Color.rgb(Math.min(255, android.graphics.Color.red(fill)+20),
                Math.min(255,android.graphics.Color.green(fill)+20),Math.min(255,android.graphics.Color.blue(fill)+20));
        d.setColors(new int[]{light, fill, fill});
        d.setCornerRadius(dp(v, radius));
        d.setStroke(dp(v, 1), 0xff46505c);
        return d;
    }

    static void keycap(Button b, int accent, boolean round) {
        GradientDrawable top = shell(b,0xff303942,round ? 60 : 12);
        top.setColors(new int[]{0xff697579,0xff414b52,0xff252e35});
        top.setStroke(dp(b,1),0xff7c8888);
        android.graphics.drawable.StateListDrawable states = new android.graphics.drawable.StateListDrawable();
        states.addState(new int[]{android.R.attr.state_pressed}, shell(b,0xff172127,round ? 60 : 12));
        states.addState(new int[]{},top);
        b.setBackgroundTintList(null);
        b.setBackground(new InsetDrawable(states,dp(b,1)));
        b.setPadding(0,0,0,0);
        b.setTextColor(accent);
        b.setShadowLayer(dp(b,1),0,dp(b,1),0xff111a1b);
        b.setElevation(dp(b,3));
    }

    static void style(Button b) {
        int left = b.getPaddingLeft(), top = b.getPaddingTop();
        int right = b.getPaddingRight(), bottom = b.getPaddingBottom();
        b.setTextColor(TEXT);
        b.setBackgroundTintList(null);
        RippleDrawable ripple = new RippleDrawable(ColorStateList.valueOf(0xff526885),
                shell(b, 0xff222a35, 16), null);
        b.setBackground(new InsetDrawable(ripple, dp(b, 2)));
        b.setPadding(left, top, right, bottom);
    }

    static void styleSelected(Button b) {
        int left = b.getPaddingLeft(), top = b.getPaddingTop();
        int right = b.getPaddingRight(), bottom = b.getPaddingBottom();
        b.setTextColor(TEXT);
        b.setBackgroundTintList(null);
        RippleDrawable ripple = new RippleDrawable(ColorStateList.valueOf(0xffa9d2ff),
                shell(b, 0xff31557a, 16), null);
        b.setBackground(new InsetDrawable(ripple, dp(b, 2)));
        b.setPadding(left, top, right, bottom);
    }

    /** Row toggle: the active side keeps the accent fill, the other stays neutral. */
    static void styleSelectedOrNormal(Button b, boolean selected) {
        if (selected) styleSelected(b);
        else style(b);
    }

    static void styleDanger(Button b) {
        int left = b.getPaddingLeft(), top = b.getPaddingTop();
        int right = b.getPaddingRight(), bottom = b.getPaddingBottom();
        b.setTextColor(0xffffe8e8);
        b.setBackgroundTintList(null);
        RippleDrawable ripple = new RippleDrawable(ColorStateList.valueOf(0x66ffb3b3),
                shell(b, 0xff70252d, 16), null);
        b.setBackground(new InsetDrawable(ripple, dp(b, 2)));
        b.setPadding(left, top, right, bottom);
    }
}
