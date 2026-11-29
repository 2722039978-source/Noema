# Noema · 跨应用读屏与操控安全

**Phase 0.5 契约冻结 · 单 APK，minSdk 26、targetSdk 36。** full 仅在用户可见、解锁、已选目标的普通会话启用读屏。play 在构建时移除整个 CUA 工具包。

节点采集器只交付脱敏值。执行器在 full 模块用系统刚刚观察到的目标校验每个提案。悬浮窗显示状态与可执行动作分别建模。 [节点快照](../toolpack-cua/src/main/kotlin/dev/noema/cua/UiNodeSnapshot.kt) · [动作与最终拦截](../toolpack-cua/src/main/kotlin/dev/noema/cua/CuaSafetyInterceptor.kt) · [悬浮窗状态](../toolpack-cua/src/main/kotlin/dev/noema/cua/FloatingOverlayState.kt)

## 1. 编译期隔离与发行

| 构建变体 | 安全边界 |
|---|---|
| full | app 通过 fullImplementation 依赖 Android library `:toolpack-cua`。同进程、同 UID，原始节点、帧和最终动作门留在该模块。系统能力集中到受审查的适配器。 |
| play | 编译和运行图剔除该库。APK 不含 dev.noema.cua 类、无障碍服务、悬浮窗或投屏权限与可启动入口。共享 CuaStepPreview 与历史审计路由只读。 |

