// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

import android.annotation.SuppressLint;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import androidx.annotation.RequiresApi;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Sources AAC from the active XR client's playback mix. */
@RequiresApi(Build.VERSION_CODES.Q)
final class Cv10RecordingAudio extends Thread {
    private static final String TAG = "Cv10RecordingAudio";
    private static final int RATE = 48_000;
    private static final int CHANNELS = 2;
    private static final int FRAME_BYTES = CHANNELS * Short.BYTES;
    private static final int CHUNK = 960 * FRAME_BYTES;
    private final Cv10RecordingMuxer muxer;
    private final MediaProjection projection;
    private final int uid;
    private final long originUs;
    private final Runnable onReady;
    private volatile boolean stopping, audible;
    private long frames, firstSampleUs;

    Cv10RecordingAudio(Cv10RecordingMuxer muxer, MediaProjection projection, int uid, long originUs, Runnable onReady) {
        super("CV10 playback capture");
        this.muxer = muxer;
        this.projection = projection;
        this.uid = uid;
        this.originUs = originUs;
        this.onReady = onReady;
    }

    @SuppressLint("MissingPermission") // The consent activity grants RECORD_AUDIO before providing the projection.
    private AudioRecord openRecorder() {
        AudioPlaybackCaptureConfiguration capture = new AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUid(uid)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build();
        AudioFormat pcm = new AudioFormat.Builder().setSampleRate(RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build();
        int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT);
        return new AudioRecord.Builder().setAudioFormat(pcm)
                .setBufferSizeInBytes(Math.max(min, CHUNK * 4))
                .setAudioPlaybackCaptureConfig(capture).build();
    }

    @Override public void run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        AudioRecord input = null;
        MediaCodec encoder = null;
        try {
            input = openRecorder();
            if (input.getState() != AudioRecord.STATE_INITIALIZED) throw new IOException("Playback capture unavailable");
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            MediaFormat format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, CHANNELS);
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            format.setInteger(MediaFormat.KEY_BIT_RATE, 160_000);
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();
            input.startRecording();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int available = -1;
            while (!stopping) {
                if (available < 0) available = encoder.dequeueInputBuffer(10_000);
                if (available >= 0) {
                    ByteBuffer pcm = encoder.getInputBuffer(available);
                    if (pcm == null) throw new IOException("Missing AAC input buffer");
                    pcm.clear();
                    int capacity = Math.min(CHUNK, pcm.capacity());
                    int count = input.read(pcm, capacity - capacity % FRAME_BYTES, AudioRecord.READ_NON_BLOCKING);
                    if (count < 0) throw new IOException("Playback capture read returned " + count);
                    if (count > 0) {
                        int readFrames = count / FRAME_BYTES;
                        if (frames == 0) {
                            firstSampleUs = Math.max(0, System.nanoTime() / 1000 - originUs - sampleTime(readFrames));
                            onReady.run();
                        }
                        if (!audible) audible = hasSignal(pcm, count);
                        encoder.queueInputBuffer(available, 0, count, firstSampleUs + sampleTime(frames), 0);
                        frames += readFrames;
                        available = -1;
                    } else {
                        SystemClock.sleep(5);
                    }
                }
                drain(encoder, info, 0);
            }
            if (available < 0) available = encoder.dequeueInputBuffer(80_000);
            if (available >= 0) {
                encoder.queueInputBuffer(available, 0, 0, firstSampleUs + sampleTime(frames),
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                long deadline = SystemClock.uptimeMillis() + 700;
                while (!drain(encoder, info, 10_000) && SystemClock.uptimeMillis() < deadline) { }
            }
        } catch (IOException | RuntimeException error) {
            Log.w(TAG, "Could not capture XR client " + uid, error);
        } finally {
            if (input != null) input.release();
            if (encoder != null) encoder.release();
            try { muxer.disableAudio(); }
            catch (RuntimeException error) { Log.w(TAG, "Could not finalize the audio track", error); }
            if (frames == 0) onReady.run();
            Log.i(TAG, "XR client " + uid + ": captured " + frames + " PCM frames, signal=" + audible);
        }
    }

    private boolean drain(MediaCodec encoder, MediaCodec.BufferInfo info, long timeoutUs) {
        for (;;) {
            int index = encoder.dequeueOutputBuffer(info, timeoutUs);
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                muxer.format(true, encoder.getOutputFormat());
            } else if (index >= 0) {
                ByteBuffer encoded = encoder.getOutputBuffer(index);
                if (encoded != null) muxer.sample(true, encoded, info);
                encoder.releaseOutputBuffer(index, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return true;
            } else {
                return false;
            }
            timeoutUs = 0;
        }
    }

    private static long sampleTime(long frames) { return frames * 1_000_000 / RATE; }

    private static boolean hasSignal(ByteBuffer pcm, int size) {
        ByteBuffer samples = pcm.duplicate().order(ByteOrder.nativeOrder());
        for (int offset = 0; offset + Short.BYTES <= size; offset += Short.BYTES) {
            if (Math.abs(samples.getShort(offset)) > 8) return true;
        }
        return false;
    }

    void requestStop() { stopping = true; }
    boolean audible() { return audible; }
}
