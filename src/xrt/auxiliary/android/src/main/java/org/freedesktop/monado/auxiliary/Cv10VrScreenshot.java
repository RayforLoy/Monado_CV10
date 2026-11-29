// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import android.provider.MediaStore;
import android.util.Log;
import android.view.PixelCopy;
import android.view.Surface;
import android.widget.Toast;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/** A one-shot capture of the CV10 output buffer. No work is added to the XR render loop. */
final class Cv10VrScreenshot {
    private static final String TAG = "Cv10VrScreenshot";
    private static final String ALBUM = "Monado CV10";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean CAPTURING = new AtomicBoolean();

    private static final class Worker {
        static final Handler HANDLER;
        static {
            HandlerThread thread = new HandlerThread("CV10 screenshot", Process.THREAD_PRIORITY_BACKGROUND);
            thread.start();
            HANDLER = new Handler(thread.getLooper());
        }
    }

    private Cv10VrScreenshot() {}

    static void unavailable(Context context) {
        Toast.makeText(context, R.string.cv10_capture_unavailable, Toast.LENGTH_SHORT).show();
    }

    static void capture(Context context, Surface surface, int width, int height) {
        if (width <= 0 || height <= 0) {
            unavailable(context);
            return;
        }
        if (CAPTURING.compareAndSet(false, true)) {
            Worker.HANDLER.post(() -> copy(context, surface, width, height));
        }
    }

    private static void copy(Context context, Surface surface, int width, int height) {
        Bitmap frame = null;
        try {
            frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            Bitmap output = frame;
            PixelCopy.request(surface, output, result -> finish(context, output, result), Worker.HANDLER);
        } catch (RuntimeException | OutOfMemoryError error) {
            if (frame != null) frame.recycle();
            reportFailure(context, error);
            CAPTURING.set(false);
        }
    }

    private static void finish(Context context, Bitmap frame, int result) {
        Bitmap image = frame;
        try {
            if (result != PixelCopy.SUCCESS) throw new IOException("PixelCopy result " + result);
            image = uprightEyes(frame);
            String file = "CV10_" + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.ROOT).format(new Date()) + ".png";
            save(context, image, file);
            Log.i(TAG, "Saved " + file + " " + image.getWidth() + "x" + image.getHeight());
            MAIN.post(() -> Toast.makeText(context, R.string.cv10_capture_saved, Toast.LENGTH_SHORT).show());
        } catch (IOException | RuntimeException | OutOfMemoryError error) {
            reportFailure(context, error);
        } finally {
            if (image != frame) image.recycle();
            frame.recycle();
            CAPTURING.set(false);
        }
    }

    private static Bitmap uprightEyes(Bitmap frame) {
        int size = frame.getHeight();
        if (frame.getWidth() != 2 * size) return frame;
        Bitmap upright = Bitmap.createBitmap(frame.getWidth(), size, Bitmap.Config.ARGB_8888);
        drawUprightEyes(new Canvas(upright), frame);
        return upright;
    }

    /** Both captures use the inverse of the lens-specific rotations in the CV10 output. */
    static void drawUprightEyes(Canvas canvas, Bitmap frame) {
        int size = frame.getHeight();
        if (frame.getWidth() != 2 * size) {
            canvas.drawBitmap(frame, 0, 0, null);
            return;
        }
        Rect left = new Rect(0, 0, size, size);
        Rect right = new Rect(size, 0, 2 * size, size);
        canvas.save();
        canvas.rotate(90f, left.exactCenterX(), left.exactCenterY());
        canvas.drawBitmap(frame, left, left, null);
        canvas.restore();
        canvas.save();
        canvas.rotate(-90f, right.exactCenterX(), right.exactCenterY());
        canvas.drawBitmap(frame, right, right, null);
        canvas.restore();
    }

    private static void save(Context context, Bitmap image, String filename) throws IOException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver resolver = context.getContentResolver();
            ContentValues entry = new ContentValues();
            entry.put(MediaStore.Images.Media.DISPLAY_NAME, filename);
            entry.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
            entry.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/" + ALBUM);
            entry.put(MediaStore.Images.Media.IS_PENDING, 1);
            Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, entry);
            if (uri == null) throw new IOException("No MediaStore entry");
            boolean published = false;
            try {
                try (OutputStream stream = resolver.openOutputStream(uri)) {
                    write(image, stream);
                }
                entry.clear();
                entry.put(MediaStore.Images.Media.IS_PENDING, 0);
                published = resolver.update(uri, entry, null, null) == 1;
                if (!published) throw new IOException("Could not publish screenshot");
            } finally {
                if (!published) resolver.delete(uri, null, null);
            }
            return;
        }

        File directory = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES);
        if (directory == null) throw new IOException("No app pictures directory");
        File file = new File(directory, filename);
        boolean saved = false;
        try {
            try (OutputStream stream = new FileOutputStream(file)) {
                write(image, stream);
            }
            saved = true;
        } finally {
            if (!saved) file.delete();
        }
    }

    private static void write(Bitmap image, OutputStream stream) throws IOException {
        if (stream == null || !image.compress(Bitmap.CompressFormat.PNG, 100, stream)) {
            throw new IOException("Could not write screenshot");
        }
    }

    private static void reportFailure(Context context, Throwable error) {
        Log.w(TAG, "Could not capture the CV10 output", error);
        MAIN.post(() -> Toast.makeText(context, R.string.cv10_capture_failed, Toast.LENGTH_SHORT).show());
    }
}
