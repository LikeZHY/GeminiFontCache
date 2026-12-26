# Gemini 长对话防卡顿

> 极致轻量、零混淆依赖的 LSPosed 模块，解决 Android 端 Google Gemini 长对话上下滑动与流式回复严重掉帧及 Native Heap 内存暴涨问题。

> [!IMPORTANT]
> ### ⚠️ 作用域必看（请勿瞎选 App）
> - **✅ 唯一需要勾选**：**Google**（`com.google.android.googlequicksearchbox`）——安卓端 Gemini 真正的聊天界面与渲染引擎运行在 Google 主程序的 `:search` 进程中；
> - **❌ 不要只勾选 `Gemini`（`com.google.android.apps.bard`）**：它只是一个 5 MB 的桌面启动壳，只勾它**不会生效**；
> - **❌ 不要勾选其他 App 或系统框架**：模块代码已硬编码限定仅在 `com.google.android.googlequicksearchbox:search` 生效，多选其他应用完全无效；
> - 勾选完成后请**强行停止 Google App** 再重新打开 Gemini。

---

## 为什么会卡？（根因分析）

在 Android 上，Gemini 的实际界面与渲染引擎运行在 Google 主程序 `com.google.android.googlequicksearchbox:search` 进程中。通过 `simpleperf` 采样与反编译定位，长对话卡顿的主因（**占 ~80% CPU 开销**）来自如下调用链：

```text
TextView.onDraw / onMeasure
 └─ android.text.TextLine.handleRun
    └─ ...robin.ui.common.text.AppCompatTextAppearanceSpanImpl.updateMeasureState
       └─ android.graphics.Paint.setFontVariationSettings("'wght' 700")
          └─ android.graphics.Typeface.createFromTypefaceWithVariation
             └─ minikin::FontCollection::createCollectionWithVariation
                └─ SkTypeface_FreeTypeStream::onMakeClone
                   └─ FT_Set_Var_Design_Coordinates -> tt_set_mm_blend
```

1. **客户端缓存失效**：Gemini 聊天列表的加粗/标题 Span（`AppCompatTextAppearanceSpanImpl`）在未命中缓存的分支里，会在每一帧 `onDraw()` 和 `onMeasure()` 中反复构造 `'wght' 700` 并调用 `setFontVariationSettings()`；流式回复时每输出新字符还会触发整段重排重绘，调用次数呈雪球式增长（实测滑动几下就触发 **2,500+ 次**，而实际用到的不同字体组合仅有 **15 种**）。
2. **大体积 CJK 可变字体放大器**：在刷入完整 CJK 可变字体（如 30–80 MB、含大体积 `gvar` 变体表）或部分自带大体积可变中文字体的国产 ROM 上，每一次无缓存克隆都会在主线程中对 `gvar` 表执行 `tt_set_mm_blend` 与内核缺页分配（`do_page_fault`），导致单帧飙升至数百毫秒乃至数秒，同时堆积大量瞬态 `FT_Face` 对象，引发 **Native Heap 突破 1 GB**、`ReferenceQueueD`（`FT_Done_Face`）与 `MarkCompact` GC 风暴。

---

## 原理与特性

- **不碰任何 R8/ProGuard 混淆类**：仅 Hook Android 框架层稳定方法 `android.graphics.Typeface.createFromTypefaceWithVariation`，Google App 正常更新也不会轻易失效。
- **精准进程隔离**：仅在 `com.google.android.googlequicksearchbox:search` 进程生效，不干涉桌面搜索栏、语音等其他组件。
- **有界 LRU + 根字体归一化缓存**：按 `(rootTypeface, canonicalAxes)` 缓存最多 32 个变体实例，同时合并链式派生与清空重置操作，彻底消除重复克隆与 Native 内存泄漏。
- **零外部依赖**：安装包仅 ~20 KB，无需 Gradle 即可 3 秒离线编译。

---

## 实机前后对比（OnePlus / Android 17，同一长对话 `Views: 621`）

| 指标 | 优化前 | 优化后（本模块） | 变化 |
| :--- | :--- | :--- | :--- |
| **Janky frames** | `5 / 309` (`1.62%`)，初始打开 `24 / 897` (`2.68%`) | **`0 / 952` (`0.00%`)** | **清零** |
| **Janky (legacy)** | `43 / 309` (`13.92%`) | **`3 / 952` (`0.32%`)** | **-97.7%** |
| **帧耗时 P50 / P90 / P99** | `7 ms` / `15 ms` / `97–150 ms` | **`5 ms` / `7 ms` / `7 ms`** | **稳锁高刷** |
| **单帧峰值** | `650 ms` / `950 ms`（打开峰值 `4,700 ms`） | **`12 ms`**（>12 ms 全部为 0） | **-98.7%+** |
| **Missed Vsync / Slow UI** | `12` / `18` | **`0` / `0`** | **清零** |
| **5 秒滑动 CPU 周期** | `5.07B` cycles | **`1.76B` cycles** | **-65.3%** |
| **`libft2.so` + `libminikin.so`** | `25.75%` + `10.17%` | **< 1%（彻底消失）** | **归零** |
| **`HeapTaskDaemon` + `ReferenceQueueD`** | `11.02%` + `12.09%` | **< 1%（彻底消失）** | **归零** |
| **Native Heap** | `1,045 MB`（滑 6 次 +228 MB） | **`160 MB`**（滑 12 次零增长） | **-84.7%** |
| **TOTAL PSS** | `1,280 MB` | **`405.5 MB`** | **-68.3%** |

`logcat` 命中统计实测：`stats hits=2500 misses=15 size=15`（**99.4% 缓存命中率**）。

---

## 安装与使用

1. 前往 [Releases](https://github.com/LikeZHY/GeminiFontCache/releases) 下载最新 `GeminiFontCache-v*.apk` 并安装。
2. 打开 **LSPosed 管理器 → 模块 → Gemini 长对话防卡顿**，开启模块并确认作用域勾选了 **Google（`com.google.android.googlequicksearchbox`）**。
3. **强行停止** Google App（或重启手机），重新打开 Gemini 即可生效。
4. 可选验证生效日志：
   ```bash
   adb logcat -d -s GeminiFontCache:I
   ```

---

## 本地构建

无需 Gradle，只需要 **JDK 11+** 与 **Android SDK**（`build-tools` + `platforms`）：

- **Windows (PowerShell)**：
  ```powershell
  powershell -ExecutionPolicy Bypass -File .\build.ps1
  ```
- **Linux / macOS**：
  ```bash
  export ANDROID_HOME=/path/to/android-sdk
  ./build.sh
  ```

产物位于 `build/out/GeminiFontCache.apk`。

---

## License

[MIT License](LICENSE)
