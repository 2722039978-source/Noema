# Noema · 原生 Android 架构

**Noema Android · 架构与运行时契约。** 下文描述模块依赖和运行时边界。v0.1.0 的可用功能及实测范围见 [发布说明](releases/v0.1.0.md)。

| 施工问题 | 唯一规范来源 |
|---|---|
| 模块依赖、执行生命周期、模型请求、后台运行、Office 适配 | 本文 |
| 技能注册、授权判定、工具返回、卡片协议、远程 MCP | [技能与界面协议](SKILL_UI_CONTRACT.md) |
| 数据身份、持久化、草稿、写回、冲突和撤销 | [Room 与 SAF](STORAGE_SAF_SPEC.md) |
| 跨应用读屏、投屏、审批执行口和急停 | [CUA 安全规格](CUA_SAFETY_SPEC.md) |
| Compose Token、交互、路由签名和可访问性 | [视觉与导航](DESIGN_TOKENS_COMPOSE.md) |

Sol 从五阶段状态、运行事件与持久化端口开始接线。上层面向带会话范围的 `RunJournal<S>` 编程，`core-storage` 实现普通和临时两种端口。模型请求按来源、目的端点、正文摘要授权，厂商续传引用额外绑定轮次、模式及协议会话。 [状态与事件](../core-agent/src/main/kotlin/dev/noema/agent/AgentTurnState.kt) · [运行日志端口](../core-agent/src/main/kotlin/dev/noema/agent/RunJournal.kt) · [模型请求与流事件](../core-agent/src/main/kotlin/dev/noema/agent/LlmProviderClient.kt) · [推理强度](../core-agent/src/main/kotlin/dev/noema/agent/ReasoningEffort.kt)

## 1. Gradle 边界

产品源码、构建脚本分别使用 Kotlin、Kotlin DSL。UI 使用 Compose Material 3，异步使用 Coroutines/Flow。每个发行 flavor 独立生成一个 APK，`minSdk=26`、`compileSdk=36`、`targetSdk=36`。POI、OkHttp、AndroidX 等二进制库是依赖，项目不维护 Java 业务源码。禁止 Node.js、Electron、Tauri、Cordis、WebView 壳和网页会话反代。[HTML 原型](prototypes/noema-app-v2.html) 供视觉参考，保存在文档目录。

下表逐个列出消费模块及其**所有允许的直接项目依赖**。第三方库不在表内。工具包由应用显式注册。v0.1.0 的 full 和 play 均启用 Office。CUA 仅随 full 组装，play 可只读显示已有的脱敏 CUA 卡片。

已装配的包可逐个启停。禁用时原子移除新调用入口，撤销未消费许可，中止可取消的工作，已分发效果按原 callId 对账。重新启用时按当前版本重新注册，旧审批不能复用。

| 模块 / 产物 | 允许直接依赖 | 所有权 |
|---|---|---|
| `:core-skills` · Kotlin/JVM | 无 | 清单、注册表、技能与 UI 协议、受限资源端口、卡片深链及会话范围类型。无 Android、Compose 或数据库类型。 |
| `:core-agent` · Kotlin/JVM | `:core-skills` | RunCoordinator、状态归约、PermissionEngine、SSE 解码与厂商适配、上下文预算。声明 RunJournal 与已认证模型传输端口。 |
| `:core-storage` · Android library | `:core-agent`、`:core-skills` | 实现持久/内存 Journal、工作区与产物端口、Room、SAF、硬件凭据封装和受限 FileProvider。 |
| `:toolpack-workspace` · Kotlin/JVM | `:core-skills` | 通过注入的工作区端口读、搜、生成逐行 Diff、暂存，发起条件写回/撤销。原子性由存储端口实现。 |
| `:toolpack-office` · Android library | `:core-skills` | OOXML 生成、兼容层、回读校验、预览索引，调用产物和打开文件端口。 |
| `:toolpack-device` · Android library | `:core-skills` | CalendarContract、前台剪贴板、系统 Sharesheet 的带类型回执。 |
| `:toolpack-mcp` · Kotlin/JVM | `:core-skills` | 远程 HTTP/SSE 协议、工具清单与本地结果适配。只持有绑定到该服务器的请求端口。 |
| `:design-system` · Android library | `:core-skills` | Token、无副作用卡片、可访问性语义。通过回调交还导航或用户动作。 |
| `:toolpack-cua` · Android library | `:core-skills`、`:design-system`（视觉阶段接入） | 本地强制动作门、脱敏快照与悬浮窗状态。通过模块和 flavor 编译期隔离，与 app 同 UID、同进程。 |
| `:app` · Android application | `:core-agent`、`:core-skills`、`:core-storage`、`:design-system`、`:toolpack-workspace`、`:toolpack-office`、`:toolpack-device`、`:toolpack-mcp`，仅 full 添加 `:toolpack-cua` | 唯一主应用组装点、导航、运行宿主、已认证 OkHttp、full 组装本地 CUA 能力，play 仅保留普通卡片协议。 |

