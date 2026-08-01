package com.termux.view.gl;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.util.SparseArray;
import android.util.SparseIntArray;

import com.termux.terminal.WcWidth;

/**
 * Rasterizes glyphs into a single OpenGL texture ("font atlas").
 *
 * <p>Each glyph is drawn with a white color on a transparent background, so the
 * texture's <b>alpha channel</b> carries the glyph coverage — exactly what the
 * fragment shader needs to blend foreground over background. Antialiasing is
 * enabled so edges stay smooth.
 *
 * <p>The atlas is a regular grid of fixed-size cells living in one texture whose
 * size is bounded by the GPU's {@code GL_MAX_TEXTURE_SIZE}. A fixed <b>base</b>
 * set of code points (ASCII, Latin-1, box/block drawing, arrows, math operators,
 * fullwidth forms, CJK punctuation and Japanese kana) is baked up front. Any
 * other code point — including the full CJK Unified Ideographs / Extension blocks
 * and even supplementary-plane characters — is baked <b>on demand</b> the first
 * time it is encountered ({@link #ensureGlyph(int)}), and uploaded to the
 * texture with a partial {@code texSubImage2D}.
 *
 * <p>This means there is no reserved "extension slot": every glyph is handled by
 * the same mechanism, so no character is ever rendered blank. Dynamic cells are
 * evicted with a ring buffer; when a slot is reused the previous occupant's
 * mapping is invalidated so stale glyphs can never show through.
 */
public final class FontAtlas {

    private final int mCellWidth;   // pixels (ceil of font width)
    private final int mCellHeight;  // pixels (line spacing)
    private final int mAscent;      // pixels, positive distance from cell top to baseline
    private final int mTexSize;     // texture is mTexSize x mTexSize (power of two)
    private int mGridCols;          // final 已移除，允许自减
    private final int mGridRows;
    private final int mTotalCells;
    private int mDynamicStart;      // final 已移除，允许自增
    private int mDynamicCursor;
    private final Bitmap mBitmap;
    private final Paint mPaint;

    private final SparseArray<float[]> mUvMap = new SparseArray<>();
    private final SparseIntArray mCellOf = new SparseIntArray();
    private final SparseIntArray mSlotToCp = new SparseIntArray();

    public FontAtlas(Typeface typeface, int textSize, float fontWidth,
                     int lineSpacing, int ascent, int[] baseCodePoints, int maxTextureSize) {
        mCellWidth = Math.max(1, (int) Math.ceil(fontWidth));
        mCellHeight = Math.max(1, lineSpacing);
        mAscent = Math.max(1, ascent);

        mTexSize = largestPow2AtMost(maxTextureSize);
        mGridCols = mTexSize / mCellWidth;
        if ((mGridCols & 1) == 1) mGridCols--;            // keep an even column count
        mGridRows = mTexSize / mCellHeight;
        mTotalCells = mGridCols * mGridRows;

        mBitmap = Bitmap.createBitmap(mTexSize, mTexSize, Bitmap.Config.ARGB_8888);
        mBitmap.eraseColor(0x00000000); // fully transparent

        mPaint = new Paint();
        mPaint.setTypeface(typeface);
        mPaint.setAntiAlias(true);
        mPaint.setTextSize(textSize);
        mPaint.setColor(0xFFFFFFFF);
        mPaint.setTextAlign(Paint.Align.LEFT);

        // Lay out the base set, advancing by each glyph's cell width so wide
        // glyphs never overlap their neighbour in the grid.
        int penCol = 0, penRow = 0;
        for (int i = 0; i < baseCodePoints.length && penRow < mGridRows; i++) {
            final int cp = baseCodePoints[i];
            final int cells = (WcWidth.width(cp) == 2) ? 2 : 1;
            if (penCol + cells > mGridCols) { penCol = 0; penRow++; }
            if (penRow >= mGridRows) break;
            bakeInto(cp, penRow * mGridCols + penCol);
            penCol += cells;
        }
        mDynamicStart = penRow * mGridCols + penCol;
        if ((mDynamicStart % mGridCols) % 2 == 1) mDynamicStart++; // align to even column
        mDynamicCursor = mDynamicStart;
    }

