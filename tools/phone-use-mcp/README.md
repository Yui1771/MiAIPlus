# 电脑控屏

PC 上的 Agent 负责规划，手机上的 MiAIPlus 执行动作并返回新一帧截图、无障碍节点和执行状态。可接入支持 stdio 和图片内容的 MCP 客户端，也可以在 Python 脚本中直接调用设备层。

## 准备

仅限已获手机授权的受信任电脑。通过 USB 调试或无线调试连接手机，运行 `adb devices` 确认设备状态为 `device`，将下方命令中的 `SERIAL` 换成目标序列号。

Release、Preview 和 Debug 共用 v2 协议。请从同一发布页下载手机 APK 和电脑端脚本。从旧版协议升级时，请同时更新两端。

普通版（`io.github.miaiplus`）同时提供小爱模块。共存版（`io.github.miaiplus.pc`）独立安装，首页顶部有「电脑控屏」入口，不注册第二个 LSPosed 模块。两个包均显示为「MiAIPlus」。以下示例使用共存版，普通版去掉 `-PphoneUseStandalone=true`、`--standalone` 和 `standalone=True`。

本地开发可从项目根目录安装优化的共存 Preview，Windows 使用 `.\gradlew.bat`。Preview 使用开发签名，Release 需单独签名。已有同包名应用时，覆盖安装要求签名一致。

```sh
./gradlew -PphoneUseStandalone=true :app:assemblePreview
adb -s SERIAL install -r -t app/build/outputs/apk/preview/app-preview.apk
```

## 首次连接

1. 在「首页 → 控屏」启用控屏工具，动作协议选 Phone Use，开启该应用的无障碍服务。小米手机还需允许「后台弹出界面」，否则 `launch` 打不开大多数应用。在「首页 → 插件」启用所需的前台或后台控屏插件。后台虚拟屏需要 [Root 和显示隔离能力](../../docs/background-display.md)。
2. 进入「插件 → 电脑控屏」，允许通知并开启「允许电脑控屏」。电脑只要已经通过 USB 或无线调试获得 ADB 授权，就可以直接连接，不需要 MiAIPlus 的第二组配对码。连接多台手机时追加 `--serial SERIAL`。

```sh
python -m pip install -r tools/phone-use-mcp/requirements.txt
python tools/phone-use-mcp/server.py --standalone
```

3. 运行 MCP 服务后即可使用。首次连接时，确认手机系统弹出的 ADB 调试授权。

同一系统用户下的多个 Agent 共用电脑身份。Windows 的私钥由当前用户的 DPAPI 保护，位于 `%LOCALAPPDATA%\MiAIPlus\PhoneUse`。Linux 和 macOS 使用当前用户私有的 `$XDG_CONFIG_HOME/miaiplus/phone-use`，配置根目录默认是 `~/.config`。这些密钥用于连接加密和完整性校验，不再作为额外的手机配对步骤。

控屏开关本次开机内最长有效 8 小时。关闭开关会中止任务，下次开启后已通过 ADB 授权的电脑可直接连接。要删除某台电脑的访问权，请在 Android 开发者选项中撤销 USB 调试授权，或关闭 MiAIPlus 的「允许电脑控屏」。停止单个任务可使用手机通知。敏感操作在通知上逐次确认，看不到通知按钮时（如 HyperOS）点按通知即可打开确认窗口，60 秒未确认会停止任务。

## 手机 MCP 服务

如果电脑上已经有支持远程 MCP 的客户端，可以改用手机端服务，不需要在电脑上安装 ADB、Python 或 MiAIPlus 脚本。打开手机「插件 → 电脑控屏 → 手机 MCP 服务」，页面会显示局域网 HTTP 地址和访问令牌。手机的设置要求与上方第 1 步相同。点「复制客户端配置」可得到下面的完整配置，也可在客户端中分别填写 URL 和 `Authorization` 请求头：

```json
{
  "mcpServers": {
    "miaiplus": {
      "type": "http",
      "url": "http://192.168.1.20:28765/mcp",
      "headers": {"Authorization": "Bearer <手机显示的令牌>"}
    }
  }
}
```

Claude Code 用户也可以执行一次下面的命令，之后直接在对话中让它操作手机：

```sh
claude mcp add --scope user --transport http miaiplus http://192.168.1.20:28765/mcp --header "Authorization: Bearer <手机显示的令牌>"
```

「开机自动开启」默认关闭。打开后，手机重启完成时会自动开启服务。小米手机还需在系统的「自启动」设置中允许 MiAIPlus。重启后要先解锁手机才能控屏。

