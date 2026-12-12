# AutoModSync 1.1.0 多版本测试报告

2026 年 12 月 13 日 · Windows x64 · Gradle 9.8.2 · ModDevGradle 2.0.150 · JUnit Jupiter 5.11.4

**18 份独立双端 JAR 已构建。** 每个目标执行相同的 39 项自动测试，共 702 次通过，无失败或跳过。两个版本启动了独立服 GameTest，其中 1.21.1 还启动了客户端完成授权安装与重启入服。其余版本还需在实际整合包中运行验证。

## 构建与检查范围

1.21 和 1.21.1 使用常规 ModDevGradle 构建链生成 Minecraft 开发依赖。另 16 个目标以本地 Gradle 初始化脚本指定对应游戏、NeoForge universal 和加载器依赖的编译类路径。1.21 系列使用 Mojang 官方映射，26 系列直接使用命名类。未对这 16 个版本逐一验证全新机器在线解析开发依赖的过程。

编译与测试使用 JDK 21 或 25。测试依赖版本见 build.gradle。发行包逐份验证 ZIP、游戏版本约束、NeoForge 构建版本、字节码主版本、三套语言键和占位符、图标与 MIT 许可内容。每个发行包的 50 个模组类均与通过测试的构建逐字节相同。确认未打入测试驱动、GameTest 类、测试世界或私钥。

表中“接口”表示已静态检查游戏的 ConnectScreen.startConnecting 方法和 Mixin 回调的参数描述符及静态修饰符。文件大小单位为字节。下载与校验见[版本列表](VERSIONS.md)和 [SHA-256](../dist/SHA256SUMS.txt)。

| Minecraft | NeoForge | JDK | JUnit | 接口 | JAR 字节数 |
| --- | --- | --- | --- | --- | --- |
| 1.21 | 21.0.167 | 21 | 39/39 | OK | 190,315 |
| 1.21.1 | 21.1.268 | 21 | 39/39 | OK | 190,314 |
| 1.21.2 | 21.2.1-beta | 21 | 39/39 | OK | 190,324 |
| 1.21.3 | 21.3.100 | 21 | 39/39 | OK | 190,317 |
| 1.21.4 | 21.4.161 | 21 | 39/39 | OK | 190,320 |
| 1.21.5 | 21.5.101 | 21 | 39/39 | OK | 190,320 |
| 1.21.6 | 21.6.20-beta | 21 | 39/39 | OK | 190,332 |
| 1.21.7 | 21.7.25-beta | 21 | 39/39 | OK | 190,333 |
| 1.21.8 | 21.8.57 | 21 | 39/39 | OK | 190,312 |
| 1.21.9 | 21.9.16-beta | 21 | 39/39 | OK | 190,333 |
| 1.21.10 | 21.10.64 | 21 | 39/39 | OK | 190,314 |
| 1.21.11 | 21.11.48 | 21 | 39/39 | OK | 190,268 |
| 26.1 | 26.1.0.19-beta | 25 | 39/39 | OK | 190,319 |
| 26.1.1 | 26.1.1.15-beta | 25 | 39/39 | OK | 190,316 |
| 26.1.2 | 26.1.2.130 | 25 | 39/39 | OK | 190,301 |
| 26.2 | 26.2.0.95 | 25 | 39/39 | OK | 190,392 |
| 26.3 | 26.3.0.119 | 25 | 39/39 | OK | 190,394 |
| 26.4 | 26.4.0.24-beta | 25 | 39/39 | OK | 190,435 |

## 真实进程测试

| 目标 | 验证内容 | 结果 |
| --- | --- | --- |
| 1.21 与 1.21.1 | 两次分别启动 NeoForge GameTestServer，检查七项子命令、白名单提示、status、回环 HTTP、Ed25519 和默认空清单 | 每个目标各通过 1 项必测用例 |
| 1.21.1 | 独立客户端和测试服 JVM 使用带图标的同一发行文件，经原版连接入口预检，选择可选模组并授权、暂停、继续、安装、退出 | 安装完成，两个测试模组均在下次启动加载 |
| 1.21.1 | 测试驱动重新打开原实例。客户端读取一次性重连目标，使用普通 NeoForge 握手，服务端和客户端分别记录玩家进入世界 | 进入 minecraft:overworld，服务端正常退出 |

联调使用的 1.21.1 JAR SHA-256 为 `5e22eae9570bc235ee8cc4ece7823704fbe0de6757a58081054fe35d81050ad4`。测试驱动仅供本机联调使用，没有打进发行包。实际玩家仍需通过启动器重新打开游戏。

