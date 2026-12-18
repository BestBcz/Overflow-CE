# Overflow-CE 1.1.2 连接恢复说明

本版针对 Overflow 主动连接 OneBot 服务端的场景。反向连接仍由协议端发起。1.1.1 的 `overflow.json` 可以直接使用。从 1.0.7 更新时，请先[备份并迁移连接配置](Overflow-CE.md#备份和切换)。

## 判断连接状态

在 Mirai Console 中执行 `/overflow status`。每条活动的正向连接会显示账号、阶段、重连次数、最近的发送与接收时间、OneBot 回执、Pong 和最近一次断开的时间及原因。反向连接显示账号与在线状态。命令不会输出令牌、原始地址或对端传入的关闭文本。

- **握手中** 表示已开始建立 WebSocket，握手超过 15 秒会按配置重试。
- **核验账号中** 表示已重连，正在调用 `get_login_info`。核验最长 10 秒。仅当接口成功且返回原账号时才放行业务请求并重置重试次数。核验期间暂存原账号的事件，最多 64 条且合计不超过 1,048,576 个字符。核验失败、超时或队列超限会关闭该连接并消耗原有重试预算。
- **已连接** 表示 WebSocket 已建立。最近发送时间表示消息进入本机发送队列。Pong 表示 WebSocket 对端有响应。OneBot 回执包含业务响应及只读探测的响应。以上信号都不能单独证明 QQ 网关在线或某条消息已送达。
- **等待重连** 和 **轮次休息中** 会显示剩余等待时间。需要立即重试时可执行 `/overflow reconnect <账号>`，将最后一项替换为目标 Bot 的数字 ID。主动停止、父任务取消或重试耗尽且禁用休息时，连接退出巡检。

## 心跳与探测

`heartbeat_check_seconds` 默认 60 秒。保留 Java-WebSocket 的 Ping/Pong 检测，并由独立巡检检查握手、Pong、登录核验和重试任务。若重试任务意外中断，巡检沿用原有等待截止时间和重试次数。

已知登录账号后，连续 3 个心跳周期没有 OneBot 回执时，会发送只读的 `get_login_info`。收到正常响应无需重连。未响应时等待 10 秒后再探测一次，连续两次超时且仍无业务回执，或探测明确返回失败、账号不符时，关闭当前连接并按配置重试。不会自动重发业务请求。

设为 `0` 关闭定时 Ping/Pong 和空闲探测。握手超时、重连后的账号核验和等待任务巡检仍生效。若使用 Koishi，此处检测的是 Overflow 到 Koishi 这一段。Koishi 到 QQ 网关的连接须在 Koishi 侧核对。

## 可选的指数退避

在顶层或单条正向连接中合并以下字段。单条连接优先，其他字段保留现有值。

```json
{
  "retry_times": 5,
  "retry_wait_mills": 5000,
  "retry_max_wait_mills": 30000,
  "retry_rest_mills": 60000,
  "heartbeat_check_seconds": 60
}
```

示例中每轮依次等待 5、10、20、30、30 秒。次数耗尽后休息 60 秒再连接，下一轮恢复基础间隔。省略 `retry_max_wait_mills` 或设为 `0`，仍按 5 秒固定间隔重试。通过代码接入时也可用 `BotBuilder.retryMaxWaitMills(30000)`。

`retry_times < 1` 或 `retry_wait_mills < 0` 禁用自动重连。`retry_rest_mills < 0` 表示次数耗尽后停止。

## 本地构建和验证

在 Windows 下使用 JDK 17 和仓库 Gradle Wrapper 执行以下命令。

```powershell
.\gradlew.bat test :overflow-core-all:shadowJar
Get-FileHash -Algorithm SHA256 .\overflow-core-all\build\libs\overflow-core-all-1.1.2-all.jar
```

备份原核心及配置后，在隔离副本中替换为 `overflow-core-all-1.1.2-all.jar`，确保只加载一个核心。启动后验证收发、回执及状态，在测试端模拟断线，确认重连后账号保持一致、收发恢复。若需回滚，先停止实例，再成套恢复备份。