    /** Returns the atlas UV rect {@code [u0, v0, u1, v1]} for a code point, or null if unmapped. */
    public float[] getUV(int codePoint) {
        return mUvMap.get(codePoint);
    }

    /**
     * Ensures {@code codePoint} is present in the atlas, baking it on demand if
     * necessary, and returns the cell index it lives in, or -1 if the atlas is
     * full. Safe to call every frame for any visible code point.
     */
    public int ensureGlyph(int codePoint) {
        final int existing = mCellOf.get(codePoint, -1);
        if (existing >= 0) return existing;

        // 1. 动态获取字符实际占用宽度（不再硬编码为2）
        int cells = WcWidth.width(codePoint);
        // 2. 致命防御：如果字符宽度为0，直接跳过不渲染，防止图集被破坏
        if (cells <= 0) return -1;

        // 3. 核心对齐修复：宽字符（占2格）必须严格从偶数列开始存放
        int slot = mDynamicCursor;
        if (cells == 2 && (slot % mGridCols) % 2 == 1) {
            slot++;
            if (slot >= mTotalCells) {
                mDynamicCursor = mDynamicStart;
                slot = mDynamicCursor;
            }
        }

        // 检查剩余空间
        if (slot + cells > mTotalCells) {
            // 空间不足，回卷到动态起始区
            mDynamicCursor = mDynamicStart;
            slot = mDynamicCursor;
            if (cells == 2 && (slot % mGridCols) % 2 == 1) {
                slot++;
                if (slot >= mTotalCells) slot = mDynamicStart;
            }
        }

        // 4. 更新光标，并对齐偶数列防止溢出
        mDynamicCursor = slot + cells;
        if (mDynamicCursor >= mTotalCells) mDynamicCursor = mDynamicStart;

        bakeInto(codePoint, slot);
        return slot;
    }

    private void bakeInto(int codePoint, int slot) {
        // Evict the previous occupant of this slot so its glyph can never leak
        // through after reuse.
        final int prev = mSlotToCp.get(slot, -1);
        if (prev != -1 && prev != codePoint) {
            mCellOf.delete(prev);
            mUvMap.remove(prev);
        }

        final int col = slot % mGridCols;
        final int row = slot / mGridCols;
        final int x = col * mCellWidth;
        final int y = row * mCellHeight;
        final int w = cellPixelWidth(codePoint);

        final Canvas canvas = new Canvas(mBitmap);
        canvas.save();
        canvas.clipRect(x, y, x + w, y + mCellHeight);
        canvas.drawColor(0, PorterDuff.Mode.CLEAR);       // wipe the cell region
        canvas.drawText(new String(Character.toChars(codePoint)), 0, 1, x, y + mAscent, mPaint);
        canvas.restore();

        final float u0 = (float) x / mTexSize;
        final float v0 = (float) y / mTexSize;
        final float u1 = (float) (x + w) / mTexSize;
        final float v1 = (float) (y + mCellHeight) / mTexSize;
        mUvMap.put(codePoint, new float[]{u0, v0, u1, v1});
        mCellOf.put(codePoint, slot);
        mSlotToCp.put(slot, codePoint);
    }

    private int cellPixelWidth(int codePoint) {
        return (WcWidth.width(codePoint) == 2 ? 2 : 1) * mCellWidth;
    }

    public Bitmap getBitmap() { return mBitmap; }
    public int getCellWidth() { return mCellWidth; }
    public int getCellHeight() { return mCellHeight; }
    public int getGridCols() { return mGridCols; }
    public int getTextureSize() { return mTexSize; }

    private static int largestPow2AtMost(int v) {
        if (v <= 0) return 2048;
        int p = 1;
        while (p * 2 <= v) p <<= 1;
        return p;
    }
}
