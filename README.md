<p align="center">
  <img src="docs/assets/noema-logo.svg" width="120" height="120" alt="Noema 应用图标">
</p>

<h1 align="center">Noema</h1>
<p align="center"><strong>手机上的 AI，模型由你选，文件由你掌握。</strong><br>Local-first AI agent for Android</p>

<p align="center">
  <img alt="Kotlin + Compose" src="https://img.shields.io/badge/Kotlin-Jetpack%20Compose-735BF5">
  <img alt="Apache-2.0" src="https://img.shields.io/badge/License-Apache%202.0-1346C9">
  <img alt="Android 8.0–16" src="https://img.shields.io/badge/Android-8.0%E2%80%9316-22814B">
  <img alt="Full 30.42 MiB, Play 7.22 MiB" src="https://img.shields.io/badge/APK-Full%2030.42%20MiB%20%7C%20Play%207.22%20MiB-735BF5">
</p>

Noema 是用 Kotlin 和 Compose 开发的原生 Android Agent。带上自己的 API Key，用一根手指调推理强度，把结果做成手机上的可编辑 Office 文件。Full 版还可以运行 Linux 命令、Python 和本地 stdio MCP Server，并在选定的手机应用里读屏和操作。

**[Noema v0.1.8 公测](https://github.com/2722039978-source/Noema/releases/tag/v0.1.8)** · [下载与校验说明](docs/releases/v0.1.8.md)

## 为什么是 Noema | Why Noema

1. **自带模型，Key 可以进硬件保险箱。** 提供 DeepSeek、OpenAI (GPT)、Google Gemini、Anthropic Claude 和自定义 HTTPS 兼容中转。编辑同一服务的模型或预算时，留空可保留已有 Key。模型和远程 MCP 的 HTTPS 请求默认使用系统代理，模型 Key 只用于目标服务的认证。可验证硬件保护时，Android Keystore 用 TEE 或 StrongBox 中的密钥加密存储，也可选择仅存内存。 [模型清单与连接测试](docs/ARCHITECTURE.md#4-模型sse-与连续推理强度)
2. **一根手指调推理。** 改一句话，拨轻一点。要理清长文，往右拉。输入框旁的 `⚡` 是常用入口，蓝紫星尘轨道从 0 到 1000 连续调节，界面显示 0–100% 和 Light、Standard、High、Ultra 四档。弹层可切模型、查看实际映射到的参数，收起即停止星尘绘制。
3. **Office 在手机上生成，覆盖原件前停下来让你确认。** 模型给出内容后，端侧引擎离线生成并回读核验 DOCX、PPTX、XLSX。草稿可用 WPS 或 Office 打开、编辑和另存，具体兼容性以设备回归为准。Office 使 v0.1.8 签名 APK 增加 Full 1.56 MiB、Play 1.55 MiB。自管工作区按版本和 SHA-256 写回与撤销。Android 文件选择器授权的 SAF 文件默认留草稿或另存，覆盖须备份原件、两次独立确认并校验 SHA-256，写完回读。
4. **临时对话关掉就从 Noema 清除。** 例如只想推敲一段文字又不希望它进入历史。独立的 `FLAG_SECURE` 窗口阻止系统截录屏，关闭自动填充及 Noema 内的系统剪贴板读写，轮次数据只驻内存。兼容端点默认需要按配置版本和摘要显式授权，模型服务仍按其政策处理收到的请求。
5. **Full 与 Play 各取所需。** Full 可打开本轮选定的应用、脱敏读屏、点击、滑动、填写普通输入框和返回。悬浮窗显示当前步骤，提供返回 Noema 和红键急停，通知和音量减键也可停止。可验证的具名发送和删除逐步等待本机审批。支付、转账和授敏权终步在目标应用由你完成。Play 提供对话、工作区、Office、MCP 和历史脱敏回执。

## 三分钟上手 | Quick Start

| 下载哪个 | 两版都有 | 适合你在做什么 |
| --- | --- | --- |
| [Play APK · 7.22 MiB](https://github.com/2722039978-source/Noema/releases/download/v0.1.8/Noema-0.1.8-play-release.apk) | BYOK、临时对话、工作区、记忆区块、Office、Web、远程 MCP | 试对话和文件产出，查看已有脱敏回执 |
| [Full APK · 30.42 MiB](https://github.com/2722039978-source/Noema/releases/download/v0.1.8/Noema-0.1.8-full-release.apk) | 同上 | 运行内置 Alpine 或外部 SSH，使用本地 stdio MCP，或在用户选定的应用读屏和执行脚本 |

1. **下载并校验。** 两版共用包名 `dev.noema.app`，任选其一。v0.1.8 沿用 v0.1.7 的正式证书，满足从该版覆盖升级的签名与版本条件。安装前将 APK 哈希与发布摘要对照。 [发布说明](docs/releases/v0.1.8.md) · [SHA256SUMS.txt](https://github.com/2722039978-source/Noema/releases/download/v0.1.8/SHA256SUMS.txt)

   ```powershell
   Get-FileHash -Algorithm SHA256 -Path .\Noema-0.1.8-*-release.apk
   ```

   macOS 或 Linux 可用 `shasum -a 256 Noema-0.1.8-*-release.apk`。

2. **接上自己的模型。** 点「立即配置模型」，选服务商、粘贴 API Key，再点「测试连接并启用」。可以切换应用复制 Key，也可跳过测试。自定义中转填写 HTTPS 地址后，可拉取模型清单。安全存储方式和预算在高级选项中调整，已有模型可从列表编辑或删除。
3. **开始聊天或附图。** 输入框提供拍照、相册和 `⚡`。支持图片的模型每轮可接收最多 4 张，每张转码后不超过 4 MiB。点思考胶囊看本轮的模型 ID、目的域和实测耗时，从抽屉进入模型、产物库和工作区，从结果卡进入审计回执。

### 复制一句就能试

1. **试对话** ·「把‘周五下午三点前交初稿，请把预计风险也写上’改成两句清楚的消息。」
2. **试 Office** ·「做一张 Office 采购表格，保存为可编辑的 XLSX。列为物品、数量、单价，两行填写便签、3、8 和文件夹、2、12。」在普通对话中使用支持工具调用的模型。将 XLSX 换成 DOCX 或 PPTX，也可体验另外两种格式。
3. **试工作区** · 在工作区胶囊挂载「我的工作区」，发「做一个包含待办和已完成两列的 index.html，保存到当前工作区」。从工作区打开该文件的「本地预览」，再发一条消息继续修改。
4. **试 Full 读屏** · 先从普通对话进入「读屏与操控」，选应用、开启悬浮窗并确认看得到红键。返回该对话后发「打开选中的应用，读一下当前列表，向上滑一页后把看到的项目整理出来」。要保存文件，可先绑定「我的工作区」，再在同一请求里指定文件名。
5. **试 Full Linux** · 从抽屉进入「Linux 环境」。ARM64 手机可下载或导入 Alpine 镜像，校验后启动内置 VM。Full APK 已包含 QEMU，镜像沿用 v0.1.6 发布的已校验 Alpine 归档，约 285 MiB，单独下载。使用外部 Linux 时，先比对并固定 SSH 主机指纹。回到普通对话发「用 Linux Python 将 3、5、8 画成柱状图，把 PNG 作为卡片交付」。 [Linux 环境说明](docs/LINUX_VM_SPEC.md) · [v0.1.6 Alpine 镜像](https://github.com/2722039978-source/Noema/releases/download/v0.1.6/noema-alpine-aarch64.tar.gz)

## 架构与安全 | Architecture & Safety

箭头从使用者指向依赖。五个标记为 JVM 的模块在普通 JDK 上构建，无 Android 依赖。 [模块 DAG](docs/ARCHITECTURE.md)

```mermaid
flowchart TD
    A[app] --> AG["core-agent · JVM"]
    A --> S["core-skills · JVM"]
    A --> DB[core-storage]
    A --> UI[design-system]
    A --> W["toolpack-workspace · JVM"]
    A --> D[toolpack-device]
    A --> M["toolpack-mcp · JVM"]
    A --> WEB["toolpack-web · JVM"]
    A -->|Office 默认启用| O[toolpack-office]
    A -->|fullImplementation| C[toolpack-cua]
    A -->|fullImplementation| L[toolpack-linux]
    AG --> S
    DB --> AG
    DB --> S
    UI --> S
    W --> S
    D --> S
    M --> S
    WEB --> S
    O --> S
    C --> S
    C --> UI
    L --> S
```

Agent 先给模型技能索引，命中后才加载规则和 Schema。模型及 MCP 出站核对资料来源和 HTTPS 目标，授权在执行边界复查。Full 先裁掉敏感输入和无法识别公开语义的子树，再读公开字段。丢失可信回执的写操作标记为未知。 [技能与卡片协议](docs/SKILL_UI_CONTRACT.md) · [文件写回与撤销](docs/STORAGE_SAF_SPEC.md) · [CUA 安全规格](docs/CUA_SAFETY_SPEC.md)

### 从源码构建

准备 JDK 21、Android SDK Platform 36 和 Build Tools 36.0.0。用 `ANDROID_HOME` 或本地 `local.properties` 指向 SDK，Kotlin/JVM 字节码目标为 17。以下为 Windows 命令，在其他系统用 `./gradlew`。

```powershell
.\gradlew.bat :app:assemblePlayDebug
.\gradlew.bat :app:assembleFullRelease
```

正式发布版本默认开启 R8 和资源裁剪。Full 发包先执行 `python tools/linux-runtime/fetch-termux-qemu.py`，构建时传入 `'-Pnoema.linux.requireBinaries=true'` 校验引擎。本地签名从受保护的位置注入 `NOEMA_SIGNING_STORE_FILE`、`NOEMA_SIGNING_STORE_PASSWORD`、`NOEMA_SIGNING_KEY_ALIAS`、`NOEMA_SIGNING_KEY_PASSWORD`。缺少签名配置时，Release 构建产出未签名 APK。 [工程纪律](AGENTS.md) · [运行时构建](tools/linux-runtime/README.md) · [v0.1.8 验收记录](docs/releases/v0.1.8.md)

### 许可与致谢

Noema 源码采用 Apache-2.0。APK 随附许可文本及上游归属。感谢霞鹜文楷及其上游 Klee、JetBrains Mono、Apache POI、AndroidX、Kotlin 和 OkHttp 等项目。Noema UI Text 是霞鹜文楷子集，与 JetBrains Mono 一同按 SIL OFL 1.1 分发。 [Apache-2.0](LICENSE) · [移植源码与许可](NOTICE) · [字体许可与来源](design-system/src/main/assets/licenses/fonts/NOTICE.txt) · [Office 依赖与摘要](toolpack-office/build.gradle.kts)

## v0.1.8 公测 | Preview

本版加入 Google Gemini、运行中纠偏、网页搜索与抓取、PDF 与视觉 OCR。Full 增加多 App 操控会话、Linux 暖待机与手动终端。升级后先打开一次普通模式生成模型快照，再使用临时对话。内置 Linux 的软件包需在 `guest-v2` 新盘上重新安装。 [提交体验 Issue](https://github.com/2722039978-source/Noema/issues/new) · [发布验收与校验值](docs/releases/v0.1.8.md)
