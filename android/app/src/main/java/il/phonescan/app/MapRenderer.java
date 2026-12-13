package il.phonescan.app;

import android.opengl.GLES20;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Draws a coloured point model (x y z r g b) that only ever grows: points go into fixed-size GPU chunks, so
 * nothing is copied or dropped while the scan runs. Used live on the scan screen and for the 3D model viewer.
 */
public final class MapRenderer {
    private static final int CHUNK = 65536; // points per GPU buffer
    private static final int STRIDE = 6 * 4;

    private static final String VS =
            "uniform mat4 u_Mvp; uniform float u_Size; uniform float u_Tint;\n"
          + "attribute vec3 a_Pos; attribute vec3 a_Col; varying vec3 v_Col;\n"
          + "void main() {\n"
          + "  gl_Position = u_Mvp * vec4(a_Pos, 1.0);\n"
          + "  gl_PointSize = clamp(u_Size / max(gl_Position.w, 0.05), 2.0, 48.0);\n"
          + "  v_Col = mix(a_Col, vec3(0.15, 0.85, 1.0), u_Tint);\n"
          + "}\n";
    private static final String FS =
            "precision mediump float; varying vec3 v_Col;\n"
          + "void main() { gl_FragColor = vec4(v_Col, 1.0); }\n";

    private int prog, uMvp, uSize, uTint, aPos, aCol;
    private final List<int[]> chunks = new ArrayList<>(); // {buffer id, points used}
    private final FloatBuffer staging =
            ByteBuffer.allocateDirect(CHUNK * STRIDE).order(ByteOrder.nativeOrder()).asFloatBuffer();
    private int total;

    /** GL thread, after every surface creation (old buffers are gone with the old context). */
    public void create() {
        chunks.clear();
        total = 0;
        prog = GLES20.glCreateProgram();
        GLES20.glAttachShader(prog, shader(GLES20.GL_VERTEX_SHADER, VS));
        GLES20.glAttachShader(prog, shader(GLES20.GL_FRAGMENT_SHADER, FS));
        GLES20.glLinkProgram(prog);
        uMvp = GLES20.glGetUniformLocation(prog, "u_Mvp");
        uSize = GLES20.glGetUniformLocation(prog, "u_Size");
        uTint = GLES20.glGetUniformLocation(prog, "u_Tint");
        aPos = GLES20.glGetAttribLocation(prog, "a_Pos");
        aCol = GLES20.glGetAttribLocation(prog, "a_Col");
    }

    public int size() { return total; }

    /** GL thread. [p] = interleaved x y z r g b. */
    public void append(float[] p) {
        int n = p.length / 6, done = 0;
        while (done < n) {
            int[] c = chunks.isEmpty() ? null : chunks.get(chunks.size() - 1);
            if (c == null || c[1] == CHUNK) {
                int[] id = new int[1];
                GLES20.glGenBuffers(1, id, 0);
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, id[0]);
                GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, CHUNK * STRIDE, null, GLES20.GL_STATIC_DRAW);
                c = new int[] {id[0], 0};
                chunks.add(c);
            }
            int k = Math.min(CHUNK - c[1], n - done);
            staging.clear();
            staging.put(p, done * 6, k * 6);
            staging.flip();
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, c[0]);
            GLES20.glBufferSubData(GLES20.GL_ARRAY_BUFFER, c[1] * STRIDE, k * STRIDE, staging);
            c[1] += k;
            done += k;
            total += k;
        }
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
    }

    /**
     * @param sizePx point size in pixels at 1 m (voxel size x focal length in pixels)
     * @param tint 0 = true colour, up to 1 = marked (live view, so scanned parts stand out from the camera image)
     */
    public void draw(float[] mvp, float sizePx, float tint) {
        if (total == 0) return;
        GLES20.glEnable(GLES20.GL_DEPTH_TEST);
        GLES20.glUseProgram(prog);
        GLES20.glUniformMatrix4fv(uMvp, 1, false, mvp, 0);
        GLES20.glUniform1f(uSize, sizePx);
        GLES20.glUniform1f(uTint, tint);
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glEnableVertexAttribArray(aCol);
        for (int[] c : chunks) {
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, c[0]);
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, STRIDE, 0);
            GLES20.glVertexAttribPointer(aCol, 3, GLES20.GL_FLOAT, false, STRIDE, 12);
            GLES20.glDrawArrays(GLES20.GL_POINTS, 0, c[1]);
        }
        GLES20.glDisableVertexAttribArray(aPos);
        GLES20.glDisableVertexAttribArray(aCol);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
    }

    private static int shader(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        return s;
    }
}
