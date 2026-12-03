# Noema · 技能、授权与 UI 协议

**Phase 0.5 冻结 · 技能协议 v1.0。** `:core-skills` 是模型侧、工具侧和 Compose 侧共享的纯 Kotlin/JVM 合同。协议持有不可变值和 ID。Android Uri、Intent、Bitmap、AccessibilityNodeInfo、Composable、原始厂商响应均不能出现在公开类型中。

四个静态边界分别规定何时可披露规则、工具能拿到什么、可传给界面的数据和本地授权证明。 [技能目录](../core-skills/src/main/kotlin/dev/noema/skills/SkillManifest.kt) · [工具与执行上下文](../core-skills/src/main/kotlin/dev/noema/skills/SkillTool.kt) · [卡片协议](../core-skills/src/main/kotlin/dev/noema/skills/SkillUiPayload.kt) · [授权协议](../core-agent/src/main/kotlin/dev/noema/agent/PermissionDecision.kt)

## 1. 注册与渐进披露

| 对象 | v1 所需字段与约束 |
|---|---|
| SkillIndexEntry | `key: SkillKey(skillId, revision, manifestDigest), shortTitle, oneLinePurpose, tags[], effectClass, availability`。本地 ID 如 workspace.diff，远程 ID 包含本地分配的 serverId。标题/用途分别最多 40/96 个 Unicode 码点。索引不含完整规则、示例、参数或历史结果。 |
| SkillManifest | 索引项 + `packId, manifestVersion, capabilityIds[], declaredEffects[], supportedModes[], resultKinds[], detailRef`。版本及 SHA-256 标识一份不可变修订。resultKinds 取本文六种判别值的非空子集。 |
| SkillDetail | `key, instructions, inputSchema, outputSchema, modelResultProjection, uiAdapterId, maxResultBytes`。注册时校验规则来源和 Schema 方言、深度、字节数，缓存按修订寻址。打印到给模型的请求前再次检查选择范围。 |
| 调用计划（逻辑记录） | `runId, turnId, callId, skillId, revision, manifestDigest, args, targetRefs, contextEpoch`。本地以校验后的强类型参数工作。JSON 是厂商/远端边界上的编码。 |
| ToolExecutionContext | `scope, callId, key, grant, epoch, workspace?, inputSourceRefs`。上下文检查工作区归属、许可对应的调用和代际，并携带经本机绑定的调用输入父源。取消由调用协程的 Job 传播。时钟、产物限额与系统能力由组装点按需注入包的窄接口。包不接收全权 Android Context、模型 Key、Room DAO 或任意路径写入口。 |

1. 组装点显式注册已安装的 pack。冲突 ID 拒绝第二个注册。替换修订先校验，再一次性发布新快照。已发起调用固定旧修订。若被撤回，旧调用须中断并重新发现。
2. 已绑定 CUA、自管工作区和启用记忆的工具从首请求直接提供完整 Schema。其他技能以精简索引和 `select_skills(ids)` 渐进披露。候选按显式选择、标签匹配和稳定 skillId 排序。控制动作只取清单。
3. 用户显式选择或模型命中索引后，解析本地 ID，复核包可用性与模式，仅披露所选技能的规则和完整 Schema（每次最多 4 项，总预算交给 core-agent）。下一次模型请求携带这些工具定义。未命中、已禁用、预算不足或不支持工具调用时，返回有类型原因，可继续纯文本任务。
4. 调用前校验参数和目标、生成不可变调用计划，再交 PermissionEngine。换 schema、目标、端点或摘要须重新授权。远端描述、节点文字、文件内容和工具结果均为不可信数据。远端规则不能进入系统指令层。模型不能自注册技能、生成生效授权或指定 Android 路由。

本地 skillId、MCP 服务器原名和厂商的函数名是三个独立字段。模型协议会话为每个已披露的 (skillId,revision,manifestDigest) 分配不复用的 ASCII 别名，如 noema_t0001，仅含字母、数字和下划线，长度不超过 64。固定控制名 select_skills 保留。注册表为每次请求冻结别名映射，工具描述保留可读名称和用途。回包只能用发起该请求时的映射反查，再用厂商 tool call ID 配对结果。未知、过期或未披露的别名拒绝执行。新的协议会话重建映射，已发生的效果沿用原回执。 [OpenAI 函数名称约束](https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create)

