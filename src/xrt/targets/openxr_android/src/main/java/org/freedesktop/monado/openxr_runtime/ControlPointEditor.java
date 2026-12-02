// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.function.Consumer;

final class ControlPointEditor {
    private final Activity activity;
    private final Dialog dialog;
    private final ControlPointDraft draft;
    private final Consumer<ControlPointCalibration.Preview> preview;
    private final LinearLayout grid;
    private final TextView selection;
    private final Button grid3, grid5, undo;
    private Button[] points;
    private int point;
    private int pointer = -1;
    private float startX, startY;
    private ControlPointCalibration dragOrigin;

    ControlPointEditor(Activity activity, ControlPointCalibration starting,
                       Consumer<ControlPointCalibration.Preview> preview,
                       Consumer<ControlPointCalibration> save,
                       Consumer<ControlPointCalibration> export, Runnable close) {
        this.activity = activity;
        this.preview = preview;
        draft = new ControlPointDraft(starting);
        point = starting.center();
        dialog = new Dialog(activity, android.R.style.Theme_Material_Light_NoActionBar);
        dialog.setOnDismissListener(d -> close.run());

        LinearLayout content = stack();
        content.setBackgroundColor(activity.getColor(R.color.cv10_ui_surface));
        content.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(bars.left + dp(16), bars.top + dp(8), bars.right + dp(16), bars.bottom + dp(8));
            }
            return insets;
        });
        content.setPadding(dp(16), dp(8), dp(16), dp(8));
        TextView title = text(activity.getString(R.string.cv10_eye_editor), 22, R.color.cv10_ui_ink);
        if (Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        row(content, title, button(activity.getString(android.R.string.cancel), dialog::dismiss));

        LinearLayout upper = stack();
        content.addView(upper, new LinearLayout.LayoutParams(-1, 0, 1));
        grid3 = button("3×3", () -> resize(3));
        grid5 = button("5×5", () -> resize(5));
        undo = button(activity.getString(R.string.cv10_eye_undo), this::undo);
        row(upper, grid3, grid5, undo);
        TextView hint = text(activity.getString(R.string.cv10_eye_editor_hint), 14, R.color.cv10_ui_muted);
        hint.setPadding(0, dp(2), 0, dp(4));
        upper.addView(hint);
        grid = stack();
        upper.addView(grid, new LinearLayout.LayoutParams(-1, 0, 1));
        selection = text("", 14, R.color.cv10_ui_ink);
        selection.setPadding(0, dp(3), 0, dp(8));
        upper.addView(selection);

        TextView pad = new TextView(activity) {
            @Override public boolean onTouchEvent(MotionEvent event) {
                if (touch(this, event)) performClick();
                return true;
            }
            @Override public boolean performClick() { return super.performClick(); }
        };
        pad.setText(R.string.cv10_eye_pad);
        pad.setTextSize(18);
        pad.setTextColor(activity.getColor(R.color.cv10_ui_muted));
        pad.setGravity(Gravity.CENTER);
        pad.setBackground(panel());
        content.addView(pad, new LinearLayout.LayoutParams(-1, 0, 1));
        row(content, button(activity.getString(R.string.cv10_eye_export), () -> {
                    if (pointer < 0) export.accept(draft.field());
                }),
                button(activity.getString(R.string.cv10_eye_save), () -> {
                    if (pointer >= 0) return;
                    save.accept(draft.field());
                    dismiss();
                }));
        dialog.setContentView(content);
    }

    void show() {
        dialog.show();
        buildGrid();
        updatePreview();
    }

    void dismiss() { dialog.dismiss(); }

    private void buildGrid() {
        grid.removeAllViews();
        int side = draft.field().side;
        points = new Button[side * side];
        for (int y = 0; y < side; y++) {
            LinearLayout line = new LinearLayout(activity);
            grid.addView(line, new LinearLayout.LayoutParams(-1, 0, 1));
            for (int x = 0; x < side; x++) {
                int index = y * side + x;
                Button button = points[index] = button("", () -> {
                    if (pointer >= 0) return;
                    point = index;
                    updatePreview();
                });
                button.setContentDescription(activity.getString(R.string.cv10_eye_point_index, y + 1, x + 1));
                LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, -1, 1);
                size.setMargins(dp(2), dp(2), dp(2), dp(2));
                line.addView(button, size);
            }
        }
    }

    private void resize(int side) {
        if (pointer >= 0) return;
        ControlPointCalibration before = draft.field();
        if (before.side == side) return;
        draft.preview(before.resize(side));
        draft.commit(before);
        gridChanged(before.side);
    }

    private void undo() {
        if (pointer >= 0) return;
        int oldSide = draft.field().side;
        if (draft.undo().side != oldSide) gridChanged(oldSide);
        else updatePreview();
    }

    private void gridChanged(int oldSide) {
        int newSide = draft.field().side;
        float scale = (newSide - 1f) / (oldSide - 1);
        point = Math.round((point / oldSide) * scale) * newSide + Math.round((point % oldSide) * scale);
        buildGrid();
        updatePreview();
    }

    private boolean touch(View pad, MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                pointer = event.getPointerId(0);
                startX = event.getX();
                startY = event.getY();
                dragOrigin = draft.field();
            }
            case MotionEvent.ACTION_MOVE -> move(pad, event);
            case MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                if (event.getPointerId(event.getActionIndex()) == pointer) {
                    move(pad, event);
                    boolean tap = draft.field().equals(dragOrigin) && event.getActionMasked() == MotionEvent.ACTION_UP;
                    draft.commit(dragOrigin);
                    pointer = -1;
                    dragOrigin = null;
                    undo.setEnabled(draft.canUndo());
                    return tap;
                }
            }
            case MotionEvent.ACTION_CANCEL -> {
                if (dragOrigin != null) draft.preview(dragOrigin);
                pointer = -1;
                dragOrigin = null;
                updatePreview();
            }
        }
        return false;
    }

    private void move(View pad, MotionEvent event) {
        int index = event.findPointerIndex(pointer);
        if (index < 0) return;
        // Equal physical drag distances move equally on either axis.
        float scale = 220f / Math.max(1, pad.getWidth());
        int x = dragOrigin.offset(point, 0) + Math.round((event.getX(index) - startX) * scale);
        int y = dragOrigin.offset(point, 1) + Math.round((event.getY(index) - startY) * scale);
        ControlPointCalibration next = dragOrigin.withPoint(point, x, y);
        if (!next.equals(draft.field())) {
            draft.preview(next);
            updatePreview();
        }
    }

    private void updatePreview() {
        ControlPointCalibration field = draft.field();
        for (int i = 0; i < points.length; i++) {
            Button button = points[i];
            int x = field.offset(i, 0), y = field.offset(i, 1);
            String marker = x != 0 || y != 0 ? "◆" : "•";
            if (!marker.contentEquals(button.getText())) button.setText(marker);
            if ((i == point) != button.isSelected()) mark(button, i == point);
        }
        mark(grid3, field.side == 3);
        mark(grid5, field.side == 5);
        undo.setEnabled(draft.canUndo());
        selection.setText(activity.getString(R.string.cv10_eye_point_readout, point / field.side + 1,
                point % field.side + 1, field.offset(point, 0) / 10.0, field.offset(point, 1) / 10.0));
        preview.accept(new ControlPointCalibration.Preview(field, point));
    }

    private void mark(Button button, boolean active) {
        button.setSelected(active);
        button.setBackgroundTintList(ColorStateList.valueOf(activity.getColor(
                active ? R.color.cv10_ui_primary : R.color.cv10_ui_container)));
        button.setTextColor(activity.getColor(active ? R.color.cv10_ui_on_primary : R.color.cv10_ui_ink));
    }

    private GradientDrawable panel() {
        GradientDrawable background = new GradientDrawable();
        background.setColor(activity.getColor(R.color.cv10_ui_container));
        background.setStroke(dp(1), activity.getColor(R.color.cv10_ui_tint));
        background.setCornerRadius(dp(16));
        return background;
    }

    private LinearLayout stack() {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private void row(LinearLayout parent, View... children) {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        for (View child : children) row.addView(child, new LinearLayout.LayoutParams(0, -2, 1));
        parent.addView(row, new LinearLayout.LayoutParams(-1, -2));
    }

    private Button button(String label, Runnable pressed) {
        Button button = new Button(activity);
        button.setAllCaps(false);
        button.setText(label);
        button.setMinimumWidth(0);
        button.setMinWidth(0);
        button.setMinimumHeight(0);
        button.setMinHeight(dp(44));
        button.setPadding(dp(4), 0, dp(4), 0);
        button.setOnClickListener(view -> pressed.run());
        mark(button, false);
        return button;
    }

    private TextView text(String label, int size, int color) {
        TextView view = new TextView(activity);
        view.setText(label);
        view.setTextSize(size);
        view.setTextColor(activity.getColor(color));
        return view;
    }

    private int dp(int size) { return Math.round(activity.getResources().getDisplayMetrics().density * size); }
}
