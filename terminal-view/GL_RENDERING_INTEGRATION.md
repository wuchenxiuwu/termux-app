# Termux 终端 GPU 渲染（OpenGL ES）集成说明

本目录 `src/main/java/com/termux/view/gl/` 是一套用 **GLSL / OpenGL ES 2.0** 实现的终端渲染后端，
目标是消除原 `TerminalRenderer`（基于 `Canvas.drawTextRun` 逐 run 光栅化）在快速滚动/大输出时的掉帧问题。

**本方案当前为终端的“唯一”渲染路径**：原始 `Canvas` 终端绘制已移除，终端完全由独立的 GL 渲染线程绘制。
（这是为了“直接替代”原始绘图方式；如需回退，请保留历史版本中的 `mRenderer.render(canvas…)` 分支。）

---

## 1. 为什么能“丝滑”

原渲染链路（掉帧来源）：

```
onDraw(Canvas)
  └─ TerminalRenderer.render()
       └─ 同 style 连续字符切成 run，每个 run 调一次 Canvas.drawTextRun()
       └─ 背景/光标用 Canvas.drawRect()
  → 一屏几十~上百次 2D draw call，CPU 光栅化，滚动整屏重绘
```

GPU 渲染链路（本方案，业界 Alacritty / kitty / WezTerm 同款思路）：

```
SurfaceView.Surface ──EGL──> GL 上下文（独立渲染线程）
  └─ GlslTerminalRenderer.render()
       └─ 每个可见字符 cell = 1 个 quad（顶点 + UV + 颜色 + 标志）
       └─ 整屏一次性 glDrawArrays（1 个 draw call）
       └─ 片段着色器：从字体图集采样字形 alpha，合成 前景/背景/特效
  → 滚动时 mTopRow 变化只重传一次顶点网格，无逐字 CPU 光栅化
```

关键点：**整屏只有 1 个 draw call**；字形仅在字体变化时才重新光栅化一次（预烘焙进图集纹理），
日常滚动/刷新只更新顶点缓冲并重新绘制，GPU 处理极小工作量。

---

## 2. 文件清单

| 文件 | 作用 |
|------|------|
| `gl/Shaders.java` | 顶点/片段 GLSL 着色器（ES 1.0 / `#version 100`）+ 特效标志位常量 |
| `gl/FontAtlas.java` | 用 `Paint` 把字形光栅化进一张受 `GL_MAX_TEXTURE_SIZE` 约束的 ARGB_8888 纹理图集（alpha 通道即覆盖率）；基础字符集静态烘焙，其余字符（含全部 CJK 扩展区 / 补充平面）首次出现时按需烘焙并用 `texSubImage2D` 局部上传，环形复用槽位 |
| `gl/EGLHelper.java` | 基于 `EGL14` 的上下文管理，绑定到 `SurfaceView` 的 `Surface`（亦兼容 `TextureView` 的 `SurfaceTexture`） |
| `gl/GlslTerminalRenderer.java` | 核心渲染器：遍历 emulator 屏幕，构建顶点缓冲，单批次 `glDrawArrays`；颜色/特效解码逻辑与原 `TerminalRenderer` 对齐 |

对 `TerminalView.java` 的改动：

- 类改为 `extends SurfaceView implements SurfaceHolder.Callback`（SurfaceView 拥有独立 Surface 层，独立于 View 系统合成，UI 线程不再背负任何 Canvas 终端绘制）
- **移除原 `Canvas` 终端绘制分支**（`mRenderer.render(canvas…)` 不再调用）；终端完全由 GL 渲染线程绘制
- 选区把手（handle）已由 GL 在终端表面绘制（`GlslTerminalRenderer` 输出纯色 quad，见 `FLAG_SOLID`）；
  原 `PopupWindow + Canvas drawable` 的**绘制路径已移除**——`TextSelectionHandleView.onDraw` 变为空实现、仅保留 `onMeasure` 维持尺寸，
  `PopupWindow` 现在仅作为**透明的触摸输入目标**（承接拖拽手势），不再用 Canvas 画任何像素
