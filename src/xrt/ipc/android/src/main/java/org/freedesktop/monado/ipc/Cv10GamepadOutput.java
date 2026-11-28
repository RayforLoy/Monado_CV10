// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.ipc;

import android.content.Context;
import android.util.AtomicFile;
import android.util.Log;
import org.freedesktop.monado.auxiliary.Cv10GamepadState;
import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

public final class Cv10GamepadOutput {
    private final Context context;
    private final Object owner;
    private Sender sender;
    Cv10GamepadOutput(Context context,Object owner) { this.context=context; this.owner=owner; }
    private static AtomicFile file(Context c) { return new AtomicFile(new File(c.getNoBackupFilesDir(),"cv10-paired-pc")); }
    public static synchronized void pair(Context c,String host,String key) throws IOException {
        if (!host.matches("[a-zA-Z0-9.:-]{1,253}") || !key.matches("[0-9a-fA-F]{32}")) throw new IOException("Invalid host or pairing key");
        AtomicFile f=file(c); FileOutputStream out=f.startWrite();
        try {
            out.write((host+"\n"+key).getBytes(StandardCharsets.US_ASCII)); f.finishWrite(out);
        } catch (IOException e) { f.failWrite(out); throw e; }
    }
    public static synchronized void forget(Context c) { file(c).delete(); }
    public static synchronized boolean paired(Context c) { return file(c).getBaseFile().isFile(); }
    public synchronized void release() {
        Cv10GamepadState.release(owner);
        if (sender!=null) { sender.stopSending(); sender=null; }
    }
    synchronized void submit(int mode,boolean hands,int[] values) {
        int[] state=values.clone();
        state[0]&=0xf3ff;
        for (int i=1;i<=4;i++) state[i]=Math.max(-32767,Math.min(32767,state[i]));
        for (int i=5;i<=6;i++) state[i]=Math.max(0,Math.min(255,state[i]));
        if (mode==1) { Cv10GamepadState.submit(owner,hands,state); return; }
        if (sender==null) { sender=new Sender(context); sender.start(); }
        sender.offer(state);
    }
    private static final class Sender extends Thread {
        private final Context context;
        private final LinkedBlockingDeque<int[]> queue=new LinkedBlockingDeque<>(64);
        private volatile boolean running=true;
        private volatile Socket socket;
        Sender(Context context) { super("CV10-paired-PC"); this.context=context; }
        void offer(int[] report) { if (!queue.offer(report)) { queue.poll(); queue.offer(report); } }
        void stopSending() {
            running=false; interrupt();
            Socket s=socket; if (s!=null) try { s.close(); } catch (IOException ignored) {}
        }
        @Override public void run() {
            int[] last=new int[7];
            while (running) {
                try (Socket s=new Socket()) {
                    socket=s;
                    String[] pair=new String(file(context).readFully(),StandardCharsets.US_ASCII).split("\n");
                    byte[] key=new byte[16];
                    for (int i=0;i<16;i++) key[i]=(byte)Integer.parseInt(pair[1].substring(i*2,i*2+2),16);
                    s.connect(new InetSocketAddress(pair[0],41860),1500);
                    s.setTcpNoDelay(true); s.setSoTimeout(1800);
                    byte[] nonce=new byte[32]; new DataInputStream(s.getInputStream()).readFully(nonce);
                    Mac mac=Mac.getInstance("HmacSHA256"); mac.init(new SecretKeySpec(key,"HmacSHA256"));
                    long serial=0;
                    while (running) {
                        int[] next=queue.poll(200,TimeUnit.MILLISECONDS); if (next!=null) last=next;
                        ByteBuffer b=ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);
                        b.putLong(++serial).putShort((short)last[0]).put((byte)last[5]).put((byte)last[6]);
                        for (int i=1;i<=4;i++) b.putShort((short)last[i]);
                        mac.update(nonce);
                        OutputStream out=s.getOutputStream(); out.write(b.array()); out.write(mac.doFinal(b.array()));
                    }
                } catch (InterruptedException e) { return; }
                catch (Exception e) {
                    Log.d("Cv10Gamepad","Paired PC unavailable");
                    // Reconnect with the most recent state, never replay stale button edges.
                    int[] queued; while ((queued=queue.poll())!=null) last=queued;
                    try { Thread.sleep(600); } catch (InterruptedException stop) { return; }
                } finally { socket=null; }
            }
        }
    }
}
