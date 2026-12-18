<div align="center">
  <a href="https://github.com/BestBcz/Overflow-CE/releases/latest"><img alt="Overflow" width="100%" src="https://mirai.mamoe.net/assets/uploads/files/1702556314432-overflow.png"/></a>

  <h1>Overflow-CE</h1>

  通过 OneBot 11 连接 Mirai，让现有插件继续收发消息。

  [![Release](https://img.shields.io/github/v/release/BestBcz/Overflow-CE?label=Overflow-CE)](https://github.com/BestBcz/Overflow-CE/releases/latest)
  [![Mirai](https://img.shields.io/badge/mirai--core--api-2.16.0-blue)](https://github.com/mamoe/mirai)
  [![OneBot 11](https://img.shields.io/badge/OneBot-11-313343)](https://11.onebot.dev)
  [![License](https://img.shields.io/github/license/BestBcz/Overflow-CE)](LICENSE)

  形象图由 [人间工作](https://www.pixiv.net/artworks/114225110) 绘制
</div>

Overflow-CE 是 [MrXiaoM/Overflow](https://github.com/MrXiaoM/Overflow) 的社区维护分支，沿用上游许可证、包名、Mirai 服务发现和数据目录。

**[下载最新版](https://github.com/BestBcz/Overflow-CE/releases/latest)** · [连接恢复](docs/connection-recovery.md) · [配置说明](docs/configuration.md) · [迁移与回滚](docs/Overflow-CE.md) · [开发文档](docs/dev/README.md)

## 1.1.2 连接恢复

**从 1.1.1 升级可直接沿用 `overflow.json`。** [下载 1.1.2 完整 JAR](https://github.com/BestBcz/Overflow-CE/releases/download/v1.1.2/overflow-core-all-1.1.2-all.jar) · [SHA-256 校验文件](https://github.com/BestBcz/Overflow-CE/releases/download/v1.1.2/overflow-core-all-1.1.2-all.jar.sha256)

正向 WebSocket 连续 3 个心跳周期没有 OneBot 回执时，核心会调用只读接口 `get_login_info` 检查协议端。重连后会先核验原 Bot 账号，再恢复业务请求。默认仍按固定间隔重试，也可[启用指数退避](docs/connection-recovery.md#可选的指数退避)。

| Mirai Console 命令 | 用途 |
| --- | --- |
| `/overflow status` | 查看连接阶段、最近收发、OneBot 回执、Pong、断线原因和重连次数 |
| `/overflow reconnect <账号>` | 立即重连指定的正向连接。将 `<账号>` 换成 Bot 的数字 ID |

使用 Koishi 时，以上检查覆盖 Overflow 到 Koishi 的连接。QQ 网关的在线状态需在 Koishi 侧确认。

## 安装与升级

> **从 1.0.7 升级前请备份 `overflow.json`。** 新版启动时会重写配置，请先将旧连接字段迁移到 [`connections` 数组](docs/Overflow-CE.md#备份和切换)。

1. 从 Release 的 Assets 下载以 `-all.jar` 结尾的完整核心和对应的 `.sha256` 文件，核对校验值。
2. 停止实例，备份核心、启动配置和数据。在 Mirai Console 2.16.0 的类库目录中替换原核心，确保只加载一个核心实现。请勿放入 `plugins` 目录。首次部署可参考[手动安装说明](docs/install/Raw.md)。
3. 按 [OneBot 连接说明](docs/UserManual.md#连接) 配置地址与令牌。启动后验证群消息接收、发送回执和断线重连。

更多信息见 [1.1.2 发布说明](https://github.com/BestBcz/Overflow-CE/releases/tag/v1.1.2)、[本地构建和验证](docs/connection-recovery.md#本地构建和验证)及 [1.1.1 日志容错与重连修复](docs/Overflow-CE.md)。

## 兼容性说明

支持标准 OneBot 11 接口及兼容的协议实现。依赖 Mirai 内部特性或 MiraiCode 的插件可能无法正常运行，详见[接口支持情况](docs/dev/progress.md)。

+ [x] 使用正向(主动)或反向(被动) WebSocket 连接
+ [x] 在连接时使用 token 鉴权
+ [x] 在代码中调用自定义的 action
+ [x] 在消息中使用 CQ 码 *测试中*
+ [x] 将 mirai 消息段序列化/反序列化为 json
+ [ ] 使用 MiraiCode (Mirai 码) 处理消息 *不支持*

如果你的 Overflow 与 Onebot 实现 (如 LLOnebot、NapCat、Gensokyo 等) 可部署且已部署在了同一文件系统，推荐安装附属插件 [LocalFileService](https://github.com/MrXiaoM/LocalFileService)。

## 鸣谢

感谢 [MrXiaoM 和 Overflow 贡献者](https://github.com/MrXiaoM/Overflow/graphs/contributors)、[Mirai](https://github.com/mamoe/mirai) 与 [onebot-client](https://github.com/cnlimiter/onebot-client) 的开发者。

上游相关链接 · [project-tRNA](https://github.com/project-tRNA) · [Mirai Forum](https://mirai.mamoe.net/topic/2565)
