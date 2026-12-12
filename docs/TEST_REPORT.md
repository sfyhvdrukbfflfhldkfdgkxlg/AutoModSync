# AutoModSync 1.0.0 测试报告

**测试日期**　2026 年 12 月 13 日，北京时间

**发布文件**　`AutoModSync-1.21.1-1.0.0.jar`，152,577 字节

**SHA-256**　`69881b1b0f471173a6040abe9f9ecbaf607e2f269e02af41be077b5963990ace`

## 结论

Windows 上完成 Java 21 实际构建、36 项 JUnit 测试、NeoForge 独立服 GameTest 和两个游戏进程之间的回环联调。联调使用上面列出的同一份发布 JAR，客户端首次安装一个必需模组和一个可选模组。退出后测试驱动再次启动客户端，AutoModSync 自动重新连接，服务端记录玩家加入，客户端成功进入主世界。

| 项目 | 实测环境 |
| --- | --- |
| 系统 | Windows 10 x64，Intel HD Graphics 4600 |
| Java | Microsoft OpenJDK 21.0.13.1，64 位 |
| 游戏与加载器 | Minecraft Java 1.21.1，NeoForge 21.1.268，FML 4.0.45 |
| 构建 | Gradle Wrapper 9.8.2，ModDevGradle 2.0.150，Java class 版本 65 |
| 测试工具 | JUnit Jupiter 5.11.4，NeoForge GameTest，独立客户端与服务端 JVM |

## 构建与回归

先使用 Gradle Wrapper 运行构建，再以 `--rerun-tasks --no-build-cache` 重新执行任务。将源码压缩包解到独立目录，使用已下载的构建依赖执行 `gradlew.bat --offline clean build`，两处构建的 JAR 与联调文件哈希一致。常规发布 JAR 不含 GameTest、测试驱动、样例模组、签名私钥或 Minecraft 游戏本体。

| 测试类 | 通过 | 主要检查 |
| --- | ---: | --- |
| CatalogTest | 14 | TOML、版本属性、JarJar、物理端声明、黑名单、依赖闭包、循环依赖、重复和多 ID 文件、升降级、同版本替换、归档上限 |
| ProtocolTest | 5 | 篡改或过期签名、密钥变化、路径和 URL 限制、无正文 GET、禁止跳转、配置和一次性重连 |
| ServerTest | 6 | 回环 HTTP 和真实 TLS、临时 PKCS#12、默认拒绝、撤销授权、断点和缓存、并发总限速、扫描刷新 |
| SyncJobTest | 9 | 并发、暂停、继续、取消、重试、断点、错误哈希、元数据不符、硬链接、文件占用、事务恢复、子 JVM 退出后安装和回滚 |
| EndToEndTest | 1 | 服务端签名发布、授权前目录不变、前置补全、更新授权开关、可选项记忆、再次检查匹配、保留额外客户端模组、回滚 |
| PackScaleTest | 1 | 2,048 个循环关联的合成条目，签名、验签、计算 1,024 个待补文件。只测试清单和规划规模 |
| **合计** | **36** | **0 失败，0 错误，0 跳过** |

[逐项执行记录](TEST_RESULTS.txt)列出测试类、方法与结果。

## 游戏运行测试

### 独立服接口与指令

运行 `gradlew.bat -Psmoke runGameTestServer`，使用 127.0.0.1:38566，在真正的 FML 事件总线中加载模组和 Brigadier 指令树。检查七个子命令、`wh` 补全至 `whitelist`、执行 `status`，通过 HTTP 验证默认空清单的 Ed25519 签名。该测试可从源码复现。

### 首次信任与连接时序

在独立的开发客户端配置中，通过连接入口加入回环目标。仅本机测试程序监听游戏端口。在玩家确认之前未收到游戏连接，展示了[首次授权界面](screenshots/first-use.png)。授权后安装成功并退出。重启时 NeoForge 加载样例，自动重连后监听程序收到握手前八字节 `10 00 ff 05 09 31 32 37`。该项只验证时序。完整入服由下一项独立验证。

### 发布 JAR 双端联调

使用 NeoForge 开发运行环境启动两个独立 JVM。服务端为带真实游戏网络监听器的 GameTest 世界。测试驱动负责准备样例、操作测试界面、检查玩家状态、启动第二次客户端进程。测试驱动与游戏模组分离，未随发布 JAR 分发。

1. 双端 `mods/` 放入相同发布 JAR，客户端最初没有两个样例。服务端在 127.0.0.1:38567 发布已签名的 HTTP 清单，在 127.0.0.1:38568 接受游戏连接。测试实例预设已核对的公钥指纹。
2. 服务器授权必需样例 `riversample 1.1.0` 和可选样例 `willowpalette 2.1.0`，均为测试生成的 lowcodefml JAR。客户端选中可选项，查看两项变更并授权安装。两个文件共 135,972 字节。限速 24 KiB/s，暂停及继续按钮实测生效。
3. 校验完成后，客户端生成两份以摘要命名的 JAR 并退出。测试驱动重新启动同一实例。NeoForge 模组列表显示两个样例，客户端没有再次显示同步页面。重连记录使用后已清除。
4. 服务端日志出现 `Dev joined the game`，测试驱动确认服务端玩家列表非空。客户端经历连接和地形接收阶段，随后玩家对象和世界均存在，当前维度是 `minecraft:overworld`，服务端 GameTest 正常结束。

[可选模组](screenshots/optional.png) · [变更清单](screenshots/review.png) · [指纹确认](screenshots/confirm.png) · [暂停状态](screenshots/paused.png) · [重启提示](screenshots/restart.png)

![游戏内显示总进度、分文件进度、速度和剩余时间](screenshots/download.png)

### 复测建议

在两个独立实例中使用相同版本的 NeoForge 和 AutoModSync。选用可合法分发的测试 JAR。按[服主管理说明](SERVER.md)授权一个必需模组和一个可选模组，公布公钥指纹。在干净客户端加入，检查没有提前发起游戏握手，首次取消后 `mods/` 保持不变。重新加入并授权，测试暂停和恢复。退出后从同一启动器实例再次进入，核对玩家连接记录和已加载 ID。随后分别测试撤销白名单、修改密钥、替换同版本文件和断网重试。

## 修正与限制

- 修正了回滚调用的中断异常处理，补齐测试环境依赖。测试发现 `URI.normalize()` 对根目录以上的父路径仍可能保留 `..`，现在显式拒绝残余父路径。
- GameTest 可以远快于每秒 20 刻。早期测试在客户端或 HTTP 初始化完成前超时，现已扩大测试刻数并单独设置真实时间上限。游戏内实际预检仍使用客户端配置的超时时间。
- 有一次双进程联调在 Intel 显卡的 `ig75icd64.dll` 内崩溃，栈位于 NeoForge EarlyDisplay。仅对隔离的测试实例设置 `earlyWindowControl = false` 后双端联调通过。发布模组不会修改玩家的 FML 配置。此前单客户端测试曾在默认启动画面下成功。
- 尚未在 Linux、macOS、FCL、PojavLauncher 或公网反向代理中实测。没有对真实超大型整合包、数 GiB 文件、所有第三方网络通道或模组组合进行全面测试。验证使用本机回环网络和开发环境的 GameTest 世界，不涵盖公网身份认证及线上服务器运维。
- 模组本身正常退出游戏，重新启动实例由玩家或启动器完成。自动重连需重新启动到主菜单。如果 NeoForge 在进入主菜单前就因现有模组问题拒绝启动，请按[恢复说明](RECOVERY.md)离线处理。