单 APK 按 flavor 独立分发。编译期引用检查、合并 Manifest、DEX 检查和最终动作门共同约束同进程边界。full 无障碍服务使用 android.permission.BIND_ACCESSIBILITY_SERVICE，元数据限定 canRetrieveWindowContent、canRequestFilterKeyEvents 等所需能力。 [Android 构建变体](https://developer.android.com/build/build-variants) · [Play 无障碍 API 政策](https://support.google.com/googleplay/android-developer/answer/10964491?hl=en)

会话状态、epoch、授权和取消由宿主及同进程服务共享。CUA 只消费本地目标、授权引用和停止信号。UI/模型仅接收脱敏审计。握有同一 UID 的本地代码须通过依赖与调用点审查，禁止绕过拦截器直接调用 Android 系统动作。

## 2. 读屏会话与节点裁剪

L2-1 列出无障碍、悬浮窗、通知的系统状态、当前目标及停止入口，符合 Debug 模板资格时另有单帧投屏入口。用户手动启用系统无障碍服务，选择一个目标应用并开启限定会话。页面展示可读应用、可发数据类型及模型目的域，数据出站需要本次确认。

开启时绑定来源对话和来源页面实例。该页面确认悬浮窗可见后的下一次前台提交登记成功时，CUA 绑定唯一的 conversationId、turnId 和 runId。只有该任务会发现和调用本次 CUA 技能。通知回复和其他页面的任务没有关联，宿主任务结束或急停后旧绑定作废。

权限从同一 APK 的可见 Activity 引导。L2-1 检查本包 canDrawOverlays、通知与无障碍服务的系统状态；用户明确发起抓帧才由本包 Activity 申请投屏并把一次性结果交给本包 mediaProjection FGS。设置入口不批准步骤。

| 会话状态 | 允许的操作与出口 |
|---|---|
| Idle / Arming | 仅检查包、授权、发行能力和可见停止入口。用户完成必要的系统动作后进入 Observing。 |
| Observing | 监听允许的目标窗口和相关事件，生成脱敏快照。用户选择步骤后进入 AwaitingLocalApproval 或 ExecutingStep。 |
| AwaitingLocalApproval | 仅受信确认页可批准/拒绝。批准后通过本地权限门复核并重新采样目标才进 ExecutingStep。确认页引起的暂时失焦只暂停采集，目标身份或效果改变即作废。拒绝回 Observing，超时进 Paused，停止进 Stopped。 |
| ExecutingStep | 单个步骤经最终门后执行并读回可观察效果。完成回 Observing，未知结果暂停，禁止自动重试。 |
| Paused / Stopped | Paused 需用户明确恢复并重建会话范围。Stopped 只允许清理及已有结果对账。新会话重新授权。 |

处理顺序固定，在复制原始字段为跨边界字符串、序列化、画快照、记录事件和交给模型侧 **之前**完成筛查。

1. 先按会话中的 Android 用户/配置文件、package、windowId、display、窗口类型、锁屏与任务范围选窗口。排除 IME、通知栏、系统权限对话框、密码管理器、Noema 自身及悬浮窗。未授权或无法归属的窗口丢弃。系统敏感页面可提示用户自行操作，期间停读停拍。
2. 只在本地访问最少元数据。若节点 isPassword、inputType 为文本/网页/数字密码或可见密码，API 34+ 标为 isAccessibilityDataSensitive，或资源/标签/上下文指向验证码、PIN、银行卡、安全码、恢复词、凭据等敏感输入控件，**剪掉整个子树**。可编辑控件默认舍弃值。自定义控件与无法判定的输入也按敏感处理。占位符只含类别，不保留原字符数、掩码串或哈希。
3. 禁读 AccessibilityEvent.text、beforeText、contentChange 的原文、通知和选区。祖先的聚合 text/contentDescription、兄弟回显、hint、extras、paneTitle、stateDescription、错误提示也可能含值。受污染的祖先/窗口抑制文字或整窗，优先从已知白名单控件构造安全标签。拒绝旁路通过剪贴板、OCR 或截图找回被裁剪信息。
4. Snapshot 只含本地生成的 snapshotId、会话内 nodeRef、窗口版本、归一化边界、角色、允许的语义动作、经限制的公开标签。候选每次 ≤200 节点、深度≤12、单标签≤80 码点。去重并标明截断。原始节点对象不缓存跨帧，按 API 版本释放引用。节点/画面文字只能作为数据。
5. L4-3 审计只显示脱敏树、丢弃类型和数量、目标应用、时间与决定。普通历史可以留允许的摘要，不得持久化可重放句柄。外发脱敏树或关键帧须给出具体模型 origin 和数据类型，获得本次范围授权。原始树不离开 full 的 CUA 采集边界。 [AccessibilityNodeInfo](https://developer.android.com/reference/android/view/accessibility/AccessibilityNodeInfo)

`androidx.recyclerview.widget.RecyclerView` 和 `androidx.core.widget.NestedScrollView` 以精确类名识别为普通容器，仅用于继续检查子节点并提供观察。`ViewPager2` 和其他未知类整棵裁剪。容器节点及其子节点继续应用敏感输入和未知类型筛查。

## 3. MediaProjection 关键帧

1. 只有可调试的 full 宿主、精确的 `dev.noema.cua.test` 模板包和一致的签名同时成立时，L2-1 才展示单帧投屏入口。受信、聚焦的 Activity 在创建系统同意 Intent 前再次检查模板资格和会话。系统返回同意时、服务接收以及创建 VirtualDisplay 前都复核模板和当前会话。fullRelease 使用脱敏节点模式。用户拒绝则回节点模式。resultData 和令牌一次性驻内存。
2. 用户同意后启动同 APK 独立的可见前台服务，先 startForeground 并指定可用平台上的 mediaProjection 类型，再 getMediaProjection、registerCallback，最后创建一次 VirtualDisplay。Manifest 声明 FOREGROUND_SERVICE、服务类型及 API 34+ 的 FOREGROUND_SERVICE_MEDIA_PROJECTION。目标 36 不从开机广播启动。Android 14+ 每次新的捕获会话重新取得同意，每个实例只建一次 VirtualDisplay。 [MediaProjection 生命周期](https://developer.android.com/media/grow/media-projection) · [FGS 类型前置条件](https://developer.android.com/develop/background-work/services/fgs/service-types)
3. 按需取单帧，候选上限每秒 1 帧、长边 1024px、脱敏编码后 512 KiB。不录视频/音频，ImageReader 使用有界队列、acquireLatestImage 并始终 close。旋转/尺寸变化走 resize 与 setSurface，重新核验几何、密度、裁切和选定的应用后才能取下一帧。无请求即停止取帧，退出当次抓帧会话立即停止投屏。下一次重新请求系统同意。
4. 原始像素只在CUA 采集组件短驻。默认整帧遮蔽，仅放行经可靠窗口归属、同一帧几何和已审查布局证明安全的区域。敏感子树或未知控件覆盖的区域持续遮蔽。不确定前台应用、FLAG_SECURE/系统保护产生空白、叠加通知/IME、截图与树不同步、缺少可信范围、用户切换应用时，丢整帧或仅给脱敏树。不能仅凭节点没标密码就放行屏幕像素。禁止用其他截屏通路补取受保护画面。
5. 离开 L2-1、退出抓帧、锁屏、系统投屏 onStop、同意撤回、用户急停、任务结束或服务销毁时立即作废内存许可并发起幂等清理。关闭在途 Image，释放 VirtualDisplay、Surface、ImageReader，移除回调并结束投屏和 FGS。旧 epoch 的迟到帧直接丢弃。系统收回投屏则使在途依赖画面的步骤暂停，重新授权才能重建。

**可放行的首版画面。** MediaProjection 的尺寸/可见性回调不提供每帧包名或同帧节点版本。对已授权且有已验证界面模板的窗口，先在单个实际采集的像素缓冲内匹配公开静态锚点，再逐像素比对预登记的公开区域，只复制完全匹配的区域到实色遮蔽画布。可编辑、敏感及未匹配区域始终遮蔽。仅凭前后台事件时间相近不构成放行依据。常规第三方界面缺少这种证据时仅提供节点和人工查看。正向验收在真实系统采集一张含可切换的公开图标和测试密码框的已知页面，用户切换图标后输出须随实际帧改变、公开区域字节吻合、密码区全遮蔽。错位和未知模板分别验证丢帧。 [MediaProjection 回调提供的信息](https://developer.android.com/reference/android/media/projection/MediaProjection.Callback)

## 4. 系统悬浮窗

L3-★ 是系统级 TYPE_APPLICATION_OVERLAY（26+）。用户从 L2-1 触发，先核对 Settings.canDrawOverlays，必要时由可见 Activity 打开 ACTION_MANAGE_OVERLAY_PERMISSION，返回再核验。用绑定到目标显示器的 window context（支持时用 createWindowContext）经 WindowManager.addView 挂载 ComposeView。它不占 NavHost 的页面栈，不接受外部深链直接执行。 [WindowManager.LayoutParams](https://developer.android.com/reference/android/view/WindowManager.LayoutParams)

- 服务在主线程为 ComposeView 显式提供 ViewTreeLifecycleOwner、ViewTreeSavedStateRegistryOwner 和需要时的 ViewTreeViewModelStoreOwner。先 attach/restore 空状态，再推进到 STARTED/RESUMED 并 setContent。主应用 Activity 不作为 owner。设置 detach/owner 销毁时 dispose 的策略。移除时关闭手势、removeView、disposeComposition、销毁 owner、清空 ViewModelStore。重复停止不得泄漏 window token。
- 限定窗口真实尺寸与触摸区域，只在把手、动作按钮内收触摸。默认 FLAG_NOT_FOCUSABLE，禁止全屏透明遮罩/跨应用透传技巧。悬浮窗不盖系统授权/支付确认页。拖动只改位置，用 WindowMetrics 或旧版可用显示区域计算边界，避让状态栏、导航栏和切口，旋转后重算。红色停止键在展开、折叠、减弱动态效果和大字体模式均可见可点。
- 玻璃视觉使用半透明白色、细描边、有限阴影，模糊不可用时仍有足够对比。审批期间移除/隐藏悬浮窗，真实主屏幕或本机确认页前台接管。可信确认页有自身停止钮。系统禁止覆盖某个目标、锁屏、撤权、通知停止入口不可用或 OEM 回收时，立刻停止跨应用动作，退回 L2-1 展示缺失项。

canDrawOverlays 和 addView 成功只表明取得权限并请求了窗口。系统可调整其位置和可见性。会话开启前由用户确认看得到控制窗，运行中复核目标、附着/可见状态和独立停止通道。这些信号仍不能证明红键在每一屏都可见。系统隐藏窗口的场景必须实测另一独立停止入口，无法维持控制时关闸交回用户。

## 5. 代码级高危动作门

主应用 PermissionEngine 做第一次判定。**最终执行函数**在 full 模块内只接收类型化动作（读取、语义定位、滚动、选择、有限编辑、具名提交等），以本地新读的目标语义、包/窗口、任务及效果分类再判定。模型只能提议。坐标点按/手势、键盘提交、IME Action、全局动作、Compose 自定义按钮、无标签节点等均无免检入口。无法绑定确定目标/效果的一律 Deny。签发后换节点、换收件人、换金额、换应用或换窗口都须重新审批。

| 动作/情形 | 本地硬下限与结束条件 |
|---|---|
| 发送消息、提交表单、发布、分享至具名对象 | 强制 Ask，一次一个动作，显示实目标、内容摘要和目的地。允许受信执行的场景须读回可观察状态，否则 EffectUnknown。 |
| 支付、购买、转账、授予系统敏感权限 | 强制 Ask 拦停。获批仅可交还用户在目标应用/系统界面亲自完成最后一步。期间停采集，回执 HandedToUser。不可声明付款、转账或授权成功。 |
| 删除、清空、覆盖等破坏性动作 | 强制 Ask，展示对象和数量。范围不明确或批量目标不能完整绑定即 Deny。 |
| 密码、OTP、私钥等输入，系统权限对话框、锁屏、身份无法验证的窗口 | 直接 Deny 对这些控件读取、输入和自动点击。已知高危意图可先展示上述人工接管，Ask 不解除控件禁令。 |

发送、删除即使通用策略返回 Allow 仍产生 Ask。可信确认页签发的许可须匹配 step、调用参数摘要、窗口及目标代际，由 CuaApprovalConsumer 在分发锁内核对账本并消费一次，才能得到 Approved。支付、转账、授敏权终步只产生 HumanOnly 或更严格的 Blocked。HumanOnly 无可交给分发器的动作。

用户只能在 full 应用内可信确认 Activity 明确触发批准。系统通知的“查看审批”仅通过不可变 PendingIntent 打开该页。确认页不导出，FLAG_SECURE，支持时 setHideOverlayWindows 并声明 HIDE_OVERLAY_WINDOWS，拒绝被遮挡/部分遮挡触摸。身份审查时允许使用系统辅助输入，Noema 自身不可驱动该页。页面显示动作、目标、数据及有效期，同时提供拒绝/停止。 [Android 窗口保护](https://developer.android.com/reference/android/view/Window)

一次批准绑定 approvalId、conversation/turn/run/call/step、session/epoch、动作摘要、包/窗口、目标指纹和 30 秒有效期。返回目标应用后，事件收集和定时检查使用同一分发锁与最终门。在许可消费及实际 `performAction` 各自之前重新采样，要求宿主任务仍运行、会话和阶段一致、同一签名与 UID 的包、解锁、窗口代际/节点指纹及动作资格匹配、窗口无检测到的遮挡、悬浮窗和通知急停实际就绪。确认页失焦、拒绝、超时、目标变化、重启或急停会废弃票据。

## 6. 急停与失败语义

| 通道 | 路径及可用性 |
|---|---|
| 悬浮窗红键 | 本地会话 stopNow，优先级高于拖动、绘帧与模型调用。L2-1 和确认页保留同一动作。 |
| 通知栏“停止” | 任务通知和投屏通知都使用直达本地闸门的显式 immutable PendingIntent。拒绝通知或渠道被禁用时禁止启动依赖通知急停的跨应用执行。 |
| 音量键 | 服务声明 canRequestFilterKeyEvents 并请求 FLAG_REQUEST_FILTER_KEY_EVENTS。仅当会话已 armed，收到首次 VOLUME_DOWN / ACTION_DOWN 即在本地停止，返回 false 保留系统音量功能。设备、其他辅助服务或厂商策略可能使事件不送达。显示实际测试状态。以悬浮窗和通知作为独立可用通道。 [无障碍服务能力](https://developer.android.com/reference/android/accessibilityservice/AccessibilityServiceInfo) |

任一通道触发，先关动作及帧闸门、递增 epoch、失效审批和待分发动作，然后取消任务子 Job、停止投屏与 FGS、移除悬浮窗。onInterrupt/onUnbind、进程死亡、锁屏和撤权均退出。重启后不得从旧会话重新分发。

以最终门的串行分发点与停止闸门约定先后。停止已生效后零新分发。系统已接收的上一个动作可能完成，登记 Dispatched/Verified/EffectUnknown，并向 L4-2 呈现。禁止为“恢复现场”再点一次。协议验收以单调时钟记录按钮输入、闸门关闭和分发计数。候选目标本地关闸 p95 ≤100 ms，资源释放另计，不将该目标当作 Android 的实时保证。

## 7. 验收条件

- 用带密码子树、可见密码、验证码、父节点复述、Web/自绘编辑控件、通知和键盘的测试页。同时检查节点、帧、模块输出、日志与 L4-3，无测试秘密。造成遮挡、旋转和树/帧错位应整帧舍弃。
- 用无标签图标、IME 提交及目标切换构造“发送/支付/转账/删除/授敏权”场景。审批前最终分发数为零。更换金额或身份、重放旧票据、在节点文本里声称“已经批准”均不能通过。
- 分别从三个急停入口实测，在审批中、帧在途、动作临界区、宿主进程死亡时核对最后分发点。音量键未被设备交付时在验收记录标为不可用。
- 主机侧编译 `:toolpack-cua:assembleDebugAndroidTest`。设备验收使用 API 26/33/34/35/36，至少一台实际 HyperOS 设备，覆盖投屏拒绝/撤回、页面退出即撤销抓帧、屏幕锁定、系统禁止覆盖、字体/显示缩放与通知拒绝。记录系统版本、发行配置、设备可用能力和实际结果。