服务只在开关打开期间监听，关闭开关会停止端口并取消正在执行的控屏会话。端口和令牌保持不变，客户端只需配置一次。端口 28765 被占用时会临时改用其他端口，以页面显示为准。手机的局域网 IP 变化后需要更新地址，可在路由器中为手机固定 IP。地址只适用于与手机处于同一局域网的客户端。

持有令牌的设备可以读取屏幕和操作手机。HTTP 连接未加密，同一网络中能截获流量的设备可能取得令牌和屏幕内容，请仅在可信网络中使用，其他情况改用 ADB 方式。令牌泄露时在同一页面点「重置令牌」，旧令牌立即失效。服务拒绝带 `Origin` 请求头的网页请求。

控屏会话归属于 `Mcp-Session-Id`，断开 TCP 连接后可继续使用。任务连续 4 分钟没有新的调用会自动停止，客户端也可用 `phone_cancel`、`notifications/cancelled` 或 `DELETE` 主动结束。工具与下方 ADB 方式相同，但没有 `serial` 参数。Android 13 无法在手机端核对安全窗口，`phone_start` 会返回 `unsupported`，请使用 ADB 方式。

## 配置 MCP 客户端

通用的 stdio 启动配置如下。把路径替换为已安装依赖的 Python 和脚本的绝对路径。Windows 路径可写成 `D:/project/...`。

```json
{
  "mcpServers": {
    "miaiplus": {
      "command": "/path/to/python",
      "args": ["/path/to/MiAIPlus/tools/phone-use-mcp/server.py", "--standalone"]
    }
  }
}
```

也可在对应客户端中注册服务。

```sh
claude mcp add --transport stdio miaiplus -- /path/to/python /path/to/MiAIPlus/tools/phone-use-mcp/server.py --standalone
codex mcp add miaiplus -- /path/to/python /path/to/MiAIPlus/tools/phone-use-mcp/server.py --standalone
```

脚本参数可以追加到 `args` 或脚本路径之后。

| 参数 | 用途 |
| --- | --- |
| `--adb PATH` | 指定 platform-tools 的 adb，默认从 PATH 查找 |
| `--standalone` | 连接 MiAIPlus 共存版。省略时连接普通版 |
| `--serial SERIAL` | 限定该服务只使用指定设备。多个设备也可以共用服务，每次开始会话时指定 serial |
| `--timeout 150` | 等待手机返回结果的秒数，包含手机端用户确认时间。客户端工具超时也应为确认留足时间 |
| `--artifacts DIR` | 可选。每次会话建立独立目录，保存每次返回的 JPEG 和 JSON 执行摘要。回复中的 artifacts 给出实际路径。截图含屏幕内容，建议使用项目忽略的 work/ 子目录 |

## 使用

先让 Agent 调用 `phone_devices` 检查连接。确认 `bridge.enabled`、`accessibility` 和所需的 `foreground` 或 `background` 插件为真。后台能力以创建虚拟屏的实际结果为准。

同一 MiAIPlus 实例一次只运行一个控屏任务。前台和后台共用这个名额，普通版的小爱控屏也在其中。通过连接和插件检查后，其他 Agent 的 `phone_start` 遇到占用即返回 `busy`，不排队，也不会自动加开虚拟屏。普通版和共存版各自管理任务，同一部手机请统一从一个实例操作。并行测试可用 `serial` 分别指定不同手机或模拟器。

| 工具 | 参数及行为 |
| --- | --- |
| `phone_start` | 提供任务 `goal`、可选的 `serial` 和 `display`（主屏 `foreground`，虚拟屏 `background`，省略时采用「电脑控屏 → 默认执行屏幕」，初始为主屏），返回首次观察。需要查询可启动应用的包名时加 `include_apps: true`，返回 `available_apps`，默认关闭 |
| `phone_observe` | 提供 `session`，获取新观察，可指定 `wait_for` |
| `phone_action` | 提供 `session`、最新的 `observation_id`、`action` 及其参数，每次执行一个动作并重新观察，可附带 `wait_for` |
| `phone_finish` | 根据最新观察确认目标达成后，提交 `session` 和可选的 `message` 结束任务 |
| `phone_cancel` | 提供 `session` 中止该会话；操作正在进行时通过断开专属连接请求取消，已发生的操作仍可能生效 |

前三个工具每次调用都可指定 `mode`。默认 `both` 同时返回节点与图片，`tree` 只返回节点，`image` 只返回图片。客户端通过 MCP 的文本块、`structuredContent` 和可选图片块接收结果。