- 增加 `GlslTerminalRenderer` / `EGLHelper` / `RenderThread`（独立 GL 线程，避免阻塞 UI）字段
- 选区把手不再走 Canvas：GL 线程每帧在选区激活时把 `renderTextSelection()` post 到 UI 线程重定位把手；`TerminalView` 已**彻底移除 `onDraw` 终端绘制**。`invalidate*()` 系列仍唤醒 GL 渲染线程
- 字体尺寸/类型变化时标记图集需重建
- `SurfaceHolder.Callback` 回调管理 GL 线程生命周期：`surfaceCreated` 启动 GL 线程并绑定 Surface、`surfaceChanged` 请求重绘、`surfaceDestroyed` 先 `stopSoon()` 再 `join()` 等待线程结束（避免 Surface 失效后仍在绘制）；`onDetachedFromWindow` 停止 GL 线程
- 主题 `Theme.TermuxActivity` 的 `android:windowBackground` 改为 `@android:color/transparent`：SurfaceView 默认位于窗口 UI 层**之下**，若不透明窗口背景会合成在它之上而遮住终端。终端 Surface 由 GL 清成黑色，视觉与原黑色背景一致；抽屉/工具栏在同一窗口 UI 层之上，正常显示。

> **注意**：`mRenderer`（`TerminalRenderer`）仍被构造并保留，仅用于**字体度量**（决定行列数、坐标换算），
> 不再用于绘制。若不需要度量，可进一步重构，但保留它风险最低。

---

## 3. 编译与验证（需在 Android 环境，本沙箱无 SDK，未编译验证）

```bash
# 在 termux-app 工程根目录
./gradlew assembleDebug
# 安装到设备/模拟器，打开终端，快速滚动 / cat 大文件观察流畅度
```

验证项：
- [ ] 字符、颜色、加粗、下划线、反显、选区高亮、方块光标正常
- [ ] 快速滚动 / `cat /dev/urandom | head -c 1M`：帧率明显提升，无整屏重绘卡顿
- [ ] 缩放字体（双指）后字形正确重建
- [ ] 退出 Activity 不崩溃（GL 线程正确销毁）
- [ ] 确认 `Theme.TermuxActivity` 的 `windowBackground` 已为透明（否则终端被窗口背景遮住）

---

## 4. 已知限制与下一步

1. **CJK 汉字 / 全部扩展区已支持**：图集改为按需动态烘焙——任何字符（含 CJK 统一表意文字、
   Extension A/B/C… 乃至补充平面字符）首次出现时实时烘焙进纹理并用 `texSubImage2D` 局部上传，
   不再有“预留扩展槽”的概念，所有字形走同一机制，中文零空白。极端情况下若图集槽位用尽
   （基本不可能，单屏可见不同字形数量远小于容量），才回退为空格。
2. **光标形状**：仅 `BLOCK`（方块反显）完整处理；`UNDERLINE` / `BAR` 退化为方块高亮。
3. **选区把手**已改为 GL 绘制（纯色矩形 quad，覆盖在光标字符上方；坐标与 glyph 共用绝对行约定，
   并随 `u_topRow` 一起滚动对齐）。`PopupWindow` 仍保留仅用于承接把手拖拽触摸（透明、不绘制）。
   > 附带修正：顶点着色器新增 `u_topRow` uniform 并减去首可见行，**修复了此前 GL 渲染器在滚动 (mTopRow>0) 时整屏错位的问题**——
   > glyph 与把手现在都按绝对行 → 屏幕像素的同一映射，滚动时仅重传顶点网格。
   如需更精致的把手形状，可后续把 `text_select_handle_*` drawable 作为独立纹理采样（见 5）。
4. **独立 Surface 层（SurfaceView）**：不再依赖窗口硬件加速——SurfaceView 自身是独立 Surface，由 EGL 直接绘制，合成开销更低、滚动延迟更小；代价是宿主窗口背景必须透明（见 2）。
5. 本沙箱无 Android SDK / NDK / 真机，代码**未经编译与运行验证**，需在 Android Studio 编译。

---

## 5. 后续优化建议

- **动态字体图集（CJK）**：已实现（见 4.1），可作为进一步打磨点（如按使用频率 evict、LOD、按 density 放大烘焙）。
- **光标形状**：在着色器内实现 bar/underline 光标。
- **增量 VBO 上传**：仅 `mTopRow`/内容变化时重传，或用 `glBufferSubData` 更新变化行。
- **禁用混合**：片段已输出不透明色（`alpha=1`），可关闭 `GL_BLEND`。
- **选区把手形状**：当前为纯色矩形 quad（Material Blue 500）。若要还原原 `text_select_handle_*` 的圆形/带柄外观，
  可把该 drawable 烘焙为独立小纹理，在 `emitSolidQuad` 处改为采样该纹理（复用或新增一个 `a_flags` 位）。
