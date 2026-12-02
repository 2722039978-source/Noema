# Noema Linux 环境

从 Full 的抽屉打开「Linux 环境」。默认选择内置 Alpine，ARM64 设备安装镜像后可运行 Bash、Git、curl、jq、SQLite、GCC 和 Python。也可切到已有 Linux 主机或本机 Termux sshd。普通对话里的三个 Linux 技能和本地 stdio MCP 走同一个 SSH/SFTP 执行接口。

## 双后端

| | 内置 Alpine 虚拟机 | 外部 Linux (SSH) |
| --- | --- | --- |
| 执行 | APK 中的 Termux aarch64 QEMU，SSH 到 Alpine Dropbear | SSH 到用户配置的用户名、主机和端口 |
| 认证 | 私钥驻内存，公钥通过只读种子盘注入。系统提供 Ed25519 时使用该签名，兼容路径使用 P-256 | 初次探测只验证主机公钥，用户比对并固定 SHA-256 后才认证。公钥变更立即拒绝。密码或私钥走本机硬件凭据仓 |
| 工作区 | 9p 仅挂载专用交换目录。Android 从未共享区写好快照后原子移入，回读和回收通过限定路径的 SFTP。9p 缺失时走来宾磁盘上的 SFTP | 使用登录用户的 `~/.noema-workspace/<workspaceId>`，同步调用使用独立临时子目录 |
| 网络 | 受限 `net0` 只经环回随机端口转发 SSH。QEMU 暂停启动，QMP 先断开 NAT `net1` 再继续。联网租约启用前从 Android 活跃网络筛选 IPv4 DNS，缺少可用地址时提示并拒绝启用。租约结束时断开 NAT，无法恢复时停止虚拟机 | 由外部主机控制出站。Noema 核对目标、命令、披露来源和工作区授权后逐次确认 |
| 生命周期 | 校验导入或从发布页加载镜像，读基础盘、写覆盖盘。支持空闲关机、重置覆盖盘和 QMP 磁盘快照 | 配置和公钥证据保存在应用私有目录，SSH 会话随执行释放 |

Full 的 Android 构建提取原生库到 `nativeLibraryDir`，以该目录为动态库查找路径运行 QEMU。v0.1.7 沿用 v0.1.6 发布的已验签 Alpine 镜像，启用前核对发布摘要、归档清单及成员 SHA-256。SAF 导入同样校验归档和成员。工作区是来宾唯一挂载的 Android 目录。退到后台时，只有缺少前台服务租约的活动 Linux 操作会被取消。持有运行中租约的对话轮和用户确认的镜像下载可继续。后台执行失去租约、用户停止执行或 VM 空闲超时后，内置 VM 关闭。 [v0.1.6 Alpine 镜像](https://github.com/2722039978-source/Noema/releases/download/v0.1.6/noema-alpine-aarch64.tar.gz)

外部 SSH 的范围检查使用 SFTP `lstat` 和规范路径核对，拒绝经符号链接访问文件。外部主机及其账户权限决定该主机上命令的实际访问范围。已授权的来宾程序也可以在自己的磁盘内保存它读取过的数据。

## Agent 技能与回收

| 技能 | 用法 |
| --- | --- |
| `linux.exec` | 支持 `timeoutSec`、`network`、`syncWorkspace`、`exportPaths`。默认离线并同步已选工作区。外部 SSH 优先使用 Bash，主机无 Bash 时使用 `sh` |
| `linux.python` | `code` 上限 32 KiB，按 UTF-8 字节计。完整审批参数的 JSON 上限 36 KiB。用临时 Python 文件执行代码，逐个传递 `arguments`。将图片、表格或数据写到相对路径并提交 `exportPaths` |
| `linux.packages` | `list` 与 `install`。`auto` 检测 apk 或 apt，`pip` 使用用户的 Noema Python 环境。安装只传有效包名并请求联网确认 |

命令返回独立 stdout、stderr、退出码和实际耗时。每路捕获上限 256 KiB，达到上限时在日志中标明。已确认的离线免逐次确认只适用于内置 VM，结构化装包和联网仍逐次确认。临时对话没有 Linux 或本地 MCP 的技能索引与执行端口。

执行前记录同步文件的真实 SHA-256。零退出时，自管工作区的 UTF-8 文本按基线有条件提交，支持整轮撤销。SAF 的现有文件生成草稿，覆盖原件仍需独立确认链。新增二进制、无法回写的候选和指定导出按上限保留为交付文件。删除写入日志供核对。图片经本机解码、重新编码和回读后生成图集。断开时保留未知效果，禁止自动重跑。

## 本地 stdio MCP

在管理页为当前后端录入启动命令并探测。合法的工具按 `mcp.local.<serverId>.<tool>` 注册。一次连接的 `stdin` 和 `stdout` 用 UTF-8 换行分隔 JSON-RPC，`stderr` 独立保留有界诊断。调用前重新核验工具签名和权限，校验输入 Schema 与返回值。合法文本写入已核验的交付文件，只把有界摘要送入后续模型请求。图表、图片与文件内容沿用本机校验。混合返回保留文本及其他产物各自的模型回执和来源。Server 进程随探测或调用通道启动和关闭，持久数据可由 Server 保存在其 Linux 后端。 [MCP stdio transport](https://modelcontextprotocol.io/specification/2025-11-25/basic/transports)

## 构建与验收

Linux 运行时体积单列，Office 的压缩 APK 增量预算维持 25 MiB。Play 的类路径、R8 映射、DEX、Manifest 和 APK 资源检查排除 Linux/本地 MCP 运行实现，共用的 `LinuxCenter` 序列化标记只在 Full 注册导航。 [镜像与引擎构建](../tools/linux-runtime/README.md) · [v0.1.7 验收记录](releases/v0.1.7.md)

实现参考 Linxr 的 Android 上 QEMU/Alpine 生命周期与 Podroid 的来宾启动管线。 [Linxr](https://github.com/AI2TH/Linxr) · [Podroid](https://github.com/ExTV/Podroid)
