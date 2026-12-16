// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.Test;

public class Cv10KitReportStereoTest {
    @Test
    public void splitsPackedStereoAndReadsCv10Trailer() {
        int frameBytes = Cv10KitReport.FRAME_WIDTH * Cv10KitReport.FRAME_HEIGHT;
        int metadata = Cv10KitReport.CAMERA_HEIGHT * Cv10KitReport.FRAME_WIDTH;
        byte[] raw = new byte[frameBytes];
        raw[0] = 1;
        raw[Cv10KitReport.CAMERA_WIDTH] = 2;
        raw[metadata] = 1; // deviceNs = 1
        raw[metadata + 0x12] = 1; // frameNumber = 1
        raw[metadata + 0x16] = 121; // exposureUs = 121
        raw[metadata + 0x1c] = 1; // frameMarker = 1

        Cv10KitReport.StereoFrame stereo = Cv10KitReport.stereo(
                ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN), Cv10KitReport.FRAME_WIDTH, 1);
        assertNotNull(stereo);
        assertEquals(1, stereo.camera0[0]);
        assertEquals(2, stereo.camera1[0]);
        assertEquals(1, stereo.frame.deviceNs);
        assertEquals(1, stereo.frame.frameNumber);
        assertEquals(121, stereo.frame.exposureUs);
        assertEquals(1, stereo.frame.frameMarker);
        assertEquals(Cv10KitReport.CAMERA_WIDTH * Cv10KitReport.CAMERA_HEIGHT, stereo.camera0.length);
        assertEquals(Cv10KitReport.CAMERA_WIDTH * Cv10KitReport.CAMERA_HEIGHT, stereo.camera1.length);
        assertEquals(Cv10KitReport.FRAME_WIDTH, stereo.trailer.length);
    }
}
