<p align="center">
  <img src="docs/assets/noema-logo.svg" width="120" height="120" alt="Noema 应用图标">
</p>

<h1 align="center">Noema</h1>
<p align="center"><strong>手机上的 AI，模型由你选，文件由你掌握。</strong><br>Local-first AI agent for Android</p>

<p align="center">
  <img alt="Kotlin + Compose" src="https://img.shields.io/badge/Kotlin-Jetpack%20Compose-735BF5">
  <img alt="Apache-2.0" src="https://img.shields.io/badge/License-Apache%202.0-1346C9">
  <img alt="Android 8.0–16" src="https://img.shields.io/badge/Android-8.0%E2%80%9316-22814B">
  <img alt="Full 6.23 MiB, Play 6.16 MiB" src="https://img.shields.io/badge/APK-Full%206.23%20MiB%20%7C%20Play%206.16%20MiB-735BF5">
</p>

Noema 用 Kotlin 和 Compose 做了一个原生 Android Agent。带上自己的 API Key，用一根手指调推理强度，把结果做成手机上的可编辑 Office 文件。两个正式签名包都不到 10 MiB。Full 版还提供能随时急停的读屏和滚动。

**[下载 v0.1.0 公测 APK](https://github.com/2722039978-source/Noema/releases/tag/v0.1.0)** · [发布与校验说明](docs/releases/v0.1.0.md)

## 为什么是 Noema | Why Noema

1. **自带模型，Key 可以进硬件保险箱。** 可以在 DeepSeek（`deepseek-flash`、`deepseek-v4-pro`）、OpenAI、Anthropic 和自定义 HTTPS 兼容端点之间切换。Gemini 可尝试通过 Google 的 OpenAI 兼容 Chat 端点接入。模型和 MCP 请求默认使用系统代理，模型 Key 只放入发给目标服务的 HTTPS 请求，代理握手不拿它做认证。可验证硬件保护时，Android Keystore 用 TEE 或 StrongBox 中的密钥加密存储。也可以在重新录入时选择「仅在内存使用」，已有持久凭据须先通过停用检查。 [Google Gemini 兼容接口](https://ai.google.dev/gemini-api/docs/openai)
2. **一根手指调推理。** 改一句话，拨轻一点。要理清长文，往右拉。输入框旁的 `⚡` 是常用入口，蓝紫星尘轨道从 0 到 1000 连续调节，界面显示 0–100% 和 Light、Standard、High、Ultra 四档。弹层可切模型、查看实际映射到的参数，收起即停止星尘绘制。
3. **Office 在手机上生成，覆盖原件前停下来让你确认。** 模型给出内容后，端侧引擎离线生成并回读核验 DOCX、PPTX、XLSX。草稿可用 WPS 或 Office 打开、编辑和另存，具体兼容性以设备回归为准。Office 能力使正式 APK 增加约 1.51 MiB。自管工作区按版本和 SHA-256 写回与撤销。Android 文件选择器授权的 SAF 文件默认留草稿或另存，覆盖须备份原件、两次独立确认并校验 SHA-256，写完回读。
4. **临时对话关掉就从 Noema 清除。** 例如只想推敲一段文字又不希望它进入历史。独立的 `FLAG_SECURE` 窗口阻止系统截录屏，关闭自动填充及 Noema 内的系统剪贴板读写，轮次数据只驻内存。兼容端点默认需要按配置版本和摘要显式授权，模型服务仍按其政策处理收到的请求。
5. **Full 与 Play 各取所需。** 要让手机在你选中的 App 里观察脱敏内容并受控滚动，选 Full。用悬浮窗红键、通知或音量减键急停，音量键可用性视设备而定。支付、转账和授予敏感权限的最终确认始终交给你。只用对话、工作区、Office 和 MCP，选 Play，CUA 代码、权限和系统入口均在编译期裁掉。

## 三分钟上手 | Quick Start

| 下载哪个 | 两版都有 | 适合你在做什么 |
| --- | --- | --- |
| [Play · 6.16 MiB](https://github.com/2722039978-source/Noema/releases/download/v0.1.0/Noema-0.1.0-play-release.apk) | BYOK、临时对话、工作区、Office、远程 MCP | 先试对话和文件产出，也能查看已有脱敏回执 |
| [Full · 6.23 MiB](https://github.com/2722039978-source/Noema/releases/download/v0.1.0/Noema-0.1.0-full-release.apk) | 同上 | 需要指定应用的脱敏读屏、悬浮窗、受控滚动或按次抓帧 |

1. **下载并校验。** 两版共用包名 `dev.noema.app`，任选其一。安装前将输出与 [SHA256SUMS.txt](https://github.com/2722039978-source/Noema/releases/download/v0.1.0/SHA256SUMS.txt) 对照。已有不同签名的开发版时，先导出要保留的数据，再卸载旧版。

   ```powershell
   Get-FileHash -Algorithm SHA256 -Path .\Noema-0.1.0-*-release.apk
   ```

   macOS 或 Linux 可用 `shasum -a 256 Noema-0.1.0-*-release.apk`。

2. **接上自己的模型。** 打开「☰ → 模型与远程 MCP → 添加模型」，保存模型，在模型详情录入 API Key 并选中。用自定义端点时选对应的 Chat 或 Responses 协议，填写 HTTPS 地址、模型 ID 和 token 上限。要走代理，在 Android 的网络设置中配置系统代理。
3. **认准四层入口。** L1 对话发任务，用 `⚡` 调力度，点思考胶囊看公开摘要、步骤和实测耗时。L2 抽屉找历史、模型和产物库。L3 工作区选文件、看草稿和逐行差异。L4 从卡片进审计回执，核对授权、SHA-256 和写回状态。

### 复制一句就能试

1. **试对话** ·「把‘周五下午三点前交初稿，请把预计风险也写上’改成两句清楚的消息。」
2. **试 Office** ·「做一张 Office 采购表格，保存为可编辑的 XLSX。列为物品、数量、单价，两行填写便签、3、8 和文件夹、2、12。」在普通对话中使用支持工具调用的模型。将 XLSX 换成 DOCX 或 PPTX，也可体验另外两种格式。
3. **试工作区** ·「在选中的工作区搜索‘待确认’，列出匹配文件。为第一处文字准备一份修改草稿，等我看差异。」先授权或新建工作区，导入测试文本，再点「下一轮使用此工作区」。
4. **试 Full 读屏** ·「告诉我选中应用目前显示的列表项。如果需要滚动，请先让我确认。」先在普通对话的读屏入口选目标、开启悬浮窗，再按界面提示绑定任务和打开目标应用。

## 架构与安全 | Architecture & Safety

箭头从使用者指向依赖。四个标记为 JVM 的模块在普通 JDK 上构建，无 Android 依赖。 [模块 DAG](docs/ARCHITECTURE.md)

```mermaid
flowchart TD
    A[app] --> AG["core-agent · JVM"]
    A --> S["core-skills · JVM"]
    A --> DB[core-storage]
    A --> UI[design-system]
    A --> W["toolpack-workspace · JVM"]
    A --> D[toolpack-device]
    A --> M["toolpack-mcp · JVM"]
    A -->|Office 默认启用| O[toolpack-office]
    A -->|fullImplementation| C[toolpack-cua]
    AG --> S
    DB --> AG
    DB --> S
    UI --> S
    W --> S
    D --> S
    M --> S
    O --> S
    C --> S
    C --> UI
```

Agent 先给模型技能索引，命中后才加载规则和 Schema。模型及 MCP 出站核对资料来源和 HTTPS 目标，授权在执行边界复查。Full 先裁掉敏感输入和未知控件的子树，再读取可披露字段。丢失可信回执的写操作标记为未知。 [技能与卡片协议](docs/SKILL_UI_CONTRACT.md) · [文件写回与撤销](docs/STORAGE_SAF_SPEC.md) · [CUA 安全规格](docs/CUA_SAFETY_SPEC.md)

### 从源码构建

准备 JDK 21、Android SDK Platform 36 和 Build Tools 36.0.0。用 `ANDROID_HOME` 或本地 `local.properties` 指向 SDK，Kotlin/JVM 字节码目标为 17。以下为 Windows 命令，在其他系统用 `./gradlew`。

```powershell
.\gradlew.bat :app:assemblePlayDebug
.\gradlew.bat :app:assembleFullRelease
```

正式发布版本默认开启 R8 和资源裁剪。本地自签名时从受保护的位置注入 `NOEMA_SIGNING_STORE_FILE`、`NOEMA_SIGNING_STORE_PASSWORD`、`NOEMA_SIGNING_KEY_ALIAS`、`NOEMA_SIGNING_KEY_PASSWORD`。缺少签名配置时，Release 构建产出未签名 APK。完整验收任务见 [AGENTS.md](AGENTS.md) 和 [v0.1.0 实测记录](docs/releases/v0.1.0.md)。

### 许可与致谢

Noema 源码采用 Apache-2.0。APK 随附许可文本。感谢霞鹜文楷及其上游 Klee、JetBrains Mono、Apache POI、AndroidX、Kotlin 和 OkHttp 等项目。Noema UI Text 是霞鹜文楷子集，与 JetBrains Mono 一同按 SIL OFL 1.1 分发。其余依赖适用各自的许可。 [Apache-2.0](LICENSE) · [字体许可与来源](design-system/src/main/assets/licenses/fonts/NOTICE.txt) · [Office 依赖与摘要](toolpack-office/build.gradle.kts)

## v0.1.0 公测 | Preview

本版主机单测共执行 184 次，去重为 160 项，全部通过。Full/Play Debug Lint 为 0 错误、0 警告。两种 flavor 分别在 Office 开启和关闭下完成四个 R8 APK 的隔离校验。API 26/36 真机、OEM 悬浮窗和急停、WPS/Office 三格式编辑另存仍待回归。欢迎附上机型、Android 版本、APK 版本及复现步骤。 [提交体验 Issue](https://github.com/2722039978-source/Noema/issues/new) · [发布验收与校验值](docs/releases/v0.1.0.md)
