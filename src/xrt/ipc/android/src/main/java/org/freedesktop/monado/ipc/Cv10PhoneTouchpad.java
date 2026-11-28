// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.ipc;

import android.content.Context;
import android.graphics.Canvas;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.widget.TextView;

/** The phone's physical portrait pad, expressed as OpenXR coordinates (right/up positive). */
final class Cv10PhoneTouchpad extends TextView {
    interface Input {
        void touch(boolean active, float x, float y, boolean transition);
        void click(boolean pressed);
    }

    private final Input input;
    private final Cv10StickSkin skin = new Cv10StickSkin(this);
    private final int slop;
    private final int doubleTapSlop;
    private int finger = -1;
    private float downX, downY, x, y;
    private float tapX, tapY;
    private long lastTap = -1;
    private boolean tapCandidate, moveScheduled, clicked;
    private final Runnable sendMove = () -> {
        moveScheduled = false;
        if (finger != -1) publish(true, false);
    };

    Cv10PhoneTouchpad(Context context, String label, String description, Input input) {
        super(context);
        this.input = input;
        ViewConfiguration config = ViewConfiguration.get(context);
        slop = config.getScaledTouchSlop();
        doubleTapSlop = config.getScaledDoubleTapSlop();
        setText("");
        setContentDescription(description);
        setFocusable(true);
        setTextSize(19);
        setGravity(Gravity.CENTER);
        setTextColor(Cv10PhonePadSkin.TEXT);
        setBackground(Cv10PhonePadSkin.shell(this, 0xff19202a, 21));
        setClipToOutline(true);
        // Android accessibility activates the click directly.
        setOnClickListener(v -> {
            input.click(true);
            input.click(false);
        });
    }

    private int dp(int value) { return Cv10PhonePadSkin.dp(this, value); }

    private void publish(boolean active, boolean transition) {
        float dx = x - downX;
        float dy = downY - y;
        float radius = Math.max(1f, Math.min(getWidth(), getHeight()) * 0.32f);
        float denominator = Math.max(radius, (float) Math.hypot(dx, dy));
        float nx = dx / denominator;
        float ny = dy / denominator;
        if (active) skin.move(nx,ny,clicked); else skin.release();
        input.touch(active, active ? nx : 0f, active ? ny : 0f, transition);
    }

    private void finish() {
        removeCallbacks(sendMove);
        moveScheduled = false;
        if (clicked) {
            input.click(false);
            clicked = false;
        }
        if (finger != -1) publish(false, true);
        tapCandidate = false;
        finger = -1;
        setPressed(false);
        invalidate();
    }

    private void checkSlop(float sampleX, float sampleY) {
        float dx = sampleX - downX, dy = sampleY - downY;
        if (dx * dx + dy * dy > slop * slop) tapCandidate = false;
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        final int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_CANCEL) {
            finish();
            lastTap = -1;
            return true;
        }
        if (action == MotionEvent.ACTION_DOWN) {
            finish();
            finger = event.getPointerId(0);
            x = downX = event.getX();
            y = downY = event.getY();
            float dx = downX - tapX, dy = downY - tapY;
            long interval = event.getEventTime() - lastTap;
            clicked = lastTap >= 0 && interval <= ViewConfiguration.getDoubleTapTimeout()
                    && dx * dx + dy * dy <= (float) doubleTapSlop * doubleTapSlop;
            lastTap = -1;
            tapCandidate = !clicked;
            setPressed(true);
            publish(true, true);
            if (clicked) {
                performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
                input.click(true);
            }
        } else if (action == MotionEvent.ACTION_MOVE) {
            int i = event.findPointerIndex(finger);
            if (i < 0) return true;
            for (int h = 0; h < event.getHistorySize(); ++h)
                checkSlop(event.getHistoricalX(i, h), event.getHistoricalY(i, h));
            x = event.getX(i);
            y = event.getY(i);
            checkSlop(x, y);
            if (!moveScheduled) {
                moveScheduled = true;
                postOnAnimation(sendMove);
            }
        } else if (action == MotionEvent.ACTION_POINTER_DOWN) {
            tapCandidate = false;
        } else if (action == MotionEvent.ACTION_UP || (action == MotionEvent.ACTION_POINTER_UP
                && event.getPointerId(event.getActionIndex()) == finger)) {
            int i = event.getActionIndex();
            checkSlop(event.getX(i), event.getY(i));
            boolean tap = tapCandidate && action == MotionEvent.ACTION_UP
                    && event.getEventTime() - event.getDownTime() < ViewConfiguration.getLongPressTimeout();
            if (tap) {
                lastTap = event.getEventTime();
                tapX = downX;
                tapY = downY;
            }
            finish();
        }
        invalidate();
        return true;
    }

    @Override protected void onDetachedFromWindow() {
        finish();
        super.onDetachedFromWindow();
    }

    @Override protected void onDraw(Canvas canvas) {
        float radius = Math.min(dp(72), Math.min(getWidth(),getHeight()) * .46f);
        skin.draw(canvas,getWidth()/2f,getHeight()/2f,radius);
    }
}
