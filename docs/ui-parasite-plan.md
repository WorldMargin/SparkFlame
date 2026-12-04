# UI 寄生方案设计（feature/ui-parasite 分支）

> 目标：把配置 UI 从模块 App 搬进抖音进程，消除跨进程配置/资源同步；
> 模块 App 转型为「授权中心 + 拉起引擎 + 配置迁移通道」。
> 状态：设计阶段，未实施。

## 一、架构定位

### 模块 App 的新角色（保留，不删除）

| 能力 | 现状位置 | 新架构 | 改动 |
|---|---|---|---|
| 签名授权 `AuthGate` | app/core | 不变，仍校验模块 App 签名 | 零 |
| 定时自启/拉起 `AutoWakeScheduler` | `app/provider/` | 不变，仍在 App 进程 | 零 |
| 配置导入导出 `SparkTransfer` | `app/config/` | 不变，赋新用途：play 版/国内版配置迁移通道 | 零（补文档） |
| 配置面板（12 个 Activity） | `app/ui/` | **搬进抖音进程**，寄生设置页入口 | 主体工作 |
| 签名提示弹窗 `SigStore` | app/config | 保留（授权链路的一部分） | 零 |

### 入口

`SettingsInjector` 已在抖音设置页 `DouYinSettingNewVersionActivity` 注入「续火花」条目，
当前点击后 `startActivity` 跳模块 App。改为：点击后在**抖音进程内**直接 inflate 寄生配置面板。

## 二、寄生的核心收益（不只是跳转）

1. **删掉跨进程配置层**：`ConfigProvider`（ContentProvider Binder）+ `ConfigClient` 跨进程读 + 调用方校验，
   改为宿主进程内直接读写配置文件。
2. **删掉资源同步链路**：头像/贴纸/emoji 本来就在抖音 `files/tc_effect/...`、`files/sticker/` 里，
   现在跨进程推到模块 App 再读。寄生后 UI 直读抖音目录，以下全部删除：
   - `ResourceSync.kt`（123 行）——同步时机状态机
   - `StickerCache.kt`（264 行）——宿主侧打包推送
   - `StickerImageStore.kt`（54 行）+ `AvatarLoader.kt`（141 行）——模块侧接收缓存
   - `spark_res_state.json` 状态文件、`sticker/` + `sticker.next/` 双缓冲目录
   - 收益不止代码量：运行时同步滞后、版本不匹配、推送中断等一致性问题一并消失
3. **进程复用**：不再启动模块 App 进程；自启/拉起仍由 App 负责（低频、必要）。

## 三、配置存储与备份（已定方案）

### 主配置：抖音 files 目录
宿主进程直接读写，不走跨进程。

### 备份：模块 App 内一份（双向复制通道）
- **每次保存配置时，宿主进程同时向 App 写一份备份**（通过 ContentProvider）。
- **抖音内配置文件丢失时**（清数据 / 重装 / 被其它模块删），从 App 备份恢复。
- App 这份备份也是 `SparkTransfer` 的迁移源——play 版/国内版之间复制配置。

### 为什么仍需要一个跨进程通道（不能全删 ConfigProvider）
宿主进程（抖音 uid）和模块 App（独立 uid）**不能互写私有目录**，所以备份写入必须走 Binder。
但 `ConfigProvider` 从 12+ 个 method 大幅简化为只剩 2 个：
- `METHOD_BACKUP_CONFIG`（新）：宿主进程 → App，写配置备份（原 `METHOD_WRITE` 反转方向）
- `METHOD_SIG_STATE`（保留）：宿主进程读授权状态

砍掉的：read/markSent/putSnapshots/emojiversion/putStickers/putAvatars/putEmojiChunk 等
——资源同步全删后这些都不再需要。

### 安全边界
- 签名授权状态仍留 App 的 `SigStore`（SharedPreferences），**不进备份**、不随配置迁移——
  防止把配置备份拷到改包上绕过授权。
- 业务配置（模板/会话/标签）在抖音 files，其它模块理论上可读——可接受（非敏感数据）。
- play 版/国内版是不同包名（`com.ss.android.ugc.aweme.mobile` vs `com.ss.android.ugc.aweme`），
  各自 files 目录不同——配置迁移走 App 备份 + `SparkTransfer` 导出/导入。

## 三·五、首次引导流程（寄生面板）

首次安装注入后，寄生面板先走引导，再进正常设置页。

```
首次注入
  └─ 欢迎页：标题「欢迎使用 SparkFlame」
       ├─ [第一次使用？快速配置] ──► 快速选择页
       │                              「已为您提前勾选有火花的会话」
       │                              （复用 selectedIds()：!isGroup && !isHidden && hasSpark && !forcedSkip）
       │                            └─ 一键配置页：列出内置模板，点击选中 + 可预览
       │                                 └─ [下一步] → 使用选中的模板写回配置，进主面板
       └─ [已有配置，导入配置] ──► 复用 SparkSettingsActivity.importConfig() / SparkTransfer
                                    └─ 导入后直接进主面板
```

### 要点