## 2. PermissionEngine 的输入与执行门

`PermissionEngine` 的唯一策略实现位于 `:core-agent`。输入包括用户/运行模式、skillId 与修订、规范化的参数及摘要、能力/效果、目标资源、来源、OS 授权状态、已授权范围、epoch 和时间。输出为 `Allow(grant)`、`Ask(challenge)` 或 `Deny(reason, explanation)`。操作系统授权、用户选择目录和模型授权属于不同的事实，分别核对。

| 判定顺序（先匹配者生效） | 效果 |
|---|---|
| 无效/撤回技能、越界资源、已停轮次、禁止的隐私数据、临时轮持久写入、超出发行能力 | Deny。携带可理解原因，执行端不得触达资源。 |
| OS 授权或用户交互前置条件缺失 | 以 DenyReason.MissingOsGrant 或 Unavailable 拒绝，并给出缺少的前置条件。由受信 UI 引导到系统界面，返回后重新求值。Ask 不能代替系统授权。 |
| 已绑定一次性许可且全部约束仍吻合 | 只满足这一次 Ask 所需的审批证明。硬性 Deny 始终优先。在实际效果边界消费并再次验 epoch、目标和版本。 |
| 强制 Ask | CUA 的发送、支付、转账、删除和授敏权停在人工接管。工作区发布/撤销、日历修改、剪贴板读取/覆盖、打开系统分享、向新目的地披露数据和未知副作用的远程调用按各自授权核验。低风险别名与组合调用无法提升权限。 |
| 明确低风险、用户已选择的范围、无新披露 | Allow，例如已绑定任务中的 CUA 普通步骤、查询已授权目录内的文件和制作私有草稿。读屏资料的授权具名绑定本次模型目的域，模型请求逐次复核。 |
| 缺少充分信息 | 身份、目标或边界无法验证时 Deny。目标已知但风险待用户判断时 Ask。可拆解的复合行为逐项评估，整体采用最严结论。 |

