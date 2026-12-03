# Noema · Room、临时对话与 SAF

**Phase 0.5 契约冻结 · Room v1 设计 · D1、D5 已批准。** 本规格定义“已写回”和“已撤销”的验收条件。工作区所有权、文件身份、内容哈希、版本和用户授权分别存储。对于不能提供原子条件写入的第三方目录，保留原件优先。

`SessionStore.Persistent` 与 `SessionStore.Ephemeral` 分别接受不同的会话类型。只有前者提供草稿发布、备份和撤销端口。自管提交、SAF 新副本和非原子覆盖分别返回 `CommitResult.Managed`、`SafCopy`、`SafOverwrite`。 [会话端口与凭据模式](../core-storage/src/main/kotlin/dev/noema/storage/SessionStore.kt) · [写回、备份与撤销类型](../core-storage/src/main/kotlin/dev/noema/storage/DraftWorkspacePort.kt)

## 1. 两套运行容器

在创建 turn 之前固化 `SessionMode=Persistent|Ephemeral`。普通容器按需打开 Room、草稿和产物仓。临时容器构造内存 Journal、内存草稿/产物仓和无磁盘缓存的网络适配器，不注入数据库、文件写端口或持久任务调度。即使同进程正打开普通库，临时轮不能取得其写句柄。两个容器的资源 ID 和导航解析域相互隔离。

| 路径 | 普通会话 | 临时会话的约束 |
|---|---|---|
| 消息、摘要、工具参数/结果、卡片、审批、审计 | 按下述 Schema 保存已允许的投影 | 只进 RAM。禁止 Room（含 WAL/SHM/FTS）、DataStore、SharedPreferences、WorkManager 输入、分析 SDK、崩溃附件及 Logcat 写入内容或关联 ID。 |
| 文件、图片、OOXML、Diff | 私有草稿，交付经条件写回或明确另存 | 全内存流、缩略图、解码和预览。禁 filesDir、cacheDir、磁盘图片缓存、POI 临时文件、FileProvider、分享/下载/导出。只有证实全链路内存运行的操作才开放。超预算提示缩小内容。 |
| 系统与第三方效果 | 每项按授权及回执执行 | 禁日历、剪贴板读写、系统分享、工作区工具、记忆区块、CUA 服务与投屏、MCP。模型只使用核验过的官方地址或已逐项授权的兼容配置。可只读使用已有配置和凭据。目录授权或配置改动在普通设置完成。 |
| UI、通知、输入与传输 | 普通轮可恢复页面、可用快捷回复 | 独立窗口启用 FLAG_SECURE，禁最近任务预览、内容捕获、自动填充、保存输入/导航参数到 Bundle、SavedStateHandle、rememberSaveable 和回退栈持久化。键盘请求不学习。前台通知只含常量文案/停止，无 RemoteInput、正文或持久业务 ID。网络禁磁盘 HTTP 缓存、body 日志、请求队列重放，OpenAI Responses 显式 store=false，不创建服务端会话对象。 |

临时模式约束 Noema 及其受控组件的本地持久化。页面显示当前请求将发往的 HTTPS origin，服务端按实际服务商的政策保留数据。应用不向系统输入法主动提交历史。切换模式创建空会话。退出及进程死亡取消 Job、释放引用、关闭流，敏感可变字节尽力清零。旋转只保留进程内 ViewModel。进程重建时读取普通模式发布的模型配置快照，旧版回滚日志数据库支持只读兼容，历史与仍在运行的任务都从空白开始。

**零落盘验证。** 在普通历史已存在和全新安装两种条件下，对提示、工具参数、图片/文件及模型片段植入不同标记。离线可控响应、旋转、后台、取消、强杀重启后，比较 Noema 的 databases（含 WAL/SHM）、files、cache、no_backup、shared_prefs、saved state、任务/通知载荷、日志和备份清单。再用测试构建的写入探针覆盖临时容器调用链及第三方临时文件创建，防止“写后删”逃过终态快照。不得以搜不到明文证明未写密文。重启后历史计数、最近项和临时凭据引用均无新增。

