# Noema Linux 环境

从 Full 的抽屉打开「Linux 环境」。默认选择内置 Alpine，ARM64 设备安装镜像后可运行 Bash、Git、curl、jq、SQLite、GCC 和 Python。也可切到已有 Linux 主机或本机 Termux sshd。普通对话里的三个 Linux 技能和本地 stdio MCP 走同一个 SSH/SFTP 执行接口。

## 双后端

| | 内置 Alpine 虚拟机 | 外部 Linux (SSH) |
| --- | --- | --- |
| 执行 | APK 中的 Termux aarch64 QEMU，SSH 到 Alpine Dropbear | SSH 到用户配置的用户名、主机和端口 |
| 认证 | 私钥驻内存，公钥通过只读种子盘注入。系统提供 Ed25519 时使用该签名，兼容路径使用 P-256 | 初次探测只验证主机公钥，用户比对并固定 SHA-256 后才认证。公钥变更立即拒绝。密码或私钥走本机硬件凭据仓 |
| 工作区 | 内置来宾把旧版镜像启动时的 9p 交换挂载移至 /mnt/noema-exchange，离线清除旧版可见的 w-*，再为 /workspace 挂载独立 tmpfs。带工作区的 exec 和 python 以持久系统盘为只读后备，使用独立 QCOW2 写层，不挂载 9p；QEMU 暂停打开写层后立即 unlink，调用结束回收整个进程。每个租约前后在锁内卸载并重新挂载，核验空目录，清理失败则停机 | 使用登录用户的 `~/.noema-workspace/<workspaceId>`，同步调用使用独立临时子目录 |
| 网络 | 受限 `net0` 只经环回随机端口转发 SSH。QEMU 暂停启动，QMP 先断开 NAT `net1` 再继续。控制网口只用受限 IPv4；联网网口使用双栈 slirp。联网租约启用前读取 Android 当前网络的可用 DNS，缺少上游或来宾 IPv6 路由时提示并拒绝执行。租约结束时断开 NAT，无法恢复时停止虚拟机 | 由外部主机控制出站。Noema 核对目标、命令、披露来源和工作区授权后逐次确认 |
| 生命周期 | 校验导入或从发布页加载镜像，读基础盘、写覆盖盘。空闲 30 秒通过 QMP stop 温待机，后续工作通过 cont 唤醒并核验 query-status；用户可选空闲满 5、15 或 30 分钟关机。支持重置覆盖盘和磁盘快照 | 配置和公钥证据保存在应用私有目录，SSH 会话随执行释放 |

