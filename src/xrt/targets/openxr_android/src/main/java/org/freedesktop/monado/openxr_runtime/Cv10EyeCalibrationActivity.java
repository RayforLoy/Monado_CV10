// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.app.Presentation;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.view.Display;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.Keep;
import androidx.appcompat.app.AppCompatActivity;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.freedesktop.monado.auxiliary.Cv10IpdSettings;
import org.freedesktop.monado.auxiliary.MonadoView;

public final class Cv10EyeCalibrationActivity extends AppCompatActivity {
    private static final String PROFILE = "eye_control_points";
    private static final String USE_PROFILE = "eye_use_control_points";
    private SharedPreferences prefs;
    private LinearLayout content;
    private ControlPointEditor editor;
    private ControlPointCalibration.Preview previewState;
    private Presentation presentation;
    private Cv10EyeCalibrationPreview chart;
    private String exportDraft;

    private final ActivityResultLauncher<String[]> importer =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri == null) return;
                try (var stream = getContentResolver().openInputStream(uri)) {
                    if (stream == null) throw new IOException("Missing input");
                    byte[] data = new byte[ControlPointCalibration.MAX_FILE_BYTES + 1];
                    int length = 0;
                    while (length < data.length) {
                        int count = stream.read(data, length, data.length - length);
                        if (count < 0) break;
                        length += count;
                    }
                    if (length == data.length) throw new IOException("Profile size");
                    save(ControlPointCalibration.decode(new String(data, 0, length, StandardCharsets.UTF_8)));
                } catch (IOException | IllegalArgumentException | SecurityException error) {
                    toast(R.string.cv10_eye_invalid);
                }
            });

    private final ActivityResultLauncher<String> exporter =
            registerForActivityResult(new ActivityResultContracts.CreateDocument("application/octet-stream"), uri -> {
                String data = exportDraft;
                exportDraft = null;
                if (uri == null || data == null) return;
                try (var stream = getContentResolver().openOutputStream(uri, "wt")) {
                    if (stream == null) throw new IOException("Missing output");
                    stream.write(data.getBytes(StandardCharsets.UTF_8));
                } catch (IOException | SecurityException error) {
                    toast(R.string.cv10_eye_file_error);
                }
            });

    @Keep
    public static int[] readActiveOffsets(Context context) {
        SharedPreferences prefs = Cv10IpdSettings.preferences(context);
        return prefs.getBoolean(USE_PROFILE, false) ? saved(prefs).nativeOffsets() : null;
    }

    private static ControlPointCalibration saved(SharedPreferences prefs) {
        try {
            String profile = prefs.getString(PROFILE, null);
            if (profile != null) return ControlPointCalibration.decode(profile);
        } catch (IllegalArgumentException | ClassCastException ignored) {
            // Leave factory optics active when a saved profile cannot be read.
        }
        return ControlPointCalibration.FACTORY;
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = Cv10IpdSettings.preferences(this);
        if (state != null) exportDraft = state.getString("export");
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(20 * getResources().getDisplayMetrics().density);
        content.setPadding(padding, padding, padding, padding);
        var scroll = new ScrollView(this);
        scroll.addView(content);
        setContentView(scroll);
        renderSettings();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putString("export", exportDraft);
        super.onSaveInstanceState(state);
    }

    private void renderSettings() {
        content.removeAllViews();
        var title = new TextView(this);
        title.setTextSize(24);
        title.setText(R.string.cv10_eye_title);
        content.addView(title);
        var hint = new TextView(this);
        hint.setText(R.string.cv10_eye_help);
        content.addView(hint);
        boolean custom = prefs.getBoolean(USE_PROFILE, false);
        button(R.string.cv10_eye_factory, () -> select(false)).setEnabled(custom);
        button(R.string.cv10_eye_saved, () -> select(true)).setEnabled(!custom && prefs.contains(PROFILE));
        button(R.string.cv10_eye_editor, this::openEditor);
        button(R.string.cv10_eye_import, () -> importer.launch(new String[]{"*/*"}));
        button(R.string.cv10_eye_export, () -> export(saved(prefs))).setEnabled(prefs.contains(PROFILE));
        button(android.R.string.cancel, this::finish);
    }

    private Button button(int label, Runnable listener) {
        var button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setOnClickListener(view -> listener.run());
        content.addView(button, new LinearLayout.LayoutParams(-1, -2));
        return button;
    }

    private void select(boolean enabled) {
        prefs.edit().putBoolean(USE_PROFILE, enabled).apply();
        renderSettings();
        toast(R.string.cv10_eye_reenter);
    }

    private void save(ControlPointCalibration field) {
        prefs.edit().putString(PROFILE, field.encode()).putBoolean(USE_PROFILE, true).apply();
        renderSettings();
        toast(R.string.cv10_eye_reenter);
    }

    private void export(ControlPointCalibration field) {
        exportDraft = field.encode();
        exporter.launch("eye-calibration.cv10");
    }

    private void openEditor() {
        if (editor != null) return;
        if (MonadoView.findCv10(this) == null) {
            toast(R.string.cv10_eye_connect);
            return;
        }
        editor = new ControlPointEditor(this, saved(prefs), next -> {
            previewState = next;
            resumePreview();
        }, this::save, this::export, () -> {
            editor = null;
            previewState = null;
            closePreview();
        });
        editor.show();
    }

    private void resumePreview() {
        if (previewState == null) return;
        if (presentation == null) {
            Display display = MonadoView.findCv10(this);
            if (display == null) return;
            var next = new Presentation(this, display, android.R.style.Theme_Material_NoActionBar_Fullscreen);
            var view = new Cv10EyeCalibrationPreview(next.getContext());
            next.setContentView(view);
            Window window = next.getWindow();
            window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                    | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
            var params = window.getAttributes();
            params.width = WindowManager.LayoutParams.MATCH_PARENT;
            params.height = WindowManager.LayoutParams.MATCH_PARENT;
            if (Build.VERSION.SDK_INT >= 30) params.setFitInsetsTypes(0);
            window.setAttributes(params);
            window.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
            next.setOnDismissListener(ignored -> {
                if (presentation == next) {
                    presentation = null;
                    chart = null;
                }
            });
            try {
                next.show();
            } catch (WindowManager.InvalidDisplayException | WindowManager.BadTokenException error) {
                toast(R.string.cv10_eye_connect);
                return;
            }
            presentation = next;
            chart = view;
        }
        chart.update(previewState);
    }

    private void closePreview() {
        var old = presentation;
        presentation = null;
        chart = null;
        if (old != null) old.dismiss();
    }

    @Override protected void onResume() {
        super.onResume();
        resumePreview();
    }

    @Override protected void onPause() {
        closePreview();
        super.onPause();
    }

    @Override protected void onDestroy() {
        if (editor != null) editor.dismiss();
        super.onDestroy();
    }

    private void toast(int message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }
}
