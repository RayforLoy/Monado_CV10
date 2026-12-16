// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.content.Context;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Shared by the kit activity and locator service. Positive offsets raise both hands. */
final class HandHeight {
    private static final String PREFS = "parallax_hand_calibration";
    private static final String KEY = "vertical_cm";
    private static final int LIMIT = 20;
    private static volatile int cm;

    private HandHeight() {}

    static void load(Context context) {
        PlaneSetup.init(context);
        cm = clamp(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY, 0));
        ParallaxRuntimePose.trimQuarters = clamp(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getInt("screen_roll_quarters",0));
    }

    private static int clamp(int value) {
        return Math.max(-LIMIT, Math.min(LIMIT, value));
    }

    static float meters() {
        return cm * .01f;
    }

    static void addControls(LinearLayout content) {
        Context context = content.getContext();
        load(context);
        TextView value = new TextView(context);
        value.setTextSize(18);
        value.setPadding(0, Math.round(12 * context.getResources().getDisplayMetrics().density), 0, 0);
        value.setAccessibilityLiveRegion(TextView.ACCESSIBILITY_LIVE_REGION_POLITE);
        content.addView(value);
        TextView hint = new TextView(context);
        hint.setText("虚拟手柄偏高请下调，偏低请上调。双手和射线起点一起移动，自动保存。");
        content.addView(hint);
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        content.addView(row, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        int[] steps = {-5, -1, 0, 1, 5};
        Runnable refresh = () -> {
            int current = cm;
            String label = current == 0 ? "0 厘米" : (current < 0 ? "下调 " : "上调 ") + Math.abs(current) + " 厘米";
            value.setText("手动高度微调　" + label);
            for (int i = 0; i < steps.length; i++) {
                int target = steps[i] == 0 ? 0 : current + steps[i];
                row.getChildAt(i).setEnabled(target != current && Math.abs(target) <= LIMIT);
            }
        };
        for (int step : steps) {
            Button button = new Button(context);
            button.setText(step == 0 ? "归零" : (step < 0 ? "下调 " : "上调 ") + Math.abs(step));
            button.setContentDescription(step == 0 ? "手柄高度归零" : button.getText() + " 厘米");
            button.setOnClickListener(view -> {
                cm = step == 0 ? 0 : clamp(cm + step);
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY, cm).apply();
                refresh.run();
            });
            row.addView(button, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        }
        refresh.run();
        PlaneSetup.addButtons(content);
        addRollControls(content);
    }

    private static void addRollControls(LinearLayout content) {
        Context context=content.getContext();
        TextView status=new TextView(context);
        status.setTextSize(18);
        content.addView(status);
        TextView help=new TextView(context);
        help.setText("仅空间模式使用此微调。自动调平后画面仍有一侧偏低时，点对应的抬高按钮，每次 0.25°。");
        content.addView(help);
        LinearLayout row=new LinearLayout(context);
        content.addView(row,LinearLayout.LayoutParams.MATCH_PARENT,LinearLayout.LayoutParams.WRAP_CONTENT);
        Runnable refresh=()->{
            int n=ParallaxRuntimePose.trimQuarters;
            status.setText(String.format(java.util.Locale.ROOT,"画面水平微调　%s%.2f°",
                    n==0 ? "" : n>0 ? "左侧抬高 " : "右侧抬高 ",Math.abs(n)*.25));
            row.getChildAt(0).setEnabled(n<20);
            row.getChildAt(1).setEnabled(n!=0);
            row.getChildAt(2).setEnabled(n> -20);
        };
        for (int step:new int[]{1,0,-1}) {
            Button b=new Button(context);
            b.setText(step>0 ? "抬高左侧" : step<0 ? "抬高右侧" : "微调归零");
            b.setOnClickListener(v->{
                int n=step==0 ? 0 : clamp(ParallaxRuntimePose.trimQuarters+step);
                ParallaxRuntimePose.trimQuarters=n;
                context.getSharedPreferences(PREFS,Context.MODE_PRIVATE).edit().putInt("screen_roll_quarters",n).apply();
                refresh.run();
            });
            row.addView(b,new LinearLayout.LayoutParams(0,LinearLayout.LayoutParams.WRAP_CONTENT,1));
        }
        refresh.run();
    }
}
