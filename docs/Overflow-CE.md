# Overflow-CE 1.1.1 迁移与回滚

[Overflow-CE 1.1.1](https://github.com/BestBcz/Overflow-CE/releases/tag/v1.1.1) 基于上游 [main 的 df50820](https://github.com/MrXiaoM/Overflow/commit/df508203570b13f3a179272ecf352f16d95e6a35)，包含 v1.1.0 后的 6 个提交。兼容目标为 Mirai Console 2.16.0。沿用上游版本显示规则，运行时会在 `1.1.1` 后附加 Git 提交数。

## 本版变化

- `bots/<账号>/logs` 和 `logs/onebot` 在首次创建、换日或追加时遇到文件占用、权限不足等访问故障，仍向控制台输出消息。每个日志器每分钟最多告警一次。下一条日志重新尝试写入，不补写失败期间的内容。默认仍按日分文件，换日时清理超过一周的旧文件。
- 正向 WebSocket 断开时，结束这条连接上等待回执的请求，由持锁协程自行释放锁。其他连接继续收发。重连不会自动重发未确认的请求，缺少回执时应先核对实际送达情况。
- 日志写入失败不再阻断事件分发、回执匹配或重连。每次断开只调度一次重试，主动关闭和父任务取消会停止等待中的重试。
- 默认每次等 5 秒，尝试 5 次。次数用尽后休息 60 秒再连并重新计数。连接成功即清零。`retry_times < 1` 或 `retry_wait_mills < 0` 禁用自动重连，`retry_rest_mills < 0` 表示次数用尽即停止。单条连接的设置优先于顶层设置。

## 备份和切换

1. 确认启动脚本、实际工作目录和配置路径。配置默认在工作目录的 `overflow.json`，指定了 `-Doverflow.config` 时按指定路径备份。停机后将原核心 JAR、启动脚本或加载器配置、插件、`bots`、`config`、`data` 和配置文件一起备份到运行目录之外。
2. 在独立目录中用副本验证。只替换核心类库，使用 `overflow-core-all-1.1.1-all.jar`，保留原 Mirai Console 和终端。确保运行时只有一个核心实现，旧核心须移出 classpath，检查加载器是否会自动下载旧版。不要把核心放入 `plugins`，也不要使用缺少依赖的 `overflow-core-all-1.1.1.jar`。参见[手动安装说明](install/Raw.md)。
3. **首次启动前迁移配置。** 加载时程序会按新结构重写配置，旧字段可能直接丢失。从 1.0.7 升级时，将顶层 `ws_host` 和 `token` 移到正向连接的 `host` 和 `token`，反向连接则将 `reversed_ws_port` 改为 `type: websocket-reverse` 条目中的 `port`。已有 `connections` 时逐项核对即可。保留其他自定义配置，参见[配置字段](configuration.md)。

如果旧配置中的 `reversed_ws_port` 为 `-1`，只保留正向连接即可。旧日志开关的中文后缀应去掉，完整键名为 `no_log___DO_NOT_REPORT_IF_YOU_SWITCH_THIS_ON`。其他通用字段仍可放在顶层。

下面仅展示需要合并的部分。请按实际环境修改地址和令牌。旧令牌若曾出现在调试输出中，切换时在两端同步更换，并关闭敏感配置输出。

```json
{
  "connections": [
    {
      "enable": true,
      "type": "websocket",
      "host": "ws://127.0.0.1:3001",
      "token": "<在本机替换>"
    }
  ]
}
```

## 验收和回滚

1. 使用隔离的 OneBot 测试端，避免多个实例同时登录同一账号或共用目录。启动后确认版本、目标地址、登录信息和两个日志目录。发送一条带唯一标记的测试群消息，确认监听器只收到一次。由机器人发送一条消息，核对请求与响应的 `echo`、成功状态、消息 ID 及群内实际送达。
2. 仅在测试环境断开正向连接，观察按配置等待和重连。恢复测试端后重复收发，确认另一条连接不受影响。若测试文件占用，只操作副本中的临时日志，解除后确认下一条恢复落盘。主动停止测试实例，确认没有额外重连。
3. 验证通过后再安排正式切换。若失败，先停止新实例，将新核心移出加载路径，成套恢复原 JAR、启动配置、原版 `overflow.json` 和同一时点的数据。若已轮换令牌，保留双方一致的新令牌。确认没有重复运行的实例后再启动旧版并复测收发。

## 本地构建

本次使用 Windows、JDK 17 和仓库 Gradle 7.6.1。测试使用临时目录和本机回环服务，Windows 另有文件共享冲突测试。

```powershell
.\gradlew.bat test :overflow-core-all:shadowJar
Get-FileHash -Algorithm SHA256 .\overflow-core-all\build\libs\overflow-core-all-1.1.1-all.jar
```

测试报告位于 `overflow-core/build/reports/tests/test/index.html`。完整 JAR 作为 Mirai 核心类库加载。构建无需发布凭据。`dev.yml` 在面向 main 的推送和 PR 时构建，`snapshot.yml` 的发布任务仅在上游 main 推送时运行，`publish.yml` 的上游发布任务由手动触发。
