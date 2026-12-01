// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import androidx.annotation.RequiresApi;

/** Owns the user-approved audio projection for precisely one CV10 recording. */
@RequiresApi(Build.VERSION_CODES.Q)
public final class Cv10RecordingProjectionService extends Service {
    static final String CONSENT = "org.freedesktop.monado.cv10.AUDIO_CONSENT";
    private static final String STOP = "org.freedesktop.monado.cv10.STOP_RECORDING";
    private static final String CHANNEL = "cv10_recording";
    private static final int NOTIFICATION = 7610;
    private int request;
    private MediaProjection projection;
    private final MediaProjection.Callback callback = new MediaProjection.Callback() {
        @Override public void onStop() {
            Cv10VrRecording.projectionEnded(request);
            stopSelf();
        }
    };

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && STOP.equals(intent.getAction())) {
            Cv10VrRecording.projectionEnded(request);
            stopSelf();
            return START_NOT_STICKY;
        }
        int ticket = intent == null ? 0 : intent.getIntExtra(Cv10RecordingConsentActivity.REQUEST, 0);
        if (projection != null || !Cv10VrRecording.awaitingConsent(ticket)) {
            if (projection == null) stopSelf();
            return START_NOT_STICKY;
        }
        request = ticket;
        try {
            startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            Intent consent = Build.VERSION.SDK_INT >= 33 ? intent.getParcelableExtra(CONSENT, Intent.class) :
                    intent.getParcelableExtra(CONSENT);
            MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
            projection = manager.getMediaProjection(Activity.RESULT_OK, consent);
            if (projection == null) throw new IllegalStateException("Audio projection unavailable");
            projection.registerCallback(callback, new Handler(Looper.getMainLooper()));
            if (!Cv10VrRecording.projectionReady(this, request, projection, this::stopSelf)) stopSelf();
        } catch (RuntimeException error) {
            Log.w("Cv10VrRecording", "Audio projection failed", error);
            Cv10VrRecording.consentFailed(this, request);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private Notification notification() {
        NotificationManager notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(CHANNEL,
                getString(R.string.cv10_video_notification), NotificationManager.IMPORTANCE_LOW));
        Intent stop = new Intent(this, getClass()).setAction(STOP);
        PendingIntent action = PendingIntent.getService(this, 0, stop, PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle(getString(R.string.cv10_video_notification))
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, getText(R.string.cv10_video_stop), action).build())
                .build();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        if (projection != null) {
            projection.unregisterCallback(callback);
            projection.stop();
            projection = null;
        }
        Cv10VrRecording.projectionEnded(request);
        super.onDestroy();
    }
}
