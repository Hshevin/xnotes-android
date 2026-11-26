# iPadOS 首页 H3 契约（2026-11-24）

上级计划：[iPadOS 首页对齐 Android](ipados-home-plan-2026-11-24.md)
状态：已实现并在 iPad 模拟器验收；真机视觉与 Apple Pencil 手感待真机验证
本轮边界：只做本地提交与模拟器验证；不安装真机、不推送、不合并到 `master`

## S4 按设定新建笔记与模板库（gpt-6.2-astra）

目标：iPad 的「新建笔记」页与 Android `NewNoteScreen` 一样可选纸张大小与方向、页面样式（纸色、模板）和封面；做出的 `.xnote` 与 Android `Editor.createNoteFile(…, NewNoteSetup)` 的产物一致。

Android 参照：`app/src/main/java/com/xnotes/ui/Editor.kt` 的 `NewNoteSetup`、`createNoteFile`（约 7480–7500 行）、`stampNewNoteDefaults`；`app/src/main/java/com/xnotes/platform/TemplateLibrary.kt`（内置、自带示例、导入三类，`embed`）；`app/src/main/java/com/xnotes/ui/NewNoteScreen.kt`、`TemplatePicker.kt` 了解界面要的数据；自带示例在 `app/src/main/assets/templates`。

要求：

1. `LiteStore` 增加按设定新建：`fun create(directory: Path, baseName: String, setup: LiteNoteSetup): LiteOpen`，`LiteNoteSetup(widthMm, heightMm, style: PageStyle, cover: PageStyle?)`。页数、DPI、封面（第 0 页、`cover = true`、页边距为 0）、引用锚点、`created` 与 Android 一致；命名、去重、原子发布复用现有 `create` 流程（重构共用，不复制）。Android 的新笔记正文样式偏好 iPad 暂无，按 `Document.blank()` 默认处理并记录。
2. 模板库公共化：`shared/src/commonMain` 新增模板库（名称自定），提供：所有可选模板（内置三种、自带示例、顶层文件夹 `.xnote/templates/` 里的导入模板；同 Android 的键规则：内置按 ruling id，其余按内容哈希），按键取模板，`embed(doc, key)` 把非内置模板写进文档（与 Android `embed` 相同：纯 JSON 进 `doc.templates`，带图包进 `doc.templatePackages`）。Android 的 `TemplateLibrary` 改为调用公共实现（Android 只留资源读取与文件位置），`app/src/test` 一个字都不改且通过。
3. 自带示例进 iPad：把 `app/src/main/assets/templates` 里的示例作为 iOS 应用资源（`iosApp` 工程拷贝阶段或 iosKit 资源，任选其一，写明），iPad 能列出、能嵌入。
4. 新建页的缩略预览需要「用某个样式画一页」：给出公共函数（或说明现有哪个函数）可在 iOS 用 `CgSurfaceFactory` 画出带纸色与模板的空白页。
5. 测试：commonTest（JVM 与 iOS）覆盖尺寸换算、封面、各类模板键、embed 前后文档读回一致（`DocumentCodec` 读回）、与 Android `createNoteFile` 同设定产物结构一致；iOS 测试覆盖自带示例可列出与嵌入。

## S5 iPad 导出 PDF（gpt-6.2-astra）

目标：iPad 首页条目菜单「导出 PDF」把一本笔记（含 PDF 批注笔记）或一张画布导出为 PDF 文件，交给系统分享面板。用 CoreGraphics PDF 上下文、复用现有绘制器；读屏用的标签结构不做。

Android 参照：`app/src/main/java/com/xnotes/platform/Pdf.kt` 的 `PdfExporter.export`（页序、纸色、模板、PDF 背景页按原样矢量绘入、批注在上、正文排版文字、书签可不做）。

要求：

1. `iosMain` 新增导出（建议 `com.xnotes.platform.ios.PdfExport`）：`fun export(session/doc, out: Path, onProgress, isCancelled): Boolean`。每页尺寸取页面像素按 DPI 换算成点；有 `pdfPage` 的页把源 PDF 对应页以矢量绘入（PDFium 或 `CGPDFDocument`，任选，写明）；纸色、模板、墨迹、形状、图片、文本框、正文排版用现有 CoreGraphics `Renderer` 画；荧光笔与半透明墨迹保持透明度。画布：按内容边界加边距导出成一页。
2. 写到临时文件，完成后原子改名；取消或失败删掉临时文件。
3. 测试（iosTest）：普通笔记多页尺寸正确、PDF 批注笔记的背景页来自源 PDF（页数、尺寸一致，可用 PDFium 读回）、画布一页、取消不留文件。

## 验收（S4、S5 各自）

