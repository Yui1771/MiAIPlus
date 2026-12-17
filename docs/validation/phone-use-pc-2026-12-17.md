# 电脑端 Phone Use 验证

2026-12-17 UTC，Xiaomi 23054RA19C，Android 15 / API 35。电脑通过官方 MCP 客户端和 Python 设备层发出确定性指令，未调用真实模型。[电脑控屏指南](../../tools/phone-use-mcp/README.md)

## v2 配对与非调试构建

基于 `29beb80` 的开发工作树，使用优化的共存 Preview（`io.github.miaiplus.pc`，开发签名）。检查 APK 清单及安装状态，确认未启用调试。以下摘要用 APK SHA-256 前 16 位区分构建。

- `1e6a4efb56e1bbf4` 上验证未配对拒绝、两端核对码和电脑指纹一致、手机拒绝后仍无法连接，以及确认后的加密通信。MCP 协商 `2025-11-25`、列出 6 个工具，读取节点与 JPEG，返回首页、按文字点击、等待目标、结束任务均通过。另一个客户端申请前后台都收到 `busy`，任务执行时新的配对请求收到 `pairing_busy`。
- 任务中覆盖安装 `f202b883a36284a6` 后，旧会话返回 `session_lost`，服务在打开首页前按原期限恢复。使用已有配对创建新任务成功。用同一台电脑的两个独立临时身份验证逐个解除配对。移除空闲身份后它再次连接返回 `pairing_required`，另一身份的任务仍可观察并结束。移除正在控屏的身份后旧会话失效。测试完成后已清除两份测试配对和临时权限。
- 普通 Debug、Release、Preview 和 Debug AndroidTest 构建成功，Debug／Release Lint 分别为 0 错误、55／45 条警告。普通签名 Release（`5484199edc5bfa33`）已核对包名、签名、对齐、模块注册、电脑服务与调试组件隔离。该签名包的小爱注入、后台虚拟屏成功路径未在本轮实测。
- 共存构建定向测试 101/101 通过。普通 Windows 单测 528/529，遗留缓存替换用例在 WSL2 单独执行通过，详见下文。Windows 和 WSL2 的电脑端模拟回归各通过 28/28 项。Android 13 的安全窗口元数据检查仍限模拟与转储验证。

## v1 共存 Debug 实机

以下为基于 `e763a9c` 的旧协议验证，对应 `phone-use-v1.0.4` 发布前的开发构建。

跨应用与安全窗口测试使用 SHA-256 前缀 `bbd7491a7acd952e`。停止任务按编号取消、设备忙碌状态和握手校验收紧后，使用 `49d9eeeee89c6614` 复测连接、首页导航、两个客户端争用、正常结束和任务中撤销授权。

- MCP stdio 协商 `2025-11-25`，列出 6 个工具。验证 `tree`、`image`、`both` 和 `auto`，等待超时可取新观察和图片。动态按钮实际点击两次，旧观察返回 `stale_observation`，过期目标返回 `validation_error`。
- 通过应用列表和包名启动独立测试应用，等待目标包名和文字，进入编辑页，按资源 ID 聚焦，输入中文并保存回读。布局变化时拒绝旧点击，重新观察后继续。两个「选中」按钮触发 `selector_ambiguous`，步数不变。用新候选仅点中第二个，归一化滑动两次到达列表底部。
- 在 MiAIPlus 的 Compose 页面按文字进入插件和控屏配置，读取开关状态，返回首页并核对本地记录。简单测试页观察约 0.3–0.8 秒，点击并等待约 1.4 秒。复杂设置页单步约 4.5–6 秒，默认 3 秒等待曾超时，改用 10 秒完成。以上为单机抽样，未做 ADB 性能对照。
- 两个独立客户端争用同一实例时，后来的前台、后台请求都返回 `busy`。单独申请后台虚拟屏时，共存包无权启动 `su`，任务停止，前台测试页保持原状，任务占用解除。成功创建及操作虚拟屏仍待实机验证。
- 两个应用的 `FLAG_SECURE` 测试页均中止会话，未交付受保护的观察。敏感点击触发手机通知，取消后点击计数仍为零。等待中断、关闭授权均释放任务，撤销后旧会话返回 `session_lost`，状态查询返回 `bridge_disabled`。手动允许路径由 Robolectric 覆盖。
- 同签名覆盖安装恢复原期限内的授权，旧会话失效，新任务可启动。撤销后覆盖安装不会恢复服务。测试结束后保留共存版，关闭电脑授权，撤回临时无障碍和通知权限，移除独立测试应用，核对套接字和 ADB 转发已清除。

## v1 构建与回归

- `python tools/phone-use-mcp/test_server.py -v` 在 Windows（Python 3.14、MCP SDK 1.28.1）和 WSL2 Linux（Python 3.13、MCP SDK 1.30.0）各通过 22/22 项。使用真实 stdio 和模拟设备，覆盖协议协商、握手、取消、选择设备和错误恢复。另在 Linux 确认标准输入保持开启时，SIGINT 和 SIGTERM 可中止挂起请求并关闭设备层。
- 最终共存 Debug 定向单测 81/81，覆盖电脑控屏、观察、Provider 及设置页状态，构建及 Lint 通过。常规 Debug、Release、Preview、Debug AndroidTest 均构建成功，Debug 和 Release Lint 分别为 0 错误、54 和 40 条警告。检查 APK 清单、DEX 和模块元数据，共存包未注册 Xposed 模块，Release 和 Preview 不含电脑桥接服务。
- Windows JDK 21 的 `:app:testDebugUnitTest` 最终复跑通过 515/516。唯一失败为 `ModelsDevCatalogTest.staleCacheUsesValidatorsAnd304RenewsTimestampAcrossRestart`。用 Temurin 21.0.7、Robolectric API 33 对照，当前代码与基线在 Windows 均读到旧值，WSL2 单独运行该用例均通过。最小探针显示 Windows 的 `File.renameTo` 无法覆盖已有文件，导致 `AtomicFile` 写入的新值未生效。首次全量构建中 `EtaBridgeTest` 另有一次异步消息队列断言失败，单独执行四轮及全量复跑均通过。
- Android 13 窗口保护仅验证了模拟元数据和 API 35 测试应用的窗口转储。Android 13 的动作前、回传前检查之间仍存在窗口切换的时间差。
