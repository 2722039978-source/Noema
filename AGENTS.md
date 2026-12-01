# Noema · Sol 工程纪律

1. **模块依赖。** 以 [模块 DAG](docs/ARCHITECTURE.md) 为准。`:core-agent`、`:core-skills` 只用 Kotlin/JVM、JDK 与约定库，禁止 Android 插件、android.jar、`android.*`、`androidx.*` 及传递平台类型。共享技能类型归 core-skills，工具包不得反向依赖 app。
2. **技术栈与依赖。** Kotlin、Gradle Kotlin DSL、Coroutines/Flow、原生 Compose Material 3。固定 minSdk 26、targetSdk 36。禁止 Node、Electron、Tauri、Cordis、WebView 壳及网页会员反代。新增重依赖先取得项目负责人批准。POI 只进 office 模块，压缩 APK 增量上限 25 MiB，精确配置 R8。
3. **单 APK 发行。** 一次选择一个 flavor。`fullImplementation` 才可依赖 `:toolpack-cua` 和 `:toolpack-linux`。`play` 必须从编译与运行依赖、DEX、合并 Manifest、原生库和系统入口剔除操控、Linux 和本地 stdio MCP 的实现，仍可查看历史卡片。Full 的 QEMU 从已核验的 APK 原生库目录执行。Linux 运行时单列体积，Office 的 25 MiB 压缩增量预算独立核验。
4. **手机三条红线。** 顶栏左边只放 ☰ 和 Noema Logo，右边只放临时对话和新对话。思考胶囊只原地展开公开摘要、步骤和实测耗时。连续星尘滑块唯一高频入口是输入框的 ⚡ 胶囊，收起即停绘。
5. **技能与模型。** 默认只披露技能索引，命中后才加载规则及 Schema。成功返回六类强类型卡片，路由只传稳定 ID。每次模型/MCP 出站都核对来源与目的域。Allow/Ask/Deny 在执行边界复查，通知回复、模型文字及远程声明不能批准动作。
6. **存储与撤销。** 自管工作区以版本和 SHA 做原子提交及冲突安全撤销。通用 SAF 默认草稿或另存，覆盖原件必须两次独立确认、事前核验 SHA 并备份原件、写后回读。无法取得可信回执时登记未知，绝不盲重试。临时会话仅使用内存端口，覆盖、备份、导出、日志及系统恢复数据均不得写盘。
7. **密钥与后台。** API Key 用不可导出的 TEE/StrongBox 密钥加密，密文只存 noBackupFilesDir，allowBackup=false。无法证明硬件保护时，风险提示后由用户选择仅内存或显式 Debug/降级。禁止明文与静默降级。仅为用户启动的可见任务按需使用 specialUse FGS，结束即停，失去资格则暂停。mediaProjection 只在抓帧时授权使用，退出即释放。
8. **CUA 最终门。** 本地先裁掉 isPassword、敏感输入及未知控件的整个子树，再读取可披露字段。按当前窗口/目标/epoch 重新判定动作。发送、删除必须 Ask。支付、转账、授敏权的终步永远交给用户在目标界面完成。保留悬浮窗、通知、音量键急停，停止后禁止新分发。
9. **测试覆盖。** 改契约须更新正反单测，覆盖阈值边界、未知/旧协议、六卡路由、授权重放、临时会话隔离、覆盖时散列变化、人工终步伪装及先脱敏后读值。平台实现须补 API 26/36 真机或仪器测试。Office 须在裁剪 release 上三格式写后重开、编辑、另存取证。不得禁用断言或把合同单测写成真机验收。
10. **每次交付。** 在项目根用 Gradle Wrapper 运行以下命令，修复失败后再交付。Windows 使用下列写法，其他系统将 `.\gradlew.bat` 换为 `./gradlew`。本项目用 JDK 21 运行 Gradle，Kotlin/JVM 字节码目标为 17，Android SDK Platform 36 和 Build Tools 36.0.0 须可用，SDK 由 ANDROID_HOME 或本机 local.properties 定位。

    ```powershell
    .\gradlew.bat :core-skills:test :core-agent:test :core-storage:testDebugUnitTest :toolpack-cua:testDebugUnitTest :toolpack-linux:testDebugUnitTest
    .\gradlew.bat :app:verifyFlavorIsolation :app:verifyReleaseFlavorIsolation :app:lintFullDebug :app:lintPlayDebug
    ```

    发包启用 `-Pnoema.linux.requireBinaries=true` 校验预编译引擎，并检查 Full 与 Play 发布 APK 的隔离。报告实际跑过的命令、测试结果和未进行的设备验收。

11. **Linux 最终门。** Linux 与本地 stdio MCP 只接普通持久会话。联网、`linux.packages` 安装和外部 SSH 逐次确认，外部 SSH 在认证前复核固定公钥。内置 VM 的 NAT 网卡在启动前断开，按批准的执行租约启用并在退出时恢复。工作区只交换当前选定快照，回写必须核对执行前 SHA，SAF 原件保留覆盖审批链。详见 [Linux 环境规范](docs/LINUX_VM_SPEC.md)。