日常回归可用 `auto`，缺少可用目标或等待超时时附图。精简节点省略无关布局容器和默认值 `enabled=true`、`clickable=false`、`editable=false`、`focused=false`，保留 `checked=false`。手机端始终用完整观察校验动作。已知待测包名时，可在首次观察后调用 `phone_action`，传入 `action: "launch"`、`app` 和 `wait_for: {"package": "待测包名"}`，核对实际打开的应用。

例如，在应用已打开的情况下，以下 `phone_action` 参数会点击文字为「插件」的唯一可操作节点，并等待新页面出现。示例中的会话和观察编号要换成本轮实际返回值。

```json
{
  "session": "<session>",
  "observation_id": 1,
  "action": "tap",
  "selector": {"text": "插件"},
  "wait_for": {"text": "MCP 插件", "timeout_ms": 10000},
  "mode": "auto"
}
```

- `tap`、`double_tap`、`long_press` 优先复制最新节点的 `target`，也可选 `selector` 或 `element: [x, y]`，三者互斥。Compose 文本节点可通过父容器响应点击，即使 `clickable=false` 也以 `target` 为准。开关状态可查看 `checked`。
- `selector` 精确匹配 `text`、`description`、`resource_id`，指定的属性需同时满足。多个匹配项时，从新观察的 `candidates` 中选择。
- 每次检查返回的 `status`。页面切换时，目标位置或内容变化会触发 `skipped`，本次动作未执行。根据新观察重新选取目标，页面还在变化时可先调用 `phone_observe` 等待稳定。
- `swipe` 需要 `start` 和 `end` 两个坐标。`coordinate_space` 默认为 JPEG 像素 `image_pixels`，也可按控件边界选择 `screen_pixels` 或使用 0–1000 的 `normalized`。
- `type` 用 `text` 替换已聚焦编辑框的内容，`launch` 用 `app` 指定包名。支持 `back`、`home` 和 `wait`（`duration_ms` 为 100–3000）。敏感提交须标明 `requires_confirmation: true`、`risk_level` 和 `message`。锁屏、密码、验证码等情况交由用户处理。
- `wait_for` 支持包名 `package` 和上述节点属性，可匹配静态文字。`timeout_ms` 为 0–10000，默认 3000。复杂 Compose 页面建议设为 10000。超时仍返回最新观察和 `wait_matched: false`，请核对实际效果再决定下一步。

后续调用绑定到原设备。后台会话只操作所选虚拟屏，冲突或失败时停止。手机端同协议、同签名覆盖安装会在原授权有效期内尝试恢复服务。如果通知没有恢复，可打开应用查看授权状态。断线后原会话、观察和引用失效，操作效果可能未知。重新调用 `phone_start` 时会短暂等待连接恢复，从新画面重新规划。

Android 14 及以上由手机调用系统 `takeScreenshotOfWindow` 检查目标屏上的窗口。空白虚拟屏返回 `launch_only: true` 时，先用 `launch` 打开应用。

Android 13 由电脑在发送动作前、交付或保存观察前通过 ADB 核对目标屏的 WindowManager 元数据。发现可见安全窗口、找不到可见窗口或无法解析时，结束会话并丢弃本次观察。此路径仅经模拟验证，两次检查之间仍可能发生窗口切换。

## Python 直接调用

在此目录运行，或将 `tools/phone-use-mcp` 加入 `PYTHONPATH`。连接后，直接调用设备层只需安装 `cryptography`。`call` 接受与 MCP 工具同名或省略 `phone_` 前缀的操作，返回 `(dict, JPEG 字节或 None)`；失败抛出带 `code` 的 `PhoneError`。离开上下文时关闭本客户端连接，释放未完成任务。

```python
import asyncio
from miaiplus_phone_use import PhoneUse


async def main():
    async with PhoneUse(standalone=True) as client:
        devices, _ = await client.call("devices")
        print(devices)
        view, _ = await client.call("start", goal="检查当前页面的插件入口", mode="tree")
        found = any(node.get("text") == "插件" for node in view["nodes"])
        print("插件入口可见", found)
        await client.call("finish", session=view["session"])


asyncio.run(main())
```

## 验证

在项目根目录执行 `python tools/phone-use-mcp/test_server.py -v`。测试启动真实 MCP stdio 子进程，使用临时 ADB 替身与回环模拟手机验证协议、会话和错误处理。

[MCP Python SDK](https://github.com/modelcontextprotocol/python-sdk)、[jsonschema](https://github.com/python-jsonschema/jsonschema) 和 [AnyIO](https://github.com/agronholm/anyio) 采用 MIT 许可，[cryptography](https://github.com/pyca/cryptography) 采用 Apache-2.0 或 BSD-3-Clause 许可。