`:shared:testDebugUnitTest`、`:shared:iosSimulatorArm64Test`（`-PiosTestDevice=<UDID>`）、`:iosKit:iosSimulatorArm64Test`、`:app:testDebugUnitTest` 通过，零失败零跳过；`:app:assembleDebug` 被自动审批拦下就写明。在本文末尾追加「S4 实现记录」「S5 实现记录」（中文，测试数，公开 API 最终签名，不写本机绝对路径）。只做本地提交。

## H3 界面（主代理）

- 视图选项面板（磁贴大小、缩略图形状、显示类型／页数／时间／大小／颜色、文件夹位置、紧凑行、按文件夹记住），画廊／分栏／时间线布局，捏合换磁贴大小。
- 新建笔记页（纸张、方向、模板、封面、名称）。
- 偏好设置（只放 iPad 已有的：用手指绘画、回收站保留天数、日期样式、显示扩展名、侧栏显示项）、关于。
- 条目菜单：分享（系统分享面板）、导出 PDF。拖动磁贴到文件夹移入。

## S4 实现记录

- 新建入口为 `LiteStore.create(directory: Path, baseName: String, setup: LiteNoteSetup): LiteOpen`。设定类型为 `LiteNoteSetup(widthMm: Double, heightMm: Double, style: PageStyle, cover: PageStyle? = null)`，位于 `com.xnotes.storage.lite`。Android 表单和 LiteStore 都调用 `LiteNoteSetup.newDocument(embed: (Document, String?) -> Unit): Document`。按 150 dpi 将毫米换算成页面像素，保留一张正文页，可在第 0 页加同尺寸、四边距为零的封面。新笔记带创建时间、文档 UUID 和各页永久编号。Android 继续应用已保存的新笔记正文样式，iPad 正文沿用 `Document.blank()` 默认值。
- `LiteStore.templates(): TemplateCatalog` 从应用资源和文稿根的 `.xnote/templates/` 取得模板。共用的 `com.xnotes.core.template.TemplateCatalog` 提供 `all(): List<Entry>`、`entry(key: String): Entry?`、`embed(doc: Document, key: String?, assets: Path? = KFiles.tempDirectory()): Boolean`。前三项内置键依次为 `lines`、`dots`、`grid`，其余键为 SHA-256 的前 16 个小写十六进制字符。纯 JSON 存入笔记的 `templates`，图片包按原字节复制、核对键后存入 `templatePackages`。显式传入的 `assets` 由文档拥有者清理，省略时调用方负责释放临时包。按设定新建复用已有的重名编号、暂存回读及排他发布。所选模板缺失或包内容已变化时，新建失败并清理暂存。
- Xcode 的 Copy Bundle Resources 直接引用 `app/src/main/assets/templates`，保留 `examples/` 目录。iPad 从 `NSBundle.mainBundle` 读取同一份三种内置模板、20 种页面示例和 10 种图片封面。Android 保留 AssetManager、SAF、旧目录与图片缓存的适配。
- iPad 表单可调用 `com.xnotes.iosapp.previewNotePage(setup: LiteNoteSetup, catalog: TemplateCatalog, cover: Boolean, edge: Int, dark: Boolean): UIImage`。长边 `edge` 以像素计，`cover = false` 预览正文。它复用分页编辑器的 `PageImages` 和 `CgSurfaceFactory`，支持纸色、模板参数、文字及包内图片。
- 4 项公共回归在 JVM 和 iOS 分别验证毫米／像素换算、有无封面、样式继承、永久页编号、创建时间、模板键与来源、去重命名、失效选择的清理，以及删除库来源后的 `DocumentCodec.readComplete` 回读。另有 1 项 Android 宿主测试把同一套 Cornell 页面与 Book Cloth 封面分别交给实际的 `Editor.createNoteFile` 和 `LiteStore.create`，对照写出的页面结构、样式、锚点和模板包字节。iOS 的两项专项测试分别通过应用资源查找入口列出示例、创建并重开含图封面的笔记，以及检查预览的正文纸色、模板文字和封面像素。
- 使用 JDK 21 与 iPad Pro 13 英寸（M5）iOS 27.2 模拟器，`:shared:testDebugUnitTest` 2725 项、`:app:testDebugUnitTest` 1819 项、`:shared:iosSimulatorArm64Test` 2536 项、`:iosKit:iosSimulatorArm64Test` 41 项，共 7121 项通过，零失败、零错误、零跳过。`app/src/test` 保持原样。
- Xcode 的 XNotes 模拟器构建通过，产物 `XNotes.app/templates` 中 33 个模板与 Android 资源逐文件一致。
- `:app:assembleDebug` 通过，调试 APK 中的原生库仅含 arm64-v8a。本轮为本地构建与模拟器验收，真机体验由后续首页界面验收覆盖。

## S5 实现记录

