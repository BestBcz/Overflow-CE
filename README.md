<div align="center">
  <img src="docs/assets/overflow-ce.png" alt="Overflow-CE" width="120" height="120" />
  <h1>Overflow-CE</h1>
  <p>用 OneBot 11 连接 Mirai，让现有插件继续收发消息。</p>
  <p>
    <a href="https://github.com/BestBcz/Overflow-CE/releases/latest"><img alt="最新发布版" src="https://img.shields.io/github/v/release/BestBcz/Overflow-CE?label=Release&amp;color=ff5938" /></a>
    <a href="https://github.com/mamoe/mirai"><img alt="Mirai 2.16.0" src="https://img.shields.io/badge/Mirai-2.16.0-121629" /></a>
    <a href="https://11.onebot.dev"><img alt="OneBot 11" src="https://img.shields.io/badge/OneBot-11-121629" /></a>
    <a href="LICENSE"><img alt="许可证" src="https://img.shields.io/github/license/BestBcz/Overflow-CE" /></a>
  </p>
  <p>
    <a href="https://github.com/BestBcz/Overflow-CE/releases/latest"><b>下载稳定版</b></a> ·
    <a href="docs/configuration.md">配置参考</a> ·
    <a href="docs/connection-recovery.md">连接恢复</a> ·
    <a href="docs/dev/README.md">开发文档</a>
  </p>
</div>

Overflow-CE 是 [MrXiaoM/Overflow](https://github.com/MrXiaoM/Overflow) 的社区维护分支。它在 Mirai 和 OneBot 11 之间转换消息与事件，支持正向、反向 WebSocket 和令牌鉴权，沿用上游包名、服务发现方式和数据目录。

## 快速开始

1. 在 [Releases](https://github.com/BestBcz/Overflow-CE/releases) 下载以 `-all.jar` 结尾的完整核心和配套的 `.sha256` 文件，核对校验值。
2. 停止 Mirai Console 2.16.0，将完整核心放入[启动类库目录](docs/install/Raw.md)。只保留一个核心实现，**不要放入 `plugins` 目录**。
3. 按[连接说明](docs/UserManual.md#连接)设置 `overflow.json` 中的 `connections`。正向连接填写协议端地址，反向连接设置监听端口，两端令牌须一致。
4. 启动后执行 `/overflow status`，确认账号已连接，再用测试群验证收发和撤回。

从 1.1.2 升级到 1.1.3 可沿用现有配置。其他版本的切换步骤见[迁移与回滚](docs/Overflow-CE.md)。

## 1.1.3 · 消息发送回执

群聊、好友、临时会话、陌生人和合并转发消息均会校验发送回执。插件调用 `sendMessage` 时，成功会得到带消息 ID 的回执，失败会抛出异常。发送失败事件中的 `receipt` 为空，`exception` 记录失败原因。

| 遇到的情况 | 建议操作 |
| --- | --- |
| 连接未就绪，请求未发送 | 用 `/overflow status` 检查连接状态 |
| OneBot 返回失败 | 根据 `echo` 和 `retcode` 对照协议端日志 |
| 异步受理、回执超时、断线或缺少有效的 `message_id` | 消息可能已经发出。先核对聊天记录，再决定是否重发 |

核心不会自动重发消息。迟到、重复或来自其他连接的回执不会完成新的请求。插件若自行重试，请留意重复发送的风险。

## 连接排查

| Mirai Console 命令 | 用途 |
| --- | --- |
| `/overflow status` | 查看连接阶段、最近收发、回执、Pong、断线原因和重连次数 |
| `/overflow reconnect <账号>` | 立即重连指定的正向连接，将 `<账号>` 换成 Bot 数字 ID |

正向连接连续 3 个心跳周期没有 OneBot 回执时，核心会调用 `get_login_info` 探测连接。重连后会核验原账号。使用 Koishi 时，请在 Koishi 侧另外确认 QQ 网关的在线状态。详见[心跳、重连和指数退避](docs/connection-recovery.md)。

## 兼容性与开发

- 支持 JSON 消息段和自定义 OneBot action。CQ 码支持仍在测试中。MiraiCode 暂不支持，依赖 Mirai 内部实现的插件请查阅[接口支持情况](docs/dev/progress.md)。
- 如果 Overflow 和协议端共用文件系统，可安装 [LocalFileService](https://github.com/MrXiaoM/LocalFileService) 传输本地资源。
- 使用 JDK 17 在仓库根目录运行测试并构建完整核心。

```shell
./gradlew test :overflow-core-all:shadowJar
```

Windows 下使用 `.\gradlew.bat`。构建产物位于 `overflow-core-all/build/libs/`。

## 鸣谢

感谢 [Overflow 贡献者](https://github.com/MrXiaoM/Overflow/graphs/contributors)、[Mirai](https://github.com/mamoe/mirai) 与 [onebot-client](https://github.com/cnlimiter/onebot-client) 的开发者。项目沿用[上游许可证](LICENSE)。

[project-tRNA](https://github.com/project-tRNA) · [Mirai Forum](https://mirai.mamoe.net/topic/2565)
