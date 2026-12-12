# AutoModSync 1.1.1 兼容性测试

2026 年 12 月 13 日 · Windows x64 · Minecraft Java 1.21.1 · Java 21 · Gradle 9.8.2

## 安装

下载 [AutoModSync 1.1.1 双端 JAR](https://github.com/sfyhvdrukbfflfhldkfdgkxlg/AutoModSync/raw/refs/heads/main/dist/AutoModSync-1.21.1-1.1.1.jar)。关闭游戏和服务端，将原有 AutoModSync 文件移到 mods 目录外备份，再将同一份新 JAR 放进各自的 mods 目录。原有配置和签名密钥可以保留。此补丁只更新 Minecraft 1.21.1 构建。

- 文件名为 `AutoModSync-1.21.1-1.1.1.jar`，共 190,310 字节。
- SHA-256 为 `76b8a99244a36dcbd0eadbdfda30c914c908d8c439beab7f02b9be29d9dbd728`。
- 编译使用 NeoForge 21.1.265。客户端和服务端都要求 Minecraft `[1.21.1]` 与 NeoForge `[21.1.265,21.2)`。

## 测试结果

| NeoForge | 版本约束测试 | 客户端和服务端联调 |
| --- | --- | --- |
| 21.1.264 | 拒绝 | 未启动 |
| 21.1.265 | 接受 | 安装、退出、重启和自动重连通过 |
| 21.1.266、21.1.267 | 接受 | 未逐版启动 |
| 21.1.268 | 接受 | 安装、退出、重启和自动重连通过 |
| 21.2.0 | 拒绝 | 未启动 |

使用同一份发布 JAR，分别在 21.1.265 和 21.1.268 启动独立的 NeoForge 客户端及 GameTest 测试服。每轮双端使用相同加载器版本。测试驱动在本机回环地址模拟选择可选模组、授权下载、暂停、继续、退出，并重开原实例。重启后由模组自行重连，两次均记录了服务端接收玩家和客户端进入主世界。未测试混用不同加载器版本的客户端和服务端。

## 自动检查

- 40 项 JUnit 测试全部通过，无跳过。新增的 [BuildMetadataTest](../src/test/java/dev/automodsync/BuildMetadataTest.java) 读取 Gradle 实际生成的 TOML，检查游戏版本、加载器范围与双端依赖声明。另行解包复核了发布文件中的 TOML、图标、Java 21 字节码和测试文件隔离。
- [CheckManifests](../tools/CheckManifests.java) 对本次提交中的 20 个 JAR 做 400 组签名清单互验。26 组同游戏版本清单通过，374 组跨版本清单被拒绝，包括 Minecraft 1.21 与 1.21.1 间的双向检查。清单互验独立于游戏连接测试。
- 在项目根目录运行 `.\gradlew.bat "-Pmc=1.21.1" clean build` 可重建此版本并运行 JUnit。双进程联调使用工作区独立测试驱动，未打包进模组。其他版本的验证范围见 [1.1.0 测试报告](TEST_1.1.0.md)。
