# Noema · 跨应用读屏与操控安全

**v0.1.6 · 单 APK，minSdk 26、targetSdk 36。** Full 的操作范围由用户从前台普通对话选定，绑定解锁设备上的一个目标应用和一个对话。Play 在构建时移除整个 CUA 工具包。

节点采集器只交付脱敏值。执行器在 full 模块用系统刚刚观察到的目标校验每个提案。悬浮窗显示状态与可执行动作分别建模。 [节点快照](../toolpack-cua/src/main/kotlin/dev/noema/cua/UiNodeSnapshot.kt) · [动作与最终拦截](../toolpack-cua/src/main/kotlin/dev/noema/cua/CuaSafetyInterceptor.kt) · [悬浮窗状态](../toolpack-cua/src/main/kotlin/dev/noema/cua/FloatingOverlayState.kt)

## 1. 编译期隔离与发行

| 构建变体 | 安全边界 |
|---|---|
| full | app 通过 fullImplementation 依赖 Android library `:toolpack-cua`。同进程、同 UID，原始节点、帧和最终动作门留在该模块。系统能力集中到受审查的适配器。 |
| play | 编译和运行图剔除该库。APK 不含 dev.noema.cua 类、无障碍服务、悬浮窗或投屏权限与可启动入口。共享 CuaStepPreview 与历史审计路由只读。 |

