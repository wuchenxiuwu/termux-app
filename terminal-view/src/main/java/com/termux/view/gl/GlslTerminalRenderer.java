package com.termux.view.gl;

import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.opengl.GLES20;
import android.opengl.GLUtils;

import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalRow;
import com.termux.terminal.TextStyle;
import com.termux.terminal.WcWidth;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;

/**
 * GPU terminal renderer.
 *
 * <p>Replaces the per-run {@code Canvas.drawTextRun()} of the original
 * {@code TerminalRenderer} with a single batched draw call: every visible
 * character cell becomes a quad, all quads are uploaded in one vertex buffer
 * and drawn with one {@code glDrawArrays}. The fragment shader (see
 * {@link Shaders}) samples the glyph from the font atlas and composites
 * foreground over background, resolving inverse/underline/selection/cursor
 * inline. This is what makes scrolling "silky": {@code mTopRow} changes only
 * require re-uploading the vertex grid — no per-glyph CPU rasterization.
 */
public final class GlslTerminalRenderer {

    // Vertex layout (floats): local(2) cell(2) uvLocal(2) atlasUV(4) fg(4) bg(4) flags(1) = 19
    private static final int FLOATS_PER_VERTEX = 19;
    private static final int VERTICES_PER_CELL = 6;
    private static final int STRIDE = FLOATS_PER_VERTEX * 4;

    private int mProgram;
    private int mAtlasTexture;
    private int mMaxTextureSize;
    private FontAtlas mAtlas;

    private int aLocal, aCell, aUvLocal, aAtlasUV, aFg, aBg, aFlags;
    private int uViewport, uCellSize, uAtlas, uTopRow;

    private int mColumns, mRows;
    private float mCellW, mCellH;
    private int mViewportW, mViewportH;

    private int mVBO;
    private float[] mVertexData;
    private FloatBuffer mVertexBuffer;
    private int mCapacityCells;

    // Selection drag handles: drawn as solid quads on the GL surface. The popup
    // window that owns them is kept only for touch input (made transparent).
    private final int[] mHandleX = new int[2];
    private final int[] mHandleY = new int[2];
    private final int[] mHandleW = new int[2];
    private final int[] mHandleH = new int[2];
    private final boolean[] mHandleVisible = new boolean[2];
    private static final int HANDLE_COLOR = 0xFF2196F3; // Material Blue 500

    public void init(Typeface typeface, int textSize, float fontWidth, int lineSpacing, int ascent,
                     int columns, int rows, int viewportW, int viewportH) {
        mColumns = columns;
        mRows = rows;
        mCellW = fontWidth;
        mCellH = lineSpacing;
        mViewportW = viewportW;
        mViewportH = viewportH;

        mProgram = createProgram(Shaders.VERTEX, Shaders.FRAGMENT);
        aLocal = GLES20.glGetAttribLocation(mProgram, "a_local");
        aCell = GLES20.glGetAttribLocation(mProgram, "a_cell");
        aUvLocal = GLES20.glGetAttribLocation(mProgram, "a_uvLocal");
        aAtlasUV = GLES20.glGetAttribLocation(mProgram, "a_atlasUV");
        aFg = GLES20.glGetAttribLocation(mProgram, "a_fg");
        aBg = GLES20.glGetAttribLocation(mProgram, "a_bg");
        aFlags = GLES20.glGetAttribLocation(mProgram, "a_flags");
        uViewport = GLES20.glGetUniformLocation(mProgram, "u_viewport");
        uCellSize = GLES20.glGetUniformLocation(mProgram, "u_cellSize");
        uAtlas = GLES20.glGetUniformLocation(mProgram, "u_atlas");
        uTopRow = GLES20.glGetUniformLocation(mProgram, "u_topRow");

        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);

