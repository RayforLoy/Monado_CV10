// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.media.MediaRecorder;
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
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    // The UI state and surface registration are owned by the main thread.
    private static final Set<Runnable> listeners = new LinkedHashSet<>();
    private static Surface source;
    private static boolean waiting;
    private static Capture capture;
    private static final Runnable finishWithoutSurface = () -> {
        if (source == null && capture != null) stop();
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
        if (waiting) return R.string.cv10_video_cancel;
        if (capture == null) return R.string.cv10_video_start;
        return capture.stopping ? R.string.cv10_video_saving : R.string.cv10_video_stop;
    }

    public static boolean buttonEnabled() { return supported() && (capture == null || !capture.stopping); }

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
            waiting = false;
            changed();
        } else if (source != null && source.isValid()) {
            begin(app);
        } else if (armIfWaiting) {
            waiting = true;
            toast(app, R.string.cv10_video_waiting);
            changed();
        } else {
            toast(app, R.string.cv10_capture_unavailable);
        }
    }

    static void attach(Context context, Surface surface) {
        if (!supported()) return;
        if (source == surface) return;
        source = surface;
        MAIN.removeCallbacks(finishWithoutSurface);
        if (capture != null && !capture.stopping) capture.useSurface(surface);
        if (waiting && capture == null && surface.isValid()) begin(context.getApplicationContext());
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

    private static void begin(Context app) {
        waiting = false;
        capture = new Capture(app, source);
        Worker.handler.post(capture::start);
        changed();
    }

    private static void stop() {
        if (capture.stopping) return;
        capture.stopping = true;
        MAIN.removeCallbacks(finishWithoutSurface);
        Worker.handler.post(capture::stopWhenIdle);
        changed();
    }

    private static void toast(Context app, int message) {
        Toast.makeText(app, message, Toast.LENGTH_SHORT).show();
    }

    private static final class Capture {
        private final Context app;
        private volatile Surface source;
        private final ContentResolver resolver;
        private final Runnable copy = this::copyFrame;
        private final String filename = "CV10_"
                + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.ROOT).format(new Date()) + ".mp4";
        private ParcelFileDescriptor file;
        private Uri uri;
        private MediaRecorder recorder;
        private Surface encoderSurface;
        private Bitmap frame;
        private volatile boolean stopping;
        // Frame copies, file writes and encoder teardown all run on Worker.handler.
        private boolean copying, finished;
        private Throwable failure;
        private int frames;
        private long nextFrameMs, lastFrameMs;

        Capture(Context app, Surface source) {
            this.app = app;
            this.source = source;
            resolver = app.getContentResolver();
        }

        void useSurface(Surface surface) {
            source = surface;
            Worker.handler.post(() -> {
                if (finished || stopping || copying || frame == null) return;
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
                file = resolver.openFileDescriptor(uri, "w");
                if (file == null) throw new IOException("Could not open the video file");

                recorder = Build.VERSION.SDK_INT >= 31 ? new MediaRecorder(app) : new MediaRecorder();
                recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
                recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
                recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
                recorder.setVideoSize(WIDTH, HEIGHT);
                recorder.setVideoFrameRate(FPS);
                recorder.setVideoEncodingBitRate(8_000_000);
                recorder.setOutputFile(file.getFileDescriptor());
                recorder.setOnErrorListener((r, what, extra) ->
                        finish(new IOException("Encoder error " + what + "/" + extra)));
                recorder.prepare();
                encoderSurface = recorder.getSurface();
                frame = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
                recorder.start();
                Log.i(TAG, "Recording " + filename);
                nextFrameMs = lastFrameMs = SystemClock.uptimeMillis();
                copyFrame();
            } catch (IOException | RuntimeException | OutOfMemoryError error) {
                finish(error);
            }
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
                        encoderSurface.unlockCanvasAndPost(canvas);
                    }
                    ++frames;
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
            if (saved) Log.i(TAG, "Saved " + filename + " (" + frames + " submitted frames)");
            final int message = saved ? R.string.cv10_video_saved : failure != null ? R.string.cv10_video_failed : 0;
            MAIN.post(() -> {
                if (capture == this) {
                    capture = null;
                    changed();
                }
                if (message != 0) toast(app, message);
            });
        }

        private boolean closeEncoder() {
            boolean saved = false;
            try {
                if (frames >= 2) {
                    recorder.stop();
                    saved = true;
                }
            } catch (RuntimeException error) {
                failure = error;
            } finally {
                try {
                    if (recorder != null) recorder.release();
                } catch (RuntimeException error) {
                    failure = error;
                }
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
