// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.ipc;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.media.AudioManager;
import android.os.Build;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

final class Cv10PhonePadVolume extends View {
    private static final long CENTER_HOLD_MS = 2000;
    private static final int TAP_MAX_MS = 220;
    private final String label;
    private final Cv10PhonePadView.Input input;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final AudioManager audio;
    private final int slop;
    private long tapTime, downTime;
    private int pointer = -1;
    private float downX, downY, tapX, tapY, settleX, settleY, fraction;
    private boolean adjusting, armed, centered, moved;
    private int lastStep;
    private final Runnable recenter = () -> centerIfHeld();

    Cv10PhonePadVolume(Context context, String label, Cv10PhonePadView.Input input) {
        super(context);
        this.label = label;
        this.input = input;
        audio = context.getSystemService(AudioManager.class);
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        refreshVolume();
        setContentDescription(label);
        setClickable(true);
    }

    void refreshVolume() {
        fraction = (audio.getStreamVolume(AudioManager.STREAM_MUSIC) - minimum()) /
                (float) Math.max(1, maximum() - minimum());
        invalidate();
    }

    private void centerIfHeld() {
        if (pointer < 0 || !armed || adjusting || centered) return;
        centered = true;
        input.recenter();
        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
        invalidate();
    }

    private int minimum() {
        return Build.VERSION.SDK_INT >= 28 ? audio.getStreamMinVolume(AudioManager.STREAM_MUSIC) : 0;
    }

    private int maximum() { return audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC); }

    @Override protected void onDraw(Canvas canvas) {
        float inset = Cv10PhonePadSkin.dp(this, 3), radius = Cv10PhonePadSkin.dp(this, 12);
        float right = Math.max(inset, getWidth() - inset), bottom = Math.max(inset, getHeight() - inset);
        paint.setColor(0xff222c39);
        canvas.drawRoundRect(inset, inset, right, bottom, radius, radius, paint);
        paint.setColor(centered ? 0xff3e8075 : armed ? 0xff685124 : 0xff32546a);
        if (fraction > 0) {
            canvas.save();
            canvas.clipRect(inset, inset, inset + fraction * (right - inset), bottom);
            canvas.drawRoundRect(inset, inset, right, bottom, radius, radius, paint);
            canvas.restore();
        }
        paint.setColor(Cv10PhonePadSkin.TEXT);
        paint.setTextSize(Math.min(Cv10PhonePadSkin.dp(this, 12), getHeight() / 2f));
        float width = paint.measureText(label);
        if (width > getWidth() - 4 * inset && width > 0) {
            paint.setTextSize(paint.getTextSize() * Math.max(0.25f, (getWidth() - 4 * inset) / width));
        }
        canvas.drawText(label, (getWidth() - paint.measureText(label)) / 2,
                (getHeight() - paint.ascent() - paint.descent()) / 2, paint);
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        int index = event.getActionIndex(), action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            pointer = event.getPointerId(0);
            downX = event.getX(); downY = event.getY(); downTime = event.getEventTime();
            adjusting = tapTime != 0 && downTime - tapTime <= ViewConfiguration.getDoubleTapTimeout() &&
                    Math.hypot(downX - tapX, downY - tapY) <= Math.max(2 * slop, Cv10PhonePadSkin.dp(this, 32));
            refreshVolume();
            lastStep = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
            tapTime = 0;
            moved = false; armed = false; centered = false;
            getParent().requestDisallowInterceptTouchEvent(true);
            return true;
        }
        if (action == MotionEvent.ACTION_MOVE) {
            index = event.findPointerIndex(pointer);
            if (index < 0) return true;
            for (int i = 0; i < event.getHistorySize(); i++) {
                move(event.getHistoricalX(index, i), event.getHistoricalY(index, i));
            }
            move(event.getX(index), event.getY(index));
        } else if ((action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP) &&
                event.getPointerId(index) == pointer) {
            move(event.getX(index), event.getY(index));
            if (!adjusting && !moved && event.getEventTime() - downTime <= TAP_MAX_MS) {
                tapTime = event.getEventTime();
                tapX = event.getX(index); tapY = event.getY(index);
                performClick();
            }
            finish();
        } else if (action == MotionEvent.ACTION_CANCEL) {
            tapTime = 0;
            finish();
        }
        return true;
    }

    private void move(float x, float y) {
        float dx = x - downX, up = downY - y;
        if (Math.hypot(dx, up) > slop) moved = true;
        if (adjusting && moved) {
            fraction = Math.max(0, Math.min(1, x / Math.max(1, getWidth())));
            int step = minimum() + Math.round(fraction * (maximum() - minimum()));
            if (step != lastStep) {
                input.volume(fraction);
                lastStep = step;
            }
            invalidate();
        } else if (!adjusting && !centered) {
            boolean eligible = up >= Cv10PhonePadSkin.dp(this, 40) && up > Math.abs(dx);
            if (eligible && (!armed || Math.hypot(x - settleX, y - settleY) > slop)) {
                settleX = x; settleY = y;
                removeCallbacks(recenter);
                postDelayed(recenter, CENTER_HOLD_MS);
            } else if (!eligible && armed) {
                removeCallbacks(recenter);
            }
            armed = eligible;
            invalidate();
        }
    }

    private void finish() {
        removeCallbacks(recenter);
        pointer = -1;
        armed = centered = false;
        invalidate();
    }

    @Override public boolean performClick() { super.performClick(); return true; }
    @Override protected void onDetachedFromWindow() {
        tapTime = 0;
        finish();
        super.onDetachedFromWindow();
    }
}
