// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;

/** Serializes the two encoders and buffers only the short interval before both formats arrive. */
final class Cv10RecordingMuxer {
    private static final int MAX_PENDING_BYTES = 4 * 1024 * 1024;
    private record Sample(boolean audio, byte[] data, long pts, int flags) {}

    private final MediaMuxer muxer;
    private final ArrayList<Sample> pending = new ArrayList<>();
    private MediaFormat videoFormat, audioFormat;
    private int pendingBytes, videoTrack = -1, audioTrack = -1, videoSamples, audioSamples;
    private boolean useAudio = true, started, closed;

    Cv10RecordingMuxer(FileDescriptor fd) throws IOException {
        muxer = new MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
    }

    synchronized void format(boolean audio, MediaFormat format) {
        if (closed) return;
        if (audio) audioFormat = format;
        else videoFormat = format;
        startIfReady();
    }

    synchronized void disableAudio() {
        if (closed) return;
        useAudio = false;
        startIfReady();
    }

    synchronized void sample(boolean audio, ByteBuffer buffer, MediaCodec.BufferInfo info) {
        if (closed || (audio && !useAudio) || info.size == 0 ||
                (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) return;
        if (!started && pendingBytes + info.size > MAX_PENDING_BYTES) disableAudio();
        if (started) {
            write(audio, buffer, info);
        } else if (pendingBytes + info.size <= MAX_PENDING_BYTES) {
            byte[] bytes = new byte[info.size];
            ByteBuffer data = buffer.duplicate();
            data.position(info.offset).limit(info.offset + info.size);
            data.get(bytes);
            pending.add(new Sample(audio, bytes, info.presentationTimeUs, info.flags));
            pendingBytes += bytes.length;
        }
    }

    private void startIfReady() {
        if (started || videoFormat == null || (useAudio && audioFormat == null)) return;
        videoTrack = muxer.addTrack(videoFormat);
        if (useAudio) audioTrack = muxer.addTrack(audioFormat);
        muxer.start();
        started = true;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        for (Sample sample : pending) {
            info.set(0, sample.data().length, sample.pts(), sample.flags());
            write(sample.audio(), ByteBuffer.wrap(sample.data()), info);
        }
        pending.clear();
        pendingBytes = 0;
    }

    private void write(boolean audio, ByteBuffer buffer, MediaCodec.BufferInfo info) {
        int track = audio ? audioTrack : videoTrack;
        if (track < 0) return;
        muxer.writeSampleData(track, buffer, info);
        if (audio) ++audioSamples;
        else ++videoSamples;
    }

    synchronized boolean hasAudio() { return audioSamples > 0; }

    synchronized boolean finish() {
        if (closed) return false;
        try {
            if (!started) disableAudio();
            if (!started) return false;
            muxer.stop();
            return videoSamples >= 2;
        } finally {
            closed = true;
            pending.clear();
            muxer.release();
        }
    }
}