两个 JVM 核心须在普通 JDK 上编译，禁止 Android 插件、android.jar、android.*、androidx.* 及传递平台 API。fullImplementation 是接入 CUA 的唯一依赖边。play 的编译/运行图、DEX、合并 Manifest 均须剔除 CUA 服务、控窗及投屏权限。两个 flavor 的 applicationId 相同，每次分发其一。full 的模块隔离不能提供操作系统权限沙箱，所有真实 Android 动作集中在最终门之后。参见 [Gradle 构建变体](https://developer.android.com/build/build-variants)。

## 2. 所有者、协程与并发

- 一个对话有多轮，提交一条用户输入创建一个 `turnId` 和一个逻辑 `runId`。同轮的模型重试递增 `attempt`，每个已定意图有稳定 `callId`，每个写操作有稳定 `opId`。UI 重订阅、网络重连、进程恢复都不能借换 ID 重做副作用。
- `:app` 持有应用级运行宿主，Activity、ViewModel、通知、悬浮窗都是观察者。每轮一个子 Job、一个有界命令队列和一个串行 reducer。模型读流和技能子任务只提交事件，只有 reducer 可改变阶段。普通轮在同一 Room 事务中追加 `(runId,seq)`、更新快照和操作意图，再发布 `StateFlow`。临时轮在同一内存临界区完成等价操作。
- Compose、WindowManager 与需要主线程的系统回调使用 Main.immediate。网络/SAF/Room 阻塞适配走可注入的 IO 调度器，哈希、Diff、压缩走 Default，POI 用限并发 1 的工作队列。禁止在 reducer 或主线程中等待 IO。一次模型请求独占本轮流，独立只读工具每轮最多并行 3 个。改变外部状态的调用按计划顺序执行，同一资源跨轮加锁，外部版本仍以条件提交判定。
- 屏幕使用生命周期感知订阅。状态用 `StateFlow`。事件只从 Journal 读，先订阅可重放当前 lastSeq 的水位 Flow，再按 `seq>afterSeq` 分页追至该水位，每次唤醒都追到最新水位并按序号去重。Room 对运行行做可观察查询。内存容器在同一锁内发布水位。实时通知只负责唤醒，断连重订仍会读当前水位。验收须在首次补读与首次水位通知之间只提交最后一条审批或终态事件，它仍应恰好显示一次。文字增量可合帧，终止、审批和回执不得合并丢弃。急停有独立原子闸门，不等队列排空。计时用单调时钟，审计同时记 UTC 时间。

## 3. 五阶段与中断

```mermaid
flowchart LR
    I[Input] --> R[Reasoning]
    R -->|完整工具请求| T[Tooling]
    T -->|Allow| E[Executing]
    T -->|Ask| A[AwaitingApproval]
    A -->|按原计划复核| T
    R -->|新资料出站需同意| A
    A -->|回到出站检查| R
    E -->|工具回执| R
    R -->|收束本轮| E
    E -->|交付条件满足| D[Delivered]
```

| 当前阶段 | 可接受事件与下一阶段 | 退出前必须成立 |
|---|---|---|
| Input | 用户提交 → Reasoning。缺少模型或凭据 → Paused。 | 锁定模式、端点和模型能力版本、滑块值、已选工作区。完成输入预算检查。 |
| Reasoning | 发请求前的资料披露需要确认 → AwaitingApproval。流完整结束且提出调用 → Tooling。纯文本答案或最后一次模型答复 → Executing 的交付步骤。 | 网络发送前已通过目的地检查。工具参数完整，调用 ID 已配对。未封口的流只产生 UI 增量。 |
| Tooling | 确定清单/Schema、验证参数、求有效权限。Allow → Executing，Ask → AwaitingApproval。Deny 生成结构化拒绝 → Reasoning，必要目标无法完成 → Failed。 | 技能修订、参数摘要、目标、风险与 OS 前置条件已确定。 |
| Executing | 工具结果回到 Reasoning，可再次进入 Tooling。最终交付先提交已批准草稿并回读，再到 Delivered。无外部写入的纯问答走空交付步骤。 | 产生真实回执。草稿文件操作默认在最终交付批次写回。日历等即时外部写操作在执行点单独审批、记账。 |
| Delivered | 终态，区分 Completed 与 Partial。整轮撤销作为独立审计操作运行。 | Completed 的必需动作均已验证。Partial 仅用于用户明确接受的跳过/人工接手，必须列出条目。有未知结果时禁止结束为成功。 |
| AwaitingApproval | 本机明确同意 → 返回挑战记录的 gate，工具回 Tooling，模型资料披露回 Reasoning。按原摘要重新校验，在效果边界消费单次许可。拒绝时工具按 Deny 分支，模型发送移除该资料或暂停请用户缩小任务。超时 → Paused(ApprovalExpired)。 | 释放网络流、文件句柄与工作线程。待审批内容变更必须重发。 |
| Paused | 保存最近安全检查点和 `resumePhase`。显式继续后复核授权、模型与外部回执，从安全阶段恢复。撤回 → Cancelled。 | 用户暂停、进程死亡、后台资格丢失、限额、授权撤回、冲突或副作用结果未知均标明原因。 |
| Failed / Cancelled | 两个独立终态。重做由用户发起新轮，引用既有回执。 | Failed 记录原因与已完成项。用户取消/急停为 Cancelled。均不得自动重播。 |

文字流断开不代表用户取消。模型连接异常时丢弃未封口调用。尚无副作用的请求仅在可识别的限流/瞬时网络错误下最多重试两次，遵守 Retry-After 并截断于轮次期限。已发送但未收到结果的非幂等动作置 `EffectUnknown`，进入 Paused 对账。普通轮重启扫出非终态并暂停，在途批次按账本恢复。临时轮进程死亡即消失。

用户暂停或停止时先关执行闸门、递增 epoch、失效审批，再取消子 Job、OkHttp Call 和待分发的本地动作。句柄在 finally 中关闭。已进入不可中断提交点的操作仅在有界清理段完成结果登记，禁止在清理段再开副作用。已提交的外部效果列入审计，撤销由用户另行发起。纯观察者退出不调用 cancel。同进程 CUA 组件按[急停协议](CUA_SAFETY_SPEC.md)处理。

以上中断适用于所有非终态。审批等待不占 IO 线程，若无合格的前台服务工作则停 FGS，用普通通知提示回应用。用户拒绝某工具后，同一规范化意图不可在本轮自动反复申请。每次执行最多 12 次模型请求、24 个技能调用。相同计划重复或触及额度时暂停。L1 的“继续任务”只接受可见用户操作。继续前核对原轮、调用、工作区操作和已核验回执。尚未进入工具执行的安全输入／推理阶段使用原 runId 和较新的 epoch 继续，旧审批失效。已经进入执行的轮次可以用匹配的已核验回执收束为部分完成。证据仍不足时留在暂停并引导本轮审计，未核实副作用禁止重发。

## 4. 模型、SSE 与连续推理强度

默认用 OkHttp 流式 POST，`:app` 提供按目标注入凭据的传输端口。纯 JVM 核心消费字节流。固定官方 HTTPS origin，兼容端点需用户在 L2-4 明确配置其 API base URL 和专属凭据。禁止 Cookie、网页订阅登录，以及模型或 MCP 消息改写端点。关闭自动重定向。跨 origin 拒绝转发整个请求，含正文、附件与鉴权。用户确认迁移 origin 后要重新选凭据。厂商 URL、端点类型、模型 ID、能力版本共同索引能力表。

模型与 MCP 每次使用系统为目标 HTTPS URL 选择的首选路由，直接连接需由系统选择或系统无代理配置。路由变化时重新选择，网络层按本次路由建立连接。证书与主机名仍按配置的 HTTPS 目的域校验。API Key 仅在加密隧道内发往绑定目的地，代理 CONNECT 不携带 API Key、业务正文或 Proxy-Authorization。代理认证和 TLS 校验失败分别提示，当前请求不会自动转直连或再次提交。请求正文限制为一次性写入，关闭 Cookie、缓存和自动重定向。

每个出站请求（含首次模型请求、压缩、重试、MCP 参数和关键帧）在打开连接发送字节前都过 PermissionEngine 的披露检查。每条消息、工具投影、附件和摘要携带来源引用。派生内容继承所有来源的目的地约束，混合内容取允许范围交集。用户选择模型并发送，覆盖本次亲自输入的内容。更换 origin 时默认新建网络上下文，只带本次输入。历史资料逐项新获披露许可后才可加入。用户界面仍可在本地显示旧消息。批准前不给新端点发送待批数据，也不能借摘要、重试、重定向或改协议会话转发。厂商专用签名/推理续传项只回原协议会话。

工作区产物记录参与读取的真实文件标识、可核对的内容 SHA-256 和模型输入父源。发送前递归复核祖先披露策略、目录授权及文件版本，并查验当前模型和 MCP 配置与凭据。一旦停用、更换配置版本或撤权，旧轮的下一次发网被拒。模型选择只作用于后续任务。已开启的轮次继续沿用其已登记的配置身份，并逐次复查。

临时对话可选择官方 HTTPS 档案。兼容档案在普通设置中逐项启用，初始关闭。授权绑定 profileId、配置版本、模型 ID、HTTPS origin、完整 endpoint 与协议。编辑、停用或撤权使既有授权失效。临时 Activity 重建时只读加载设置，当前选择驻 RAM。页面显示实际域名与服务端保留边界。临时轮可向所选模型发送文本或本轮显式添加的图片。技能、MCP、持久历史和后台重放保持禁用。

**图片入口。** 系统 Photo Picker 逐项提供读取权限，每轮最多 4 张。系统相机只收到应用私有 `cacheDir/conversation-camera/` 的本次 FileProvider URI。回调后读取并重新编码，随后撤销 URI 授权，覆写并删除缓存文件。进程启动会清理上次未回收的相机缓存。图片缩放至长边最多 2048 px，重编码为 JPEG 或 PNG 以去除原始元数据，每张上限 4 MiB。普通图片与所属轮次在 Room 同一事务保存，历史只加载缩略图引用。临时图片字节只保留在会话内存，重置和关闭时释放。旧模型配置升级后默认关闭图片输入，按能力显式开启。 [Android Photo Picker](https://developer.android.com/training/data-storage/shared/photopicker) · [Activity Result Contracts](https://developer.android.com/reference/kotlin/androidx/activity/result/contract/ActivityResultContracts)

附件引用绑定输入轮与资料来源。`ModelAttachmentReader` 只读取该轮已登记的转码快照，`ModelDisclosureScope` 核对来源和目标配置，OkHttp 复算包含图片字节的请求摘要并消费当前轮许可。图片数据只参与本轮和本轮工具续跑。后续同模型可参考公开答复，答复继承图片只向该模型披露的约束。对话中仍可在本地查看已有图片。

| 协议与实际请求 | Light / Standard / High / Ultra 的有效参数 |
|---|---|
| OpenAI Responses · `api.openai.com/v1/responses` | `reasoning.effort`。支持四档的模型可映射 low / medium / high / xhigh。只发该模型接受值。仅有前三档时最后两档均为 high。兼容 Chat Completions 形态另用顶层 `reasoning_effort`。 [OpenAI 推理指南](https://developers.openai.com/api/docs/guides/reasoning) |
| DeepSeek 官方 Chat · `api.deepseek.com/chat/completions` | 对声明支持 low/high/max 的模型，发送 `thinking.type=enabled` 和顶层 `reasoning_effort`，四档对应 low / high / high / max。只有开关的档案仅使用开关，固定推理模型标注固定。 [DeepSeek Thinking Mode](https://api-docs.deepseek.com/guides/thinking_mode/) |
| Anthropic Messages · `api.anthropic.com/v1/messages` | 支持手工预算时发送 `thinking.type=enabled` 与连续 `thinking.budget_tokens`。支持 adaptive 的档案用 `thinking.type=adaptive` 和 `output_config.effort` 显式能力映射，如 low / medium / high / max。仅在模型支持时采用该四元组。请求使用 x-api-key 和已固定的 anthropic-version。 [手工预算](https://platform.claude.com/docs/en/build-with-claude/extended-thinking) · [自适应推理](https://platform.claude.com/docs/en/build-with-claude/thinking-steering-and-cost) |
| 用户配置的标准 OpenAI 兼容 API | 选择 Chat 或 Responses 配置，分别按上行字段序列化。未知模型默认省略推理字段，显示“端点默认”。仅在本地已验证档案明确支持时开放映射。400 不得悄悄更换模型、发送给其他域名或按原档位显示成功。 |

DeepSeek 推荐 `deepseek-flash` 和 `deepseek-v4-pro`。`deepseek-chat` 与 `deepseek-reasoner` 显示迁移提示。官方 HTTPS 主机上的 `/v1` 与 `/v1/chat/completions` 在本地规范化至 `/chat/completions`。有查询、片段、用户信息或自定义端口的输入会被拒。 [DeepSeek API](https://api-docs.deepseek.com/)

新建官方档案默认给 200,000 上下文和 32,768 输出 token，分别受已知模型上限约束。兼容中转默认 128,000 和 16,384。模型设置的测试按钮使用与聊天相同的 HTTPS 传输和目标检查，只发送固定探测文本。兼容端点的模型清单从同一 HTTPS 服务根获取。

所有模型请求以 Noema 身份系统提示开头，其中携带实际请求的模型 ID。启用推理与工具的 DeepSeek 官方 Chat 请求把已完成的文本问答作为用户级参考上下文串入。当前轮工具调用保留官方协议要求的原生 assistant/tool 配对，以及同一轮内存续传字段。协议参数编码失败与工具续传缺失分别提示，授权失败仍使用原来的授权状态。 [DeepSeek 思考模式与工具调用](https://api-docs.deepseek.com/zh-cn/guides/thinking_mode/)

普通轮从 Room 读取启用且非空的记忆区块，将有界快照标记为本地资料来源。快照经过 `ModelDisclosureScope` 的来源与目标检查。历史回复依赖的记忆快照与当前快照一致时，才可作为已授权参考。临时轮跳过记忆读取和工具装配。

共用输入为 `effortPermille`（0…1000，拖动连续、传输取最近千分位）。分界是 250、560、840，等于分界归入高一档。四个快捷定位为 120、420、720、1000。默认初值 Standard=420。每份能力档案给出完整的四档有效值或 fixed/unsupported、`windowTokens`、输出上限、工具支持、协议版本。L3-3 和思考胶囊详情可读出实际参数。拖动只改下一次提交，不能改写在跑请求。

手工预算普通模式设 `L=1024`、`H=min(profile.maxThinking, max_tokens-reservedAnswer)`，候选 `reservedAnswer=1024`。H≥L 时发送 `L+floor((H-L)*effortPermille/1000)`。H<L 时先请求调整输出预算或换模型，绝不发送无效字段。本期不启用放宽上限的手工 interleaved 模式。例如 max_tokens=8192、模型上限≥7168、滑块 500，预算为 4096。UI 分别显示请求档与有效档，供应商档数较少时保留连续手感。

SSE 按 UTF-8 增量解码，支持 LF/CRLF/CR、BOM、多行 data 拼接、注释心跳、任意网络拆包和相邻事件。空行分帧，保持 event/id，逐次请求限制单帧 1 MiB、单工具参数 128 KiB。截断、溢出和坏 JSON 产生有类型错误。OpenAI Responses 识别 text delta、按 item/call ID 拼参数、completed/failed/incomplete。Chat 按 choice/tool index 拼参数，核对 finish_reason 与该端点的流结束标记（标准 Chat 为 `[DONE]`）。Anthropic 按 block index 收 text_delta 和 input_json_delta.partial_json，检查 message_stop 与 stop_reason。遇到 length、max_tokens 或过滤终止，保留截断状态，绝不执行半截调用。只有厂商成功终止且参数全部匹配 Schema 才提交 Tooling。模型 SSE 默认重新发起安全请求，不把本地 seq 当作厂商续传游标。 [OpenAI 流式响应](https://developers.openai.com/api/docs/guides/streaming-responses) · [Anthropic 流式事件](https://platform.claude.com/docs/en/build-with-claude/streaming)

思考胶囊的数据源是公开推理摘要（厂商明确支持时）、实际阶段、工具名与单调时钟耗时。思考胶囊及整轮审计显示本轮锁定的模型 ID 与 HTTPS 目的域。原始私有推理不进入 UI、Room、日志和摘要。厂商要求原样续传的签名块、加密项或 DeepSeek 工具历史只在同一 origin、同一协议会话的易失缓冲中原样回传。压缩或进程死亡导致必需续传项丢失时结束旧协议会话。存在未对账副作用时先暂停。

普通和临时窗口在创建及恢复前台时请求当前物理分辨率所支持的最高刷新率。星尘跟随原生帧时钟。文本流按约 16 ms 聚合同类显示事件，遇到状态或终态先发布累积文本。AndroidX ProfileInstaller 安装随包的 ART 基准配置。 [窗口的首选显示模式](https://developer.android.com/reference/android/view/WindowManager.LayoutParams#preferredDisplayModeId) · [AndroidX ProfileInstaller](https://developer.android.com/jetpack/androidx/releases/profileinstaller)

## 5. 上下文、凭据与前台运行

**压缩。** 用 `B=windowTokens-reservedOutput-safetyMargin` 计算可用输入，reservedOutput 含当前档推理及答复所需总输出，safetyMargin 候选为窗口的 5% 向上取整。每次请求重新估算系统规则、已披露 Schema、消息、工具对和附件费用。达到 B 的 75% 尝试压缩至 55% 以下。保留当前任务、用户原始约束、权限范围、选中资源、未完成调用与结果配对、基线/回执引用、最近完整交互。早期完成回合生成带来源 ID 的短摘要。压缩后若低于 90% 可保留必要内容发送，即便未降到 55%。压缩后仍达到或超过 90% 则暂停。B≤0 或模型窗口未知同样暂停并说明缺少的预算。工具输出与摘要始终标记为数据，不得改变授权。禁止静默截断，临时轮的计数和摘要全在 RAM。

**API Key（D5）。** Android Keystore 生成不可导出的 AES-256-GCM 包装密钥。API 26–30 检查 KeyInfo.isInsideSecureHardware，31+ 接受已证实的 TEE/StrongBox securityLevel。优先可用的 StrongBox（28+），失败可尝试 TEE 并重新核验。每次加密由 Keystore 生成新 IV，AAD 绑定 profileId、origin、用途与版本。仅 IV、密文和版本写入应用私有 noBackupFilesDir，应用设置 allowBackup=false，并排除备份和迁移。HTTP 鉴权在主应用内按次解密，释放引用，禁请求日志、剪贴板和异常回显。普通厂商 API token 是须发给服务器的字节串，Keystore 持有的是加密密钥。硬件保护无法证实时弹窗明示风险，由用户选 MemoryOnly（仅本次 RAM）或 DebugDegraded（另一个不可导出 Android Keystore 密钥，允许软件级保护）。降级需在可信窗口单独确认，使用独立密钥别名并显示当前保护模式。重新录入时可直接选择仅在内存使用。同一绑定若有持久化记录，先以无秘密的停用标记原子替换旧密文并回读，再启用新 RAM Key。停用核验失败时提示实际状态，新 Key 不生效。软件 Keystore 也失效时提示原因，由用户明确选择内存。 [Android Keystore](https://developer.android.com/privacy-and-security/keystore) · [KeyInfo](https://developer.android.com/reference/android/security/keystore/KeyInfo) · [AtomicFile](https://developer.android.com/reference/android/util/AtomicFile)

模型和 MCP 每次发送检查当前凭据绑定及凭据快照的有效性。更换或移除凭据时，已取得的旧快照随即作废。

模型配置页将「保存并启用」提交到同一个 Room 事务。输入新 Key 或切换 HTTPS origin 时，先写入独立凭据绑定，再提交新配置与激活选择。事务未提交时保留原配置及其凭据，提交后清理旧绑定。硬件保护不可用时按现有可信确认流程选择存储方式。

**前台宿主（D3）。** 从可见 Activity 的用户动作启动。API 26+ 建通知渠道并及时 startForeground。28+ 声明基础 FOREGROUND_SERVICE，34+ 声明实际服务类型和对应权限。用户启动的通用长任务使用有真实用途说明的 specialUse 与 FOREGROUND_SERVICE_SPECIAL_USE，Manifest 用 PROPERTY_SPECIAL_USE_FGS_SUBTYPE 描述用户可见的 Agent 任务，按分发渠道声明/审核。仅 full 在用户发起抓帧时单独取得 MediaProjection 同意并启用 mediaProjection FGS，退出捕获立即释放。Agent 运行宿主声明 specialUse，抓帧服务单独声明 mediaProjection。应用启动时注册 Activity 生命周期回调，并用宿主窗口的实时生命周期状态兜底。宿主可见时继续执行。宿主不可见且前台服务不可用时保存安全检查点，等待返回前台继续。不循环拉活、不在开机广播中启动任务。结束即取消常驻通知。 [前台服务类型](https://developer.android.com/develop/background-work/services/fgs/service-types) · [Android 15 行为变化](https://developer.android.com/about/versions/15/behavior-changes-15)

通知按阶段与已验证项显示进度，未知工作量显示不定进度。停止动作使用显式 immutable PendingIntent。RemoteInput 仅限普通轮，使用单用途显式 mutable PendingIntent（API 31+）、不可导出接收器、轮次/epoch/一次性 nonce，解锁后接受限长文本作为新输入排队。绝不解释成批准、恢复或改权限。临时轮通知只含通用状态和停止。13+ 请求 POST_NOTIFICATIONS。拒绝时 FGS 仍有系统通知义务，但通知栏快捷回复/停止可能不可见，CUA 启动条件另见安全规格。小米/HyperOS 的后台回收、悬浮窗授权、通知可见性纳入实机验收。 [通知权限](https://developer.android.com/develop/ui/compose/notifications/notification-permission) · [通知与快捷回复](https://developer.android.com/develop/ui/compose/notifications/create-notification)

## 6. Office 兼容档案（D4）

1. **依赖与边界。** 仅 office 包可引入 POI。固定 POI、同版本 OOXML schema、XMLBeans、ZIP 库和 StAX 实现的版本、校验和与许可证。由构建期产出可重现的 Android 适配 JAR。优先 poi-ooxml-lite，只有实际模板缺少 CT 类型才换匹配的 full，二者不能重复打包。产品源码只使用 Kotlin。 [POI 组件与依赖](https://poi.apache.org/components/) · [Android 适配样例](https://github.com/centic9/poi-on-android)
2. **XMLBeans/StAX。** 通过包内重定位统一 StAX API、必要的 QName/命名空间引用和实现。只选一个解析器（候选 Aalto）。输入、输出、事件三个工厂在专用初始化入口显式绑定，使用重定位后的工厂名，先自检再建文档。保留 XMLBeans 类型系统 holder、编译生成的实现与 .xsb 资源的原打包路径。SPI 文件按实际包名合并。关闭 DTD/外部实体与外部关系解析，限制 ZIP 展开量、条目数和图片像素。 [适配项目构建文件](https://github.com/centic9/poi-on-android/blob/master/poishadow/build.gradle)
3. **AWT。** 从版本化的空白 OOXML 模板走 XSLF/XWPF/XSSF 或对应的 schema 型别写可编辑形状、段落/表格、单元格。仅为这些已用路径重定位/适配必要的颜色、尺寸等值类型。按模板用 EMU/显式列宽。禁用 Java2D 绘页、桌面字体测量、autoSizeColumn、ImageIO 桌面解码与依赖临时文件的 SXSSF。图像用 Android 解码或已验证的编码字节，预览按实际产物提取的内容在 Compose 绘制。缺少真实实现的 AWT 调用必须失败，不提供假成功桩件。
4. **R8 与大小。** office 自带 consumer rules，锁定由反射/SPI 发现的三个工厂及构造器、所用 schema 的 TypeSystemHolder、反射构造的实现与必要成员。显式保留加载路径和所需服务描述。按已固定版本从模板依赖生成类名清单。禁止全局 keep POI、全局 dontwarn 或任意 pickFirst 遮盖重复类。CI 检查 release APK 中 .xsb、SPI 与类的实际名称，记录 DEX 引用数、下载增量和运行峰值堆。固定预算为压缩 APK 增量 ≤25 MiB、每次一个 Office 任务，超额由负责人复核功能档案。 [Android R8 保留规则](https://developer.android.com/topic/performance/app-optimization/keep-rules-overview)
5. **回读与打开。** 写私有草稿并计算 H1。关闭流，从实际交付位置重新开流计算 H2、重开 OPC 包。H1=H2 且包关系、内容类型、页/段/表/单元格及预期可编辑对象均通过才发已验证卡片。失败保留可诊断草稿、禁止成功回执。FileProvider 仅分享已验证的只读交付副本，精确 MIME、content URI、临时读授权和系统 ACTION_VIEW/选择器。外部 Office 可另存编辑。授权工作区写回仍走受保护的提交路径。无接收应用时留在 L3-1。 [Android 安全文件共享](https://developer.android.com/training/secure-file-sharing/share-file)

适配时按锁定构件核对 Aalto 的 `com.fasterxml.aalto.stax.InputFactoryImpl`、`OutputFactoryImpl`、`EventFactoryImpl`。对实际按名称查找的工厂分别用精确的 `-keep class <FQCN> { public <init>(); }`。同步核对重定位后的 XMLInputFactory/XMLOutputFactory/XMLEventFactory 绑定键。实际使用的 TypeSystemHolder 及其 typeSystem 入口和 schema 实现的反射构造器逐项纳入 consumer rules，`.xsb` 由打包资源规则保留。验收分别触发建、写、关、重开四段，检查是否有工厂找不到、类冲突或 schema handle 丢失。 [适配项目的工厂绑定](https://github.com/centic9/poi-on-android/blob/master/poitest/src/main/java/org/dstadler/poiandroidtest/poitest/MainActivity.java)

FileProvider 配置 `exported=false`、`grantUriPermissions=true`。Office 打开只从 `filesDir/exports/verified/` 生成 URI，另有单独的私有相机缓存路径。Office 的 ACTION_VIEW 携 `FLAG_GRANT_READ_URI_PERMISSION` 与对应 ClipData，三种 MIME 后缀分别为 presentationml.presentation、wordprocessingml.document、spreadsheetml.sheet，统一前缀为 `application/vnd.openxmlformats-officedocument.`。导出时重新校验摘要。

### 本地签名与设备验收

Release 默认构建 unsigned APK。本机签名需同时提供以下四项。Gradle 属性优先，缺少的项可用对应环境变量提供。密钥库放在检出目录之外，口令从本机环境或用户级 Gradle 配置读取。

| Gradle 属性 | 环境变量 |
|---|---|
| `noema.signing.storeFile` | `NOEMA_SIGNING_STORE_FILE` |
| `noema.signing.storePassword` | `NOEMA_SIGNING_STORE_PASSWORD` |
| `noema.signing.keyAlias` | `NOEMA_SIGNING_KEY_ALIAS` |
| `noema.signing.keyPassword` | `NOEMA_SIGNING_KEY_PASSWORD` |

从项目根执行 `.\gradlew.bat :app:assembleFullRelease`，验收 Play 时使用 `:app:assemblePlayRelease`。使用 APK 输出元数据定位文件，取证时记录 APK SHA-256、签名证书摘要、flavor 和设备 API。签名配置沿用相同的生产依赖、R8 和资源裁剪设置。

1. 在 API 26、34、35、36 的验收设备上安装已签名的裁剪 Release。用同一组三格式样本从 Noema 普通会话走实际 Office 生成入口，记录工作区或交付卡的原件 SHA、验证结果和对象内容。
2. 从 L3-1 以系统文件 URI 打开 PPTX、DOCX、XLSX。分别在 WPS 中编辑一项原生对象，例如幻灯片形状、文档段落、电子表格单元格，再另存为新文件并重开，记录新文件 SHA 和可复核的改动。对照原件 SHA 与初始内容，确认编辑另存的对象和格式。缺类、损坏、哈希差异和预算超额均应如实记录。
3. `.\gradlew.bat :toolpack-office:connectedReleaseAndroidTest` 在设备上执行库的三格式生成、回读、编辑和私有副本测试。生产 R8 裁剪后的发布入口、FileProvider 和 WPS 另存验收使用步骤 1–2 的应用 APK。主机 `:app:verifyReleaseFlavorIsolation` 提供依赖、Manifest、DEX 和 R8 映射检查结果。

## 7. 已批准的工程决议

| 决议 | 冻结行为 |
|---|---|
| D1 · 文件 | 自管区按版本与 SHA 原子提交、整轮冲突安全撤销。通用 SAF 默认草稿加另存。覆盖已有原件须经过两次明确确认、校验原件 SHA、将原始字节核验并备份到草稿历史、写后回读。通用覆盖是非原子外部效果。 |
| D2 · 发行 | 单 APK、targetSdk 36。full 含独立 Gradle CUA 库，play 编译期移除。支付、转账、授敏权的最后一步始终交给用户亲自完成。 |
| D3 · 后台 | 用户触发的任务期间才按需运行 specialUse FGS，进度和快捷回复按会话模式处理。无运行资格则暂停，结束即停。抓帧的 mediaProjection 授权及 FGS 独立管理。 |
| D4 · Office | 三格式、25 MiB 压缩增量、精确 R8 规则。minified release 必须通过写后重开、编辑和另存样本。 |
| D5 · 凭据 | TEE/StrongBox + noBackupFilesDir 密文 + allowBackup=false。无可信硬件时明示风险，由用户选择仅内存或显式 Debug/降级。 |

构建命令与验收纪律见根目录 [AGENTS.md](../AGENTS.md)。
