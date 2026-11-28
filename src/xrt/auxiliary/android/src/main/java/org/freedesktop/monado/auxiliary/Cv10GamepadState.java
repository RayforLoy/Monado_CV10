// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.auxiliary;

import androidx.annotation.Keep;
import java.util.Arrays;

/** One foreground input source per runtime. The two OpenXR routes are mutually exclusive. */
@Keep
public final class Cv10GamepadState {
    private static Object owner;
    private static final int[] report = new int[7];
    private static boolean handRoute;
    private static long changed;
    private Cv10GamepadState() {}
    public static synchronized void submit(Object source,boolean hands,int[] values) {
        if (owner!=source || handRoute!=hands || !Arrays.equals(values,report)) changed=System.nanoTime();
        owner=source; handRoute=hands;
        System.arraycopy(values,0,report,0,7);
    }
    public static synchronized void release(Object source) {
        if (owner==source) { owner=null; Arrays.fill(report,0); changed=0; }
    }
    @Keep public static synchronized long read(int[] out) {
        if (owner==null || handRoute) return 0;
        System.arraycopy(report,0,out,0,7); return changed;
    }
    // ALVR consumes Touch bindings for two hands. Keep the two analog sticks and triggers independent.
    public static synchronized void hand(float[] out,boolean right,boolean phone) {
        if (out.length<32) return;
        out[23]=0;
        if (owner==null || !handRoute) return;
        out[23]=1;
        out[24]=report[1]/32767f; out[25]=report[2]/32767f;
        out[26]=report[3]/32767f; out[27]=report[4]/32767f;
        out[28]=report[5]/255f; out[29]=report[6]/255f;
        out[30]=mask(false); out[31]=mask(true);
        if (phone && right) out[22]=1;
    }
    private static int mask(boolean right) {
        int bits=report[0], actions=0;
        if (right) {
            if ((bits&4096)!=0) actions|=Cv10ControllerActions.A;
            if ((bits&8192)!=0) actions|=Cv10ControllerActions.B;
        } else {
            if ((bits&16384)!=0) actions|=Cv10ControllerActions.X;
            if ((bits&32768)!=0) actions|=Cv10ControllerActions.Y;
        }
        if ((bits&(right?512:256))!=0) actions|=Cv10ControllerActions.GRIP;
        if ((bits&(right?128:64))!=0) actions|=Cv10ControllerActions.STICK;
        if ((bits&(right?16:32))!=0) actions|=right?Cv10ControllerActions.HOME:Cv10ControllerActions.MENU;
        return actions;
    }
}