Full 的 Android 构建提取原生库到 `nativeLibraryDir`，以该目录为动态库查找路径运行 QEMU。镜像标签默认 v0.1.6，可独立选择同一官方仓库的发布标签，启用前核对发布摘要、归档清单及成员 SHA-256。下载中断后保留按预期 SHA 命名的私有分片；仅完整匹配 Content-Range 才追加，服务端返回完整正文则从头写入。安装前核对整个归档及成员。后续启动使用本进程的 inode、ctime、设备号和长度缓存；不支持可信元数据或文件变动时重新计算 SHA。SAF 导入同样校验归档和成员。工作区是来宾唯一挂载的 Android 目录。退到后台时，缺少前台服务租约的活动 Linux 操作取消，无租约的空闲 VM 立即关机。持有运行中租约的对话轮和用户确认的镜像下载可继续。后台执行失去租约、用户停止执行或 VM 空闲超时后，内置 VM 关闭。 [v0.1.6 Alpine 镜像](https://github.com/2722039978-source/Noema/releases/download/v0.1.6/noema-alpine-aarch64.tar.gz)

外部 SSH 的范围检查使用 SFTP `lstat` 和规范路径核对，拒绝经符号链接访问文件。外部主机及其账户权限决定该主机上命令的实际访问范围。外部 SSH 账户可自行持久化其读取的数据。内置 VM 带工作区执行时，即使命令把输入复制到 /root，写入也仅留在本次调用的临时系统盘。未同步工作区时，常规系统环境可持久保存用户安装的数据。升级后使用 guest-v2/overlay.qcow2。从旧版 guest/overlay.qcow2 读取已删除扇区或恢复内部快照仍可能找回数据，所以旧盘、主机指纹和全部快照原样保存在私有目录，日常运行、回滚和重置只使用新代际。用户需要在新系统盘重新安装所需软件包，原有 SSH 配置和 VM 设置继续使用。

## Agent 技能与回收

| 技能 | 用法 |
| --- | --- |
| `linux.exec` | 支持 `timeoutSec`、`network`、`syncWorkspace`、`exportPaths`。默认离线并同步已选工作区。外部 SSH 优先使用 Bash，主机无 Bash 时使用 `sh` |
| `linux.python` | `code` 上限 32 KiB，按 UTF-8 字节计。完整审批参数的 JSON 上限 36 KiB。用临时 Python 文件执行代码，逐个传递 `arguments`。将图片、表格或数据写到相对路径并提交 `exportPaths` |
| `linux.packages` | `list` 与 `install`。`auto` 检测 apk 或 apt，`pip` 使用用户的 Noema Python 环境。安装、升级与卸载逐次确认。支持 \`==\`、\`>=\` 与 pip extras。requirements.txt 需提供工作区相对路径和预期 SHA-256，解析包名版本行及注释，拒绝 URL、pip 选项、递归包含及本地文件 |

命令返回独立 stdout、stderr、退出码和实际耗时。每路捕获上限 256 KiB，达到上限时在日志中标明。已确认的离线免逐次确认只适用于内置 VM，结构化装包和联网仍逐次确认。临时对话没有 Linux 或本地 MCP 的技能索引与执行端口。

执行前记录同步文件的真实 SHA-256。单次选区上限为 1,024 项和 24 MiB，每个文件最多 8 MiB。本次快照逐文件核对回读 SHA，结束时释放整个工作区 tmpfs。零退出时，自管工作区的 UTF-8 文本按基线有条件提交，支持整轮撤销。SAF 的现有文件生成草稿，覆盖原件仍需独立确认链。新增二进制、无法回写的候选和指定导出按上限保留为交付文件。非零退出保留已有文件的诊断草稿和有界导出。成功退出后，仅对事前在 deletePaths 中逐项确认、自管存储版本与 SHA 均未变化、SFTP 复查确实已不存在的文件产生可撤销删除回执；其余删除写入日志供核对。图片经本机解码、重新编码和回读后生成图集。断开时保留未知效果，禁止自动重跑。

## 手动终端与回环预览

Linux 环境页可连接带 PTY 的交互终端，命令由用户逐行发送。显示区使用 JetBrains Mono 并保留最近 16 Ki 字符，串口日志可实时查看。外部 SSH 在认证前核对固定主机公钥。内置终端持有整个离线 VM 租约。退出页面、进入后台、停止或更换配置会关闭终端。

用户可在连接内置终端前批准一个 1024–65535 的 guest 回环端口。服务启动后手动点“核验并开启预览”，用已固定主机公钥的 SSH 执行新镜像内置的预览助手。助手核对指定来宾回环端口在监听后，Android 才在 127.0.0.1 的随机端口开放只读 HTTP。每次只向已批准的 127.0.0.1 端口发送一个 GET/HEAD，响应上限 2 MiB。Linux 环境页可在当前会话中用原生文本控件预览根页面 HTML 正文、纯文本或 JSON。回环 HTTP 另可读取样式、脚本、图片和字体。拒绝外域、重定向及升级协议，丢弃 Cookie、认证头与写入请求。终端退出时关闭监听和在途请求。本机访问需要该次终端生成的随机 URL，关闭后失效。旧 v0.1.6 镜像没有该助手，仅提供 PTY；外部 SSH 仅提供 PTY。Dropbear 的双向转发禁令在新旧镜像均生效。

## 本地 stdio MCP

在管理页为当前后端录入启动命令并探测。合法的工具按 `mcp.local.<serverId>.<tool>` 注册。一次连接的 `stdin` 和 `stdout` 用 UTF-8 换行分隔 JSON-RPC，`stderr` 独立保留有界诊断。调用前重新核验工具签名和权限，校验输入 Schema 与返回值。合法文本写入已核验的交付文件，只把有界摘要送入后续模型请求。图表、图片与文件内容沿用本机校验。混合返回保留文本及其他产物各自的模型回执和来源。探测、外部 SSH、联网以及关联工作区的调用均逐次关闭通道。内置离线 VM 的普通调用可在同一轮、同一 Server、同一配置代际复用一个 stdio 进程，每次调用仍须本机批准并复核来源。空闲 30 秒、轮次结束、急停或配置失效会回收连接。其他 VM 操作排队时，正在执行的调用完成后释放租约；后端先确认整个 VM 进程已退出，再允许后续操作启用网络。Server 写入的磁盘数据随其 Linux 后端保存。 [MCP stdio transport](https://modelcontextprotocol.io/specification/2025-11-25/basic/transports)

## 构建与验收

Linux 运行时体积单列，Office 的压缩 APK 增量预算维持 25 MiB。Play 的类路径、R8 映射、DEX、Manifest 和 APK 资源检查排除 Linux/本地 MCP 运行实现，共用的 `LinuxCenter` 序列化标记只在 Full 注册导航。 [镜像与引擎构建](../tools/linux-runtime/README.md) · [v0.1.7 验收记录](releases/v0.1.7.md)

实现参考 Linxr 的 Android 上 QEMU/Alpine 生命周期与 Podroid 的来宾启动管线。 [Linxr](https://github.com/AI2TH/Linxr) · [Podroid](https://github.com/ExTV/Podroid)
