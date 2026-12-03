# Noema Play 发行与 Play Console 申报

Play 构建面向 `dev.noema.app`。发行工程生成签名 AAB 与供本机测试的 APK。Google Play Console 的应用签名、数据安全表、前台服务声明、隐私政策链接和发布轨道由持有该应用账号的发行方提交。提交前应按实际上线配置核对模型、搜索和 MCP 服务商及其保留条款。[Play 数据安全表](https://support.google.com/googleplay/android-developer/answer/10787469)

## 数据流与表单核对

| 用户操作 | 实际数据与去向 | 申报时核对 |
|---|---|---|
| 连接模型并发送消息 | 输入、已选择的历史、工具摘要与用户附加的图片、文档或音频，依请求授权发送至配置的模型端点 | 核对消息、文件、照片和音频对应的数据类别、可选性、用途、服务商处理与留存；按实际数据流判定收集和共享 |
| 使用搜索或远程 MCP | 查询发送到配置的搜索服务。MCP 的参数及披露来源在本机审批后交给该服务器 | 明示第三方域名和授权内容；自建服务器可能具有独立保留策略 |
| 语音输入与系统分享 | 系统识别、用户选取的文件和分享文字用于构造草稿；发送模型前由用户提交 | 端侧识别和将录音作为附件发给服务商分别披露；仅在用户选择语音输入时申请麦克风 |
| 搜索联系人 | 用户授权 READ_CONTACTS 后，按指定姓名检索匹配联系人；模型请求可包含经用户确认的结果 | 披露联系人数据的读取、用途和目标模型；用户可在系统设置中撤销权限 |
| 查询或修改所选日历 | READ_CALENDAR 读取所选日历的事件，WRITE_CALENDAR 用于经确认的修改。日程摘要可能发送至所选模型 | 披露日历内容、可选权限与目的地；用户可撤销权限 |
| 本地保存与删除 | 普通历史、工作区及产物使用应用私有存储。用户可删除对话并清理无引用数据。用户另存的文件由所选外部位置管理 | 说明设备端删除、另存文件的范围及第三方服务端删除渠道 |
| 密钥、诊断与临时会话 | 密钥使用设备密钥库保护。诊断由用户主动导出。临时会话使用内存端口，用户发起的模型请求仍会到达所选服务 | 核对故障诊断的实际导出字段和接收方。显式本机回环推理走本机 HTTP；网络服务使用 HTTPS |

## 用户启动的前台任务

Play 仅在用户主动启动、仍在执行的任务上使用 `FOREGROUND_SERVICE_SPECIAL_USE`。声明位于合并清单的 `UserTaskForegroundService` 及 `android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE`。演示材料应记录用户发起、退到后台、任务通知、独立停止和任务结束后的服务退出。记录设备 API、通知权限、应用版本和不同任务的实际操作。审批等待使用有界租约。通知提供返回应用和停止入口，审批仍在本机可信界面完成。[Android 前台服务类型](https://developer.android.com/develop/background-work/services/fgs/service-types)

## 构建与核验

在项目根设置既有上传密钥的四项 `NOEMA_SIGNING_*` 环境变量，详见 [本地签名](ARCHITECTURE.md)。运行 `./gradlew :app:bundlePlayRelease`。随构建执行的 `verifyPlayReleaseBundle` 读取 AAB 内的 protobuf Manifest、DEX、R8 mapping 与原生库列表，。配置上传密钥时还逐项验证 JAR 签名与证书。无密钥的本地 AAB 仅核验包结构与隔离。Play 排除无障碍操控、MediaProjection、Linux 和本地 stdio MCP 实现。复核签名证书与 Play Console 为本应用登记的上传证书一致。

连接测试设备后运行 `tools/qa/run-device-qa.ps1`。可传 `-Serial` 选择设备；脚本采集 API、ABI、系统页大小和六套测试的 runner 回执，并生成外部 Office 往返记录模板。无设备时状态为 `WaitingForDevice`，退出码 2。测试安装采用覆盖安装；签名不兼容会保留原安装并报告失败。真实 16 KiB 系统运行结果与包内 ELF 校验分别取证。[Android 16 KiB 页支持](https://developer.android.com/guide/practices/page-sizes)