        int[] maxTex = new int[1];
        GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, maxTex, 0);
        mMaxTextureSize = (maxTex[0] > 0) ? maxTex[0] : 2048;

        buildAtlas(typeface, textSize, fontWidth, lineSpacing, ascent, mMaxTextureSize);

        int[] vbo = new int[1];
        GLES20.glGenBuffers(1, vbo, 0);
        mVBO = vbo[0];

        ensureCapacity(columns * rows);
    }

    private void buildAtlas(Typeface typeface, int textSize, float fontWidth, int lineSpacing, int ascent, int maxTextureSize) {
        if (mAtlasTexture != 0) {
            GLES20.glDeleteTextures(1, new int[]{ mAtlasTexture }, 0);
            mAtlasTexture = 0;
        }
        int[] cps = defaultCodePoints();
        mAtlas = new FontAtlas(typeface, textSize, fontWidth, lineSpacing, ascent, cps, maxTextureSize);
        Bitmap bmp = mAtlas.getBitmap();
        int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        mAtlasTexture = tex[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mAtlasTexture);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0);
        // NOTE: the bitmap is intentionally NOT recycled — it is reused by the
        // dynamic font atlas for on-demand glyph baking (texSubImage2D).
    }

    /** Rebuild the font atlas after a font size / typeface change. */
    public void rebuildAtlas(Typeface typeface, int textSize, float fontWidth, int lineSpacing, int ascent) {
        buildAtlas(typeface, textSize, fontWidth, lineSpacing, ascent, mMaxTextureSize);
    }

    public void resize(int viewportW, int viewportH, int columns, int rows) {
        mViewportW = viewportW;
        mViewportH = viewportH;
        mColumns = columns;
        mRows = rows;
        ensureCapacity(columns * rows);
    }

    private void ensureCapacity(int cells) {
        if (cells + 2 <= mCapacityCells) return;
        mCapacityCells = cells + 2;
        mVertexData = new float[(cells + 2) * VERTICES_PER_CELL * FLOATS_PER_VERTEX];
        mVertexBuffer = ByteBuffer.allocateDirect(mVertexData.length * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer();
    }

    public void render(TerminalEmulator emulator, int topRow, int selY1, int selY2, int selX1, int selX2) {
        GLES20.glViewport(0, 0, mViewportW, mViewportH);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

        GLES20.glUseProgram(mProgram);
        GLES20.glUniform2f(uViewport, mViewportW, mViewportH);
        GLES20.glUniform2f(uCellSize, mCellW, mCellH);
        GLES20.glUniform1f(uTopRow, topRow);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mAtlasTexture);
        GLES20.glUniform1i(uAtlas, 0);

        final int columns = emulator.mColumns;
        final int rows = emulator.mRows;
        final boolean reverseVideo = emulator.isReverseVideo();
        final int cursorCol = emulator.getCursorCol();
        final int cursorRow = emulator.getCursorRow();
        final boolean cursorVisible = emulator.shouldCursorBeVisible();
        final TerminalBuffer screen = emulator.getScreen();
        final int[] palette = emulator.mColors.mCurrentColors;
        final int cursorShape = emulator.getCursorStyle();

        float[] v = mVertexData;
        int vIdx = 0;

        final int endRow = topRow + rows;
        for (int row = topRow; row < endRow; row++) {
            int selx1 = -1, selx2 = -1;
            if (row >= selY1 && row <= selY2) {
                selx1 = (row == selY1) ? selX1 : 0;
                selx2 = (row == selY2) ? selX2 : columns;
            }
            TerminalRow lineObject = screen.allocateFullLineIfNecessary(screen.externalToInternalRow(row));
            final char[] line = lineObject.mText;
            final int charsUsedInLine = lineObject.getSpaceUsed();

            int col = 0, ci = 0;
            while (col < columns && ci < charsUsedInLine) {
                final char c = line[ci];
                final boolean high = Character.isHighSurrogate(c);
                final int cp = high ? Character.toCodePoint(c, line[ci + 1]) : c;
                final int w = WcWidth.width(cp);
                if (w <= 0) {
                    ci += high ? 2 : 1;
                    continue;
                }
                final long style = lineObject.getStyle(col);
                final boolean insideCursor = cursorVisible && row == cursorRow
                    && (col == cursorCol || (w == 2 && cursorCol == col + 1));
                final boolean insideSelection = col >= selx1 && col <= selx2;

                int foreColor = TextStyle.decodeForeColor(style);
                final int effect = TextStyle.decodeEffect(style);
                int backColor = TextStyle.decodeBackColor(style);
                final boolean bold = (effect & (TextStyle.CHARACTER_ATTRIBUTE_BOLD | TextStyle.CHARACTER_ATTRIBUTE_BLINK)) != 0;
                final boolean underline = (effect & TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE) != 0;
                final boolean inverse = (effect & TextStyle.CHARACTER_ATTRIBUTE_INVERSE) != 0;
                final boolean dim = (effect & TextStyle.CHARACTER_ATTRIBUTE_DIM) != 0;
                final boolean invisible = (effect & TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE) != 0;

                if ((foreColor & 0xff000000) != 0xff000000) {
                    if (bold && foreColor >= 0 && foreColor < 8) foreColor += 8;
                    foreColor = palette[foreColor];
                }
                if ((backColor & 0xff000000) != 0xff000000) {
                    backColor = palette[backColor];
                }
                boolean reverseHere = reverseVideo ^ inverse;
                if (reverseHere) {
                    int t = foreColor;
                    foreColor = backColor;
                    backColor = t;
                }
                if (dim) {
                    int r = (0xFF & (foreColor >> 16)) * 2 / 3;
                    int g = (0xFF & (foreColor >> 8)) * 2 / 3;
                    int b = (0xFF & foreColor) * 2 / 3;
                    foreColor = 0xFF000000 | (r << 16) | (g << 8) | b;
                }
                float[] fg = rgba(foreColor);
                float[] bg = rgba(backColor);
                if (invisible) {
                    fg = bg; // hide the glyph, keep the background
                }

                float flags = 0f;
                if (inverse) flags += Shaders.FLAG_INVERSE;
                if (underline) flags += Shaders.FLAG_UNDERLINE;
                if (insideSelection) flags += Shaders.FLAG_SELECTION;
                if (insideCursor && cursorShape == TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK) flags += Shaders.FLAG_CURSOR;

                float[] uv = mAtlas.getUV(cp);
                if (uv == null) {
                    // Glyph not yet in the atlas (e.g. a CJK character) — bake it on
                    // demand, upload just its cells, then continue.
                    final int slot = mAtlas.ensureGlyph(cp);
                    if (slot >= 0) uploadAtlasCell(slot);
                    uv = mAtlas.getUV(cp);
                    if (uv == null) uv = mAtlas.getUV(' '); // still unmapped -> blank
                }
                vIdx = emitCell(v, vIdx, col, row, w, uv, fg, bg, flags);

                col += w;
                ci += high ? 2 : 1;
                while (ci < charsUsedInLine && WcWidth.width(line, ci) <= 0) {
                    ci += Character.isHighSurrogate(line[ci]) ? 2 : 1;
                }
            }
        }

        // Selection drag handles (if visible): emit solid-colour quads on top of the
        // terminal. They use the same absolute cell coordinate convention as glyphs, so
        // the vertex shader's u_topRow subtraction keeps them aligned while scrolling.
        for (int h = 0; h < 2; h++) {
            if (mHandleVisible[h]) {
                vIdx = emitSolidRect(v, vIdx, mHandleX[h], mHandleY[h], mHandleW[h], mHandleH[h]);
            }
        }

        final int vertexCount = vIdx / FLOATS_PER_VERTEX;
        mVertexBuffer.position(0);
        mVertexBuffer.put(mVertexData, 0, vIdx);
        mVertexBuffer.position(0);

        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, mVBO);
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, vIdx * 4, mVertexBuffer, GLES20.GL_DYNAMIC_DRAW);
        setAttribPointers();
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, vertexCount);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
    }

    /**
     * Uploads a single (2-cell-wide) atlas region to the GPU texture. Called right
     * after {@link FontAtlas#ensureGlyph(int)} bakes a previously-unseen code point.
     */
    private void uploadAtlasCell(int slot) {
        final int cols = mAtlas.getGridCols();
        final int cw = mAtlas.getCellWidth();
        final int ch = mAtlas.getCellHeight();
        final int sx = (slot % cols) * cw;
        final int sy = (slot / cols) * ch;
        final int w = cw * 2; // dynamic cells are 2 cells wide
        final Bitmap sub = Bitmap.createBitmap(mAtlas.getBitmap(), sx, sy, w, ch);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, mAtlasTexture);
        GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, sx, sy, sub);
        sub.recycle();
    }

    private int emitCell(float[] v, int i, int col, int row, int w, float[] uv,
                         float[] fg, float[] bg, float flags) {
        final float u0 = uv[0], v0 = uv[1], u1 = uv[2], v1 = uv[3];
        // triangle 1
        i = putVertex(v, i, 0f, 0f, 0f, 0f, col, row, u0, v0, u1, v1, fg, bg, flags);
        i = putVertex(v, i, w, 0f, 1f, 0f, col, row, u0, v0, u1, v1, fg, bg, flags);
        i = putVertex(v, i, 0f, 1f, 0f, 1f, col, row, u0, v0, u1, v1, fg, bg, flags);
        // triangle 2
        i = putVertex(v, i, 0f, 1f, 0f, 1f, col, row, u0, v0, u1, v1, fg, bg, flags);
        i = putVertex(v, i, w, 0f, 1f, 0f, col, row, u0, v0, u1, v1, fg, bg, flags);
        i = putVertex(v, i, w, 1f, 1f, 1f, col, row, u0, v0, u1, v1, fg, bg, flags);
        return i;
    }

    private int putVertex(float[] v, int i, float lx, float ly, float ux, float uy,
                          float col, float row, float u0, float v0, float u1, float v1,
                          float[] fg, float[] bg, float flags) {
        v[i++] = lx;      v[i++] = ly;            // a_local
        v[i++] = col;     v[i++] = row;           // a_cell
        v[i++] = ux;      v[i++] = uy;            // a_uvLocal
        v[i++] = u0; v[i++] = v0; v[i++] = u1; v[i++] = v1; // a_atlasUV
        v[i++] = fg[0]; v[i++] = fg[1]; v[i++] = fg[2]; v[i++] = fg[3]; // a_fg
        v[i++] = bg[0]; v[i++] = bg[1]; v[i++] = bg[2]; v[i++] = bg[3]; // a_bg
        v[i++] = flags;                                // a_flags
        return i;
    }

    // ---- Selection drag-handle overlay (drawn on the GL surface) ----

    /** Draw a solid-colour rectangle (in terminal-local pixels) as a selection handle. */
    private int emitSolidRect(float[] v, int i, int px, int py, int pw, int ph) {
        final float x0 = (float) px / mCellW;
        final float y0 = (float) py / mCellH;
        final float dx = (float) pw / mCellW;
        final float dy = (float) ph / mCellH;
        final float[] color = rgba(HANDLE_COLOR);
        return emitSolidQuad(v, i, x0, y0, dx, dy, color);
    }

    private int emitSolidQuad(float[] v, int i, float cx, float cy, float w, float h, float[] color) {
        // Two triangles covering [cx,cy]..[cx+w, cy+h] in cell units. The vertex shader
        // subtracts u_topRow, so handles stay aligned with glyphs while scrolling.
        i = putVertex(v, i, 0f, 0f, 0f, 0f, cx, cy, 0f, 0f, 0f, 0f, color, color, Shaders.FLAG_SOLID);
        i = putVertex(v, i, w, 0f, 1f, 0f, cx, cy, 0f, 0f, 0f, 0f, color, color, Shaders.FLAG_SOLID);
        i = putVertex(v, i, 0f, h, 0f, 1f, cx, cy, 0f, 0f, 0f, 0f, color, color, Shaders.FLAG_SOLID);
        i = putVertex(v, i, 0f, h, 0f, 1f, cx, cy, 0f, 0f, 0f, 0f, color, color, Shaders.FLAG_SOLID);
        i = putVertex(v, i, w, 0f, 1f, 0f, cx, cy, 0f, 0f, 0f, 0f, color, color, Shaders.FLAG_SOLID);
        i = putVertex(v, i, w, h, 1f, 1f, cx, cy, 0f, 0f, 0f, 0f, color, color, Shaders.FLAG_SOLID);
        return i;
    }

    public void setHandleRect(int index, int x, int y, int w, int h) {
        if (index < 0 || index > 1) return;
        mHandleX[index] = x; mHandleY[index] = y; mHandleW[index] = w; mHandleH[index] = h;
        mHandleVisible[index] = true;
    }

    public void clearHandle(int index) {
        if (index >= 0 && index < 2) mHandleVisible[index] = false;
    }

    private void setAttribPointers() {
        GLES20.glEnableVertexAttribArray(aLocal);
        GLES20.glVertexAttribPointer(aLocal, 2, GLES20.GL_FLOAT, false, STRIDE, 0);
        GLES20.glEnableVertexAttribArray(aCell);
        GLES20.glVertexAttribPointer(aCell, 2, GLES20.GL_FLOAT, false, STRIDE, 2 * 4);
        GLES20.glEnableVertexAttribArray(aUvLocal);
        GLES20.glVertexAttribPointer(aUvLocal, 2, GLES20.GL_FLOAT, false, STRIDE, 4 * 4);
        GLES20.glEnableVertexAttribArray(aAtlasUV);
        GLES20.glVertexAttribPointer(aAtlasUV, 4, GLES20.GL_FLOAT, false, STRIDE, 6 * 4);
        GLES20.glEnableVertexAttribArray(aFg);
        GLES20.glVertexAttribPointer(aFg, 4, GLES20.GL_FLOAT, false, STRIDE, 10 * 4);
        GLES20.glEnableVertexAttribArray(aBg);
        GLES20.glVertexAttribPointer(aBg, 4, GLES20.GL_FLOAT, false, STRIDE, 14 * 4);
        GLES20.glEnableVertexAttribArray(aFlags);
        GLES20.glVertexAttribPointer(aFlags, 1, GLES20.GL_FLOAT, false, STRIDE, 18 * 4);
    }

    private static float[] rgba(int color) {
        return new float[] {
            ((color >> 16) & 0xFF) / 255f,
            ((color >> 8) & 0xFF) / 255f,
            (color & 0xFF) / 255f,
            ((color >> 24) & 0xFF) / 255f
        };
    }

    public void destroy() {
        if (mProgram != 0) GLES20.glDeleteProgram(mProgram);
        if (mAtlasTexture != 0) GLES20.glDeleteTextures(1, new int[]{ mAtlasTexture }, 0);
        if (mVBO != 0) GLES20.glDeleteBuffers(1, new int[]{ mVBO }, 0);
        mProgram = mAtlasTexture = mVBO = 0;
    }

    private static int loadShader(int type, String src) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, src);
        GLES20.glCompileShader(shader);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            String log = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new RuntimeException("Shader compile error: " + log);
        }
        return shader;
    }

    private static int createProgram(String vs, String fs) {
        int v = loadShader(GLES20.GL_VERTEX_SHADER, vs);
        int f = loadShader(GLES20.GL_FRAGMENT_SHADER, fs);
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, v);
        GLES20.glAttachShader(p, f);
        GLES20.glLinkProgram(p);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) {
            String log = GLES20.glGetProgramInfoLog(p);
            GLES20.glDeleteProgram(p);
            throw new RuntimeException("Program link error: " + log);
        }
        GLES20.glDeleteShader(v);
        GLES20.glDeleteShader(f);
        return p;
    }

    /** Default glyph coverage: ASCII + Latin-1 + box/block drawing + arrows + math operators. */
    private static int[] defaultCodePoints() {
        ArrayList<Integer> list = new ArrayList<>();
        for (int c = 32; c <= 126; c++) list.add(c);
        for (int c = 160; c <= 255; c++) list.add(c);
        for (int c = 0x2500; c <= 0x257F; c++) list.add(c);
        for (int c = 0x2580; c <= 0x259F; c++) list.add(c);
        for (int c = 0x2190; c <= 0x21FF; c++) list.add(c);
        for (int c = 0x2200; c <= 0x22FF; c++) list.add(c);
        // Fullwidth ASCII, CJK symbols & punctuation, Japanese kana — common non-Latin glyphs.
        for (int c = 0xFF01; c <= 0xFF5E; c++) list.add(c);
        for (int c = 0x3000; c <= 0x303F; c++) list.add(c);
        for (int c = 0x3040; c <= 0x309F; c++) list.add(c);
        for (int c = 0x30A0; c <= 0x30FF; c++) list.add(c);
        int[] arr = new int[list.size()];
        for (int i = 0; i < arr.length; i++) arr[i] = list.get(i);
        return arr;
    }
}
