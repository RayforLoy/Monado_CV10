// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.ipc;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.provider.Settings;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

public final class Cv10PhonePadLayoutActivity extends Activity {
    private static final String DRAFT = "draft";
    private static final int ACCENT = 0xff8fe5ff;
    private Cv10PhonePadLayout layout, leftLayout, rightLayout;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        leftLayout = draft(saved, "left", false);
        rightLayout = draft(saved, "right", true);
        layout = saved == null || saved.getBoolean("right_selected", true) ? rightLayout : leftLayout;
        setContentView(new Editor());
    }

    private Cv10PhonePadLayout draft(Bundle state, String hand, boolean right) {
        int[] values = state == null ? null : state.getIntArray(DRAFT + hand);
        return values == null ? Cv10PhonePadLayout.read(this, right) : Cv10PhonePadLayout.fromWire(values);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putIntArray(DRAFT + "left", leftLayout.toWire());
        state.putIntArray(DRAFT + "right", rightLayout.toWire());
        state.putBoolean("right_selected", layout.right());
    }

    private final class Editor extends ViewGroup {
        private final LinearLayout toolbar;
        private final FrameLayout preview;
        private final Cv10PhonePadView pad;
        private final Handles handles;
        private final Button hand;

        Editor() {
            super(Cv10PhonePadLayoutActivity.this);
            setBackgroundColor(0xff1a222e);
            setOnApplyWindowInsetsListener((v, insets) -> {
                if (Build.VERSION.SDK_INT >= 30) {
                    android.graphics.Insets safe = insets.getInsets(
                            WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                    v.setPadding(safe.left, safe.top, safe.right, safe.bottom);
                } else {
                    v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                            insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
                }
                return insets;
            });
            toolbar = new LinearLayout(getContext());
            toolbar.setOrientation(LinearLayout.VERTICAL);
            toolbar.setPadding(dp(12), dp(8), dp(12), dp(6));
            TextView title = caption(R.string.cv10_pad_layout_title, 20, Cv10PhonePadSkin.TEXT);
            if (Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
            toolbar.addView(title);
            LinearLayout actions = new LinearLayout(getContext());
            actions.setGravity(Gravity.CENTER);
            addAction(actions, android.R.string.cancel, v -> finish(), false);
            addAction(actions, R.string.cv10_pad_layout_reset, v -> reset(), false);
            addAction(actions, R.string.cv10_pad_layout_save, v -> {
                leftLayout.save(getContext());
                rightLayout.save(getContext());
                finish();
            }, true);
            toolbar.addView(actions, new LinearLayout.LayoutParams(-1, -2));
            LinearLayout options = new LinearLayout(getContext());
            hand = addAction(options, handLabel(), v -> switchHand(), true);
            addAction(options, R.string.cv10_pad_controls, v -> chooseControls(), false);
            addAction(options, R.string.cv10_pad_volume_keys, v -> chooseVolumeKey(), false);
            toolbar.addView(options, new LinearLayout.LayoutParams(-1, -2));
            toolbar.addView(caption(R.string.cv10_pad_layout_drag, 13, Cv10PhonePadSkin.HINT));

            preview = new FrameLayout(getContext());
            preview.setPivotX(0);
            preview.setPivotY(0);
            pad = new Cv10PhonePadView(getContext(), getContext(), layout, new Cv10PhonePadView.Input() {
                @Override public void button(int bit, boolean down) {}
                @Override public void touch(boolean active, float x, float y, boolean edge) {}
                @Override public void recenter() {}
                @Override public void screenshot() {}
                @Override public void volume(float fraction) {}
                @Override public void suspend(boolean value) {}
            });
            pad.setElevation(0);
            pad.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            handles = new Handles();
            preview.addView(pad, new FrameLayout.LayoutParams(-1, -1));
            preview.addView(handles, new FrameLayout.LayoutParams(-1, -1));
            addView(preview);
            addView(toolbar);
        }

        private int dp(int value) { return Cv10PhonePadSkin.dp(this, value); }

        private TextView caption(int text, int sp, int color) {
            TextView view = new TextView(getContext());
            view.setGravity(Gravity.CENTER);
            view.setText(text);
            view.setTextColor(color);
            view.setTextSize(sp);
            return view;
        }

        private Button addAction(LinearLayout row, int label, OnClickListener click, boolean primary) {
            Button button = new Button(getContext());
            button.setAllCaps(false);
            button.setText(label);
            Cv10PhonePadSkin.style(button);
            if (primary) button.setTextColor(ACCENT);
            button.setOnClickListener(click);
            row.addView(button, new LinearLayout.LayoutParams(0, -2, 1));
            return button;
        }

        private int handLabel() { return layout.right() ? R.string.cv10_pad_right : R.string.cv10_pad_left; }

        private void switchHand() {
            handles.finishGesture(false);
            handles.selected = -1;
            layout = layout.right() ? leftLayout : rightLayout;
            hand.setText(handLabel());
            pad.setControlLayout(layout);
            handles.invalidate();
        }

        private void chooseControls() {
            int[] controls = Cv10PhonePadLayout.OPTIONAL;
            String[] names = new String[controls.length];
            boolean[] selected = new boolean[controls.length];
            for (int i = 0; i < controls.length; i++) {
                names[i] = getString(Cv10PhonePadLayout.label(controls[i]));
                selected[i] = layout.enabled(controls[i]);
            }
            new AlertDialog.Builder(getContext()).setTitle(R.string.cv10_pad_controls)
                    .setMultiChoiceItems(names, selected, (dialog, index, checked) -> selected[index] = checked)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                        handles.finishGesture(false);
                        handles.selected = -1;
                        for (int i = 0; i < controls.length; i++) layout.enable(controls[i], selected[i]);
                        pad.refreshLayout();
                        handles.invalidate();
                    }).show();
        }

        private void chooseVolumeKey() {
            String[] options = {getString(R.string.cv10_pad_volume_up), getString(R.string.cv10_pad_volume_down)};
            new AlertDialog.Builder(getContext()).setTitle(R.string.cv10_pad_volume_keys)
                    .setItems(options, (dialog, key) -> chooseVolumeBinding(key, options[key]))
                    .setNeutralButton(R.string.cv10_pad_volume_access, (dialog, which) ->
                            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)))
                    .setNegativeButton(android.R.string.cancel, null).show();
        }

        private void chooseVolumeBinding(int axis, String title) {
            int[] controls = Cv10PhonePadLayout.KEY_CHOICES;
            String[] names = new String[controls.length];
            int selected = 0;
            for (int i = 0; i < controls.length; i++) {
                names[i] = getString(Cv10PhonePadLayout.label(controls[i]));
                if (controls[i] == layout.keyControl(axis)) selected = i;
            }
            new AlertDialog.Builder(getContext()).setTitle(title)
                    .setSingleChoiceItems(names, selected, (dialog, index) -> {
                        layout.setKeyControl(axis, controls[index]);
                        dialog.dismiss();
                    }).setNegativeButton(android.R.string.cancel, null).show();
        }

        private void reset() {
            handles.finishGesture(false);
            handles.selected = -1;
            layout.reset();
            pad.refreshLayout();
            handles.invalidate();
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int width = MeasureSpec.getSize(widthSpec), height = MeasureSpec.getSize(heightSpec);
            setMeasuredDimension(width, height);
            int w = Math.max(0, width - getPaddingLeft() - getPaddingRight());
            int h = Math.max(0, height - getPaddingTop() - getPaddingBottom());
            toolbar.measure(exact(w), MeasureSpec.makeMeasureSpec(h, MeasureSpec.AT_MOST));
            // Scale the whole phone panel to fit beneath the toolbar. Editing and playback use the
            // same control plane even though the toolbar reduces the visible preview.
            preview.measure(exact(Math.min(w, h)), exact(Math.max(w, h)));
        }

        private int exact(int size) { return MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY); }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int w = toolbar.getMeasuredWidth(), h = toolbar.getMeasuredHeight();
            int left = getPaddingLeft(), top = getPaddingTop();
            toolbar.layout(left, top, left + w, top + h);
            int phoneWidth = preview.getMeasuredWidth(), phoneHeight = preview.getMeasuredHeight();
            int remaining = Math.max(0, b - t - top - getPaddingBottom() - h - dp(8));
            float scale = Math.min((float) Math.max(0, w - dp(16)) / Math.max(1, phoneWidth),
                    (float) remaining / Math.max(1, phoneHeight));
            int x = left + Math.round((w - scale * phoneWidth) / 2);
            int y = top + h + Math.round((remaining - scale * phoneHeight) / 2);
            preview.layout(x, y, x + phoneWidth, y + phoneHeight);
            preview.setScaleX(scale);
            preview.setScaleY(scale);
            handles.invalidate();
        }

        private final class Handles extends View {
            private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final int touchSlop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
            private int selected = -1, pointer = -1;
            private boolean resizing, moved;
            private float downX, downY;
            private Rect start, area;
            private int[] oldPlacement;

            Handles() {
                super(Editor.this.getContext());
                setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            }

            @Override protected void onDraw(Canvas canvas) {
                if (selected < 0) return;
                Rect rect = pad.controlBounds(selected);
                paint.setColor(ACCENT);
                paint.setStrokeWidth(dp(2));
                paint.setStyle(Paint.Style.STROKE);
                canvas.drawRoundRect(rect.left + dp(2), rect.top + dp(2), rect.right - dp(2),
                        rect.bottom - dp(2), dp(12), dp(12), paint);
                paint.setStyle(Paint.Style.FILL);
                float x = handleX(rect), y = handleY(rect);
                canvas.drawCircle(x, y, dp(10), paint);
                paint.setColor(Cv10PhonePadSkin.BACKGROUND);
                canvas.drawLine(x - dp(4), y + dp(4), x + dp(4), y - dp(4), paint);
                canvas.drawLine(x, y + dp(4), x + dp(4), y, paint);
            }

            private int handleX(Rect rect) { return rect.right - dp(11); }
            private int handleY(Rect rect) { return rect.bottom - dp(11); }

            @Override public boolean onTouchEvent(MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        beginGesture(event);
                        break;
                    case MotionEvent.ACTION_MOVE:
                        int index = event.findPointerIndex(pointer);
                        if (index >= 0) move(event.getX(index), event.getY(index));
                        break;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_POINTER_UP:
                        int up = event.getActionIndex();
                        if (pointer >= 0 && event.getPointerId(up) == pointer) {
                            move(event.getX(up), event.getY(up));
                            finishGesture(false);
                        }
                        break;
                    case MotionEvent.ACTION_CANCEL:
                        finishGesture(true);
                        break;
                    default:
                        break;
                }
                return true;
            }

            private void beginGesture(MotionEvent event) {
                downX = event.getX();
                downY = event.getY();
                resizing = false;
                if (selected >= 0) {
                    Rect bounds = pad.controlBounds(selected);
                    resizing = Math.hypot(downX - handleX(bounds), downY - handleY(bounds)) <= dp(22);
                }
                if (!resizing) {
                    selected = -1;
                    for (int i = Cv10PhonePadLayout.CONTROL_COUNT - 1; i >= 0; i--) {
                        if (pad.controlBounds(i).contains((int) downX, (int) downY)) {
                            selected = i;
                            break;
                        }
                    }
                }
                if (selected >= 0) {
                    start = pad.controlBounds(selected);
                    area = pad.controlArea();
                    oldPlacement = layout.placement(selected);
                    pointer = event.getPointerId(0);
                }
                invalidate();
            }

            private void move(float x, float y) {
                if (area == null || area.isEmpty()) return;
                int dx = Math.round(x - downX), dy = Math.round(y - downY);
                if (!moved && Math.hypot(dx, dy) < touchSlop) return;
                moved = true;
                Rect next = new Rect(start);
                if (resizing) {
                    int minimum = pad.minimumControlSize(selected);
                    next.right = Cv10PhonePadLayout.clamp(start.right + dx, start.left + minimum, area.right);
                    next.bottom = Cv10PhonePadLayout.clamp(start.bottom + dy, start.top + minimum, area.bottom);
                } else {
                    next.offsetTo(Cv10PhonePadLayout.clamp(start.left + dx, area.left, area.right - start.width()),
                            Cv10PhonePadLayout.clamp(start.top + dy, area.top, area.bottom - start.height()));
                }
                layout.place(selected, area, next);
                pad.refreshLayout();
            }

            private void finishGesture(boolean cancelled) {
                if (cancelled && moved) {
                    layout.restorePlacement(selected, oldPlacement);
                    pad.refreshLayout();
                }
                pointer = -1;
                moved = false;
            }
        }
    }
}