临时输入框的剪贴板端口不持有系统句柄。长按和右键菜单探测在读取系统剪贴板描述前取消。硬键盘剪切、复制、粘贴、无障碍对应动作及输入法的剪贴板菜单命令均被拦截，普通输入和文字选择保留。抓取系统剪贴板接口的读、写次数，并用独立标记核对系统剪贴板、重建界面和应用目录。测试还须在普通输入框触发实际读写以验证计数探针有效。系统键盘自身提供的输入能力受系统及该输入法控制，Noema 请求关闭输入学习和全屏提取界面。

## 2. Room 数据字典

应用首次进入普通对话时创建「我的工作区」。用户可以从工作区胶囊选择或新建自管项目。绑定与免逐次确认偏好保存在 Room 的 `conversation_workspace` 表中。升级后仅导入能匹配现有对话和自管工作区的旧设置。Home 的待绑定选择在第一轮成功登记时转为对话绑定。切换、解绑或调整确认开关后，旧绑定授权失效。

外部 SAF 目录的首次选择绑定原页面和会话。页面可见且普通轮登记成功时，在 Room 保存目录 ID 与授权代际，后续从同一对话可复用。执行时核对当前绑定、系统 URI 权限与目录代际。解绑和重新授权使旧绑定失效。外部目录的审批始终按动作处理。

Room v9 在 v8 上前向迁移。抽屉按最后活动时间和会话 ID 作游标，每页 32 条。打开对话后直接读消息正文和最新卡片，按事件种类索引取步骤、计时和公开摘要。完整事件序列在打开轮次审计时读取。正文首个 token 直接显示，后续 UI 更新按 40 毫秒合并。持久化流式文本按约 500 毫秒合并，并在摘要、工具、结束和中断前刷入 Journal。每批正文、事件和水位在同一事务提交。

新图像先写内容寻址的私有 blob 并验证 SHA，再把 `turn_image_blob` 引用和轮次一并登记。旧 `turn_image` 继续分段读取。删除对话后，`StorageGc` 在与发布者互斥的窗口内移除无引用的 blob、文件操作草稿目录和已核验导出。自管项目删除后保留历史账本，当前文件与会话绑定随之移除。确认中或效果未知的文件操作须先完成对账。

迁移会回填对话标题、消息正文、记忆标题及内容、产物名四组 FTS4 索引，后续增删改由 SQLite 触发器同步。DAO 通过绑定参数执行 MATCH 和字面子串检索，过滤已归档会话，按稳定业务 ID 分页。FTS 使用自己的 docid，正文在完成或中断后建立索引。

普通模型配置修改前先撤销旧只读快照，Room 提交后原子发布不含密钥的启用配置。临时模式只读该快照。旧版 WAL 库可在升级后首次打开普通模式时建立快照。

ID 默认为应用生成的 TEXT UUID，枚举存稳定 TEXT，毫秒/字节数/序号存 INTEGER，结构化公开数据用带版本的 UTF-8 JSON。`?` 允许 NULL。每个 `…Id` 指向相应父表，外部 provider/document/calendar ID 作为不透明字符串单独标识。时间用 UTC，展示时再转换。以下表仅接收普通轮。

