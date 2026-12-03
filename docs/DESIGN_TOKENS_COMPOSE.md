# Noema · Compose 视觉与导航

**Android API 26–36 设计基线。** 使用 Jetpack Compose、Material 3、Kotlin 类型安全导航。[Noema 交互原型](prototypes/noema-app-v2.html) 提供层级、字体和星尘交互参考。手机顶栏右侧只放两个动作，思考胶囊原地展开，输入框胶囊独占高频调节。

五层界面以四级页面路由和 L5 局部浮层组织。页面共用稳定 ID 的 `DeepLinkTarget`。思考胶囊读取公开摘要与工具耗时事件，底部滑块读取 `ReasoningEffort` 的同一套分档。 [路由源码](../core-skills/src/main/kotlin/dev/noema/skills/DeepLinkTarget.kt) · [滑块值与档位](../core-agent/src/main/kotlin/dev/noema/agent/ReasoningEffort.kt)

## 1. Token

| Color token | sRGB 色值 | 语义和使用位置 |
|---|---|---|
| Canvas / CanvasMuted | #FFFFFF / #F6F7FA | L1 对话、分组卡片与浮层用白色。L2–L4 画布和抽屉用冷灰。 |
| UserMessage | #F2F4F8 | 用户气泡底色。文字决定宽度，上限为阅读列的 82%。 |
| Ink / InkMuted | #0E0F12 / #555963 | 标题、正文、图标 / 次文案、坐标轴、状态。主要文字不依赖低透明度。 |
| Hairline / Focus | #E6E8F0 / #1346C9 | 1dp 分隔/描边。键盘和辅助焦点至少 2dp。 |
| EffortStart / Mid / End | #1346C9 / #735BF5 / #9F5EF8 | 滑轨渐变的 0%、50%、100% 三色。浅色星光与轨道分层绘制。 |
| DiffAddInk / Surface | #14613B / #EAF7EF | 增行使用加号、新行号和背景。 |
| DiffRemoveInk / Surface | #A72C3B / #FCEDEF | 删行使用减号、旧行号和背景。 |
| Danger / Attention | #B3261E / #795000 | 急停/失败和等待审批/冲突，均配动作文字或图形。 |

| StatusPill | 底色 / 文字色 | 用途 |
|---|---|---|
| Active | #EEF0FF / #4338CA | 当前配置、星尘与选中状态 |
| Ready | #EAF7EF / #14613B | 可用、硬件加密与已验证 |
| Pending | #FFF6E5 / #8A5300 | 待配置、暂停或等待授权 |
| Danger | #FDECEF / #A72C3B | 停用、失败与危险操作 |
| Neutral | #F1F2F6 / #4A4E59 | 普通标签或提示 |

默认跟随系统外观。设置支持固定浅色和深色。两套配色均由 Noema 定义。深色 Canvas / Surface 为 #15171B / #1D2027，Ink / InkMuted 为 #F3F3F7 / #B8BECC。星尘轨道取 #8EA5FF、#ACA0FF、#D5A0FF。增行使用 #173B2B 底与 #A1E5B8 字，删行使用 #48252E 底与 #FFB4BE 字。状态胶囊随外观替换底色与前景色。状态栏与导航栏按实际底色选择深浅图标。内容适应 Android 15 的 edge-to-edge、系统栏、显示切口、手势区和 IME。使用 WindowInsets，抽屉/输入框/底部按钮只消费一次 inset。

| Typography token | 内置字体与字重 | 默认字号 / 行高 |
|---|---|---|
| Display / Title | 霞鹜文楷子集 Medium / Regular | 28sp/36sp、21sp/30sp |
| Body / BodySmall | 霞鹜文楷子集 Regular | 17sp/28sp、15sp/24sp |
| Micro / Action | 系统无衬线 Regular 400 / Medium 500 | 12sp/18sp、14sp/20sp |
| Code / Hash | JetBrains Mono Regular / Medium | 13sp/20sp、12sp/18sp |

