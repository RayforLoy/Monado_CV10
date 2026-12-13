// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.opengl.EGL14;
import android.opengl.GLES31;
import android.util.Log;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * GPU scoring of StereoHands triangle candidates. One compute thread per
 * candidate runs the same greedy LED-to-pair matching as StereoHands.score()
 * (16 LEDs x triangulated pairs, angular error), writing count/rms/ray masks/
 * chosen pairs per candidate. Selection (thresholds, consistency, best-fit
 * replacement) stays on CPU so acceptance semantics are unchanged.
 */
final class Cv10GpuScore {
    static final int MAX_CAND = 4096;
    private static final int MAX_PAIRS = 92, LIMIT = 36;

    private static final String SRC = "#version 310 es\n"
            + "layout(local_size_x=64) in;\n"
            + "uniform uint uCand;\n"
            + "uniform uint uSize;\n"
            + "layout(binding=0, std430) readonly buffer PP { float pts[]; };\n"
            + "layout(binding=1, std430) readonly buffer PI { uint idx[]; };\n"
            + "layout(binding=2, std430) readonly buffer RA { float raysA[]; };\n"
            + "layout(binding=3, std430) readonly buffer RB { float raysB[]; };\n"
            + "layout(binding=4, std430) readonly buffer ORG { float org[]; };\n"
            + "layout(binding=5, std430) readonly buffer LED { float leds[]; };\n"
            + "layout(binding=6, std430) readonly buffer CAND { float cand[]; };\n"
            + "layout(binding=7, std430) writeonly buffer OUT { uint outD[]; };\n"
            + "float errF(vec3 v, vec3 ray){ float along=dot(v,ray);"
            + " if(along<=0.0) return 1e9;"
            + " return max(0.0, dot(v,v)/(along*along)-1.0)*55696.0; }\n"
            + "vec3 rotF(vec3 v, vec4 q){ vec3 t=2.0*cross(q.xyz,v);"
            + " return v + t*q.w + cross(q.xyz,t); }\n"
            + "bool used(uint lo, uint hi, uint i){"
            + " return i<32u ? ((lo>>i)&1u)!=0u : ((hi>>(i-32u))&1u)!=0u; }\n"
            + "void main(){ uint id=gl_GlobalInvocationID.x; if(id>=uCand) return;\n"
            + " uint base=id*8u;\n"
            + " vec3 center=vec3(cand[base],cand[base+1u],cand[base+2u]);\n"
            + " vec4 q=vec4(cand[base+3u],cand[base+4u],cand[base+5u],cand[base+6u]);\n"
            + " uint model=uint(cand[base+7u]+0.5);\n"
            + " vec3 oA=vec3(org[0],org[1],org[2]); vec3 oB=vec3(org[3],org[4],org[5]);\n"
            + " uint aLo=0u,aHi=0u,bLo=0u,bHi=0u; int count=0; float total=0.0;\n"
            + " uint ob=id*24u;\n"
            + " for(int l=0;l<16;l++){\n"
            + "  uint lo=model*48u+uint(l)*3u;\n"
            + "  vec3 led=vec3(leds[lo],leds[lo+1u],leds[lo+2u]);\n"
            + "  vec3 point=center+rotF(led,q);\n"
            + "  vec3 a=point-oA; vec3 b=point-oB;\n"
            + "  float best=13.52; int chosen=-1;\n"
            + "  for(uint k=0u;k<uSize;k++){\n"
            + "   uint li=idx[k*2u]; uint ri=idx[k*2u+1u];\n"
            + "   if(used(aLo,aHi,li)||used(bLo,bHi,ri)) continue;\n"
            + "   float e=errF(a, vec3(raysA[li*3u],raysA[li*3u+1u],raysA[li*3u+2u]));\n"
            + "   if(e>best) continue;\n"
            + "   e+=errF(b, vec3(raysB[ri*3u],raysB[ri*3u+1u],raysB[ri*3u+2u]));\n"
            + "   if(e<best){ best=e; chosen=int(k); }\n"
            + "  }\n"
            + "  outD[ob+6u+uint(l)]=uint(chosen);\n"
            + "  if(chosen>=0){\n"
            + "   uint li=idx[uint(chosen)*2u]; uint ri=idx[uint(chosen)*2u+1u];\n"
            + "   if(li<32u) aLo|=1u<<li; else aHi|=1u<<(li-32u);\n"
            + "   if(ri<32u) bLo|=1u<<ri; else bHi|=1u<<(ri-32u);\n"
            + "   total+=best; count++;\n"
            + "  }\n"
            + "  if(count+15-l<5){ count=-1; break; }\n"
            + " }\n"
            + " float rms = count>=5 ? sqrt(total/(2.0*float(count))) : 1e9;\n"
            + " outD[ob]=uint(count);\n"
            + " outD[ob+1u]=floatBitsToUint(rms);\n"
            + " outD[ob+2u]=aLo; outD[ob+3u]=aHi; outD[ob+4u]=bLo; outD[ob+5u]=bHi;\n"
            + " if(count<0){ for(int l=0;l<16;l++){ uint lo2=model; outD[ob+6u+uint(l)]=uint(-1); } }\n"
            + "}\n";