| 表与主键 | 主要字段、唯一性及用途 |
|---|---|
| conversation(conversationId) | createdAt, lastActiveAt, title, archivedAt?。索引 lastActiveAt 供 Drawer 分页。 |
| turn(turnId) | conversationId, ordinal, createdAt, userIntentRef, profileId, profileVersion, effortPermille, workspaceId?, memorySnapshotId?。内存中的记忆请求快照以 SHA-256 标识。UNIQUE(conversationId,ordinal)。 |
| run(runId) | turnId UNIQUE, state, reason?, resumePhase?, attempt, epoch, lastSeq, checkpointJson, startedAt, endedAt?。检查点仅含可公开续跑事实、未完成 call/op ID 和已核验回执。 |
| run_event(runId,seq) | 复合 PK。kind, occurredAt, safeDataJson, callId?。状态转换、快照和 seq 同事务。索引 (runId,kind,seq)。 |
| message(messageId) / context_summary(summaryId) | message 存 turnId, ordinal, role, visibleBody, completionState。UNIQUE(turnId,ordinal)。摘要存 runId, sourceRange, text, estimatorVersion。不存原始私有推理。 |
| invocation(callId) / approval(approvalId) | 调用存 runId, skillId, revision, manifestDigest, argsDigest, sanitizedPlan, effectClass, state, attempt。审批存 runId, gate, callId?, requestId?, destinationOrigin?, sourceRefs?, requestBodyDigest?, targetFingerprint, epoch, decision, reason, createdAt, expiresAt, decidedAt?。普通工具审批必带 callId，模型出站审批必带 requestId。只记审批事实，不存可重放票据。 |
| workspace(workspaceId) | backendKind(Managed/SAF), treeUri? UNIQUE, authority?, rootDocumentId?, grantedFlags, grantState, capabilityClass, adapterVersion?, lastCheckedAt。SAF 标志与安全提交能力单独存。 |
| blob(sha256) | byteCount, relativeBlobKey, createdAt。键对应只读原始字节。由外键引用决定存活，后台只回收无引用且已过恢复屏障的 blob。 |
| artifact(artifactId) / card(cardId,revision) | 产物存 turnId, callId, blobHash?, logicalKind, mime, byteCount, sha256?, locationState, verification, opId?, previewRef?。工作区产物一并保存父源，含目录、文件 ID、已读版本 SHA 和模型输入引用。图表及画廊保存带类型索引。卡存 turnId, callId, major, minor, kind, payloadJson。由外键及 run.turnId 解析可信 runId 后校验信封，按最大 revision 渲染。 |
| batch(batchId) / file_op(opId) | 批次存 turnId, direction(Commit/Undo), state, createdAt, finishedAt?。file_op 存 turnId, workspaceId, ordinal, kind, locator, baseExists, baseVersion?, baseHash?, baseBlob?, proposedExists, proposedHash?, proposedBlob?, postVersion?, postHash?, commitState, undoState。UNIQUE(turnId,workspaceId,locator)。创建/删除也有明确存在位。 |
| saf_overwrite(backupId) | 每次审批尝试对应独立备份记录，关联普通轮 file_op。保存树 URI、提供方与文档身份、原件和候选 SHA、两次不同审批 ID、备份 SHA、授权 epoch 和提交及回读状态。Room 4→5 迁移保留旧备份，以同一 opId 建立新尝试时保留历史记录。 |
| batch_item(batchId,opId) | 复合 PK。ordinal, directionToken UNIQUE, state, expectedVersion?, returnedDocId?, returnedUri?, observedHash?, failureCode?, updatedAt。索引 (batchId,ordinal)。同一提交/撤销方向的重试复用其幂等 token。 |
| effect_receipt(receiptId) | runId, callId, opId?, kind, effectState, externalRef?, safeFactsJson, observedAt。UNIQUE(callId,kind,opId) 用于有 opId 的回执。无 opId 用条件唯一索引 (callId,kind) WHERE opId IS NULL。业务多对象由一份聚合回执或不同 callId 表示。 |
| node_snapshot(snapshotId) | turnId, callId, publicSummary, risk, createdAt, expiresAt?。只存白名单审计行/遮蔽计数，原始节点、原始截图、活跃句柄和像素不会入库。 |
| data_source(sourceId) / source_edge(derivedSourceId,parentSourceId) | 记录媒体、消息、摘要或工具投影的来源及所有权，依赖边为复合 PK。每个可出站对象保存 sourceId。摘要和衍生文件保留其全部父源。历史允许披露的 origin、范围与期限只保留审计事实，新请求重新求值。 |
| model_profile(profileId) / mcp_server(serverId) | 端点 origin、非秘密配置、能力版本、keyAliasRef、enabled。模型表的可空 `temporaryApproval` 仅记录精确配置身份的摘要。短时 session ID、认证头、API Key、活投屏凭据禁止落入这些表。 |
| memory_block(blockId) | 唯一 key、title、content、enabled、updatedAt。Room 7→8 自动迁移。新建与升级时各初始化两个空白区块。只有启用且非空的内容参加普通轮的有界上下文。 |
| document_head(workspaceId,objectId) / name_slot(workspaceId,parentId,nameKey) | 仅用于自管工作区。head 存 generation, exists, blobHash?, parentId, nameKey。slot 存 slotGeneration, occupantId?。名称按该后端公开的大小写/规范化规则唯一，空槽和墓碑保留代际以识别删除再新建。 |
| provider_receipt(directionToken) | 自管写后端的幂等回执。存 opId, expectedFingerprint, objectId, preGeneration, postGeneration, slotGeneration, postExists, postHash?。与 head/slot 的条件变更在同一事务完成。 |