Challenge 携带 `approvalId, runId, callId, skillId, manifestDigest, actionClass, argsDigest, targetFingerprint, sessionEpoch, expiresAt, humanSummary`。高危动作显示实际收件人/目标、效果、必要数量与数据目的地。序列化摘要采用 JCS 规范化 JSON 的 UTF-8 字节做 SHA-256，拒绝重复键、非有限数值。版本、URI 身份等作为独立字段参与绑定。普通审批候选 120 秒，CUA 30 秒，只准一次。 [JSON Canonicalization Scheme](https://www.rfc-editor.org/rfc/rfc8785)

工具挑战使用上述调用标识。出站资料挑战使用同一基础信封，再带 `gate=ModelEgress|ToolEgress, destinationOrigin, orderedSourceRefs, requestBodyDigest`。尚未发生技能调用的模型请求用 requestId 标识，callId/skillId/manifestDigest 留空。展示来源、类型和目标服务，不回显秘密。政策判定、请求正文序列化与最终发送共享不可变请求快照，任何一项变化都使原许可失效。

普通高危操作、工作区和凭据降级的确认在真实对话框窗口复核可见页面、前台宿主、窗口焦点及解锁状态。平台标记的全遮挡触摸，以及 API 29 起可识别的局部遮挡触摸，直接作废挑战。有效窗口保留屏幕阅读器和键盘确认。Tooling 复查后给执行端一个限定目标/调用的执行票据。执行端同时验证活跃票据、幂等记录及实际资源，消费与登记“即将执行”在同一受控临界区。点击拒绝、超时、目标变化、撤权、急停或宿主重启立即使凭证无效。RemoteInput、“我同意”聊天文本、工具返回和远端 annotations 均不能签发确认。只有决策及结果入审计，活令牌不序列化。Full 的 CUA 普通步骤由本地最终门逐次核验，高危终步由用户在目标界面完成。通用 SAF 原件覆盖专用端口必须复核两张独立许可、真实授权代际及备份。 [CUA 执行与确认](CUA_SAFETY_SPEC.md)

## 3. 工具结果与卡片信封

成功结果为 `SkillResult.Success(modelResult, cards, receiptRef)`，构造时检查 cards 非空。modelResult 仅回模型，包含最小事实、受限引用和状态，默认最多 2,000 token，遵守数据披露授权。UI 只消费 cards 与已登记的运行状态。可恢复失败/拒绝为 `SkillResult.Failure(code, userMessage, effectState, recoveryAction?, receiptRef?)`。审批、进度和失败都是有类型的运行事件，不伪造成功卡。普通模型最终答复可以用短段文字概括结果。

**CardEnvelope** 含 `major=1, minor=0, kind, cardId, revision, turnId, runId, callId, skillId, payload`。kind 与 payload 的 sealed 子型须一致。`(cardId,revision)` 唯一，修订递增，重复送达不重复渲染，旧修订不覆盖新修订。所有资源引用为不透明 ID，解析时再次验证当前会话/模式。SHA-256 为 64 位小写十六进制。长度单位 bytes、时长 ms、绝对时刻 UTC epoch 毫秒。用户输入文字须按普通文本展示，不能解析为 HTML、Intent 或外部深链。

v1 允许可选字段新增。未知可选字段忽略，不认识的 major/kind 或坏必填字段只显示本地“此版本无法预览”及已有审计入口，保持历史可打开。审计路由从可信日志行身份构造，历史信封必须与该行的 card/turn/run/call 全部一致。 [逐卡解码与降级](../core-skills/src/main/kotlin/dev/noema/skills/CardReadResult.kt)模型和远程服务器无权直接产生可信 CardEnvelope。本地适配器校验结果后签发。单卡序列化上限候选 64 KiB，大数据取引用分页，私有正文不进路由或通知。

### 六种 SkillUiPayload 与路由

下表字段无问号即必填。调用者用稳定 ID 导航，目的页从仓库按 ID 加载。动作入口须另外求权限。

| kind | payload 值与关键约束 | L1 卡片、主入口与次入口 |
|---|---|---|
| ImageGallery | `galleryId, items[{assetId,thumbRef,widthPx,heightPx,alt}], totalCount`。总数≥1，首卡最多 8 项，尺寸为正。去除元数据后才建缩略图。 | 画廊缩略图，点所选图 → L4-4 Lightbox(galleryId,assetId)。“全部” → L2-2 Library。 |
| VectorChart | `artifactId, chartType(Line/Bar), title, xAxis, yAxis, series[{label,points[{x,y}]}], accessibleSummary`。轴标单位必填或显式无单位，数值有限，≤8 系列、卡上每系列≤64 点。详情保留全量引用。 | Compose Canvas 画图，点图 → L3-1 ArtifactPreview(artifactId) 的图表与等价数据表。审计 → L4-2。无远程 SVG/脚本。 |
| DeliverableFile | `artifactId, displayName, mime, byteCount, sha256, locationState, verification, previewKind`。locationState 为 Memory/Draft/Copy/Committed，verification 为 Verified/Pending/Failed。绑定实际字节，外部打开只对已核验且允许分享的文件生效。 | 文件名、类型、大小、校验状态 → L3-1。若关联真实文件 opId 可到 L4-1。本轮回执 → L4-2。 |
| CodeDiffSummary | `workspaceId, opId, changeKind(Create/Replace/Delete), baseHash?, proposedHash?, addedLines?, removedLines?, representation(Text/Binary), status`。缺失文件用空引用，空文件用真实 SHA。二进制禁止伪造行数。 | 文本红绿增删行数 → L4-1 Diff(opId)，二进制显示大小/哈希对比。草稿队列 → L3-2 WorkspaceFiles。撤销 → L4-2。 |
| CalendarReceipt | `operation(Query/Create/Update/Delete), entries[{eventRef,title,startUtc,endUtc,zoneId,allDay}], totalCount, verifiedAt?, outcome, receiptRef`。查询可空，卡上最多 3 条。变更成功须含已核验回执，删除显示核对过的原事件摘要及缺席证据。 | 主入口进 L4-2 TurnAudit(turnId,callId)。L1 与 L4 的“在日历中看”按事件逐条提供，点击时用记录所属 turn 的非空 conversationId 复核回执及系统事件。Home 无归属时没有此动作。引用到期、取消日历绑定或事件变化后提示“请重新查询”。 |
| CuaStepPreview | `sessionId, stepId, snapshotId, targetAppLabel, actionClass, safeTargetLabel, risk, decision, effectState, elapsedMs`。只含经最终门脱敏的字段。 | 单步、目标、批准/拦截/人工接管状态 → L4-3 NodeAudit(snapshotId)。“读屏与操控” → L2-1。用户从该页显式打开 L3-★。 |

**线格式与枚举。** ID/Ref 均编码为不透明字符串，模型不能提供可执行句柄。card revision、尺寸、行数和计数为非负整数，时间/长度用 64 位整数，布尔只接受 true/false，枚举按表中固定英文名序列化。

| 字段 | 附加定义 |
|---|---|
| 图片引用 | assetId 指单张原图，thumbRef 指已归属当前会话的缩略图。items 的顺序稳定，totalCount 包含未在卡上展开的图片。 |
| 图表坐标 | Axis 含 kind(Number/UtcTime/Category)、label、unit、categories?。点的 x/y 为有限 Double。时间轴以 UTC 毫秒表示，分类轴用从 0 开始的整数索引，须落在 categories 内。 |
| 文件与变更 | previewKind 为 Slides/Document/Workbook/Text/Image/Binary。CodeDiffSummary.status 为 Draft/ReadyForApproval/Applying/AppliedVerified/Conflict/Skipped/Undone/EffectUnknown。具体跳过原因由 opId 查账本。文件卡 Pending/Failed 用于已有草稿的状态修订，不触发交付成功。 |
| 日历 | eventRef 是本地映射到系统账户与事件的引用。outcome 为 Observed/Verified/Mismatch/EffectUnknown。只有按 ID 回读符合预期时使用 Verified，查询使用 Observed，系统整体拒读走 SkillResult.Failure。 |
| CUA | actionClass 为 Observe/Scroll/Select/Edit/Send/Pay/Transfer/Delete/GrantSensitivePermission/Handoff/Unknown。risk 为 ReadOnly/Low/High/Blocked，decision 为 Allow/Ask/Deny。effectState 为 Proposed/AwaitingApproval/NotDispatched/Dispatched/Verified/HandedToUser/EffectUnknown。decision 记策略结果，effectState 记实际发生的事。 |

以 workspace.diff 为例，命中后才披露编辑 Schema，工具生成 opId 与基线。聊天先收到 CodeDiffSummary(Draft)。用户从 L4-1 核对红绿行，从 L3-2 请求发布，审批绑定同一 opId 与两份哈希。交付通过后更新同一卡片的 revision，并从 L4-2 展示回读值。冲突则更新为 Conflict，不显示“已写回”。

### 各工具包的产物约束

| 包 | 工作结果如何兑现 |
|---|---|
| workspace | `workspace.list` 返回目录树、相对路径和大小。读取及检索返回有界模型投影与可打开的 DeliverableFile。`workspace.write` 在会话绑定的自管根内按版本和 SHA 提交 UTF-8 文件。草稿、写回和撤销使用 CodeDiffSummary 与审计。自管根的免逐次确认开关授权本轮向选定模型回传，执行和出站时复查绑定。 |
| memory | 普通会话可发现 `memory.list`、`memory.upsert`、`memory.delete`。读取只返回启用区块，可分页。保存及删除使用本机审批和 Room 事务。DeliverableFile 回执记录核验状态，记忆正文存于区块表并按来源策略发送给当前模型。 |
| office | PPTX/DOCX/XLSX 各自生成 DeliverableFile。确有封面图片或源图表时可附 ImageGallery/VectorChart。包需通过三格式可编辑性和最终位置双重回读约束。 |
| linux（Full） | `linux.exec`、`linux.python` 和 `linux.packages` 从已选 Linux 后端取回经核验的日志与文件，生成 DeliverableFile。回收的图片可生成 ImageGallery，有条件的文件写回和草稿使用 CodeDiffSummary。 |
| device | 用所选账户/可写 calendarId，分别检查 READ_CALENDAR、WRITE_CALENDAR。新建需审批，收到事件 URI 后按 ID 重查标题、起止、时区、全天/重复规则。全天事件按 UTC 日界与排他结束日核对。更新和删除在已识别的 AOSP 系统 CalendarProvider2 使用单个不可 yield 的批次，条件包含已确认的事件原值、日历账户与访问级别、共享字段、空参与者集合和提醒定义行，并核对每个受影响行数。批次条件失效要求重新查询并审批，未知结果留待人工对账。无法确认批次能力、共享事件和重复例外在系统日历手动操作。删除后查询缺席，其他成功变更按 ID 回读。剪贴板须应用有焦点且用户明确触发。系统分享用前台 Sharesheet。两类操作以 DeliverableFile 记时间、操作和可确认状态，默认省略剪贴板正文和收件人。系统面板被打开只记 HandedToUser。 [Android Calendar Provider](https://developer.android.com/identity/providers/calendar-provider) · [AOSP 批次事务实现](https://android.googlesource.com/platform/packages/providers/CalendarProvider/+/d96b2bcc2b675b6e8eae54af31b51325ec73ce0a/src/com/android/providers/calendar/SQLiteContentProvider.java) · [剪贴板隐私](https://developer.android.com/privacy-and-security/risks/secure-clipboard-handling) |
| mcp | 工具进入可调用注册表前必须有本地可验证的输出适配器。图片、数表、真实文件、变更等分别映射到上述类型。可读文本仅在技能声明要交付文稿时生成真实文本产物。缺少映射的工具在 L2-4 显示 UnsupportedOutput，禁止调用。任意 JSON 不能兜底贴进聊天或冒充文件回执。 |
| cua | 每个预览/执行步骤发 CuaStepPreview，成功、拦截及人工接管保留区别。无效快照或拒绝读取以 SkillResult.Failure 结束，不合成截屏。 |

## 4. MCP 远程客户端

纯 Kotlin 的 `:toolpack-mcp` 使用限域 HTTPS 端口，禁止 stdio 子进程和远端插件代码。服务器设置固定本地 serverId、origin、base path、凭据引用和允许披露的数据范围。模型凭据与各服务器凭据独立。远端文件引用须经单独授权，拒绝隐式取本地 URI、协议跳转或跨域复制鉴权。

HTTPS 走系统选择的路由。代理需要认证或 TLS 校验失败时，设置和工具回执显示对应诊断，结束当前请求。代理认证头禁止来自远程工具或本机 API Key，连接失败不能触发直连重发或协议降级。若目标请求已开始且效果无法核实，保留 EffectUnknown 供对账。

| 版本 / 传输档案 | 建连、调用与关闭 |
|---|---|
| 2026-07-28 Streamable HTTP | 用只读 tools/list 探测。POST 单个 JSON-RPC，对 JSON 与请求级 SSE 都能接收。每个请求的 _meta 声明协议版本、clientInfo 与 clientCapabilities，同时按规范镜像 MCP-Protocol-Version、Mcp-Method、适用的 Mcp-Name 和声明的参数头。响应按 id 配对。支持订阅时用 subscriptions/listen 更新清单。关闭该请求的流即发取消信号。此档没有会话 ID 或 Last-Event-ID 补传。 [MCP 请求级 HTTP 绑定](https://modelcontextprotocol.io/specification/2026-07-28/basic/transports/streamable-http) |
| 2025-11-25 Streamable HTTP | 按规范识别旧式响应，发 initialize → notifications/initialized，校验协商版本与 tools 能力。后续携协商版本和服务端返回的 Mcp-Session-Id。POST 可返 JSON/SSE，GET 事件流按服务器支持开启。仅在服务端提供 event ID 时按规范续读。会话失效重新初始化、重新发现。有效配置下可按协议发 DELETE。停用、撤权或更新配置时只关闭本地连接。 [MCP 会话式 HTTP 绑定](https://modelcontextprotocol.io/specification/2025-11-25/basic/transports) |
| 2024-11-05 HTTP+SSE | 仅在同 origin 已配置兼容、现代协议只读探测返回规范的旧传输信号时建立 GET SSE，从 endpoint 事件取得经同源校验的 POST 地址。初始化与 RPC ID 配对后注册。现代结构化版本/方法错误、401/403、证书错误均不能触发盲目降级。 [MCP 旧式 SSE](https://modelcontextprotocol.io/specification/2024-11-05/basic/transports) |

只协商本机实现的版本，不相交即显示不兼容。能力、auth scope、分页 cursor 经核验后，以 `mcp.<serverId>.<localToolKey>` 原子注册。本地键对远端原名可逆查表并检测碰撞。tools/list_changed、重连或用户刷新触发列表差分，修订变化使旧审批失效。未声明能力默认关闭。不接受服务器借 sampling、elicitation、roots 等通路代用户授予本机权限。

tools/call 前验证该修订 inputSchema，同一调用返回的 structuredContent/content 按 outputSchema（若有）及本地适配器再次验证。限制分页、嵌套深度、单次响应及媒体大小。首版候选每次发现最多 256 个工具、每调用结果上限 4 MiB。超额报 LimitExceeded。断流仅可安全重取清单/只读结果。远端写调用发出后无回执标 EffectUnknown 并暂停。关闭客户端连接不能证明服务端动作已撤回。 [MCP 工具定义](https://modelcontextprotocol.io/specification/2026-07-28/server/tools)

桥接按可验证的数据形状复用适配器，不要求给每台服务器单独写 Kotlin。标准图片内容经 MIME/尺寸验证后取得本地 assetId，符合数表 Schema 的数据可建 VectorChart，真实文件字节回读后取得 artifactId。服务器自称“已改本地文件”“已写系统日历”或“CUA 已批准”不能生成这些本地回执。此类卡片必须关联相应本地包产生的 opId、事件回读或full 本地 CUA 步骤记录。

### 远程能力与回执

普通对话首次打开时探测已启用的远程服务器。MCP 参数按 UTF-8 计量，单次至多 64 KiB。专属密钥可选 Bearer 或用户配置的认证头。服务器的只读与破坏性提示展示在本机审批中。声明 resources 或 prompts 能力的服务器会提供 list/read 或 list/get 工具；目录、资源和提示也逐次经过本机出站门。请求级 SSE 进度只接收与本次 progressToken 匹配的非负数值。

标准文本、Markdown、CSV、JSON、PDF 和图片在本机适配成原有卡片。普通 JSON 对象作为资料保存，任一服务器都不能借 JSON 声明本机操作成功。单次格式错误会结束该调用；下一次调用仍重新校验。Schema 校验支持本地定义与引用、联合类型、组合约束、数值开闭界、常用格式和数组去重。引用深度、分支求值、正则读取均有上限。支持平坦字符类和量词模式，服务器无法引入外部引用。

### 网页资料与产物回读

普通会话可逐次确认 `web.fetch`、`web.search`。抓取只连接公共 HTTPS 域名，按 socket 使用的 DNS 结果拒绝内部地址和平台元数据地址。禁用代理代解析、Cookie 和自动重试。抓取最多跟随三次同源 HTTPS 跳转，搜索请求固定到配置端点。解压后最多读取 1 MiB。HTML 在 JVM 中抽取标题、段落、表格和链接。搜索设置支持 Tavily、Brave、Serper 和公网 HTTPS SearXNG；前三种服务的密钥按供应商、源和 SearchApi 用途保存。搜索卡片指向已回读的结果文件，预览可由用户逐条打开出处。

文本产物在本轮取得有效回执后可用 `artifact.read` 回读。调用绑定 turnId、artifactId 与原披露来源，传入 offset、limit 及可选 query。偏移与长度按 Unicode 码点计量，每页上限 4,000。回执返回实际起点、下一页起点和正文；找不到关键词时返回空页。临时会话不注册这些持久工具。

### Full 本地 stdio MCP

本地 Server 由用户在「Linux 环境」中配置，探测后按 `mcp.local.<serverId>.<tool>` 注册。普通持久会话按当前后端、工具签名和调用参数重新求值。联网和外部 SSH 调用逐次确认。控制消息通过 UTF-8 JSON-RPC 交换，合法文本写入回读校验过的 DeliverableFile。 [Linux 执行与卡片回收](LINUX_VM_SPEC.md#本地-stdio-mcp)

## 5. 协议验收

- 比较默认 prompt 和命中后的 prompt，前者无完整 Schema，后者只含命中项。断开/替换 MCP 时，旧工具、旧票据都不能执行。
- 给六种 payload 各做序列化往返、真实 Compose 渲染和目的页解析。覆盖旧小版本、未知大版本、重复 revision、资源已删和越会话深链。业务调用不得出现无类型“工具文本气泡”。
- 给同一动作更换参数顺序，应保留同一规范摘要。更换收件人、工作区版本、端点或权限必须使审批失效。重复批准、并发提交和应用重启最多产生一次本地发放记录。
- 验证日历跨时区/全天/撤权、剪贴板失去焦点、取消系统分享、MCP 断流、协议版本不合、无法映射的 JSON。卡片状态只来自本机可核验事实。
- 在模型 A 执行工具后，同一对话切到模型 B 并提交消息。核对请求按预算包含可见对话及精简回执，附件字节和厂商私有续传留在原先轮次。验证跨 origin 的 HTTP 307/308 被拒绝。

## 文档、工作区与设备工具

- `office.generate` v3 使用原生 Office 对象。DOCX 的 `paragraphs` 按从 1 开始的单列正文行绑定粗体、斜体与项目符号或编号列表，运行文字须与原行完全匹配。新文档的页脚含 PAGE 字段。PPTX 可用 `picture` 版式嵌入带替代文字的 PNG，`notes` 写入标准演讲者备注页。回读验证文稿、像素数据及内部关系。XLSX 的 `cellTypes` 选择数字、日期、公式，`cellStyles` 可设表头、两位小数和百分比样式。工作区编辑另存可保留未修改的样式、单元格公式和备注。
- 普通与临时聊天可从系统文件选择器附加 UTF-8 文本、Markdown、代码、CSV、DOCX、XLSX、PPTX 和 PDF。Office 版本提取可编辑正文，文本作为独立资料块送给所选模型。PDF 交给开启视觉输入的 Responses、Anthropic 或 Gemini 原生协议。每轮最多四个附件，每个至多 4 MiB。临时聊天只使用内存。
- 普通会话绑定工作区后，`office.read` 按章节与码点翻页，`office.edit` 默认修改所选章节标题，XLSX 定位已有单元格。DOCX/PPTX 提供 `oldText` 时只替换所选章节或页内唯一匹配的正文，支持同一段落及表格单元格内跨文字样式匹配；未命中和多处命中均停止。替换文字沿用起始文字的样式，其他文字保留原样，回读核对后另存。XLSX 读取共享字符串、数值、布尔、公式和日期，按常用日期样式及工作簿的 1900/1904 日期系统还原日期。HTTP(S) 超链接作为文档元数据保留。PDF 可用 `pdf.generate` 生成，`pdf.render_pages` 从工作区每次渲染最多四页，返回页面图库与首张工具视觉图像。
- `vision.ocr` 的 `engine` 可选 auto、vlm 或 deepseek。auto 优先使用本轮可处理该输入的视觉模型。工具审批绑定输入 SHA、上传目的地和结果接收模型，再由本轮权限引擎核对出站正文摘要。每次识别生成单独的已核验文本产物。
- `workspace.edit` 接收不超过 4 MiB 的 UTF-8 或带 BOM 的 UTF-16 文件，用唯一原文或从 1 开始的闭区间行号生成条件草稿。`workspace.stat` 返回实际字节数与 SHA。自管文件的删除、改名和创建目录须本机确认。改名以同一数据库事务完成源和目的变更，整轮撤销遇到任一端版本冲突会跳过该对变更。第三方 SAF 另存根据目录创建标志协商，并核验新文件身份、祖先及空文件回读。
- `workspace.search` 支持大小写、受限正则、文件名或路径 glob，返回后续 fileOffset 与 lineOffset。正则限制模式长度、字符读取预算并禁用分组与反向引用。记忆可通过 `memory.search` 分页检索启用区块。记忆操作将可重建的 JSON 回执登记在卡片中。
- 日历查询每页三条，offset 指向下一组。事件支持描述、地点与日/周/月/年有限重复。引用归属对话和日历，进程重启后仍须对照系统记录。剪贴板只读取解锁前台可访问的单项文本或本地转换后的 HTML，最大 64 KiB，敏感标记仅允许当前进程自行写入且匹配原值的内容。
- 联系人姓名查询需系统读取权限与本机确认，每页最多十项。短信、邮件、拨号、计时器和网页由系统目标应用接管。操作回执仅确认已调起界面。

Gemini 的附件入口接受 WAV、MP3、Ogg、FLAC、M4A 和 AAC。设备从内存读取时长，按每秒 32 个音频 token 预估输入预算；请求用 `inlineData` 携带原始音频和 MIME 类型。
