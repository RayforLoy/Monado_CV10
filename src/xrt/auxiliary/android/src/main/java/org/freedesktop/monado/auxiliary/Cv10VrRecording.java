// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;
import android.view.PixelCopy;
import android.view.Surface;
import android.widget.Toast;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/** Captures Monado's own CV10 surface in the runtime process. */
public final class Cv10VrRecording {
    private static final String TAG = "Cv10VrRecording";
    private static final int WIDTH = 1600;
    private static final int HEIGHT = 800;
    private static final int FPS = 30;
    private static final int COPY_TIMEOUT_MS = 3000;
    private static final int SURFACE_RECREATE_MS = 1500;
    private static final int AUDIO_START_TIMEOUT_MS = 750;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    // The UI state and surface registration are owned by the main thread.
    private static final Set<Runnable> listeners = new LinkedHashSet<>();
    private static Surface source;
    private static boolean waiting;
    private static boolean requesting;
    private static int request, sequence, clientUid = -1;
    private static MediaProjection projection;
    private static Runnable releaseProjection;
    private static Capture capture;
    private static final Runnable finishWithoutSurface = () -> {
        if (source == null && capture != null) stop();
    };
    private static final Runnable finishWithoutClient = () -> {
        if (clientUid < 0 && capture != null) stop();
    };

    private static final class Worker {
        static final Handler handler;
        static {
            HandlerThread thread = new HandlerThread("CV10 video capture", Process.THREAD_PRIORITY_BACKGROUND);
            thread.start();
            handler = new Handler(thread.getLooper());
        }
    }

    private Cv10VrRecording() {}

    public static boolean supported() { return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q; }

    public static int buttonLabel() {
        if (requesting) return R.string.cv10_video_authorizing;
        if (waiting) return R.string.cv10_video_cancel;
        if (capture == null) return R.string.cv10_video_start;
        return capture.stopping ? R.string.cv10_video_saving : R.string.cv10_video_stop;
    }

    public static boolean buttonEnabled() { return supported() && !requesting && (capture == null || !capture.stopping); }

    public static boolean isWaiting() { return waiting; }

    public static void addListener(Runnable listener) { listeners.add(listener); }

    public static void removeListener(Runnable listener) { listeners.remove(listener); }

    private static void changed() {
        for (Runnable listener : new ArrayList<>(listeners)) listener.run();
    }

    public static void toggle(Context context, boolean armIfWaiting) {
        if (!buttonEnabled()) return;
        Context app = context.getApplicationContext();
        if (capture != null) {
            stop();
        } else if (waiting) {
            clearProjection();
        } else if (armIfWaiting || (source != null && source.isValid())) {
            Intent consent = requestConsent(app);
            try {
                app.startActivity(consent);
            } catch (RuntimeException error) {
                Log.w(TAG, "Could not display recording consent", error);
                consentFailed(app, request);
            }
        } else {
            toast(app, R.string.cv10_capture_unavailable);
        }
    }

