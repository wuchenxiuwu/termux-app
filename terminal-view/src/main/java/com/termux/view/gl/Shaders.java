package com.termux.view.gl;

/**
 * GLSL ES 1.0 (#version 100) shaders for the GPU terminal renderer.
 *
 * <p>Design goals:
 * <ul>
 *   <li>One draw call for the entire visible screen (all character cells batched into a single VBO).</li>
 *   <li>Foreground glyph is sampled from a font atlas texture; background is a flat color.</li>
 *   <li>Effects (inverse, underline, selection highlight, cursor) resolved in the fragment shader so no extra passes are needed.</li>
 * </ul>
 *
 * <p>Vertex attribute layout (per vertex, 6 vertices per character cell == 2 triangles):
 * <pre>
 *   a_position : vec2  // local quad coord in [0,1]x[0,1] (0,0 = top-left of the cell)
 *   a_cell     : vec2  // (column, row) of this cell on screen
 *   a_atlasUV  : vec4  // (u0, v0, u1, v1) glyph rect inside the atlas
 *   a_fg       : vec4  // foreground rgba (0..1)
 *   a_bg       : vec4  // background rgba (0..1)
 *   a_flags    : float // bitfield: 1=inverse 2=underline 4=bold 8=selection 16=cursor
 * </pre>
 */
public final class Shaders {

    private Shaders() {}

    /** Bit flags packed into {@code a_flags}. */
    public static final float FLAG_INVERSE   = 1f;
    public static final float FLAG_UNDERLINE = 2f;
    public static final float FLAG_BOLD      = 4f;
    public static final float FLAG_SELECTION = 8f;
    public static final float FLAG_CURSOR    = 16f;
    public static final float FLAG_SOLID     = 32f;

    public static final String VERTEX = ""
        + "attribute vec2 a_local;     // local coord in cell units, (0,0)..(w,1)\n"
        + "attribute vec2 a_cell;      // (column, row) on screen\n"
        + "attribute vec2 a_uvLocal;  // normalized local coord (0..1,0..1) used to sample atlas\n"
        + "attribute vec4 a_atlasUV;   // (u0,v0,u1,v1) glyph rect inside the atlas\n"
        + "attribute vec4 a_fg;\n"
        + "attribute vec4 a_bg;\n"
        + "attribute float a_flags;\n"
        + "\n"
        + "uniform vec2 u_viewport;   // pixels (width, height)\n"
        + "uniform vec2 u_cellSize;   // pixels (cell width, cell height)\n"
        + "uniform float u_topRow;    // first visible row (scroll offset)\n"
        + "\n"
        + "varying vec2 v_uv;\n"
        + "varying vec4 v_fg;\n"
        + "varying vec4 v_bg;\n"
        + "varying float v_flags;\n"
        + "varying vec2 v_local;      // normalized local coord (for underline etc.)\n"
        + "\n"
        + "void main() {\n"
        + "    vec2 cell = a_cell; cell.y -= u_topRow;\n"
        + "    vec2 pixel = (cell + a_local) * u_cellSize;\n"
        + "    // Convert pixel (origin top-left) to clip space (origin center, y up).\n"
        + "    vec2 clip = (pixel / u_viewport) * 2.0 - 1.0;\n"
        + "    clip.y = -clip.y;\n"
        + "    gl_Position = vec4(clip, 0.0, 1.0);\n"
        + "\n"
        + "    vec2 uv = mix(a_atlasUV.xy, a_atlasUV.zw, a_uvLocal);\n"
        + "    uv.y = 1.0 - uv.y;\n"
        + "    v_uv = uv;\n"
        + "\n"
        + "    v_fg = a_fg;\n"
        + "    v_bg = a_bg;\n"
        + "    v_flags = a_flags;\n"
        + "    v_local = a_uvLocal;\n"
        + "}\n";

    public static final String FRAGMENT = ""
        + "precision mediump float;\n"
        + "\n"
        + "uniform sampler2D u_atlas;\n"
        + "\n"
        + "varying vec2 v_uv;\n"
        + "varying vec4 v_fg;\n"
        + "varying vec4 v_bg;\n"
        + "varying float v_flags;\n"
        + "varying vec2 v_local;\n"
        + "\n"
        + "float bit(float flags, float b) {\n"
        + "    return mod(floor(flags / b), 2.0);\n"
        + "}\n"
        + "\n"
        + "void main() {\n"
        + "    float alpha = texture2D(u_atlas, v_uv).a;\n"
        + "\n"
        + "    bool inverse   = bit(v_flags, 1.0) > 0.5;\n"
        + "    bool underline = bit(v_flags, 2.0) > 0.5;\n"
        + "    bool selection = bit(v_flags, 8.0) > 0.5;\n"
        + "    bool cursor    = bit(v_flags, 16.0) > 0.5;\n"
        + "    bool solid     = bit(v_flags, 32.0) > 0.5;\n"
        + "\n"
        + "    // Underline: paint the lower part of the cell with the foreground color.\n"
        + "    if (underline && v_local.y > 0.86) {\n"
        + "        alpha = 1.0;\n"
        + "    }\n"
        + "\n"
        + "    vec4 fg = v_fg;\n"
        + "    vec4 bg = v_bg;\n"
        + "\n"
        + "    // Inverse video swaps fg/bg.\n"
        + "    if (inverse) { vec4 t = fg; fg = bg; bg = t; }\n"
        + "\n"
        + "    // Selection: tint background (translucent blue).\n"
        + "    if (selection) { bg = vec4(0.25, 0.45, 0.85, 1.0); }\n"
        + "\n"
        + "    // Block cursor: invert the whole cell so the glyph stands out.\n"
        + "    if (cursor) { vec4 t = fg; fg = bg; bg = t; }\n"
        + "\n"
        + "    vec4 color = mix(bg, fg, clamp(alpha, 0.0, 1.0));\n"
        + "    if (solid) color = v_fg; // flat handle colour, ignoring the atlas\n"
        + "    // Output fully opaque: the terminal is an opaque layer, so each pixel is either\n"
        + "    // the background or the foreground colour. (Blending stays on in Java but alpha=1\n"
        + "    // makes this an exact overwrite.)\n"
        + "    gl_FragColor = vec4(color.rgb, 1.0);\n"
        + "}\n";
}