- **快速选择页 = 预勾选 + 自定义**：`selectedIds()` 已默认把有火花的单聊全选，页面展示这个结果 + 说明"已为您提前勾选"，同时提供完整的自定义能力：
  - **移出已选**：对预勾选的会话点「不用续」→ 加入 `forcedSkip`（覆盖抖音判定）
  - **移入未勾选的**：对没火花 / 群聊 / 被判定无需续的会话点「要续」→ 加入 `forcedRenew`
  - **两类手动归属互相覆盖**：同一会话只在一边，`forcedRenew` / `forcedSkip` 互斥
  - 现有 `SparkSettingsActivity` 的「手动归属」页（含移入/移出/清空）可直接复用为这里的编辑界面
  - 判定口径：`SparkConfig.isTarget()` 里 `forcedSkip → false`、`forcedRenew → true`，其余走抖音状态自动判定
- **一键配置页**：直接复用 `ConversationEditActivity` 的模板选择区（空白 / `BuiltinTemplates.ALL` 里 body 非空的 5 个内置模板 / 自定义模板）+ 预览按钮（走 `PreviewActivity`，用当前会话快照填充占位值）。不重造模板选择 UI。
- **[下一步]**：把选中的模板写为全局默认（或批量写到已选会话），落盘配置 + 双写 App 备份，然后进主面板
- **首次判定**：新增 `spark_initialized` 标记（配置里加字段或独立文件），引导完成后写入；已导入配置的用户直接标记完成
- 引导页本身是寄生 View（走第四节容器），不用 Activity

### 直接复用续火花页（不重造）

引导的两个核心步骤就是续火花页已有的两页，**寄生化时把 Activity 改成宿主窗口内的 View 即可，逻辑原样复用**：

| 引导步骤 | 复用的现有页面 | 复用的逻辑 |
|---|---|---|
| 快速选择（预勾选 + 自定义） | `ConversationPickerActivity` | 会话多选、搜索、标签筛选、单聊/群聊分组、已选/未选切换；初始选中集合 = `selectedIds()`；手选结果写 `forcedRenew`/`forcedSkip` |
| 一键配置（模板 + 预览） | `ConversationEditActivity` | 模板来源选择（空白/内置/自定义）、`BuiltinTemplates.ALL`、预览按钮 → `PreviewActivity` |
| 导入配置 | `SparkSettingsActivity.importConfig()` | `SparkTransfer` 按项导入 |

寄生化改动：这两个 Activity 的 UI 构建逻辑（`column()`/`card()`/`sourceRow()` 等 DSL）本来就与 Activity 弱耦合，
抽成 `View` 工厂函数后放进寄生容器；`startActivityForResult` 改成容器内的页面栈 + 回调。
**引导页 = 复用组件 + 一个"首次"壳**，不新增业务逻辑。

## 四、技术风险与对策

### 风险 1：主题/资源冲突
模块 UI 用 `UiKit` 自己的颜色/dimen，在抖音进程 inflate 时走的是抖音 Resources。
- 对策：颜色全部硬编码为 ARGB 常量（现在 `UiKit` 已是 `COLOR_BG` 这类常量），
  不引用 `@color/@dimen` 资源 ID；布局全部用代码构建（现在是 `column()`/`titleBar()` 这类 DSL，已是代码构建），
  不 inflate XML。这两点现有代码已满足，风险可控。

### 风险 2：CodeMirror 编辑器（ hardest ）
`app/src/main/assets/cm6/`（4.3MB）是 WebView 编辑器，WebView 在宿主进程加载
`file:///android_asset/cm6/` 用的是宿主的 AssetManager——抖音 APK 里没这些文件。
- 对策（推荐）：**编辑器保留在模块 App**，其余 UI 全寄生。
  点「编辑脚本」时才拉起模块 App 的编辑器页（低频动作），编辑完写回抖音 files。
  这样资源同步链路仍能全删（编辑器不读头像/贴纸），只有"编辑脚本"这一个跨进程动作保留。
- 备选：Xposed hook 宿主 AssetManager 合并模块 assets（`AssetManager.addAssetPath` 反射），
  但 Android 版本兼容复杂，不推荐。

### 风险 3：Activity → 宿主窗口内 View 改造
12 个 Activity 的生命周期、回退栈、startActivityForResult 要改成宿主窗口内的 Dialog/Fragment/叠层 View。
- 对策：做一个寄生容器（在抖音设置页 Activity 上叠一个全屏 FrameLayout），
  每个原 Activity 改成一个 `View` 工厂；回退用容器内的栈管理。
- 工作量：12 个页面 × 平均改造（去掉 Activity 依赖、把 finish() 换成容器 pop），
  这是主体工作量。

## 五、实施顺序建议

1. 先做基础设施：寄生容器 + 配置直读抖音 files + `ConfigProvider` 保留过渡（双写）
2. 迁移轻量页面：设置首页、日志、许可证、文档（无编辑器、无列表交互）
3. 迁移列表页：会话列表、模板列表、变量列表
4. 迁移编辑页：会话编辑、模板编辑、宏编辑、函数编辑（不含脚本编辑器）
5. 编辑器保留模块 App（方案 b）
6. 验证稳定后删除资源同步链路 + `ConfigProvider`

## 六、与 issue #3 的关系

play 版适配（`com.ss.android.ugc.aweme.mobile`）需要两份配置存储（不同包名不同 files 目录）。
`SparkTransfer` 作为模块 App 的导出/导入通道，天然承担跨版本/跨渠道配置迁移：
用户在国内版导出配置 → 装 play 版 → 模块 App 导入 → 写入 play 版 files 目录。
这也是保留模块 App 的独立理由之一（授权 + 拉起 + 迁移）。

## 七、待确认

- 编辑器保留模块 App（方案 b）——用户确认
- play 版 APK 尚未拿到（issue #3 已请求提供），适配细节待 APK 到手后再定
