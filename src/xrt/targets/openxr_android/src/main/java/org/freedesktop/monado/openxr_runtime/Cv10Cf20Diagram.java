// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.openxr_runtime;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.RippleDrawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;

/** Original front elevation of the CF20. Each illustrated key is also a native focus target. */
final class Cv10Cf20Diagram extends ViewGroup {
    private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final View[] keys = new View[6];
    private final int[][] centers = {{105,57},{209,61},{76,133},{105,187},{134,133},{105,235}};
    private final float density;

    Cv10Cf20Diagram(Activity activity, String[] descriptions, java.util.function.IntConsumer select) {
        super(activity);
        density = getResources().getDisplayMetrics().density;
        setWillNotDraw(false);
        setBackgroundColor(0xff172126);
        for (int i = 0; i < keys.length; ++i) {
            final int key = i;
            Button target = new Button(activity);
            target.setBackground(new RippleDrawable(ColorStateList.valueOf(0x7084dace), null, null));
            target.setContentDescription(descriptions[i]);
            target.setOnClickListener(v -> select.accept(key));
            keys[i] = target;
            addView(target);
        }
    }
    void describe(int key, String description) { keys[key].setContentDescription(description); }
    private float scale() { return Math.min(getWidth() / 260f, getHeight() / 324f); }
    @Override protected void onMeasure(int w, int h) {
        setMeasuredDimension(MeasureSpec.getSize(w), Math.round(324 * density));
        for (View key : keys) {
            int spec = MeasureSpec.makeMeasureSpec(Math.round(48 * density), MeasureSpec.EXACTLY);
            key.measure(spec,spec);
        }
    }
    @Override protected void onLayout(boolean changed,int l,int t,int r,int b) {
        float scale = scale(), offset = (getWidth() - 260 * scale) / 2;
        for (int i = 0; i < keys.length; ++i) {
            float half = Math.max(24 * density, (i == 0 ? 45 : 23) * scale);
            int x = Math.round(offset + centers[i][0] * scale), y = Math.round(centers[i][1] * scale);
            keys[i].layout(Math.round(x-half), Math.round(y-half), Math.round(x+half), Math.round(y+half));
        }
    }
    @Override protected void onDraw(Canvas c) {
        float s = scale();
        c.save(); c.translate((getWidth()-260*s)/2,0); c.scale(s,s);
        ink.setColor(0xffc0d0d2); ink.setStyle(Paint.Style.STROKE); ink.setStrokeWidth(1.7f);
        c.drawRoundRect(51,6,159,317,54,54,ink);
        ink.setColor(0xff98d8d0);
        c.drawCircle(105,57,45,ink);
        c.drawCircle(76,133,14,ink); c.drawCircle(134,133,14,ink);
        c.drawRoundRect(91,166,119,256,14,14,ink);
        c.drawCircle(134,133,5,ink);
        c.drawLine(81,133,71,133,ink); c.drawLine(71,133,75,129,ink); c.drawLine(71,133,75,137,ink);
        c.drawLine(100,187,110,187,ink); c.drawLine(105,182,105,192,ink); c.drawLine(100,235,110,235,ink);
        c.drawCircle(105,57,4,ink);
        c.drawLine(159,48,182,48,ink); c.drawLine(182,48,190,57,ink);
        c.drawRoundRect(186,42,234,80,13,13,ink);
        ink.setStyle(Paint.Style.FILL); ink.setTextAlign(Paint.Align.CENTER); ink.setTextSize(12);
        c.drawText(getResources().getString(R.string.cv10_map_trigger),210,65,ink);
        ink.setColor(0xff91a2a6); ink.setTextSize(10); c.drawText("CF20",105,287,ink);
        c.drawCircle(105,298,1.8f,ink); c.restore();
    }
}
