# OA Mail 设置页 Android 16 Pixel Expressive 配色设计

- 日期：2026-12-09
- 状态：已确认（小改动）
- 范围：设置首页与二级设置页配色体系、搜索栏填充样式

## 1. 目标与原因

替换当前 `SettingCategory.containerColors()` 中前 3 项浅底容器色、后 2 项突变为实心主色的不一致问题，消除设置首页（`surfaceContainerHigh`）与二级页（`surfaceContainerLow`）卡片底色割裂，并与邮件列表（[MailRow.kt](file:///d:/Projects/oa-mail/app/src/main/java/moe/flinty/oamail/ui/mail/MailRow.kt#L151-L169)）统一到同一套 Material 3 Expressive（Android 16 Pixel Settings）分层视觉语言。

## 2. 边界与约束

- **包含**：设置首页与全部二级设置页画布/顶栏/分段卡片/独立信息卡底色、设置搜索栏填充胶囊样式、5 个分类圆形图标的浅/深色语义色盘。
- **不包含**：不修改设置分组结构、文案、路由、表单校验逻辑、`ChoiceDialog` 弹窗内选项行底色或 `StorageSettingsScreen` 顶部 `primaryContainer` 容量重点卡；不修改连接配置页本身对 `CertificateCard` 的默认底色。
- **约束**：保留动态取色及应用内浅/深色覆盖（按当前 `MaterialTheme.colorScheme.surface.luminance() < 0.5f` 判定明暗，而非仅依赖 `isSystemInDarkTheme()`）；保留 `settings-search` `testTag` 与可编辑文本语义（`hasSetTextAction()`），保证既有 `SettingsFlowTest` 零回归；所有分类图标前景/背景对比度均 ≥ 4.5:1。

## 3. 备选方案与选择

1. **Android 16 Pixel Expressive 风格（已选）**：`surfaceContainer` 柔和画布 + `surfaceContainerLowest` 亮色分段卡片（深色反转）+ 填充胶囊搜索栏 + 5 个高对比度语义彩色圆形分类图标。与现有邮件列表风格统一，分类辨识度高。
2. **`mdbox` 素雅 PixelOS 风格（未选）**：`surface` 画布 + `surfaceContainer` 卡片 + 单色图标。视觉克制但缺少 Pixel 16 设置页的彩色分类区分。
3. **仅修改局部（未选）**：只调图标或只调卡片底色，会留下首页与二级页或设置与邮件页之间的视觉割裂。

## 4. 具体配色方案

### 4.1 画布、卡片与搜索栏（基于当前 `ColorScheme`）

| 角色 | 浅色模式 | 深色模式 | 适用位置 |
| --- | --- | --- | --- |
| 页面画布 (`canvas`) | `surfaceContainer` | `surfaceContainerLowest` | `SettingsRoute`、`SettingsPage` 及其 `TopAppBar` |
| 设置项卡片 (`card`) | `surfaceContainerLowest` | `surfaceContainer` | `CategoryRow`、`ActionRow`、`InfoRow`、分组 `ToggleRow`、`ImagePermissionsScreen` 行、`CertificateCard`（设置页内）、`PrefetchSettingsScreen` 状态卡 |
| 搜索栏容器 (`searchBar`) | `surfaceContainerLowest` | `surfaceContainerHigh` | `SettingsRoute` 顶部胶囊搜索框（未聚焦透明边框，聚焦 `primary` 边框） |

### 4.2 分类圆形图标色盘

| 分类 | 浅色（圆底 / 图标） | 深色（圆底 / 图标） |
| --- | --- | --- |
| `CONNECTION`（服务器连接） | `#64D5F5` / `#004C65` | `#004E66` / `#B8EAFF` |
| `CERTIFICATE`（客户端证书） | `#A0C9FF` / `#064799` | `#0F448F` / `#D3E3FD` |
| `STORAGE`（存储空间） | `#F9C900` / `#594500` | `#5C4300` / `#FFE082` |
| `PREFETCH`（自动预取） | `#88D889` / `#145426` | `#145328` / `#B9F0BA` |
| `APPEARANCE`（外观与阅读） | `#FFBD8C` / `#783E17` | `#6F3814` / `#FFDCC2` |

## 5. 验证策略

- 新增纯 JVM 单元测试校验浅/深色 `SettingsSurfaceColors`、5 个分类的浅/深色精确配色及独立计算的 WCAG 对比度（≥ 4.5:1）。
- 运行全量单元测试（`testDebugUnitTest`）、测试源码编译（`compileDebugAndroidTestKotlin`）与调试包构建（`assembleDebug`）。
