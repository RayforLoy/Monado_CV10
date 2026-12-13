// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.opengl.EGL14;
import android.opengl.GLES31;
import android.util.Log;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;

/**
 * GPU version of StereoHands.spots(): threshold + connected-component labeling
 * in GLSL compute shaders (init, min-neighbor propagation + pointer jumping,
 * Shiloach-Vishkin style), then per-root centroid accumulation with atomics
 * and compaction on GPU. Only the compact spot list (at most 4096 entries)
 * is read back; spot order follows GPU completion order. Any failure leaves
 * gpu == null in the caller and the CPU flood fill is used instead.
 */
final class Cv10GpuSpots {
    private static final int W = 640, H = 480, N = W * H, THRESHOLD = 45;
    private static final int MAX_OUT = 4096;

    private static final String HEAD = "#version 310 es\n"
            + "layout(local_size_x=256) in;\n"
            + "uniform uint uCount;\n";
    private static final String INIT_SRC = HEAD
            + "layout(binding=0, std430) readonly buffer Img { uint img[]; };\n"
            + "layout(binding=1, std430) writeonly buffer Lab { uint label[]; };\n"
            + "layout(binding=2, std430) writeonly buffer AccX { uint accX[]; };\n"
            + "layout(binding=3, std430) writeonly buffer AccY { uint accY[]; };\n"
            + "layout(binding=4, std430) writeonly buffer AccC { uint accC[]; };\n"
            + "layout(binding=5, std430) writeonly buffer Out { uint counter;"
            + " uint sx[" + MAX_OUT + "]; uint sy[" + MAX_OUT + "]; uint oc[" + MAX_OUT + "]; };\n"
            + "void main(){ uint id=gl_GlobalInvocationID.x; if(id>=uCount) return;"
            + " uint w=img[id>>2]; uint b=(w>>((id&3u)<<3u))&255u;"
            + " label[id]= b>=" + THRESHOLD + "u ? id+1u : 0u;"
            + " accX[id]=0u; accY[id]=0u; accC[id]=0u; if(id==0u) counter=0u; }\n";
    private static final String PROP_SRC = HEAD
            + "layout(binding=0, std430) readonly buffer Src { uint src[]; };\n"
            + "layout(binding=1, std430) writeonly buffer Dst { uint dst[]; };\n"
            + "void main(){ uint id=gl_GlobalInvocationID.x; if(id>=uCount) return;"
            + " uint v=src[id]; if(v!=0u){"
            + " uint x=id%" + W + "u; uint y=id/" + W + "u;"
            + " if(x>0u && src[id-1u]!=0u) v=min(v,src[id-1u]);"
            + " if(x<" + (W - 1) + "u && src[id+1u]!=0u) v=min(v,src[id+1u]);"
            + " if(y>0u && src[id-" + W + "u]!=0u) v=min(v,src[id-" + W + "u]);"
            + " if(y<" + (H - 1) + "u && src[id+" + W + "u]!=0u) v=min(v,src[id+" + W + "u]); }"
            + " dst[id]=v; }\n";
    private static final String JUMP_SRC = HEAD
            + "layout(binding=0, std430) readonly buffer Src { uint src[]; };\n"
            + "layout(binding=1, std430) writeonly buffer Dst { uint dst[]; };\n"
            + "void main(){ uint id=gl_GlobalInvocationID.x; if(id>=uCount) return;"
            + " uint v=src[id]; dst[id]= v==0u ? 0u : src[v-1u]; }\n";
    private static final String ACCUM_SRC = HEAD
            + "layout(binding=0, std430) readonly buffer Lab { uint label[]; };\n"
            + "layout(binding=1, std430) buffer AccX { uint accX[]; };\n"
            + "layout(binding=2, std430) buffer AccY { uint accY[]; };\n"
            + "layout(binding=3, std430) buffer AccC { uint accC[]; };\n"
            + "void main(){ uint id=gl_GlobalInvocationID.x; if(id>=uCount) return;"
            + " uint v=label[id]; if(v!=0u){ uint r=v-1u;"
            + " atomicAdd(accX[r], id%" + W + "u); atomicAdd(accY[r], id/" + W + "u);"
            + " atomicAdd(accC[r], 1u); } }\n";
    private static final String COMPACT_SRC = HEAD
            + "layout(binding=0, std430) readonly buffer AccX { uint accX[]; };\n"
            + "layout(binding=1, std430) readonly buffer AccY { uint accY[]; };\n"
            + "layout(binding=2, std430) readonly buffer AccC { uint accC[]; };\n"
            + "layout(binding=3, std430) buffer Out { uint counter;"
            + " uint sx[" + MAX_OUT + "]; uint sy[" + MAX_OUT + "]; uint oc[" + MAX_OUT + "]; };\n"
            + "void main(){ uint id=gl_GlobalInvocationID.x; if(id>=uCount) return;"
            + " uint c=accC[id]; if(c>=2u && c<=180u){"
            + " uint slot=atomicAdd(counter,1u);"
            + " if(slot<" + MAX_OUT + "u){ sx[slot]=accX[id]; sy[slot]=accY[id]; oc[slot]=c; } } }\n";
    private static final int ITERS = 10;
    private static final int OUT_BYTES = (1 + 3 * MAX_OUT) * 4;