单 APK 按 flavor 独立分发。编译与运行依赖、合并 Manifest、DEX、R8 映射及最终动作门共同约束同进程边界。Full 无障碍服务使用 `android.permission.BIND_ACCESSIBILITY_SERVICE`，通过元数据声明读取窗口、分发手势和接收急停按键所需能力。 [Android 构建变体](https://developer.android.com/build/build-variants) · [AccessibilityService](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService) · [Play 无障碍 API 政策](https://support.google.com/googleplay/android-developer/answer/10964491?hl=en)

会话状态、epoch、授权和取消由宿主及同进程服务共享。CUA 只消费本地目标、授权引用和停止信号。UI/模型仅接收脱敏审计。握有同一 UID 的本地代码须通过依赖与调用点审查，禁止绕过拦截器直接调用 Android 系统动作。

## 2. 读屏会话与节点裁剪

L2-1 列出无障碍、悬浮窗、通知的系统状态、当前目标及停止入口，符合 Debug 模板资格时另有单帧投屏入口。用户手动启用系统无障碍服务，在 Noema 选择目标应用和限定会话。页面展示获准读取的应用、披露的数据类型及模型目的域。该任务可在已选应用中执行普通步骤，并向本次授权的模型目的域披露脱敏快照。每次出站复查任务范围和来源绑定。

开启时绑定来源对话和来源页面。确认悬浮窗可见后的首次前台提交登记 conversationId、turnId 和 runId。同一对话的后续前台提交可在活跃会话中绑定当前轮次和所选模型。旧轮请求失效。急停、关闭悬浮窗、重新选择目标、撤权和人工接管都会关停分发。

L2-1 从当前 APK 的可见 Activity 引导悬浮窗、通知与无障碍授权。正常截屏使用无障碍服务能力。旧 Debug 投屏模板仍需在抓帧时取得系统同意。

| 会话状态 | 允许的操作与出口 |
|---|---|
| Idle / Arming | 仅检查包、授权、发行能力和可见停止入口。用户完成必要的系统动作后进入 Observing。 |
| Observing | 等待本轮发起应用启动或观察，取得目标窗口后从系统实时采集脱敏快照。普通步骤经最终门进入 ExecutingStep。 |
| Executing | 单个步骤经最终门后分发。手势、输入和系统动作送达后自动观察当前界面。未知效果进入暂停对账。 |
| HandedOff | 撤销本轮 CUA 动作范围，在悬浮窗提示用户于目标应用手动完成。已取得的脱敏结果仍可用于本轮答复。 |
| Completed | 关停自动操控，保留完成提示和返回 Noema 入口。 |
| Paused / Stopped | Paused 需用户明确恢复并重建会话范围。Stopped 只允许清理及已有结果对账。新会话重新授权。 |

处理顺序固定，在复制原始字段为跨边界字符串、序列化、画快照、记录事件和交给模型侧 **之前**完成筛查。

1. 先按会话中的 Android 用户/配置文件、包名、窗口 ID、显示器、锁屏与任务范围选窗口。禁止观察银行、密码管理器、通知栏、系统权限对话框、Noema 自身及悬浮窗。`TYPE_INPUT_METHOD` 窗口本身始终跳过。输入法出现时可以观察仍然可见的目标应用，屏幕手势继续按实际遮挡复核。
2. 先读取用于分类的元数据，如密码标志、输入类型、资源 ID、系统敏感标志和控件状态。`isPassword`、API 34+ 的 `isAccessibilityDataSensitive`、密码/PIN/验证码/卡号/CVV/私钥等敏感输入以及无法判定安全的控件，均在访问公开字段之前裁掉整枝。普通编辑框可提供角色、边界、安全提示和编辑能力，已填内容留在目标应用。占位符只保留类别。
   数字编辑框只放行数量、年份、邮编等明确低风险资源 ID，电话输入、分格验证码和未知数字用途先裁整枝。地址栏输入须展示完整 HTTP(S) URL，由本机用户逐次确认。
3. 按可见性和公开语义识别按钮、文本、编辑框和滚动容器，适用于公开语义可识别的原生与自定义控件，包括 Compose、WebView 和 Flutter。事件原文、通知、选区、extras、paneTitle、stateDescription 等不进入快照。容器聚合标签及敏感分支附近的可疑回显按本地裁剪规则抑制。
4. 脱敏快照提供本地 `snapshotId`、窗口版本、当前帧内短编号、角色、受限的公开文本/描述、可点击/滚动/编辑状态和屏幕像素边界。每帧最多 120 个快照节点，单标签最多 80 个码点，深度与工具返回长度也有上限。截断可见。原始节点对象按 API 版本释放。节点文案按数据处理。
5. L4-3 审计只显示脱敏树、丢弃类型和数量、目标应用、时间与决定。普通历史可以留允许的摘要，不得持久化可重放句柄。外发脱敏树或关键帧须给出具体模型 origin 和数据类型，获得本次范围授权。原始树不离开 full 的 CUA 采集边界。 [AccessibilityNodeInfo](https://developer.android.com/reference/android/view/accessibility/AccessibilityNodeInfo)

## 3. 截屏与旧版 Debug 投屏

Full 在 Android 11+ 用 `AccessibilityService.takeScreenshot` 采集默认显示器。采集前后核对目标窗口、当前授权和画面遮蔽范围。敏感内容、受保护包或人工终步页面均禁止截屏。普通 TextView 标题及可点击容器的本地描述参与支付、转账、授敏权和销户终步判断；容器描述不进入快照。Android 11–13 的完整目标窗口画面需要通过窗口归属和节点树复核。系统栏、输入法、悬浮窗、未知区域及可编辑输入值保留遮蔽。Android 14+ 可能从服务可见的树里移除敏感节点，画面仅保留已核验的公开控件区域。可安全使用的画面转为长边不超过 1080 px、最多 180,000 字节的 JPEG。截屏请求至少间隔 1,100 ms，遇到系统节流会短暂等待再试。API 26–29 提供节点树。JPEG 仅在当前轮内存中保留最新一帧。 [Android 截屏接口](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService#takeScreenshot(int,%20java.util.concurrent.Executor,%20android.accessibilityservice.AccessibilityService.TakeScreenshotCallback)) · [Android 节点敏感性](https://developer.android.com/reference/androidx/core/view/accessibility/AccessibilityNodeInfoCompat#setAccessibilityDataSensitive(boolean))

1. 只有可调试的 full 宿主、精确的 `dev.noema.cua.test` 模板包和一致的签名同时成立时，L2-1 才展示旧版单帧投屏入口。创建系统同意 Intent、处理同意结果和创建 VirtualDisplay 前均复核模板和当前会话。resultData 和令牌一次性驻内存。
2. 用户同意后启动同 APK 独立的可见前台服务，先 startForeground 并指定可用平台上的 mediaProjection 类型，再 getMediaProjection、registerCallback，最后创建一次 VirtualDisplay。Manifest 声明 FOREGROUND_SERVICE、服务类型及 API 34+ 的 FOREGROUND_SERVICE_MEDIA_PROJECTION。目标 36 不从开机广播启动。Android 14+ 每次新的捕获会话重新取得同意，每个实例只建一次 VirtualDisplay。 [MediaProjection 生命周期](https://developer.android.com/media/grow/media-projection) · [FGS 类型前置条件](https://developer.android.com/develop/background-work/services/fgs/service-types)
3. 按需取单帧，候选上限每秒 1 帧、长边 1024px、脱敏编码后 512 KiB。不录视频/音频，ImageReader 使用有界队列、acquireLatestImage 并始终 close。旋转/尺寸变化走 resize 与 setSurface，重新核验几何、密度、裁切和选定的应用后才能取下一帧。无请求即停止取帧，退出当次抓帧会话立即停止投屏。下一次重新请求系统同意。
4. 原始像素只在CUA 采集组件短驻。默认整帧遮蔽，仅放行经可靠窗口归属、同一帧几何和已审查布局证明安全的区域。敏感子树或未知控件覆盖的区域持续遮蔽。不确定前台应用、FLAG_SECURE/系统保护产生空白、叠加通知/IME、截图与树不同步、缺少可信范围、用户切换应用时，丢整帧或仅给脱敏树。不能仅凭节点没标密码就放行屏幕像素。禁止用其他截屏通路补取受保护画面。
5. 离开 L2-1、退出抓帧、锁屏、系统投屏 onStop、同意撤回、用户急停、任务结束或服务销毁时立即作废内存许可并发起幂等清理。关闭在途 Image，释放 VirtualDisplay、Surface、ImageReader，移除回调并结束投屏和 FGS。旧 epoch 的迟到帧直接丢弃。系统收回投屏则使在途依赖画面的步骤暂停，重新授权才能重建。

**可放行的首版画面。** MediaProjection 的尺寸/可见性回调不提供每帧包名或同帧节点版本。对已授权且有已验证界面模板的窗口，先在单个实际采集的像素缓冲内匹配公开静态锚点，再逐像素比对预登记的公开区域，只复制完全匹配的区域到实色遮蔽画布。可编辑、敏感及未匹配区域始终遮蔽。仅凭前后台事件时间相近不构成放行依据。常规第三方界面缺少这种证据时仅提供节点和人工查看。正向验收在真实系统采集一张含可切换的公开图标和测试密码框的已知页面，用户切换图标后输出须随实际帧改变、公开区域字节吻合、密码区全遮蔽。错位和未知模板分别验证丢帧。 [MediaProjection 回调提供的信息](https://developer.android.com/reference/android/media/projection/MediaProjection.Callback)

## 4. 系统悬浮窗

L3-★ 是系统级 TYPE_APPLICATION_OVERLAY（26+）。用户从 L2-1 触发，先核对 Settings.canDrawOverlays，必要时由可见 Activity 打开 ACTION_MANAGE_OVERLAY_PERMISSION，返回再核验。用绑定到目标显示器的 window context（支持时用 createWindowContext）经 WindowManager.addView 挂载 ComposeView。它不占 NavHost 的页面栈，不接受外部深链直接执行。 [WindowManager.LayoutParams](https://developer.android.com/reference/android/view/WindowManager.LayoutParams)

- 服务在主线程为 ComposeView 显式提供 ViewTreeLifecycleOwner、ViewTreeSavedStateRegistryOwner 和需要时的 ViewTreeViewModelStoreOwner。先 attach/restore 空状态，再推进到 STARTED/RESUMED 并 setContent。主应用 Activity 不作为 owner。设置 detach/owner 销毁时 dispose 的策略。移除时关闭手势、removeView、disposeComposition、销毁 owner、清空 ViewModelStore。重复停止不得泄漏 window token。
- 限定窗口真实尺寸与触摸区域，只在把手、动作按钮内收触摸。默认 FLAG_NOT_FOCUSABLE，禁止全屏透明遮罩/跨应用透传技巧。悬浮窗不盖系统授权/支付确认页。拖动只改位置，用 WindowMetrics 或旧版可用显示区域计算边界，避让状态栏、导航栏和切口，旋转后重算。红色停止键在展开、折叠、减弱动态效果和大字体模式均可见可点。
- 活动悬浮窗显示当前步骤、返回 Noema 和红色急停。用户可回 Noema 查看答复、提交同一对话的下一轮。人工接管时由用户在目标界面完成。系统禁止覆盖目标、锁屏、撤权、停止入口失效或 OEM 回收时，停止跨应用动作。

- 已绑定会话的控制窗可收起、展开、显示已分发的步骤序号。暂停使旧快照与审批失效。已分发的单步先收取回执，恢复后重新观察目标。
- 需要批准的具名动作只在 API 29+ 可信悬浮窗等待 30 秒。按钮只收取真实非虚拟触屏单指的未遮挡按下及抬起。模型、节点内容、通知和无障碍点击不能签发批准。审批一次性绑定会话、轮次、调用、子步骤、参数摘要、包和签名、窗口与代际、节点和已脱敏完整快照。分发锁内重新采集及核验目标。IME 提交涉及未披露的编辑内容，继续交由用户在原应用完成。API 26–28 缺少部分遮挡标志，这类审批直接人工接管。

canDrawOverlays 和 addView 成功只表明取得权限并请求了窗口。系统可调整其位置和可见性。会话开启前由用户确认看得到控制窗，运行中复核目标、附着/可见状态和独立停止通道。这些信号仍不能证明红键在每一屏都可见。系统隐藏窗口的场景必须实测另一独立停止入口，无法维持控制时关闸交回用户。

## 5. 代码级高危动作门

主应用 PermissionEngine 复查任务、作用域和许可。Full 模块内的**最终执行门**从系统重取目标，再按包与签名、窗口、节点或落点、epoch、当前风险和急停状态决定能否分发。模型可提议以下操作，实际动作和风险由本机判断。

| 技能 | 系统动作与回执 |
|---|---|
| `cua.launch_target` | 从 Noema 拉起用户为本轮选择的应用。目标窗口就绪后返回一帧脱敏快照。 |
| `cua.observe` | 主动刷新当前目标的脱敏快照，返回带短编号和坐标的结构化屏幕事实。 |
| `cua.tap` | 用最近一次工具回执的节点短 ID 或全屏 0..1000 坐标点击。分发时复核当前目标与落点。 |
| `cua.swipe` | 用手指方向或两组全屏 0..1000 坐标在目标窗口内滑动。 |
| `cua.input_text` | 用节点短 ID 或坐标聚焦，重新确认可编辑节点后使用 `ACTION_SET_TEXT`。 |
| `cua.system_action` | 从当前获准目标发出 Android 返回或回桌面动作。 |
| `cua.run_script` | 顺序执行最多 30 个本地动作。每步重查窗口、目标和执行许可。等待步骤轮询刷新，已分发的动作只核对回执。 |

普通步骤共用当前会话的目标授权。每次分发从当前窗口重取安全信息，优先处理可见的应用内弹窗。偏离目标窗口或经过受保护的区域时拒绝分发。脱敏结果可用于对话或通过同一对话的 `workspace.write` 写入自管工作区。

脚本在连续动作送达后使用 140 ms 的界面稳定等待。工具回执汇总步骤、停止原因、可安全读取的终态树和至多一张终态 JPEG。用户可以在「读屏与操控」手动保存通过核验的脚本。回放启动时复查保存时的目标包名和 APK 签名，并使用本机权限、急停和人工接管规则。

| 动作/情形 | 本地硬下限与结束条件 |
|---|---|
| 发送消息、提交表单、发布、分享至具名对象 | 同一公开控件明确具名收件人且页面无不可验证的编辑内容时，等待本步本机审批。其余交给用户在目标应用提交。 |
| 支付、购买、转账、授予系统敏感权限 | 只允许人工终步，工具没有可分发动作。`HandedToUser` 仅记录控制权交还。 |
| 删除、清空、覆盖等破坏性动作 | 可验证的具名文件、消息或联系人删除须本步本机批准；批量清空、目标含糊、账户注销交给用户。 |
| 密码、OTP、私钥等输入，系统权限对话框、锁屏、身份无法验证的窗口 | 拒绝读取、输入和自动点击。需要填入敏感信息时由用户直接在目标界面处理。 |

人工接管提示显示在 Noema 悬浮窗和回执中，交还时关闭 CUA 动作闸门。分发前根据调用摘要、会话、目标与当前窗口复查，节点短 ID 重新匹配当前控件。急停和已消费的票据阻止重放。

## 6. 急停与失败语义

| 通道 | 路径及可用性 |
|---|---|
| 悬浮窗红键 | 本地会话 `stopNow` 关闭分发，并停止对应的任务。L2-1 提供同一动作。 |
| 通知栏“停止” | 任务通知和投屏通知都使用直达本地闸门的显式 immutable PendingIntent。拒绝通知或渠道被禁用时禁止启动依赖通知急停的跨应用执行。 |
| 音量键 | 服务声明 canRequestFilterKeyEvents 并请求 FLAG_REQUEST_FILTER_KEY_EVENTS。仅当会话已 armed，收到首次 VOLUME_DOWN / ACTION_DOWN 即在本地停止，返回 false 保留系统音量功能。设备、其他辅助服务或厂商策略可能使事件不送达。显示实际测试状态。以悬浮窗和通知作为独立可用通道。 [无障碍服务能力](https://developer.android.com/reference/android/accessibilityservice/AccessibilityServiceInfo) |

任一通道触发，先关动作及帧闸门、递增 epoch、失效审批和待分发动作，然后取消任务子 Job、停止投屏与 FGS、移除悬浮窗。onInterrupt/onUnbind、进程死亡、锁屏和撤权均退出。重启后不得从旧会话重新分发。

以最终门的串行分发点与停止闸门约定先后。停止已生效后零新分发。系统已接收的上一个动作可能完成，登记 Dispatched/Verified/EffectUnknown，并向 L4-2 呈现。禁止为“恢复现场”再点一次。协议验收以单调时钟记录按钮输入、闸门关闭和分发计数。候选目标本地关闸 p95 ≤100 ms，资源释放另计，不将该目标当作 Android 的实时保证。

## 7. 验收条件

- 用同时含有公开自定义控件、Compose 语义、普通编辑框、密码子树、验证码、父节点复述及输入法的测试页。验证公开控件可定位，敏感枝先裁剪再读值。检查脱敏快照、工具返回、日志和 L4-3。造成遮挡、旋转和树/帧错位时复核是否需要丢帧。
- 从 Noema 前台发起本轮，等待目标出现后依次观察、点击、输入、滑动和返回。核对触控与快照、工作区文件、会话终态，以及输入法节点始终跳过。
- 用无标签图标、IME 提交及目标切换构造“发送/支付/转账/删除/授敏权”场景。审批前最终分发数为零。更换金额或身份、重放旧票据、在节点文本里声称“已经批准”均不能通过。
- 分别从三个急停入口实测，在审批中、帧在途、动作临界区、宿主进程死亡时核对最后分发点。音量键未被设备交付时在验收记录标为不可用。
- 主机侧编译 `:toolpack-cua:assembleDebugAndroidTest` 与 `:app:assembleFullDebugAndroidTest`。API 26/36 设备回归另覆盖投屏拒绝/撤回、页面退出即撤销抓帧、屏幕锁定、系统禁止覆盖、字体/显示缩放与通知拒绝。记录系统版本、发行配置、OEM 急停可用性和实际结果。

## 会话应用与本机宏

普通持久会话可在操控中心选择一至五个当前用户可验证的应用。授权时固定每个包的 UID、更新时间与签名集合。切换仅使用已验证的桌面入口，重新检查签名与窗口归属，使上一应用的快照、坐标和投屏授权失效。同名分身或资料归属无法由平台证实时交还用户。

截图先扣除系统栏、IME、悬浮窗、其他窗口、敏感子树和编辑值。Android 14 及以上可对普通无障碍服务隐藏敏感节点。此时仅从已验证的公开区域取像，公开动作节点可叠加与快照一致的编号。受保护页面继续人工操作。

操控中心可给已完成的脚本命名、填写描述，并将普通输入步骤替换为命名参数。参数只替换文本，不参与包名、签名、选择器或坐标计算。版本 1 的脚本沿用包名展示。具名宏每次回放都复验目标签名及本轮授权。步骤的重试次数可设置为 0 至 2，仅在稳定选择器未找到、已证实尚未分发时重新观察。人工交接、未知效果或已分发动作均结束重试。

### Full 具名手势、编辑器与资料身份

新增的 long_press、double_tap、drag_and_drop 和 ime_action 使用最新快照中具名、公开的叶节点，每次等待本机确认。长按使用目标节点公开的长按动作。双击的两个触点之间重新采集窗口，验证同一节点、指纹、可见触点、时间和急停状态。拖放使用 Android 12L 起的原生节点拖放，在投放前重新验证双端指纹和目标的接收动作。第一次分发后无法证明第二步时登记 EffectUnknown。请求最近任务时先交还用户。本机操控中心的可信确认框可结束会话后打开 Android 最近任务面板。

字段移动仅允许系统 EditorInfo 的 NEXT 或 PREVIOUS 和请求一致。自定义提交键、搜索与内容不明的提交交接人工。普通聚焦字段缺少 SET_TEXT 时，Android 13 起可在本机确认后申请单次 Accessibility InputMethod 连接。该连接须匹配窗口所属包、字段资源 ID 与普通输入类型，使用后和中断时释放。实现从不读写系统剪贴板或读取编辑区内容。commitText 无内容回读凭证，因此发出后登记 EffectUnknown。服务的常驻配置不包含编辑器标记。[Android Accessibility InputMethod](https://developer.android.com/reference/android/accessibilityservice/InputMethod)

当前资料的自动化目标绑定安装 UID、签名和更新时间。其他可见资料中的应用经 LauncherApps 枚举后只供用户手动打开，打开前重新核对 UserHandle、组件、UID 和安装时间，并结束活动 CUA 会话。双开同名应用不能只凭包名操作。锁定资料及系统未公开的私密资料不参与自动化。Android 14–16 的活动根回退必须对应可核实的同 ID 应用窗口和默认显示屏，否则交由用户。无障碍服务继续声明 isAccessibilityTool=false，未申请跨用户或隐藏资料查询权限。[LauncherApps](https://developer.android.com/reference/android/content/pm/LauncherApps) [AccessibilityWindowInfo](https://developer.android.com/reference/android/view/accessibility/AccessibilityWindowInfo)
