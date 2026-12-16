package dev.parallax.cv10;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongPredicate;

public final class LocatorVideo {
    private static final int STREAM_INTERFACE = 1;
    private static final int VIDEO_ENDPOINT = 0x81;
    private static final int PROBE = 0x0100;
    private static final int COMMIT = 0x0200;
    private static final int IN_REQUEST = 0xa1;
    private static final int OUT_REQUEST = 0x21;
    private static final int GET_CURRENT = 0x81;
    private static final int GET_DEFAULT = 0x87;
    private static final int SET_CURRENT = 0x01;
    private static final int CONTROL_BYTES = 34; // UVC 1.1
    private static final int CONTROL_TIMEOUT_MS = 1000;
    private static final int FRAME_INTERVAL_100_NS = 222_222; // 45 Hz in the locator descriptor

    record Capture(FrameAssembly.Stats frames, int payloadBytes, int shortReads, int failedReads) {}

    static Capture capture(UsbManager usb, UsbDevice device) throws IOException {
        return capture(usb, device, 4, null);
    }

    static Capture capture(UsbManager usb, UsbDevice device, int seconds, Consumer<byte[]> sink)
            throws IOException {
        return capture(usb, device, seconds, sink, timestamp -> true);
    }

    public static void stream(UsbManager usb, UsbDevice device, Consumer<byte[]> sink, LongPredicate validClock)
            throws IOException {
        capture(usb, device, 0, sink, validClock);
    }

    static Capture capture(UsbManager usb, UsbDevice device, int seconds, Consumer<byte[]> sink,
                           LongPredicate validClock)
            throws IOException {
        UsbInterface stream = null;
        UsbEndpoint video = null;
        for (int i = 0; i < device.getInterfaceCount(); i++) {
            UsbInterface candidate = device.getInterface(i);
            if (candidate.getId() != STREAM_INTERFACE || candidate.getAlternateSetting() != 0
                    || candidate.getInterfaceClass() != UsbConstants.USB_CLASS_VIDEO
                    || candidate.getInterfaceSubclass() != 2) {
                continue;
            }
            for (int j = 0; j < candidate.getEndpointCount(); j++) {
                UsbEndpoint endpoint = candidate.getEndpoint(j);
                if (endpoint.getAddress() == VIDEO_ENDPOINT
                        && endpoint.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    stream = candidate;
                    video = endpoint;
                    break;
                }
            }
        }
        if (stream == null || video == null) {
            throw new IOException("找不到接口 1 上的 Bulk IN 0x81。");
        }

        UsbDeviceConnection connection = usb.openDevice(device);
        if (connection == null) {
            throw new IOException("无法打开已授权的定位模组。");
        }
        try {
            if (!connection.claimInterface(stream, true)) {
                throw new IOException("无法占用 UVC 视频接口。");
            }
            try {
                return readFrames(connection, video, negotiate(connection), seconds, sink, validClock);
            } finally {
                connection.releaseInterface(stream);
            }
        } finally {
            connection.close();
        }
    }

    private static int negotiate(UsbDeviceConnection connection) throws IOException {
        byte[] probe = new byte[CONTROL_BYTES];
        if (transfer(connection, IN_REQUEST, GET_DEFAULT, PROBE, probe) != probe.length
                && transfer(connection, IN_REQUEST, GET_CURRENT, PROBE, probe) != probe.length) {
            probe = new byte[CONTROL_BYTES];
        }
        var fields = ByteBuffer.wrap(probe).order(ByteOrder.LITTLE_ENDIAN);
        fields.putShort(0, (short) (fields.getShort(0) | 1));
        probe[2] = 1; // Format and frame indices from the Par-CG012 descriptor.
        probe[3] = 1;
        fields.putInt(4, FRAME_INTERVAL_100_NS);
        requireFullTransfer(connection, OUT_REQUEST, SET_CURRENT, PROBE, probe);
        requireFullTransfer(connection, IN_REQUEST, GET_CURRENT, PROBE, probe);

        int payloadSize = fields.getInt(22);
        if (probe[2] != 1 || probe[3] != 1 || fields.getInt(18) != FrameAssembly.FRAME_BYTES
                || payloadSize < 3 || payloadSize > 1024 * 1024) {
            throw new IOException("设备返回了不匹配的 UVC 格式或负载长度。");
        }
        requireFullTransfer(connection, OUT_REQUEST, SET_CURRENT, COMMIT, probe);
        return payloadSize;
    }

    private static int transfer(UsbDeviceConnection connection, int type, int request,
                                int selector, byte[] data) {
        return connection.controlTransfer(type, request, selector, STREAM_INTERFACE,
                data, data.length, CONTROL_TIMEOUT_MS);
    }

    private static void requireFullTransfer(UsbDeviceConnection connection, int type, int request,
                                            int selector, byte[] data) throws IOException {
        int bytes = transfer(connection, type, request, selector, data);
        if (bytes != data.length) {
            throw new IOException(String.format("UVC 控制请求 %02x/%04x 返回 %d 字节。",
                    request, selector, bytes));
        }
    }

    private static Capture readFrames(UsbDeviceConnection connection, UsbEndpoint endpoint,
                                      int payloadSize, int seconds, Consumer<byte[]> sink,
                                      LongPredicate validClock) {
        byte[] payload = new byte[payloadSize];
        var frames = new FrameAssembly(sink, validClock, seconds > 0);
        int shortReads = 0;
        int failedReads = 0;
        long deadline = seconds == 0 ? Long.MAX_VALUE : System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);

        while (!Thread.currentThread().isInterrupted() && System.nanoTime() < deadline) {
            int bytes = connection.bulkTransfer(endpoint, payload, payload.length, 200);
            if (bytes < 0) {
                failedReads++;
                continue;
            }
            if (bytes < payloadSize) shortReads++;
            frames.accept(payload, bytes);
        }
        return new Capture(frames.result(), payloadSize, shortReads, failedReads);
    }
}
