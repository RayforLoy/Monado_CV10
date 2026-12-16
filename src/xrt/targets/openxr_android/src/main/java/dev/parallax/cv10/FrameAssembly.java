package dev.parallax.cv10;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.function.Consumer;
import java.util.function.LongPredicate;

/** Assembles the locator's UVC payloads and validates the timestamps in completed frames. */
final class FrameAssembly {
    static final int WIDTH = 1280;
    static final int HEIGHT = 481;
    static final int FRAME_BYTES = WIDTH * HEIGHT;
    private static final int TRAILER = WIDTH * (HEIGHT - 1);
    private static final int FID = 0x01;
    private static final int EOF = 0x02;
    private static final int PTS = 0x04;
    private static final int SCR = 0x08;
    private static final int ERROR = 0x40;

    private final byte[] frame = new byte[FRAME_BYTES];
    private final ByteBuffer metadata = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN);
    private final byte[] sample;
    private final StringBuilder trace;
    private final Consumer<byte[]> sink;
    private final LongPredicate validClock;
    private int frameId = -1;
    private int filled;
    private boolean corrupt;
    private long lastTimestamp;
    private int frames;
    private int discarded;
    private int timestampRejected;
    private int badHeaders;
    private int minExposure = Integer.MAX_VALUE;
    private int maxExposure = -1;
    private int phaseZeroFrames;

    FrameAssembly(Consumer<byte[]> sink, LongPredicate validClock) {
        this(sink, validClock, true);
    }

    FrameAssembly(Consumer<byte[]> sink, LongPredicate validClock, boolean diagnostics) {
        this.sink = sink;
        this.validClock = validClock;
        sample = diagnostics ? new byte[FRAME_BYTES] : null;
        trace = diagnostics ? new StringBuilder("boundary,bytes,device_ns,index,exposure_us,phase\n") : null;
    }

    void accept(byte[] payload, int bytes) {
        if (bytes < 2) {
            if (bytes > 0) invalidHeader();
            return;
        }
        int header = Byte.toUnsignedInt(payload[0]);
        int flags = Byte.toUnsignedInt(payload[1]);
        int required = 2 + ((flags & PTS) != 0 ? 4 : 0) + ((flags & SCR) != 0 ? 6 : 0);
        if (header < required || header > bytes) {
            invalidHeader();
            return;
        }
        int id = flags & FID;
        if (frameId != id) {
            complete("fid");
            frameId = id;
        }
        if ((flags & ERROR) != 0 || bytes - header > frame.length - filled) {
            corrupt = true;
        } else if (!corrupt) {
            System.arraycopy(payload, header, frame, filled, bytes - header);
            filled += bytes - header;
        }
        if ((flags & EOF) != 0) complete("eof");
    }

    private void invalidHeader() {
        badHeaders++;
        if (frameId != -1) corrupt = true;
    }

    private void complete(String boundary) {
        if (corrupt || (filled != 0 && filled != frame.length)) {
            discarded++;
            if (trace != null) trace.append(boundary).append("_incomplete,").append(filled).append(",,,,\n");
        } else if (filled == frame.length) {
            long timestamp = metadata.getLong(TRAILER);
            long index = Integer.toUnsignedLong(metadata.getInt(TRAILER + 0x12));
            int exposure = Short.toUnsignedInt(metadata.getShort(TRAILER + 0x16));
            int phase = Byte.toUnsignedInt(frame[TRAILER + 0x1c]);
            boolean validTimestamp = timestamp > lastTimestamp && exposure != 0 && phase <= 1
                    && validClock.test(timestamp);
            if (trace != null) {
                trace.append(boundary).append(validTimestamp ? "_ok," : "_timestamp,")
                        .append(filled).append(',').append(timestamp).append(',').append(index).append(',')
                        .append(exposure).append(',').append(phase).append('\n');
            }
            if (validTimestamp) {
                lastTimestamp = timestamp;
                frames++;
                minExposure = Math.min(minExposure, exposure);
                if (phase == 0) phaseZeroFrames++;
                if (exposure >= maxExposure) {
                    maxExposure = exposure;
                    if (sample != null) System.arraycopy(frame, 0, sample, 0, frame.length);
                }
                if (sink != null) sink.accept(frame);
            } else {
                timestampRejected++;
            }
        }
        frameId = -1;
        filled = 0;
        corrupt = false;
    }

    Stats result() {
        return new Stats(frames, discarded, timestampRejected, badHeaders, frames == 0 ? 0 : minExposure,
                Math.max(maxExposure, 0), phaseZeroFrames, frames == 0 ? null : sample, trace == null ? "" : trace.toString());
    }

    record Stats(int frames, int discarded, int timestampRejected, int badHeaders, int minExposureUs,
                 int maxExposureUs, int phaseZeroFrames, byte[] sampleFrame, String trace) {}
}