文楷两种字重带入 3755 个 GB2312 一级汉字、生产 Kotlin/XML 字符、标点和拉丁字符。字体内部家族名为 Noema UI Text，项目保存固定字表，APK 随附 OFL 原作者声明、确切版本以及原件、子集和字表的 SHA-256。两份 JetBrains Mono 保持原文件。Micro 和 Action 由 Android 系统字体提供。正文允许系统字体缩放，微标签空间不足时换行。缺字走 Android 字体回退，U+9F98 用 cmap 检查和 API 26/36 的 `Paint.hasGlyph` 设备测试验收。 [固定字表](../tools/fonts/wenkai-codepoints.txt) · [字体许可与摘要](../design-system/src/main/assets/licenses/fonts/NOTICE.txt) · [JetBrains Mono](https://www.jetbrains.com/lp/mono/)

用 Python 3.14.7 和 fontTools 4.68.0 复现。两个输入取自原版 1.521，脚本先核对输入摘要。在项目根运行 `python tools/fonts/subset_wenkai.py --regular <原版-Regular.ttf> --medium <原版-Medium.ttf> --verify` 可复建并对比发布字节。添加 UI 字符后用 `--refresh-codepoints` 更新字表和两份字体，同时同步许可清单中的摘要。 [复现脚本](../tools/fonts/subset_wenkai.py) · [LXGW WenKai 1.521](https://github.com/lxgw/LxgwWenKai/tree/v1.521/fonts/TTF)

| 尺寸与形状 | 值 |
|---|---|
| Spacing | 4 / 8 / 12 / 16 / 24 / 32dp。手机内容边距 16dp，宽屏最大阅读列 720dp。 |
| Shape | 行内控件 8dp，产物卡 16dp，白色浮卡/输入框 24dp，胶囊 50% 圆角。 |
| 边界与层次 | 白色分组卡为 16dp 圆角与 1dp 描边，配独立分组标题。常规行高至少 56dp，依次显示矢量图标底托、标题与摘要，以及状态、开关或箭头。主操作用实心按钮，次操作用描边按钮，危险操作单独成组。 |
| 操作尺寸 | 每个可点区域至少 48×48dp。顶栏图标可为 20–24dp，滑块 thumb 可见直径 20dp，命中区独立扩展。 |

## 2. 对话页的三个动作边界

1. **顶栏。** 左侧固定 ☰ 与 Noema Logo，抽屉从左侧打开。右侧保留“临时对话”“新对话”。普通对话顶栏下方并排显示模型和工作区胶囊。工作区胶囊打开选择、新建与解绑。空态提供品牌、快捷意图和模型配置入口。
2. **思考胶囊。** 单击在原消息位置展开，左侧 2dp 蓝紫线区分详情。详情显示模型 ID、HTTPS 目的域、供应商公开摘要、实际步骤、状态与实测耗时。审批中与失败有各自提示。无公开摘要时显示运行记录。
3. **输入框。** 拇指位的 ⚡ 胶囊显示当前档名，如“⚡ Ultra”。点击在输入框上方出现独立白卡，仅该入口调节当前对话下一轮强度。提交前可反复打开。发送时把当前数值和 profileVersion 复制进新轮。工具卡、顶栏、悬浮窗和通知都不能打开滑块。L3-3 提供低频模型配置、支持范围及实际映射预览。

任务运行中，停止按钮有明确内容描述，与“新对话”区分。切换页面不取消任务。临时模式用文字和可访问性状态确认，离开后销毁其内存内容。Drawer 只列普通任务历史。审批从系统规定的可信界面发起，聊天中的思考胶囊和通知快捷回复均不能批准操作。

助手正文支持标题、加粗、分层列表、引用、行内代码与围栏代码块。代码块显示语言标签，使用 JetBrains Mono。普通对话的代码块和回复工具条提供复制。工具条显示本轮模型，最近一条符合重试条件的回复可按原模型重新生成。临时对话的文本阅读及图片预览沿用安全窗口。发送前可从输入框移除一张待发送图片，发出后点消息中的缩略图打开本轮预览。滚动默认贴底，用户滑离底部后保持阅读位置。

## 3. 蓝紫星尘连续滑块

| 项目 | 规格 |
|---|---|
| 数据 | 显示值 `p∈[0,1]` 连续。与后端共享 `effortPermille=round(p×1000)`。Light 0…249、Standard 250…559、High 560…839、Ultra 840…1000。点击四标签分别定位 120 / 420 / 720 / 1000。重置及首次值均为 Standard 420。 |
| 弹层 | 白卡横向 margin 16dp、圆角 24dp，避让 IME，优先锚在输入框上方。高度不足时在可见区域内滚动。头部居中显示紫色闪电、请求档及百分比，下方显示模型名和有效参数。点击模型名在卡内切换已配置模型，只用于之后的请求。临时页仅列已获准配置，选择只进 RAM。底部显示“选择推理强度”提示胶囊及重置。点击空白/后退收起，焦点回到底部胶囊。 |
| 交互 | 单指水平拖动、点轨道、点档名、无障碍 setProgress 共享一份 reducer。无分段吸附。RTL 按布局方向转换起终点。展示即时刷新。手势结束提交下轮偏好，普通模式可记配置，临时模式只改 RAM。一次拖动不发模型请求。 |
| 轨道 | 常规可见高度 36dp，横屏紧凑布局 32dp，实际触摸高度≥48dp。整轨显示三色渐变，已选段通过亮度和 thumb 位置区分。文字与星光分层，位置和命中区域由连续值及滑块掌管。 |
| API 33+ | AGSL RuntimeShader 仅用于滑轨范围。uniform 包含局部像素尺寸、单调时间、进度、密度和种子。用归一化坐标生成有限星点，沿进度附近作亮度衰减，输出合法的预乘颜色。按尺寸/密度缓存 shader 与 brush。更新 uniform 时只请求 draw。构造或硬件渲染失败切到 Canvas。 [Android AGSL](https://developer.android.com/develop/ui/views/graphics/agsl) · [Compose Brush](https://developer.android.com/develop/ui/compose/graphics/draw/brush) |
| API 26–32 / Canvas | 使用三色渐变、固定种子和 ≤24 个粒子。每帧只改变亮度与位置。减弱动画、失焦或离开前台时显示静态进度轨。 |
| 资源生命周期 | 弹卡展开、窗口有焦点、Lifecycle 已 RESUMED 且系统允许动画时，星尘跟随 `withInfiniteAnimationFrameNanos`。收起、失焦或进入后台即取消星尘帧订阅，静态控件仍可显示当前进度。 |

L3-3 读取[厂商映射](ARCHITECTURE.md)中的 effective 值，例如 Standard/High 可以映到同一个有效档。固定推理模型显示“模型固定”。端点未声明支持时显示“端点默认”。当前轮胶囊保留该轮提交时的档位与实际参数。

## 4. 五层界面与返回行为

`:core-skills` 的 DeepLinkTarget 声明 kotlinx.serialization 的 @Serializable route 值，app 的 NavHost 使用 composable<T>、navigate(T)、toRoute<T>()。实体只传 ID，可选参数有显式默认值。URI、正文、位图、JSON、Key 和活审批票据禁止进 route。下列为冻结签名。L3-★ 以同类型的界面命令建模，由 full 本地 CUA 服务维护生命周期。 [Navigation Compose 类型安全](https://developer.android.com/guide/navigation/design/type-safety)

| 层级 | 冻结签名 | 入口、内容与返回 |
|---|---|---|
| L1 新任务 / 对话 / Drawer | Home。Chat(conversationId)。Drawer 为 L1 局部状态 | Home 提交后进入 Chat。左侧抽屉列历史任务与 L2 入口。每项历史可重命名和确认删除。返回先收局部浮层、抽屉，再处理页面。 |
| L2-1 读屏与操控 | CuaCenter | Drawer 或读屏卡进入。看权限/目标/停止状态，从用户动作打开 L3-★、查看 L4-3。 |
| L2-2 图像与产物库 | Library | 按格式筛选与任务归属加载缩略图。进入 L3-1，或对选定图开 L4-4。 |
| L2-3 授权工作区 | Workspaces | 列目录、真实授权和写能力，选择根进 L3-2。撤权即时反映到按钮。 |
| L2-4 模型与远程 MCP | Connections | 厂商预设、当前模型及凭据状态。列表可一键切换或进入详情。远程 MCP 保留独立的连接设置。 |
| L2-5 记忆区块 | MemoryBlocks | 列出启用状态、字数和更新时间。可新建、编辑、启用、停用和删除。 |
| L2-6 Linux 环境 | LinuxCenter | Full 从普通对话的抽屉打开。管理内置 Alpine、外部 SSH 和本地 stdio MCP，查看运行诊断。 |
| L3-1 PPT/文档与产物预览 | ArtifactPreview(artifactId) | 根据真实类型显示幻灯片、文档段落、表格工作表、图表数据表或文本回执。HTML 可在断网预览中执行页面内联代码，文本源代码支持行号和复制。如有 opId 可进 L4-1，本轮可进 L4-2。 |
| L3-2 目录树与草稿队列 | WorkspaceFiles(workspaceId,turnId?=null) | 展示 SAF 权限、待写回、冲突与另存能力。点变更进 L4-1。批次与撤销进 L4-2。 |
| L3-3 模型与推理参数 | ModelDetail(profileId) | 预设显示默认模型和 Key 输入。测试连接或跳过测试均可保存并启用。地址、手写模型 ID、预算、存储方式、工具、图片能力和临时端点授权在高级设置。 |
| L3-★ 系统悬浮窗 | CuaOverlay(sessionId) | 从可见 L2-1 显式启动，仅在 Full 的本次已授权任务显示当前步骤、返回 Noema 和红色急停。返回对话后可从回执卡打开审计。 |
| L4-1 逐行代码 Diff | Diff(opId) | 有界分页、红绿行号和 +/-，切换前后快照。二进制显示 SHA/大小。返回恢复上页滚动和所选对象。 |
| L4-2 整轮审计与撤销 | TurnAudit(turnId,focusCallId?=null) | 列所有调用、文件前后 SHA、回读、不可撤效果、冲突/跳过。按钮给出可撤的文件数。日历卡通过 focusCallId 聚焦相应回执。 |
| L4-3 无障碍节点审计 | NodeAudit(snapshotId) | 展示当时已脱敏的树/摘要、遮蔽与授权判定。过期仅展示留存的审计事实，不能从历史重放动作。 |
| L4-4 全屏大图 | Lightbox(galleryId,assetId) | 从当前缩略图进入、缩放/平移/浏览。返回同一张图及列表位置。临时模式仅解析当前内存资源。 |
| L5 本地浮层 | 页面局部状态 | 推理弹卡、对话图片预览及可信确认随所属页面关闭。临时对话中的预览随安全窗口清理。 |

通过卡片直达 L4 时，返回到实际来源卡。从 L2/L3 进入时逐层返回。通知仅能打开本机已验证的任务/收件箱，入口检查模式、资源归属、当前账户/会话和权限。不可访问、已删除、未知版本、进程死亡后的临时 ID 显示本地缺失状态，返回来源或空白 L1。外部 intent 不得触发写回、撤销、开始投屏、同意或 CUA 执行。

## 5. 技能卡片与可访问性验收

Compose 以 sealed SkillUiPayload 做穷举渲染。卡片只使用协议定义的 type、字段、缩略图和图表点，主操作导航，附加操作单独走权限流程。六类字段、状态和主/次入口以[技能路由映射表](SKILL_UI_CONTRACT.md)为准。目录失权时“重新授权”代替写按钮。普通 SAF 的“另存新文件”不得写成“安全覆盖”。思考胶囊按本轮事件显示耗时，任务进度与卡片交付状态可独立变化。通用 SAF 的“更多 → 覆盖原文件”有两张独立确认卡，第二张只在原件备份核验成功后出现，标明非原子覆盖。play 不提供实时读屏入口，既有 CUA 卡只访问脱敏历史。

| 验收路径 | 观测与判据 |
|---|---|
| 小屏 320dp、横屏、字体 200%、TalkBack/键盘、减弱动画 | 顶栏两端动作可达。卡片内容换行。滑块报模型、值、档名和实际参数，支持增减和直接设值。颜色之外可凭文字、图形、顺序理解状态，普通文本对比度至少 4.5:1。 [Compose 语义](https://developer.android.com/develop/ui/compose/accessibility/semantics) |
| 同一任务切换三种交互 | 点顶栏只有约定动作，点历史思考胶囊只原地展开，点底部 ⚡ 才出现白卡。返回键先关弹层。在新任务页看不到示例数据。 |
| API 26/32 Canvas、33/35/36 AGSL、软件渲染、降动效 | 在 249/250、559/560、839/840 和端点检查标签与后端一致。用帧计数验证弹出可绘，收起/后台后连续 5 秒该控件计数不再增长。 |
| 六种卡片、深链、返回、旋转、撤权 | 逐一到正确 L3/L4，验证真实引用和返回位置。Office 没安装查看器、play 裁剪实时 CUA、文件被手改时各自显示实际状态。 |
| 临时/普通模式来回、普通任务正在执行 | 临时卡不进持久历史，切模式开新会话。导航与屏幕旋转不改后端任务状态，不触发第二次调用。 |

## 6. 设置、阅读与辅助操作

抽屉的设置入口提供系统、浅色、深色外观以及系统语言、English、简体中文。API 33 及以上使用 Android 应用语言列表，API 26–32 在 Activity 创建时应用用户选择。首次启动的三步指引介绍模型、工作区与会话隐私，设置页可再次打开。用量区从持久会话的实际回执汇总输入、输出、缓存和推理 token，估价仅累加有定价的记录。存储页展示私有产物目录占用并支持手动清理无引用数据。诊断只展示版本、平台 API 和数据库版本。许可证页读取当前 APK 中随组件打包的授权全文。

对话正文支持横向滚动表格、任务项、分隔线、斜体与删除线。内联或独立数学块支持常见符号、分数、平方根与简单上标，未识别的命令保留原文。外部 HTTPS 链接先在本机展示目标域与完整网址，经用户确认后交给系统。代码块保留原始复制内容，可切换软换行并按语言着色。普通对话可将代码另存为选定自管工作区的新草稿。源码预览的行号排除在选区之外。

资料库可按标题、任务或格式过滤。产物详情支持只读分享、下载和确认删除。Android 10 起先写入待发布的 Downloads 条目，回读长度与 SHA 后发布。旧系统使用新建文档选择器。图表显示轴范围与网格，可点选数据，辅助功能提供上一点和下一点动作。裁剪画布提供移动与尺寸调整动作，并报告当前区域。产物、灯箱、目录、差异和整轮审计各自区分加载中与不可用状态。
