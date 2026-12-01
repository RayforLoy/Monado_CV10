// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;

/** Obtains Android consent for playback capture. No phone display is created. */
public final class Cv10RecordingConsentActivity extends Activity {
    static final String REQUEST = "org.freedesktop.monado.cv10.RECORDING_REQUEST";
    private static final int AUDIO = 1, PROJECTION = 2;
    private int request;
    private boolean handedOff;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        request = getIntent().getIntExtra(REQUEST, 0);
        if (!Cv10VrRecording.awaitingConsent(request)) {
            finish();
        } else if (state == null) {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                requestProjection();
            } else {
                requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO}, AUDIO);
            }
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code != AUDIO) return;
        if (results.length != 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            requestProjection();
        } else {
            Cv10VrRecording.consentFailed(this, request);
            finish();
        }
    }

    private void requestProjection() {
        try {
            MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
            Intent consent = Build.VERSION.SDK_INT >= 34
                    ? manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                    : manager.createScreenCaptureIntent();
            startActivityForResult(consent, PROJECTION);
        } catch (RuntimeException e) {
            Log.w("Cv10VrRecording", "Could not request playback capture", e);
            Cv10VrRecording.consentFailed(this, request);
            finish();
        }
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code != PROJECTION) return;
        if (result == RESULT_OK && data != null && Cv10VrRecording.awaitingConsent(request)) {
            Intent service = new Intent(this, Cv10RecordingProjectionService.class).putExtra(REQUEST, request)
                    .putExtra(Cv10RecordingProjectionService.CONSENT, data);
            try {
                startForegroundService(service);
                handedOff = true;
            }
            catch (RuntimeException e) {
                Log.w("Cv10VrRecording", "Could not start playback capture service", e);
                Cv10VrRecording.consentFailed(this, request);
            }
        } else {
            Cv10VrRecording.consentFailed(this, request);
        }
        finish();
    }

    @Override protected void onDestroy() {
        if (isFinishing() && !handedOff) Cv10VrRecording.consentFailed(this, request);
        super.onDestroy();
    }
}