## 版本隔离

通过 `tools/CheckManifests.java` 隔离加载 18 份 1.1.0 发行 JAR 和原始 1.0.0，以 Ed25519 实际签发并互验 361 组客户端和服务端清单。同版本的 21 组均接受，包含旧版 1.21.1 双向兼容。跨版本的 340 组均拒绝。此处测的是清单互验，不等于运行了 361 次游戏连接。

在 [1.1.0 对应的提交](https://github.com/sfyhvdrukbfflfhldkfdgkxlg/AutoModSync/tree/3512b1aa5792706c70d0f4fbe1dced2d501f357a) 根目录可用 JDK 25 执行 `java -cp <gson-2.10.1.jar的路径> tools/CheckManifests.java dist` 重现互验。该工具会枚举指定目录的全部发行包，新增版本后组合数会增加。仅使用自己构建或信任的模组包。各目标完整构建命令见 [README](../README.md)。

## 测试边界

- 首轮 26.2 测试编译出现中间类文件丢失，单工作线程关闭缓存重建后通过。另发现 GameTest 与普通构建使用同一路径时会残留测试类，已将输出目录隔离，重新构建并检查最终产物。
- 未逐版验证实际 GUI、第三方模组的自定义网络通道、所有启动器或公网部署。没有在 Linux、macOS、FCL 和 PojavLauncher 上实机测试。带 -beta 后缀的 NeoForge 仍属测试版。
- 本版本只对下载页列出的游戏版本提供构建，不推断未来版本的兼容性。

## 各目标均通过的 39 项用例

- `annotationsAndAdminPolicyCannotBypassDenials()`
- `checksProjectedDependenciesInBothDirectionsAndKeepsWarningsNonBlocking()`
- `classifiesUpgradeDowngradeSameVersionReplacementAndPreservesExtras()`
- `concurrentBandwidthSharedAcrossResponses()`
- `configAndOneShotReconnect()`
- `configurationValidationAndNoSilentKeyReset()`
- `cyclicOptionalDependenciesAreClosedOnceOnlyAfterSelection()`
- `defaultDenyAdminGrantRevocationAndKeyPersistence()`
- `deniesProtectedDuplicateAndPathLikeIds()`
- `directoryAllocationAndRecursiveNestedArchivesAreBounded()`
- `duplicateRemovalRequiresWholeJarReplacement()`
- `hardLinkedPartialNeverMutatesOutsideFile()`
- `hashFailureAndManifestMetadataMismatchPreserveEverything()`
- `httpIsGetOnlyAndNeverFollowsRedirects()`
- `isolatedInstallerWaitsForParentAndCommitsOnlyTheJournal()`
- `lockOnSecondReplacementRestoresFirstWithoutPublishing()`
- `malformedAndOversizedArchivesAreNeverPublished()`
- `mergesNestedModVersionsAndEnforcesEmbeddedBlacklist()`
- `missingDependencyDoesNotGrantDistributionRights()`
- `nestedServerOnlyEntryPointStopsForcedPublication()`
- `neverOverwriteModsWithUnrecognizedRuntimeSource()`
- `onlyOriginalMinecraftTargetAcceptsUntaggedLegacyManifest()`
- `parallelRetryResumeArchiveRollbackAndCache()`
- `pauseContinueCancelAndRetryFromSavedOffset()`
- `periodicScanPicksUpFilesAndRevokesMissingJars()`
- `projectionCannotRetainLibraryRemovedByUpdate()`
- `readsPartAndResolvesPropertiesAndClientDependencies()`
- `recoversInterruptedMovesAndProtectsModifiedFiles()`
- `rejectWrongGameAtPublicationAndBeforeClientDownload()`
- `rejectsMalformedRangeAndNeverFollowsRedirect()`
- `shippedDefaultMatchesGeneratedFileAndDisabledMeansNoProbe()`
- `signatureTamperPinMismatchAndFreshness()`
- `signedManifestRequiresExactlyTheSameMinecraftBuild()`
- `signedPublicationConsentDependencyUpgradeMatchAndRollback()`
- `signsAndPlansTwoThousandLinkedEntries()`
- `staleLocalHashAndPathEscapeAreRejected()`
- `streamingRangeCacheValidationAndPathRestrictions()`
- `tlsUsingTemporaryPkcs12AndTrustedClient()`
- `unsafeArchiveEntriesAndHiddenAliasesAreRejectedBeforeReplacement()`