    private static Intent requestConsent(Context app) {
        requesting = true;
        request = ++sequence;
        changed();
        return new Intent(app, Cv10RecordingConsentActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(Cv10RecordingConsentActivity.REQUEST, request);
    }

    static boolean awaitingConsent(int ticket) { return requesting && request == ticket; }

    static void consentFailed(Context app, int ticket) {
        if (!awaitingConsent(ticket)) return;
        clearProjection();
        toast(app, R.string.cv10_video_consent_required);
    }

    static boolean projectionReady(Context context, int ticket, MediaProjection media, Runnable release) {
        if (!awaitingConsent(ticket)) return false;
        Context app = context.getApplicationContext();
        requesting = false;
        waiting = true;
        projection = media;
        releaseProjection = release;
        if (!beginIfReady(app)) {
            toast(app, R.string.cv10_video_waiting);
            changed();
        }
        return true;
    }

    static void projectionEnded(int ticket) {
        if (ticket == 0 || request != ticket) return;
        clearProjection();
        if (capture != null) stop();
    }

    private static void clearProjection() {
        Runnable release = releaseProjection;
        request = 0;
        requesting = waiting = false;
        projection = null;
        releaseProjection = null;
        if (release != null) release.run();
        changed();
    }

    public static void activeClient(Context context, int uid) {
        clientUid = uid;
        MAIN.removeCallbacks(finishWithoutClient);
        if (capture != null) {
            if (uid < 0) MAIN.postDelayed(finishWithoutClient, SURFACE_RECREATE_MS);
            else if (capture.uid != uid) stop();
        } else {
            beginIfReady(context.getApplicationContext());
        }
    }

    static void attach(Context context, Surface surface) {
        if (!supported()) return;
        if (source == surface) return;
        source = surface;
        MAIN.removeCallbacks(finishWithoutSurface);
        if (capture != null && !capture.stopping) capture.useSurface(surface);
        beginIfReady(context.getApplicationContext());
    }

    static void detach(Surface surface) {
        if (source != surface) return;
        source = null;
        if (capture != null && !capture.stopping) {
            capture.useSurface(null);
            // OpenXR can recreate its presentation during startup or after a mode change.
            MAIN.postDelayed(finishWithoutSurface, SURFACE_RECREATE_MS);
        }
    }

    private static boolean beginIfReady(Context app) {
        if (!waiting || projection == null || capture != null || clientUid < 0 ||
                source == null || !source.isValid()) return false;
        waiting = false;
        capture = new Capture(app, source, clientUid, projection);
        Worker.handler.post(capture::start);
        changed();
        return true;
    }

    private static void stop() {
        if (capture.stopping) return;
        capture.stopping = true;
        MAIN.removeCallbacks(finishWithoutSurface);
        MAIN.removeCallbacks(finishWithoutClient);
        Worker.handler.post(capture::stopWhenIdle);
        changed();
    }

    private static void toast(Context app, int message) {
        Toast.makeText(app, message, Toast.LENGTH_SHORT).show();
    }

    private static final class Capture {
        private final Context app;
        private final int uid;
        private final MediaProjection projection;
        private volatile Surface source;
        private final ContentResolver resolver;
        private final Runnable copy = this::copyFrame;
        private final Runnable startFrames = this::startCopying;
        private final String filename = "CV10_"
                + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.ROOT).format(new Date()) + ".mp4";
        private ParcelFileDescriptor file;
        private Uri uri;
        private Cv10RecordingMuxer muxer;
        private Cv10RecordingAudio audio;
        private MediaCodec encoder;
        private Surface encoderSurface;
        private Bitmap frame;
        private volatile boolean stopping;
        // Frame copies, file writes and encoder teardown all run on Worker.handler.
        private boolean copying, finished, startedCopying;
        private Throwable failure;
        private int frames;
        private long nextFrameMs, lastFrameMs;
        private long originUs, firstCanvasUs, firstEncodedUs = -1;

        Capture(Context app, Surface source, int uid, MediaProjection projection) {
            this.app = app;
            this.source = source;
            this.uid = uid;
            this.projection = projection;
            resolver = app.getContentResolver();
        }

        void useSurface(Surface surface) {
            source = surface;
            Worker.handler.post(() -> {
                if (finished || stopping || copying || !startedCopying) return;
                Worker.handler.removeCallbacks(copy);
                if (source != null) {
                    nextFrameMs = lastFrameMs = SystemClock.uptimeMillis();
                    copyFrame();
                }
            });
        }

        void start() {
            if (stopping) {
                finish(null);
                return;
            }
            try {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Video.Media.DISPLAY_NAME, filename);
                values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
                values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Monado CV10");
                values.put(MediaStore.Video.Media.IS_PENDING, 1);
                uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
                if (uri == null) throw new IOException("No MediaStore video entry");
                file = resolver.openFileDescriptor(uri, "rw");
                if (file == null) throw new IOException("Could not open the video file");

                muxer = new Cv10RecordingMuxer(file.getFileDescriptor());
                MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, WIDTH, HEIGHT);
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                format.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
                format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
                format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
                format.setInteger(MediaFormat.KEY_BIT_RATE, 8_000_000);
                encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                encoderSurface = encoder.createInputSurface();
                frame = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
                encoder.start();
                originUs = System.nanoTime() / 1000;
                audio = new Cv10RecordingAudio(muxer, projection, uid, originUs,
                        () -> Worker.handler.post(startFrames));
                audio.start();
                Worker.handler.postDelayed(startFrames, AUDIO_START_TIMEOUT_MS);
                Log.i(TAG, "Recording " + filename + " with playback UID " + uid);
            } catch (IOException | RuntimeException | OutOfMemoryError error) {
                finish(error);
            }
        }

        private void startCopying() {
            if (finished || stopping || startedCopying) return;
            startedCopying = true;
            Worker.handler.removeCallbacks(startFrames);
            nextFrameMs = lastFrameMs = SystemClock.uptimeMillis();
            copyFrame();
        }

        private void copyFrame() {
            if (finished) return;
            if (stopping) {
                finish(null);
                return;
            }
            Surface current = source;
            if (current == null) return;
            try {
                if (!current.isValid()) {
                    retryFrame(PixelCopy.ERROR_SOURCE_INVALID);
                    return;
                }
                copying = true;
                PixelCopy.request(current, frame, result -> copied(current, result), Worker.handler);
            } catch (RuntimeException | IOException error) {
                copying = false;
                finish(error);
            }
        }

        private void copied(Surface copiedFrom, int result) {
            copying = false;
            if (stopping) {
                finish(null);
                return;
            }
            Surface current = source;
            if (current == null) return;
            if (current != copiedFrom) {
                nextFrameMs = lastFrameMs = SystemClock.uptimeMillis();
                copyFrame();
                return;
            }
            try {
                if (result == PixelCopy.SUCCESS) {
                    Canvas canvas = encoderSurface.lockHardwareCanvas();
                    try {
                        Cv10VrScreenshot.drawUprightEyes(canvas, frame);
                    } finally {
                        if (frames == 0) firstCanvasUs = System.nanoTime() / 1000;
                        encoderSurface.unlockCanvasAndPost(canvas);
                    }
                    ++frames;
                    drainVideo(0);
                    lastFrameMs = SystemClock.uptimeMillis();
                    scheduleFrame();
                } else {
                    retryFrame(result);
                }
            } catch (RuntimeException | IOException error) {
                finish(error);
            }
        }

        private void retryFrame(int result) throws IOException {
            if (SystemClock.uptimeMillis() - lastFrameMs > COPY_TIMEOUT_MS) {
                throw new IOException("No CV10 frame, PixelCopy result " + result);
            }
            scheduleFrame();
        }

        private void scheduleFrame() {
            nextFrameMs = Math.max(nextFrameMs + 1000 / FPS, SystemClock.uptimeMillis());
            Worker.handler.postAtTime(copy, nextFrameMs);
        }

        void stopWhenIdle() {
            if (!copying) finish(null);
        }

        private boolean drainVideo(long timeout) {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            for (;;) {
                int index = encoder.dequeueOutputBuffer(info, timeout);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    muxer.format(false, encoder.getOutputFormat());
                } else if (index >= 0) {
                    ByteBuffer encoded = encoder.getOutputBuffer(index);
                    if (encoded != null && info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        if (firstEncodedUs < 0) firstEncodedUs = info.presentationTimeUs;
                        info.presentationTimeUs = Math.max(0, firstCanvasUs - originUs +
                                info.presentationTimeUs - firstEncodedUs);
                        muxer.sample(false, encoded, info);
                    }
                    encoder.releaseOutputBuffer(index, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return true;
                } else {
                    return false;
                }
                timeout = 0;
            }
        }

        private void finish(Throwable error) {
            if (finished) return;
            if (error != null) failure = error;
            // An in-flight PixelCopy still owns the bitmap.
            if (copying) {
                stopping = true;
                return;
            }
            finished = true;
            Worker.handler.removeCallbacks(copy);
            Worker.handler.removeCallbacks(startFrames);
            boolean saved = closeEncoder();
            try {
                if (uri != null && saved) {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.Video.Media.IS_PENDING, 0);
                    saved = resolver.update(uri, values, null, null) == 1;
                    if (!saved) throw new IOException("Could not publish the CV10 video");
                }
            } catch (IOException | RuntimeException problem) {
                saved = false;
                failure = problem;
            } finally {
                if (uri != null && !saved) {
                    try {
                        resolver.delete(uri, null, null);
                    } catch (RuntimeException problem) {
                        Log.w(TAG, "Could not remove incomplete video", problem);
                    }
                }
            }
            if (failure != null) Log.w(TAG, "Recording stopped", failure);
            boolean withAudio = muxer != null && muxer.hasAudio();
            if (saved) Log.i(TAG, "Saved " + filename + " (" + frames + " submitted frames, audio=" + withAudio + ")");
            final int message = saved ? (withAudio && audio.audible() ? R.string.cv10_video_saved :
                    R.string.cv10_video_saved_quiet) : failure != null ? R.string.cv10_video_failed : 0;
            MAIN.post(() -> {
                if (capture == this) {
                    capture = null;
                    clearProjection();
                }
                if (message != 0) toast(app, message);
            });
        }

        private boolean closeEncoder() {
            boolean saved = false;
            if (audio != null) audio.requestStop();
            try {
                if (frames >= 2) {
                    encoder.signalEndOfInputStream();
                    long deadline = SystemClock.uptimeMillis() + 1200;
                    while (!drainVideo(15_000) && SystemClock.uptimeMillis() < deadline) { }
                }
                if (audio != null) audio.join(1500);
            } catch (RuntimeException | InterruptedException error) {
                failure = error;
            }
            try {
                if (muxer != null) saved = muxer.finish();
            } catch (RuntimeException error) {
                failure = error;
            }
            try {
                if (encoder != null) encoder.release();
            } catch (RuntimeException error) {
                failure = error;
            } finally {
                if (encoderSurface != null) encoderSurface.release();
                if (frame != null) frame.recycle();
                if (file != null) {
                    try {
                        file.close();
                    } catch (IOException error) {
                        saved = false;
                        failure = error;
                    }
                }
            }
            return saved;
        }
    }
}