iPad 首页可为所选文件单独打开 `LiteSession`，在后台调用以下同步接口。调用期间保持会话和解包资源可用。返回 `true` 后可把 `out` 交给系统分享面板，返回 `false` 表示已取消，绘制或写入错误以异常报告。首页菜单与分享面板由 H3 界面接入。

```kotlin
package com.xnotes.platform.ios

import com.xnotes.storage.lite.LiteSession
import okio.Path

object PdfExport {
    fun export(
        session: LiteSession,
        out: Path,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): Boolean
}
```

- 分页笔记保持页序，以 `72 / dpi` 将含页边的纸面换算为 PDF 点。预览与导出共用 `CgPageDrawing` 的模板与正文排版，`CgRenderer` 将图形、笔迹、图片和文本框直接绘入 CoreGraphics PDF 上下文。正文和文本框文字可选取，荧光笔保留混合模式，半透明墨迹按整笔合成。
- 底稿使用 **CGPDFDocument**。从系统 PDFKit 的 `PDFPage.pageRef` 取得底稿页，以 `CGContextDrawPDFPage` 矢量绘入并叠加原 PDF 可见批注的外观，再绘制笔记批注。裁切框、底稿自带旋转、笔记额外旋转以及插入空白后的分块都计入坐标转换。PDFium 用于测试读回页数、尺寸和像素。
- 画布按可见图层顺序绘制普通对象与导图，以 `CanvasPdfLayout` 给内容边界留白并导出一页。进度从零开始，笔记按页、画布按对象计数。
- 在目标目录独占创建临时文件，关闭 PDF 上下文并确认写入、刷新和关闭文件成功后才原子改名。取消、底稿或图片读取失败、改名失败都会清理临时文件并保留已有目标。

验证使用 JDK 21.0.13.1 和指定的 iPad Pro 13 英寸（M5）iOS 27.2 模拟器。按测试报告汇总，以下 7,118 项均通过，失败、错误、跳过均为 0。

| 测试任务 | 通过数 |
| --- | ---: |
| `:shared:testDebugUnitTest` | 2,721 |
| `:shared:iosSimulatorArm64Test` | 2,539 |
| `:iosKit:iosSimulatorArm64Test` | 40 |
| `:app:testDebugUnitTest` | 1,818 |

其中新增 8 项 iOS 导出测试，覆盖 PDFium 独立读回、多页尺寸、底稿与文字、图层可见性、透明混合、取消与发布失败。`:app:assembleDebug` 通过，产物 ABI 为 `arm64-v8a`。本轮仅做本地构建与提交，分享面板交互和 iPad 真机效果待界面集成后验收。

## H3 界面与多窗口收尾记录

- 视图与浏览：补齐画廊（带多页叠纸层）、分栏（Miller columns + 右侧预览与打开／导出／分享动作）及时间线（月度热力条与按创建／保存时间切换），接入视图选项浮窗（布局、图块大小滑杆、整页缩略图、图块信息开关、排序与方向、分组、文件夹混排／置顶／隐藏、全局或按文件夹记住视图）与双指捏合缩放图块；长按磁贴或行可拖入文件夹、面包屑或侧栏目录。
- 新建笔记、分享与偏好设置：接入全屏新建笔记页（纸张规格、自定义毫米尺寸、横纵向、33 款内置与示例模板及 `.xtemplate` 导入／移除、封面开关与纸色／参数自定义，兼容窄窗分屏）；条目菜单与多选栏接入系统分享面板（含 iPad 锚点定位）与后台导出 PDF 进度弹窗；补齐偏好设置（用手指绘画、Apple Pencil 轻点两下与轻捏自定义动作、默认布局与切换器布局、侧栏分区、日期格式、回收站保留天数、颜色命名、按文件夹记住视图、显示扩展名及带确认的恢复默认）与关于页。
- 多窗口与底层修复：侧栏支持直接打开新窗口；`DocumentLeases` 按文件身份协调多窗口写锁，不同文档可并排编辑，同一文档在第二窗口自动进入干净只读参考模式并在写窗口关闭后自动恢复可编辑；`LastPresentationStore` 记录冷启动重开位置，画布保存持久化 `lastView`；`PageImages` 改为文件句柄流式打开 PDF；画布首页缩略图补齐思维导图节点绘制；`SceneDelegate` 支持从「文件」App 与隔空投送导入打开。
- 验证：使用 JDK 21 与 iPad Pro 13 英寸（M5）iOS 27.2 模拟器，`:shared:testDebugUnitTest` 2,737 项、`:shared:iosSimulatorArm64Test` 2,557 项、`:iosKit:iosSimulatorArm64Test` 54 项、`:app:testDebugUnitTest` 4,029 项，共 9,377 项通过，0 失败、0 跳过；Xcode 模拟器构建与界面实测通过。真机分享面板与 Apple Pencil 实体手势待真机验收。