    private final int progInit, progProp, progJump, progAccum, progCompact;
    private final int imgBuf, labA, labB, accX, accY, accC, outBuf;
    private final int uniInit, uniProp, uniJump, uniAccum, uniCompact;
    private final ByteBuffer outRead = ByteBuffer.allocateDirect(OUT_BYTES);

    static volatile long dbgUpNs, dbgDispNs, dbgReadNs, dbgScanNs;
    static volatile int dbgCalls;

    Cv10GpuSpots() {
        createContext();
        GLES31.glFinish();
        Log.i("Cv10GpuSpots", "GL_VERSION=" + GLES31.glGetString(GLES31.GL_VERSION)
                + " RENDERER=" + GLES31.glGetString(GLES31.GL_RENDERER));
        progInit = program(INIT_SRC);
        progProp = program(PROP_SRC);
        progJump = program(JUMP_SRC);
        progAccum = program(ACCUM_SRC);
        progCompact = program(COMPACT_SRC);
        uniInit = GLES31.glGetUniformLocation(progInit, "uCount");
        uniProp = GLES31.glGetUniformLocation(progProp, "uCount");
        uniJump = GLES31.glGetUniformLocation(progJump, "uCount");
        uniAccum = GLES31.glGetUniformLocation(progAccum, "uCount");
        uniCompact = GLES31.glGetUniformLocation(progCompact, "uCount");
        imgBuf = buffer(N);
        labA = buffer(N * 4);
        labB = buffer(N * 4);
        accX = buffer(N * 4);
        accY = buffer(N * 4);
        accC = buffer(N * 4);
        outBuf = buffer(OUT_BYTES);
        GLES31.glFinish();
        checkError("init");
    }

    private static void checkError(String where) {
        int err = GLES31.glGetError();
        if (err != GLES31.GL_NO_ERROR) {
            throw new IllegalStateException("GL error " + err + " at " + where);
        }
    }