主键、外键、NOT NULL、CHECK（存在位与哈希一致、非负尺寸、合法状态）、复合唯一索引均需迁移测试。普通预览索引含 assetId/galleryId 及其归属，访问时复核。用户删除历史时，先结束该轮并披露会失去撤销基线。有在途批次先对账。删除受保护账本前限制外键删除，清理顺序按依赖在事务内执行。不得因 schema 不匹配做破坏性重建。导出 Room schema，使用前版数据库做前向迁移与恢复测试。 [Room 迁移](https://developer.android.com/training/data-storage/room/migrating-db-versions)

## 3. SAF 授权、身份与能力

通过 ACTION_OPEN_DOCUMENT_TREE 由用户选择目录。从返回 Intent 取实际授予的 READ/WRITE 位，与请求位相交。只有授权可持久化才调用 takePersistableUriPermission，核对 persistedUriPermissions 后登记。未持久化的目录仅在实际 grant 有效期间可读。L2-3 显示只读、已授权、已撤回或须重选。重启、开始批次和操作前复核持久授权、目录身份、当次文档 flags 及实际打开结果。释放 grant 时作废待审批项，共用同一 grant 的引用清零后再 release。 [Android SAF 目录授权](https://developer.android.com/training/data-storage/shared/documents-files)

目标以 authority、已选根 documentId、父 documentId、目标 documentId（新建时为目标命名槽）标识。通过 DocumentsContract/受信 provider 的子关系查询确认根内归属。documentId 不作文件路径解析，显示名不作身份。多个树授权指向同一对象时合并底层资源锁。重命名可能返回新 URI，只有受信回执能更新绑定。无权确认归属、别名/移动后身份不明、离线或 provider 死亡均暂停。 [DocumentsContract](https://developer.android.com/reference/android/provider/DocumentsContract)

| capabilityClass | 可以给出的保证与 UI |
|---|---|
| ReadOnly | 读取及私有草稿/Diff。无写入、删除或撤销按钮。 |
| 通用 SAF（默认另存） | 可把已验证草稿**另存为用户明确选择的新文件**。AOSP 本机存储须同时匹配 `com.android.externalstorage.documents` authority、`com.android.externalstorage` 系统包身份及父目录 FLAG_DIR_SUPPORTS_CREATE。通过 DocumentsContract.createDocument 申请新文档，并验证回传的 documentId 属于同一父目录且与原件和已有身份不同。身份无法核验时保留草稿。 |
| ConditionalAtomic | 需要已验证的适配器。它把身份、命名槽、单调版本和存在性比较与发布/删除做成同一个不可分操作，支持稳定操作回执、幂等查询及读后核验。所有外部编辑路径都参与代际更新，不能存在绕开的可写 FD。首版只向应用自管工作区开放原子提交与自动撤销。 |

SAF 标准没有跨 provider 事务，也没有通用 compare-and-swap（CAS）。读 SHA 后直接打开原件截断、先删后改名、备份再覆盖、两次 rename 都会留出竞争窗口。AtomicFile 可用于应用独占的私有文件，不能给任意 content URI 加上版本比较能力。普通 SAF 即使看似本地磁盘也默认只给草稿和另存入口。 [DocumentsContract 的操作与能力](https://developer.android.com/reference/android/provider/DocumentsContract.Document) · [AtomicFile 的并发边界](https://developer.android.com/reference/android/util/AtomicFile)

D1 提供“应用自管工作区”。其内容只写入私有不可变 blob，所有修改（包括用户在该工作区的手工编辑）经过 head/slot 的版本提交。给外部查看器的文件描述符只读。L2-3 与用户通过 SAF 选入的外部目录分别标明存储来源。自管根的授权取自用户在应用内的工作区选择。workspace 的 treeUri、authority、rootDocumentId 对 Managed 为 NULL，对 SAF 三项必填。通用 SAF 不进入自管提交分支。

公开端口见 [DraftWorkspacePort.kt](../core-storage/src/main/kotlin/dev/noema/storage/DraftWorkspacePort.kt)。自管提交、SAF 新建和受控覆盖分开调用。任何 Unsupported、Conflict 或 Failed 都不能隐式升级成覆盖。内部存储负责按操作身份对账和写后回读。

表中的 baseVersion、postVersion、expectedVersion 均为版本化的 `VersionStamp(objectId?,objectGeneration?,parentId,nameKey,slotGeneration,exists)`。Kotlin 端口使用 ManagedVersion，非空 contentHash 表示对象存在，空文件仍有真实 SHA。自管后端在同一事务里校验整个戳与不可变 head 的哈希，成功时同时递增受影响的对象和槽位代际。新建前空槽的版本可表示，改名再改回也会使旧戳失效。

## 4. 草稿、哈希与原子发布

普通轮目录为 `filesDir/drafts/{turnId}/{opId}/`。路径片段只接受本地生成的 ID，显示文件名只作元数据。候选文件先在同一私有文件系统写临时件，计算原始字节 SHA-256 与长度、flush/fsync、关闭、原子改名，再发布引用。在支持的私有文件系统同步父目录元数据。长期撤销数据保存在 `filesDir/blobs/sha256/{前两位}/{完整哈希}` 的不可变 blob。校验通过后才能用 Room 引用。崩溃遗留的未引用临时件按恢复屏障回收。

1. **取基线。** ConditionalAtomic 在同一稳定快照取得 identity、generation、exists 与原始字节，读流计算 baseHash 并保存 baseBlob。若版本在读取期间变化就重取。新增记录经验证的“命名槽空闲”及槽位版本。ReadOnly/通用 SAF 只有读流时，记录本次读到的原始字节、哈希与时间，baseVersion=NULL，标记 ObservedBytes，可用于草稿和 Diff。另存必须选择经独立核验、允许创建新文件的目的地。只读根不能作为写入目标，ObservedBytes 不能用作原位 CAS 的依据。空文件有 SHA，缺席无 SHA。二进制、BOM、编码和换行均按原字节哈希。
2. **暂存或写入。** `workspace.draft` 只改私有候选，记录 proposedHash/proposedBlob。`workspace.write` 仅在会话绑定的自管根内创建或更新最多 128 KiB 的 UTF-8 文件，并从同一事务写入前像、版本和回执。重复改同一对象在本轮折叠为一个 base→final 操作。同轮建后删可折叠为 NoChange。文本在 L4-1 给旧/新行号、上下文和增删。识别不了编码则切二进制哈希视图。禁止靠重放 Diff 恢复原文。
3. **批次预检与确认。** 冻结 op 顺序、根、身份、base/proposed 哈希、代际与权限，生成 batch 及审批摘要。预检先列出已知冲突。确认后每项在锁内再次校验，按 ordinal 提交。本地锁仅协调 Noema 自己。每次调用 provider 前先在 Room 将对应 item 和 directionToken 置 Applying。
4. **条件发布。** Replace 用“当前代际/身份/baseHash 都吻合 → 发布 proposedBlob”。Create 用“原命名槽及槽代际吻合且仍为空 → 创建”。Delete 用“原对象与代际吻合 → 原子留下有代际的墓碑”。自管仓可先落不可变 blob，再在单个 SQLite 事务中条件更新逻辑 head、命名槽版本和 operation-token 回执，其中任一失败整项回滚。所有常规编辑也须经过同一提交入口。
5. **写后回读。** 以实际返回的 documentId/URI 打开已提交版本，重新算 SHA 和长度，或验证删除的墓碑及代际。只有验证与预期相符才记 AppliedVerified，保存 postVersion、postHash、实际身份与时间。Office 还须重开 OOXML 校验对象。若提交后外部又改过，登记“提交后已变化”和两份证据，不触发修正性覆盖。
6. **聚合。** 冲突、撤权或未知结果即停止继续分发，保留已完成项和未处理项，进入 Paused。重新取基线属于新意图，必须创建带原 opId 引用的新一轮、新 opId、新 directionToken 和新审批。旧操作及其回执保持不可变。同一 token 只重试完全相同的计划。原轮经用户明确接受跳过方可交付 Partial。未知结果先对账。每一项有独立原子边界，L4-2 报告已核验、跳过、未知、未执行各多少，不承诺跨目录多文件同时可见。

Full 的 Linux 工具记录本次选中工作区快照的 SHA-256。来宾命令成功退出后，自管文本按执行前基线有条件写回并纳入整轮撤销。SAF 的现有文件先比较基线，再暂存私有草稿。原件覆盖在显式入口完成两次确认。 [Linux 工作区回收](LINUX_VM_SPEC.md#agent-技能与回收)

另存分支用显式新文件意图，记录新身份后才写其内容。关闭后从新 URI 回读并比对 H1/H2。通用 provider 可能在写完前暴露该新副本，中断须标记 IncompleteCopy，展示其实际位置。若无法保证“仅删除还是自己版本的文件”，连清理半成品也交用户处理。原件不参与这条写入路径。无能力验证新身份则留在私有草稿。

### 通用 SAF 覆盖原文件（显式入口）

1. 普通轮在 L3-2 展开“更多 → 覆盖原文件”。第一张确认卡展示目录、原文件身份、初读原 SHA、候选 SHA，以及非原子竞争风险。第一次同意只允许重新读取与备份，不允许写外部文件。
2. 重新核对树/文档身份及读写 grant，流式读取原文件并计算 SHA-256。与第一张确认卡不符即返回冲突。先在 filesDir/drafts/{turnId}/{opId}/history/ 保存完整原件，关闭、重新打开核对 SHA，原子登记 backupId。失败保留原件。
3. 第二张确认卡展示已验证备份与两份 SHA。两张票据绑定会话、轮、opId、提供方、树 URI、目标文档与原件及候选 SHA。第二张再绑定已验证的备份标识和 SHA。授权 epoch 随重新选择、持久 grant 时间及标志变化、提供方更新或失权而变化。退出页面、窗口失焦、锁屏、遮挡触摸、拒绝、过期或重启会使对应票据失效。已备份时保留历史，未开写的同一草稿允许发起独立的新尝试。
4. 写前登记此次尝试，再核对当前原件 SHA。在 SAF 打开外部写句柄前复核目标身份、真实授权 epoch 并一次性消费两张票据。关闭后从实际 URI 回读，SHA 一致才返回 SafOverwritten。通用 provider 的最后一次比较与写入之间仍有竞争窗口。进入写入路径后，若 provider 抛出异常、被中断或回读结果不明，立即登记 EffectUnknown 并保留两张确认的审计标识及经核验的原件备份。后续由用户人工对账。
5. 整轮撤销只自动处理自管提交。SAF 覆盖列为 ManualRecovery，用户可另存备份。要原位恢复需以当前文件为新基线重新走全套确认、备份与回读。临时会话没有此入口。

## 5. 整轮撤销、恢复与外部编辑

用户在 L4-2 看清该轮范围后给本次 Undo 批准。只考虑本轮已证实提交的文件，按原提交顺序的逆序逐项处理。普通草稿可丢弃。日历、通知、系统分享、CUA、未知外部效果、另存副本和已获两次确认的 SAF 原件覆盖显示独立回执/人工处理。按钮写“撤销本轮文件”，并列出这些例外。

| 原操作 | 同一原子动作中必须验证 | 撤销效果 |
|---|---|---|
| Replace | 当前身份、命名绑定、generation、SHA 全部等于本轮 post。baseBlob 哈希自检成功 | 条件恢复 baseBlob 原字节，生成新代际。回读等于 baseHash 才记 Undone。 |
| Create | 目标仍是本轮新建身份，命名绑定、post 代际与 SHA 都一致 | 条件删除，回读验证墓碑/缺席。已被改名、移动、重建或编辑均保留。 |
| Delete | 本轮墓碑代际仍在、目标命名槽仍空且未被复用，baseBlob 可用 | 条件恢复约定身份/绑定及原 bytes 并回读。原名被占用则跳过，不重命名覆盖。 |

哈希不同、同哈希但代际不同（包括改后改回）、身份不明、授权撤回、provider 不再支持 CAS 或快照缺失，分别记 SkippedExternalChange / SkippedIdentity / SkippedNoAccess / SkippedUnsupported / MissingBaseline。不得将内容相同的陌生文件认作本轮文件。务必把条件检查和写/删合为 provider 的一次提交，即使竞争编辑发生在预检和提交之间也保留外部版本。撤销过程中其他项仍能安全继续，未知的在途动作停止并对账。

| 重启或重试时的事实 | 恢复动作 |
|---|---|
| 草稿已落盘、Room 还没登记 | 仅回收无引用孤儿。无外部写入。 |
| item=Applying/Undoing，provider 持有该 directionToken 的成功证明 | 按返回身份和代际回读，补记结果。若版本已变记“提交后已变化”。 |
| provider 明确证明该 token 未提交 | 回安全检查点，重做当前前置条件与必要审批。只在支持同 token 幂等时重发。 |
| 只有当前字节相似、网络超时或 provider 无法证明执行归属 | EffectUnknown，保存证据并暂停。仅凭哈希或超时不得自动覆盖、删文件或再次写。 |
| 已是 AppliedVerified/Undone | 幂等返回既有回执。新一轮修改拥有新的 opId 和版本，禁止沿用旧票据。 |

恢复器先跑再做垃圾回收。只要未终结的批次、可撤销的历史或被引用的产物仍持有 blob，就禁止清除。空间不足时先停止产生新草稿，提示用户选择要放弃撤销能力的历史，不能偷偷丢基线。

## 6. 验收向量

| 场景 | 必须观测到的结果 |
|---|---|
| 三个文件已提交，用户手改中间一个后整轮撤销 | 两项逐字节恢复，中间一项保留并列出冲突。 |
| 用户在预检后、CAS 前写入，或改后改回同一 SHA | CAS 失败。外部最后版本保留。旧撤销不能回滚后续轮。 |
| 删除后同名新建、改名后新 URI、空文件与不存在 | 以身份/代际判断，不按路径或空 SHA 推断。 |
| 通用可写云目录、目标缺少 CAS | 默认草稿与另存。只有用户显式选“覆盖原文件”才进入两次确认。任一确认缺失、哈希变化或原件备份回读失败，打开写句柄次数必须为零。 |
| 第一次确认后退出或撤回树授权，随后重新授权 | 旧确认不能打开原件写句柄。发起新的审批流程后，两次尝试的备份可以分别按 backupId 查询。 |
| 在每个私有写入、Room 事务、provider 提交及回读边界强杀 | 对账后无重复效果，无成功证据的项保持未知。关闭重开后还能审计。 |
| 授权被撤、磁盘写满、二进制、CRLF、并发两轮、WPS 另存 | 自管提交保持原子。通用 SAF 在打开写句柄后中断必须登记结果未知并保留原件备份。可恢复项按原 bytes 核验。SHA 差异准确可见。 |

应用设置 allowBackup=false、fullBackupContent=false。Android 12+ 的 dataExtractionRules 分别排除云备份和设备迁移中的应用数据。密文只在 noBackupFilesDir，Room 不接收 API Key、签名推理块、活审批票据或投屏授权数据。 [Android 备份规则](https://developer.android.com/identity/data/autobackup) · [应用备份排除范围](../app/src/main/res/xml/data_extraction_rules.xml) · [凭据模式与密钥生命周期](ARCHITECTURE.md)
