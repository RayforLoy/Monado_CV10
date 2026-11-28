// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.ipc;

import android.content.Context;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.TextView;

/** The close tab stays attached to the right end when the volume control is moved or resized. */
final class Cv10PhonePadDock extends ViewGroup {
    private final Cv10PhonePadVolume volume;
    private final TextView close;
    private final Cv10PhonePadView.Input input;
    private int tabWidth, pointer = -1;
    private float downX, downY, progress;

    Cv10PhonePadDock(Context context, String volumeLabel, String closeLabel, Cv10PhonePadView.Input input) {
        super(context);
        this.input = input;
        volume = new Cv10PhonePadVolume(context, volumeLabel, input);
        close = new TextView(context);
        close.setText(closeLabel);
        close.setGravity(Gravity.CENTER);
        close.setTextSize(11);
        close.setTextColor(Cv10PhonePadSkin.TEXT);
        close.setBackground(Cv10PhonePadSkin.shell(close, 0xff3b2c36, 12));
        addView(volume);
        addView(close);
    }

    void refreshVolume() { volume.refreshVolume(); }

    @Override protected void onMeasure(int width, int height) {
        int w = MeasureSpec.getSize(width), h = MeasureSpec.getSize(height);
        tabWidth = Math.min(w / 2, Math.max(Cv10PhonePadSkin.dp(this, 42), w / 5));
        int hSpec = MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY);
        volume.measure(MeasureSpec.makeMeasureSpec(w - tabWidth, MeasureSpec.EXACTLY), hSpec);
        close.measure(MeasureSpec.makeMeasureSpec(tabWidth, MeasureSpec.EXACTLY), hSpec);
        setMeasuredDimension(w, h);
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        volume.layout(0, 0, getWidth() - tabWidth, getHeight());
        close.layout(getWidth() - tabWidth, 0, getWidth(), getHeight());
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent event) {
        return event.getActionMasked() == MotionEvent.ACTION_DOWN && event.getX() >= getWidth() - tabWidth;
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (event.getX() < getWidth() - tabWidth) return false;
                pointer = event.getPointerId(0);
                downX = event.getX();
                downY = event.getY();
                getParent().requestDisallowInterceptTouchEvent(true);
                close.setPressed(true);
                return true;
            case MotionEvent.ACTION_MOVE:
                int index = event.findPointerIndex(pointer);
                if (index >= 0) move(event.getX(index));
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
                int up = event.getActionIndex();
                if (event.getPointerId(up) == pointer) {
                    float x = event.getX(up), y = event.getY(up);
                    move(x);
                    int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
                    boolean accepted = progress >= getWidth() - tabWidth - slop &&
                            Math.abs(y - downY) <= Math.max(tabWidth, getHeight()) && downX - x > 2 * slop;
                    reset();
                    if (accepted) input.suspend(true);
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                reset();
                return true;
            default:
                return true;
        }
    }

    private void move(float x) {
        progress = Math.max(0.0f, Math.min(getWidth() - tabWidth, downX - x));
        close.setTranslationX(-progress);
    }

    private void reset() {
        pointer = -1;
        progress = 0;
        close.setPressed(false);
        close.setTranslationX(0);
    }
}