    private static void createContext() {
        android.opengl.EGLDisplay display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (display == EGL14.EGL_NO_DISPLAY) throw new IllegalStateException("no EGL display");
        int[] version = new int[2];
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
            throw new IllegalStateException("eglInitialize failed");
        }
        int[] configAttribs = {
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RENDERABLE_TYPE, 0x0040 /* EGL_OPENGL_ES3_BIT_KHR */,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_NONE};
        android.opengl.EGLConfig[] configs = new android.opengl.EGLConfig[1];
        int[] numConfigs = new int[1];
        if (!EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0)
                || numConfigs[0] == 0) {
            throw new IllegalStateException("no EGL config");
        }
        int[] ctxAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE};
        android.opengl.EGLContext context = EGL14.eglCreateContext(display, configs[0],
                EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
        if (context == null || context.equals(EGL14.EGL_NO_CONTEXT)) {
            throw new IllegalStateException("eglCreateContext failed");
        }
        int[] surfAttribs = {EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE};
        android.opengl.EGLSurface surface = EGL14.eglCreatePbufferSurface(display, configs[0],
                surfAttribs, 0);
        if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
            throw new IllegalStateException("eglMakeCurrent failed");
        }
    }

    private static int program(String src) {
        int shader = GLES31.glCreateShader(GLES31.GL_COMPUTE_SHADER);
        GLES31.glShaderSource(shader, src);
        GLES31.glCompileShader(shader);
        int[] ok = new int[1];
        GLES31.glGetShaderiv(shader, GLES31.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            throw new IllegalStateException("shader compile failed: " + GLES31.glGetShaderInfoLog(shader));
        }
        int prog = GLES31.glCreateProgram();
        GLES31.glAttachShader(prog, shader);
        GLES31.glLinkProgram(prog);
        GLES31.glGetProgramiv(prog, GLES31.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) {
            throw new IllegalStateException("program link failed: " + GLES31.glGetProgramInfoLog(prog));
        }
        GLES31.glDeleteShader(shader);
        return prog;
    }

    private static int buffer(int bytes) {
        int[] id = new int[1];
        GLES31.glGenBuffers(1, id, 0);
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, id[0]);
        GLES31.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, bytes, null, GLES31.GL_DYNAMIC_COPY);
        return id[0];
    }

    /** Fills rays like the CPU flood fill; returns spot count, or 0 on overflow (LIMIT). */
    int spots(byte[] image, StereoHands.Camera camera, StereoHands.Vec[] rays) {
        long t0 = System.nanoTime();
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, imgBuf);
        GLES31.glBufferSubData(GLES31.GL_SHADER_STORAGE_BUFFER, 0, image.length,
                ByteBuffer.wrap(image));
        long tUp = System.nanoTime();
        dbgUpNs += tUp - t0;

        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 0, imgBuf);
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 1, labA);
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 2, accX);
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 3, accY);
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 4, accC);
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 5, outBuf);
        GLES31.glUseProgram(progInit);
        GLES31.glUniform1ui(uniInit, N);
        dispatch();
        barrier();
        for (int i = 0; i < ITERS; i++) {
            GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 0, labA);
            GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 1, labB);
            GLES31.glUseProgram(progProp);
            GLES31.glUniform1ui(uniProp, N);
            dispatch();
            barrier();
            GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 0, labB);
            GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 1, labA);
            GLES31.glUseProgram(progJump);
            GLES31.glUniform1ui(uniJump, N);
            dispatch();
            barrier();
        }
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 0, labA);
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 1, accX);
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 2, accY);
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 3, accC);
        GLES31.glUseProgram(progAccum);
        GLES31.glUniform1ui(uniAccum, N);
        dispatch();
        barrier();
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 0, accX);
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 1, accY);
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 2, accC);
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 3, outBuf);
        GLES31.glUseProgram(progCompact);
        GLES31.glUniform1ui(uniCompact, N);
        dispatch();
        barrier();
        long t1 = System.nanoTime();
        dbgDispNs += t1 - tUp;

        GLES31.glFinish();
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, outBuf);
        ByteBuffer mapped = (ByteBuffer) GLES31.glMapBufferRange(
                GLES31.GL_SHADER_STORAGE_BUFFER, 0, OUT_BYTES, GLES31.GL_MAP_READ_BIT);
        if (mapped == null) throw new IllegalStateException("glMapBufferRange failed");
        mapped.order(ByteOrder.LITTLE_ENDIAN);
        mapped.position(0);
        if (mapped.limit() < OUT_BYTES) mapped.limit(OUT_BYTES);
        outRead.clear();
        outRead.put(mapped);
        outRead.flip();
        GLES31.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER);
        checkError("readback");
        long t2 = System.nanoTime();
        dbgReadNs += t2 - t1;
        dbgCalls++;

        outRead.order(ByteOrder.LITTLE_ENDIAN);
        IntBuffer ints = outRead.asIntBuffer();
        int total = Math.min(ints.get(0), MAX_OUT);
        int count = 0;
        for (int slot = 0; slot < total; slot++) {
            int n = ints.get(1 + 2 * MAX_OUT + slot);
            if (n < 2 || n > 180) continue;
            StereoHands.Vec ray = camera.ray((double) ints.get(1 + slot) / n,
                    (double) ints.get(1 + MAX_OUT + slot) / n);
            if (ray == null) continue;
            if (count >= StereoHands.LIMIT) { dbgScanNs += System.nanoTime() - t2; return 0; }
            rays[count++] = ray;
        }
        dbgScanNs += System.nanoTime() - t2;
        return count;
    }

    private static void dispatch() {
        GLES31.glDispatchCompute((N + 255) / 256, 1, 1);
    }

    private static void barrier() {
        GLES31.glMemoryBarrier(GLES31.GL_SHADER_STORAGE_BARRIER_BIT
                | GLES31.GL_BUFFER_UPDATE_BARRIER_BIT);
    }
}
