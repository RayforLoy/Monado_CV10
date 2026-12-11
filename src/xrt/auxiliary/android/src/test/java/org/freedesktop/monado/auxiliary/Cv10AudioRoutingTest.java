// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.media.AudioDeviceInfo;
import org.junit.Test;

public class Cv10AudioRoutingTest {
    private static final String CV10 = "USB-Audio - HUAWEI GLASS CV10";

    @Test
    public void choosesCv10UsbHeadsetAheadOfOtherCv10UsbTypes() {
        int headset = Cv10AudioRouting.usbOutputPriority(AudioDeviceInfo.TYPE_USB_HEADSET, CV10);
        int device = Cv10AudioRouting.usbOutputPriority(AudioDeviceInfo.TYPE_USB_DEVICE, CV10);
        int accessory = Cv10AudioRouting.usbOutputPriority(AudioDeviceInfo.TYPE_USB_ACCESSORY, CV10);
        assertTrue(headset > device && device > accessory && accessory > 0);
    }

    @Test
    public void ignoresHdmiAndUnrelatedUsbAudio() {
        assertEquals(0, Cv10AudioRouting.usbOutputPriority(AudioDeviceInfo.TYPE_HDMI, CV10));
        assertEquals(0, Cv10AudioRouting.usbOutputPriority(AudioDeviceInfo.TYPE_HDMI, "70713346"));
        assertEquals(0, Cv10AudioRouting.usbOutputPriority(AudioDeviceInfo.TYPE_USB_HEADSET, "USB DAC"));
    }
}
