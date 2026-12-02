// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.content.Context;
import android.opengl.GLSurfaceView;
import android.util.Log;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;
import org.freedesktop.monado.ipc.MonadoImpl;
import static android.opengl.GLES20.*;

/** A static chart sampled through the same distortion function as the OpenXR compositor. */
final class Cv10EyeCalibrationPreview extends GLSurfaceView implements GLSurfaceView.Renderer {
    private static final int SIDE = 33;
    private static final int LAYOUT = 8 * Float.BYTES;
    private static final String VERTEX = """
            attribute vec2 position;
            attribute vec2 uvR, uvG, uvB;
            varying vec2 r, g, b;
            void main() {
                gl_Position = vec4(position, 0.0, 1.0);
                r = uvR; g = uvG; b = uvB;
            }
            """;
    private static final String FRAGMENT = """
            precision highp float;
            varying vec2 r, g, b;
            uniform vec2 leftPoint, rightPoint;
            uniform float halfWidth;
            vec3 chart(vec2 uv) {
                vec2 p = (uv - 0.5) / vec2(0.86, 0.86 / 1.5) + 0.5;
                vec2 point = gl_FragCoord.x < halfWidth ? leftPoint : rightPoint;
                vec2 delta = abs(p - point) * vec2(1.5, 1.0);
                if (length(delta) < 0.018) return vec3(1.0, 0.8, 0.05);
                if (any(lessThan(p, vec2(0.0))) || any(greaterThan(p, vec2(1.0)))) return vec3(0.0);
                vec2 tile = floor(p * vec2(12.0, 8.0));
                float shade = mix(0.18, 0.78, mod(tile.x + tile.y, 2.0));
                return vec3(shade);
            }
            void main() {
                gl_FragColor = vec4(chart(r).r, chart(g).g, chart(b).b, 1.0);
            }
            """;

    private final ByteBuffer mesh = ByteBuffer.allocateDirect(2 * SIDE * SIDE * LAYOUT).order(ByteOrder.nativeOrder());
    private final FloatBuffer vertices = mesh.asFloatBuffer();
    private final ShortBuffer triangles = ByteBuffer.allocateDirect(2 * (SIDE - 1) * (SIDE - 1) * 6 * Short.BYTES)
            .order(ByteOrder.nativeOrder()).asShortBuffer();
    private volatile ControlPointCalibration.Preview preview;
    private ControlPointCalibration drawn;
    private int program;
    private int width;

    Cv10EyeCalibrationPreview(Context context) {
        super(context);
        for (int eye = 0; eye < 2; eye++) {
            for (int y = 0; y < SIDE - 1; y++) {
                for (int x = 0; x < SIDE - 1; x++) {
                    int a = (eye * SIDE + y) * SIDE + x;
                    int b = a + SIDE;
                    triangles.put((short) a).put((short) b).put((short) (a + 1));
                    triangles.put((short) (a + 1)).put((short) b).put((short) (b + 1));
                }
            }
        }
        triangles.flip();
        setEGLContextClientVersion(2);
        setRenderer(this);
        setRenderMode(RENDERMODE_WHEN_DIRTY);
    }

    void update(ControlPointCalibration.Preview next) {
        preview = next;
        requestRender();
    }

    @Override public void onSurfaceCreated(GL10 ignored, EGLConfig config) {
        int vertex = shader(GL_VERTEX_SHADER, VERTEX);
        int fragment = shader(GL_FRAGMENT_SHADER, FRAGMENT);
        program = glCreateProgram();
        glAttachShader(program, vertex);
        glAttachShader(program, fragment);
        String[] attributes = {"position", "uvR", "uvG", "uvB"};
        for (int i = 0; i < attributes.length; i++) glBindAttribLocation(program, i, attributes[i]);
        glLinkProgram(program);
        glDeleteShader(vertex);
        glDeleteShader(fragment);
        int[] linked = new int[1];
        glGetProgramiv(program, GL_LINK_STATUS, linked, 0);
        if (linked[0] != GL_TRUE) {
            Log.e("Cv10EyeCalibration", glGetProgramInfoLog(program));
            glDeleteProgram(program);
            program = 0;
        }
    }

    private static int shader(int type, String source) {
        int id = glCreateShader(type);
        glShaderSource(id, source);
        glCompileShader(id);
        return id;
    }

    @Override public void onSurfaceChanged(GL10 ignored, int width, int height) {
        this.width = width;
        glViewport(0, 0, width, height);
    }

    @Override public void onDrawFrame(GL10 ignored) {
        glClearColor(0, 0, 0, 1);
        glClear(GL_COLOR_BUFFER_BIT);
        var current = preview;
        if (program == 0 || current == null) return;
        var field = current.field();
        if (!field.equals(drawn)) {
            MonadoImpl.fillCv10CalibrationPreview(field.nativeOffsets(), mesh);
            drawn = field;
        }
        glUseProgram(program);
        float x = current.point() % field.side / (float) (field.side - 1);
        float y = current.point() / field.side / (float) (field.side - 1);
        glUniform2f(glGetUniformLocation(program, "leftPoint"), x, y);
        glUniform2f(glGetUniformLocation(program, "rightPoint"), 1f - x, y);
        glUniform1f(glGetUniformLocation(program, "halfWidth"), width * 0.5f);
        for (int i = 0; i < 4; i++) {
            vertices.position(i * 2);
            glVertexAttribPointer(i, 2, GL_FLOAT, false, LAYOUT, vertices);
            glEnableVertexAttribArray(i);
        }
        glDrawElements(GL_TRIANGLES, triangles.remaining(), GL_UNSIGNED_SHORT, triangles);
        for (int i = 0; i < 4; i++) glDisableVertexAttribArray(i);
    }
}
