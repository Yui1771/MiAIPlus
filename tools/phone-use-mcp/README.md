# 电脑控屏

PC 上的 Agent 负责规划，手机上的 MiAIPlus 执行动作并返回新一帧截图、无障碍节点和执行状态。可接入支持 stdio 和图片内容的 MCP 客户端，也可以在 Python 脚本中直接调用设备层。

## 准备

仅限已获手机授权的受信任电脑。通过 USB 调试或无线调试连接手机，运行 `adb devices` 确认设备状态为 `device`，将下方命令中的 `SERIAL` 换成目标序列号。

独立 Debug 包（`io.github.miaiplus.pc`）可与正式版共存。两者均显示为「MiAIPlus」，共存版首页顶部有「电脑控屏」入口。从项目根目录执行以下命令，Windows 使用 `.\gradlew.bat`。

```sh
./gradlew -PphoneUseStandalone=true :app:assembleDebug
adb -s SERIAL install -r -t app/build/outputs/apk/debug/app-debug.apk
```

以下示例使用共存版。普通 Debug 包 `io.github.miaiplus` 构建时去掉 `-PphoneUseStandalone=true`，启动时去掉 `--standalone` 或 `standalone=True`。

1. 在对应应用的「首页 → 控屏」打开「启用控屏工具」，动作协议选 Phone Use，开启该应用的无障碍服务。在「首页 → 插件」启用所需的前台或后台控屏插件。后台虚拟屏需要 [Root 和显示隔离能力](../../docs/background-display.md)。
2. 共存版从「首页 → 电脑控屏」进入，普通 Debug 版从「首页 → 运行状态 → 电脑控屏」进入。开启「允许电脑控屏」并允许通知。已获 ADB 授权的电脑可在本次开机内读取屏幕和操作手机，最长 8 小时。通过手机通知确认敏感操作或停止任务。停止任务和断线后授权仍有效，关闭开关即撤销。
3. 使用 Python 3.10+。接入 MCP 时，在项目根目录安装依赖，可使用虚拟环境。[MCP Python SDK](https://github.com/modelcontextprotocol/python-sdk)、[jsonschema](https://github.com/python-jsonschema/jsonschema) 和 [AnyIO](https://github.com/agronholm/anyio) 均采用 MIT 许可。

```sh
python -m pip install -r tools/phone-use-mcp/requirements.txt
```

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
| `--standalone` | 连接 MiAIPlus 共存版。省略时只连接普通 Debug 包 |
| `--serial SERIAL` | 限定该服务只使用指定设备。多个设备也可以共用服务，每次开始会话时指定 serial |
| `--timeout 150` | 等待手机返回结果的秒数，包含手机端用户确认时间。客户端工具超时也应为确认留足时间 |
| `--artifacts DIR` | 可选。每次会话建立独立目录，保存每次返回的 JPEG 和 JSON 执行摘要。回复中的 artifacts 给出实际路径。截图含屏幕内容，建议使用项目忽略的 work/ 子目录 |

## 使用

先让 Agent 调用 `phone_devices` 检查连接。确认 `bridge.enabled`、`accessibility` 和所需的 `foreground` 或 `background` 插件为真。后台能力以创建虚拟屏的实际结果为准。

同一 MiAIPlus 实例一次只运行一个控屏任务。前台和后台共用这个名额，普通 Debug 版的小爱控屏也在其中。通过连接和插件检查后，其他 Agent 的 `phone_start` 遇到占用即返回 `busy`，不排队，也不会自动加开虚拟屏。普通版和共存版各自管理任务，同一部手机请统一从一个实例操作。并行测试可用 `serial` 分别指定不同手机或模拟器。

| 工具 | 参数及行为 |
| --- | --- |
| `phone_start` | 提供任务 `goal`、可选的 `serial` 和 `display`（默认 `foreground`，虚拟屏用 `background`），返回首次观察。需要查询可启动应用的包名时加 `include_apps: true`，返回 `available_apps`，默认关闭 |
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

后续调用绑定到原设备。后台会话只操作所选虚拟屏，冲突或失败时停止。手机端同签名 Debug 覆盖安装会在原授权有效期内尝试恢复服务。如果通知没有恢复，可打开应用查看授权状态。断线后原会话、观察和引用失效，操作效果可能未知。重新调用 `phone_start` 时会短暂等待连接恢复，从新画面重新规划。

Android 14 及以上由手机调用系统 `takeScreenshotOfWindow` 检查目标屏上的窗口。空白虚拟屏返回 `launch_only: true` 时，先用 `launch` 打开应用。

Android 13 由电脑在发送动作前、交付或保存观察前通过 ADB 核对目标屏的 WindowManager 元数据。发现可见安全窗口、找不到可见窗口或无法解析时，结束会话并丢弃本次观察。此路径仅经模拟验证，两次检查之间仍可能发生窗口切换。

## Python 直接调用

在此目录运行，或将 `tools/phone-use-mcp` 加入 `PYTHONPATH`。设备层仅依赖 Python 标准库。`call` 接受与 MCP 工具同名或省略 `phone_` 前缀的操作，返回 `(dict, JPEG 字节或 None)`；失败抛出带 `code` 的 `PhoneError`。离开上下文时关闭本客户端连接，释放未完成任务。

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
