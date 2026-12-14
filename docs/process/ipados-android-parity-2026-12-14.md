# iPadOS 与 Android 功能差异补齐（2026-12-14）

用户要求：先列出 iPadOS 与 Android 的功能差异，再「尽力都补上」，为上线 iPadOS 版做准备；完成后合并进 `ipados`。应用图标入口按用户要求放在「关于」里，长按图标更换。
状态：已实现；自动测试与 iPad Air 11 英寸（M4）/ iPadOS 27.2 模拟器操作通过，iPad 与 Apple Pencil 待真机验证
本轮边界：只做本地提交与合入本地 `ipados`；未推送、未安装到真机、未发布

## 补齐内容

- 阅读：上下滚动或左右翻页、旋转视图、允许拖过页边、末页拉动加页、PDF 滤镜可让图片保持原色。左右翻页时，加页、撤销加页后都停在整页上。旋转时直尺收起并停用。
- 书写与插入：消失墨迹、贴纸、拍照、从屏幕取色、完整键盘快捷键（含导图节点复制与剪切）。
- 文字：代码高亮、代码语言菜单（长按代码块按钮）、Helix 主题导入、粘贴为 Markdown 或代码、导入 Markdown 文件、查找区分大小写与全字匹配。
- 文件：缺少原 PDF 时先在文件夹里找，找不到再选择或只打开笔迹；重复副本可设为独立文档；笔记文件夹可切换；多选批量导出 PDF。
- AI：回答按 Markdown 排版（标题、列表、表格、公式、带高亮的代码），失败后重新回答，对话可改名、搜索，可从对话打开原文档，浮窗里只列本文档的对话。
- 模板与外观：图片模板、保留笔记自带模板、新笔记与新画布的默认样式、边角样式、应用图标。
- 图层拖动排序此前已有，不在本轮新增。

## 实现要点

- Markdown：iOS 使用共享代码里的 `MarkdownReader`，Android 仍用 commonmark-java；两端共用 `MarkdownEmitter`，由 `MarkdownCorpusTest` 的 279 段对照语料检查。
- 公式：排版库的文字测量使用 Compose 内部不支持并发的样式缓存，后台排版会与界面争用，造成公式退回源码或应用退出。现在一律经 `MainWork` 在主线程排版；主线程等待后台持有的锁时会先处理这些任务，避免互相等待。由 `MathEngineTest` 检查。
- 笔记文件夹：`IosWorkspaces` 保存安全书签，每个文件夹的最近、固定、标签、会话、索引、缩略图与 Zotero 对应分开保存；切换前先保存全部窗口。
- 应用图标：由 Android 矢量图转换，放在 `iosApp/XNotes/Assets.xcassets/AppIcon<名称>.appiconset`，另有同名 `IconPreview` 供选择界面显示。

## 仍按平台不同

两端都预读最近切走的两个标签，iPad 按可用内存自动限制大小。Android 的手写笔按键录入、音量键与前缓冲／手动缓存设置没有对应的 iPad 功能；iPad 使用 Apple Pencil 轻点两下与轻捏。

## 验证

- `:iosKit:iosSimulatorArm64Test`、`:shared:iosSimulatorArm64Test`、`:shared:testDebugUnitTest`、`:app:testDebugUnitTest` 通过。
- 模拟器逐项操作：Markdown 导入、左右翻页与加页、旋转与旋转后书写、消失墨迹、取色、代码语言、查找、AI 回答排版与对话列表、缺少 PDF 的三种处理、设为独立文档、批量导出、切换文件夹并冷启动恢复、边角、应用图标，浅色与深色各看过。
- 未验证：相机拍照、真实模型返回的 AI 回答、iCloud 与外接存储中的笔记文件夹、外接键盘、Apple Pencil 手感与性能。