    private final int prog;
    private final int uniCand, uniSize;
    private final int pairPtsBuf, pairIdxBuf, raysABuf, raysBBuf, orgBuf, ledBuf, candBuf, outBuf;
    private final ByteBuffer pairPtsBB = direct(MAX_PAIRS * 3 * 4);
    private final ByteBuffer pairIdxBB = direct(MAX_PAIRS * 2 * 4);
    private final ByteBuffer raysABB = direct(LIMIT * 3 * 4);
    private final ByteBuffer raysBBB = direct(LIMIT * 3 * 4);
    private final ByteBuffer orgBB = direct(6 * 4);
    private final ByteBuffer ledBB = direct(32 * 3 * 4);
    private final ByteBuffer candBB = direct(MAX_CAND * 8 * 4);
    private final ByteBuffer outRead = ByteBuffer.allocateDirect(MAX_CAND * 24 * 4);
    private final int[] outputs = new int[MAX_CAND * 24];

    private static ByteBuffer direct(int bytes) {
        ByteBuffer b = ByteBuffer.allocateDirect(bytes);
        b.order(ByteOrder.LITTLE_ENDIAN);
        return b;
    }

    Cv10GpuScore() {
        createContext();
        GLES31.glFinish();
        Log.i("Cv10GpuScore", "GL_VERSION=" + GLES31.glGetString(GLES31.GL_VERSION));
        prog = program(SRC);
        uniCand = GLES31.glGetUniformLocation(prog, "uCand");
        uniSize = GLES31.glGetUniformLocation(prog, "uSize");
        pairPtsBuf = buffer(MAX_PAIRS * 3 * 4);
        pairIdxBuf = buffer(MAX_PAIRS * 2 * 4);
        raysABuf = buffer(LIMIT * 3 * 4);
        raysBBuf = buffer(LIMIT * 3 * 4);
        orgBuf = buffer(6 * 4);
        ledBuf = buffer(32 * 3 * 4);
        candBuf = buffer(MAX_CAND * 8 * 4);
        outBuf = buffer(MAX_CAND * 24 * 4);
        GLES31.glFinish();
        checkError("init");
    }

    static volatile long dbgNs;
    static volatile int dbgCalls;

    /** Returns per-candidate output words (24 per candidate): count, rms bits, masks, chosen. */
    int[] run(float[] candF, int candCount, int pairCount,
            float[] pairPts, int[] pairIdx, float[] raysA, float[] raysB,
            float[] origins, float[] leds) {
        long t0 = System.nanoTime();
        if (candCount == 0) {
            dbgNs += System.nanoTime() - t0;
            dbgCalls++;
            return outputs;
        }
        upload(pairPtsBuf, pairPtsBB, pairPts, pairCount * 3);
        upload(pairIdxBuf, pairIdxBB, pairIdx, pairCount * 2);
        upload(raysABuf, raysABB, raysA, LIMIT * 3);
        upload(raysBBuf, raysBBB, raysB, LIMIT * 3);
        upload(orgBuf, orgBB, origins, 6);
        upload(ledBuf, ledBB, leds, 32 * 3);
        upload(candBuf, candBB, candF, candCount * 8);

        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 0, pairPtsBuf);
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 1, pairIdxBuf);
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 2, raysABuf);
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 3, raysBBuf);
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 4, orgBuf);
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 5, ledBuf);
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 6, candBuf);
        GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 7, outBuf);
        GLES31.glUseProgram(prog);
        GLES31.glUniform1ui(uniCand, candCount);
        GLES31.glUniform1ui(uniSize, pairCount);
        GLES31.glDispatchCompute((candCount + 63) / 64, 1, 1);
        GLES31.glMemoryBarrier(GLES31.GL_SHADER_STORAGE_BARRIER_BIT
                | GLES31.GL_BUFFER_UPDATE_BARRIER_BIT);
        GLES31.glFinish();

        int bytes = candCount * 24 * 4;
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, outBuf);
        ByteBuffer mapped = (ByteBuffer) GLES31.glMapBufferRange(
                GLES31.GL_SHADER_STORAGE_BUFFER, 0, bytes, GLES31.GL_MAP_READ_BIT);
        if (mapped == null) throw new IllegalStateException("glMapBufferRange failed");
        mapped.order(ByteOrder.LITTLE_ENDIAN);
        mapped.position(0);
        if (mapped.limit() < bytes) mapped.limit(bytes);
        outRead.clear();
        outRead.limit(bytes);
        outRead.put(mapped);
        GLES31.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER);
        checkError("readback");
        outRead.order(ByteOrder.LITTLE_ENDIAN);
        outRead.position(0);
        outRead.asIntBuffer().get(outputs, 0, candCount * 24);
        dbgNs += System.nanoTime() - t0;
        dbgCalls++;
        return outputs;
    }

    private static void upload(int buf, ByteBuffer bb, float[] data, int floats) {
        bb.clear();
        bb.asFloatBuffer().put(data, 0, floats);
        uploadBytes(buf, bb, floats * 4);
    }

    private static void upload(int buf, ByteBuffer bb, int[] data, int ints) {
        bb.clear();
        bb.asIntBuffer().put(data, 0, ints);
        uploadBytes(buf, bb, ints * 4);
    }

    private static void uploadBytes(int buf, ByteBuffer bb, int bytes) {
        bb.position(0);
        bb.limit(bytes);
        GLES31.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, buf);
        GLES31.glBufferSubData(GLES31.GL_SHADER_STORAGE_BUFFER, 0, bytes, bb);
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
                EGL14.EGL_RENDERABLE_TYPE, 0x0040,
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
}
