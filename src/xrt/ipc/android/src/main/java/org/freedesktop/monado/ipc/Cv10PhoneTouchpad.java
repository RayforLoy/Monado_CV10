// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.ipc;

import android.content.Context;
import android.graphics.Canvas;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

/** A floating stick whose origin is fixed at the initial touch until that finger lifts. */
final class Cv10PhoneTouchpad extends View {
    interface Input {
        void report(boolean active, float x, float y, boolean clicked, boolean transition);
    }

    private final Input input;
    private final float travelFraction, maxTravel;
    private final boolean coalesceMoves;
    private final Cv10StickSkin skin = new Cv10StickSkin();
    private final int slop;
    private final int doubleTapSlop;
    private View drawingLayer;
    private int pointer = -1;
    private float originX, originY, axisX, axisY;
    private float tapX, tapY;
    private long lastTap = -1;
    private boolean tapCandidate, moveScheduled, clicked;

    private final Runnable sendMove = () -> {
        moveScheduled = false;
        if (pointer != -1) report(false);
    };

    Cv10PhoneTouchpad(Context context, String description, float travelFraction,
                      int maxTravelDp, boolean coalesceMoves, Input input) {
        super(context);
        this.input = input;
        this.travelFraction = travelFraction;
        maxTravel = maxTravelDp == 0 ? Float.POSITIVE_INFINITY : Cv10PhonePadSkin.dp(this, maxTravelDp);
        this.coalesceMoves = coalesceMoves;
        ViewConfiguration config = ViewConfiguration.get(context);
        slop = config.getScaledTouchSlop();
        doubleTapSlop = config.getScaledDoubleTapSlop();
        setContentDescription(description);
        setFocusable(true);
    }

    // Draw in the controller's coordinate space so the ring can cross a touch zone's edge.
    void setDrawingLayer(View layer) { drawingLayer = layer; }

    void drawStick(Canvas canvas, int left, int top) {
        if (pointer == -1 || getVisibility() != VISIBLE) return;
        float radius = Math.min(Cv10PhonePadSkin.dp(this, 72), Math.min(getWidth(), getHeight()) * .44f);
        skin.draw(canvas, left + originX, top + originY, radius, axisX, axisY, clicked);
    }

    private void report(boolean transition) {
        input.report(pointer != -1, axisX, axisY, clicked, transition);
    }

    void cancelTouch() {
        lastTap = -1;
        finish();
    }

    private void finish() {
        removeCallbacks(sendMove);
        moveScheduled = false;
        if (pointer == -1) return;
        pointer = -1;
        axisX = axisY = 0;
        clicked = tapCandidate = false;
        drawingLayer.invalidate();
        report(true);
    }

    private void checkSlop(float x, float y) {
        float dx = x - originX, dy = y - originY;
        if (dx * dx + dy * dy > slop * slop) tapCandidate = false;
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                finish();
                pointer = event.getPointerId(0);
                originX = event.getX();
                originY = event.getY();
                float dx = originX - tapX, dy = originY - tapY;
                clicked = lastTap >= 0 && event.getEventTime() - lastTap <= ViewConfiguration.getDoubleTapTimeout()
                        && dx * dx + dy * dy <= (float) doubleTapSlop * doubleTapSlop;
                lastTap = -1;
                tapCandidate = !clicked;
                if (clicked) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                drawingLayer.invalidate();
                report(true);
                break;
            case MotionEvent.ACTION_MOVE:
                int index = event.findPointerIndex(pointer);
                if (index >= 0) move(event, index);
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                tapCandidate = false;
                break;
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_UP:
                int up = event.getActionIndex();
                if (event.getPointerId(up) == pointer) {
                    checkSlop(event.getX(up), event.getY(up));
                    if (event.getActionMasked() == MotionEvent.ACTION_UP && tapCandidate
                            && event.getEventTime() - event.getDownTime() < ViewConfiguration.getLongPressTimeout()) {
                        lastTap = event.getEventTime();
                        tapX = originX;
                        tapY = originY;
                    }
                    finish();
                }
                break;
            case MotionEvent.ACTION_CANCEL:
                cancelTouch();
                break;
            default:
                break;
        }
        return true;
    }

    private void move(MotionEvent event, int index) {
        if (tapCandidate) {
            for (int h = 0; h < event.getHistorySize(); ++h) {
                checkSlop(event.getHistoricalX(index, h), event.getHistoricalY(index, h));
            }
        }
        float x = event.getX(index), y = event.getY(index);
        checkSlop(x, y);
        float dx = x - originX, dy = originY - y;
        float travel = Math.max(1f, Math.min(maxTravel,
                Math.min(getWidth(), getHeight()) * travelFraction));
        float scale = Math.max(travel, (float) Math.hypot(dx, dy));
        axisX = dx / scale;
        axisY = dy / scale;
        drawingLayer.invalidate();
        if (!coalesceMoves) {
            report(false);
        } else if (!moveScheduled) {
            moveScheduled = true;
            postOnAnimation(sendMove);
        }
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused) cancelTouch();
    }

    @Override protected void onDetachedFromWindow() {
        cancelTouch();
        super.onDetachedFromWindow();
    }
}
