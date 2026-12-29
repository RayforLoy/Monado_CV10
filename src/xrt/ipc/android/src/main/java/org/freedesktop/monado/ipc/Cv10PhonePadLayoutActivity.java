// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.ipc;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.provider.Settings;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;

public final class Cv10PhonePadLayoutActivity extends Activity {
    private static final String DRAFT = "draft";
    private static final int ACCENT = 0xff8fe5ff;
    private Cv10PhonePadLayout layout, leftLayout, rightLayout;

    private Editor editor;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        leftLayout = draft(saved, "left", false);
        rightLayout = draft(saved, "right", true);
        layout = saved == null
                ? (org.freedesktop.monado.auxiliary.Cv10ControllerRoles.phoneIsRight(this) ? rightLayout : leftLayout)
                : saved.getBoolean("right_selected", true) ? rightLayout : leftLayout;
        editor = new Editor();
        setContentView(editor);
        immersive();
    }

    private void immersive() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY |
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_FULLSCREEN |
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION |
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus) immersive();
    }

    @Override public void onBackPressed() { editor.tools(); }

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
        private final Button menu;
        private final Cv10PhonePadView pad;
        private final Handles handles;
        private boolean trying;
        private int topInset, rightInset;

        Editor() {
            super(Cv10PhonePadLayoutActivity.this);
            setOnApplyWindowInsetsListener((view,insets) -> {
                if (Build.VERSION.SDK_INT >= 28 && insets.getDisplayCutout() != null) {
                    topInset = insets.getDisplayCutout().getSafeInsetTop();
                    rightInset = insets.getDisplayCutout().getSafeInsetRight();
                    requestLayout();
                }
                return insets;
            });
            pad = new Cv10PhonePadView(getContext(), getContext(), layout, new Cv10PhonePadView.Input() {
                @Override public void button(int bit, boolean down) {}
                @Override public void touch(boolean active, float x, float y, boolean edge) {}
                @Override public void recenter() {}
                @Override public void swapHands() {
                    org.freedesktop.monado.auxiliary.Cv10ControllerRoles.swapHands(getContext());
                    selectHand(org.freedesktop.monado.auxiliary.Cv10ControllerRoles.phoneIsRight(getContext()));
                }
                @Override public void screenshot() {}
                @Override public void volume(float fraction) {}
                @Override public void suspend(boolean value) { setPreviewSuspended(value); }
            });
            pad.setElevation(0);
            pad.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            handles = new Handles();
            addView(pad);
            addView(handles);
            menu = new Button(getContext());
            menu.setText(R.string.pad_edit);
            menu.setAllCaps(false);
            menu.setOnClickListener(v -> { if (trying) setTrying(false); else tools(); });
            addView(menu);
        }

        private void setPreviewSuspended(boolean suspended) { pad.setSuspended(suspended); }
        private int dp(int value) { return Cv10PhonePadSkin.dp(this, value); }

        private void tools() {
            // List both hands explicitly; a toggle labelled with the current hand
            // reads as if tapping it selects that hand, which is the opposite.
            String left = getString(R.string.cv10_pad_left);
            String right = getString(R.string.cv10_pad_right);
            String[] items = {getString(trying ? R.string.pad_edit : R.string.pad_try),
                    (layout.right() ? "" : "\u2713 ") + left,
                    (layout.right() ? "\u2713 " : "") + right,
                    getString(R.string.cv10_pad_controls),
                    getString(R.string.cv10_pad_volume_keys),getString(R.string.cv10_pad_layout_reset),
                    getString(R.string.cv10_pad_layout_save),getString(android.R.string.cancel)};
            new AlertDialog.Builder(getContext()).setTitle(R.string.cv10_pad_layout_title)
                    .setItems(items,(dialog,index) -> {
                        switch (index) {
                        case 0: setTrying(!trying); break;
                        case 1: selectHand(false); setTrying(false); break;
                        case 2: selectHand(true); setTrying(false); break;
                        case 3: chooseControls(); break;
                        case 4: chooseVolumeKey(); break;
                        case 5: reset(); setTrying(false); break;
                        case 6: leftLayout.save(getContext()); rightLayout.save(getContext()); finish(); break;
                        case 7: finish(); break;
                        }
                    }).show();
        }

        private void setTrying(boolean value) {
            trying = value;
            handles.finishGesture(false);
            handles.setVisibility(value ? GONE : VISIBLE);
            menu.setText(value ? R.string.pad_finish_try : R.string.pad_edit);
            pad.setImportantForAccessibility(value ? View.IMPORTANT_FOR_ACCESSIBILITY_AUTO :
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            if (value) android.widget.Toast.makeText(getContext(),R.string.pad_try_back,
                    android.widget.Toast.LENGTH_LONG).show();
            else pad.resetPreviewMode();
        }

        private void selectHand(boolean right) {
            handles.finishGesture(false);
            handles.selected = -1;
            layout = right ? rightLayout : leftLayout;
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
            pad.measure(exact(width),exact(height));
            handles.measure(exact(Math.min(width,height)),exact(Math.max(width,height)));
            menu.measure(MeasureSpec.makeMeasureSpec(width,MeasureSpec.AT_MOST),
                    MeasureSpec.makeMeasureSpec(height,MeasureSpec.AT_MOST));
        }

        private int exact(int size) { return MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY); }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int w = r-l, h = b-t;
            pad.layout(0,0,w,h);
            handles.layout(0,0,handles.getMeasuredWidth(),handles.getMeasuredHeight());
            int rotation = getDisplay() == null ? 0 : getDisplay().getRotation();
            int degrees = w <= h ? 0 : rotation == android.view.Surface.ROTATION_270 ? 90 : -90;
            handles.setPivotX(0); handles.setPivotY(0);
            handles.setRotation(degrees);
            handles.setTranslationX(degrees == 90 ? w : 0);
            handles.setTranslationY(degrees == -90 ? h : 0);
            int right = w-rightInset-dp(6), top = topInset+dp(4);
            menu.layout(right-menu.getMeasuredWidth(),top,right,top+menu.getMeasuredHeight());
            handles.invalidate();
        }

        private final class Handles extends View {
            private final TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            private final DashPathEffect dashed = new DashPathEffect(new float[] {dp(6), dp(5)}, 0);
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
                drawTouchZone(canvas);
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

            private void drawTouchZone(Canvas canvas) {
                Rect zone = pad.controlBounds(Cv10PhonePadLayout.JOYSTICK);
                if (zone.isEmpty()) return;
                paint.setColor(Cv10PhonePadSkin.HINT);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(dp(1));
                paint.setPathEffect(dashed);
                canvas.drawRoundRect(zone.left + dp(4), zone.top + dp(4), zone.right - dp(4),
                        zone.bottom - dp(4), dp(12), dp(12), paint);
                paint.setPathEffect(null);
                paint.setStyle(Paint.Style.FILL);
                paint.setTextAlign(Paint.Align.CENTER);
                paint.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP,
                        14, getResources().getDisplayMetrics()));
                String label = getString(R.string.cv10_pad_touch_zone);
                CharSequence text = TextUtils.ellipsize(label, paint,
                        Math.max(0, zone.width() - dp(20)), TextUtils.TruncateAt.END);
                canvas.drawText(text, 0, text.length(), zone.exactCenterX(),
                        zone.exactCenterY() - (paint.ascent() + paint.descent()) / 2, paint);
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
