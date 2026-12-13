<img src="src/main/resources/automodsync.png" width="88" height="88" alt="AutoModSync">

# AutoModSync

Minecraft Java Edition · NeoForge · 1.21 至 1.21.11 使用 Java 21 · 26.1 至 26.4 使用 Java 25

玩家加入独立服务器时，AutoModSync 先从独立的同步接口取得签名清单，在本机比较 JAR、版本和依赖。需要变更时，玩家可以核对内容并授权。下载和校验全部完成后才安装。退出并重新打开同一游戏实例，客户端会尝试重新连接一次。

[按游戏版本下载](docs/VERSIONS.md) · [校验 SHA-256](dist/SHA256SUMS.txt) · [管理指令](docs/SERVER.md) · [1.1.2 测试报告](docs/TEST_1.1.2.md)

![客户端下载进度](docs/screenshots/download.png)

## 安装

**Minecraft 1.21.1 请下载 [AutoModSync 1.1.2 双端 JAR](https://github.com/sfyhvdrukbfflfhldkfdgkxlg/AutoModSync/raw/refs/heads/main/dist/AutoModSync-1.21.1-1.1.2.jar)**。使用 Java 21，支持 NeoForge 21.1.265 起的 21.1 系列。

其他游戏版本请从[版本表](docs/VERSIONS.md)选择对应的 1.1.2 构建。先退出游戏并关闭服务端，将旧的 AutoModSync 移到实例外备份，再把匹配的同一份 JAR 放进双端各自的 `mods/`。不要同时安装不同版本，或把整个下载包放入游戏。

### 一条命令开启批量补全

在 1.1.2 及以上版本中，服主确认有权向所有能访问下载端口的人分发这些文件后，使用 4 级管理员权限执行

```text
/automodsync whitelist add *
```

控制台输入时去掉开头的 `/`。命令立即扫描，把当前符合条件的模组及前置 ID 写入白名单并更新签名清单。结果中 `added` 是新增 ID 数，`skipped` 是未发布的 JAR 数。再次执行不会重复添加。以后装了新 ID 再运行一次。已授权 ID 的版本更新沿用原有规则。

执行前请把仅供服主使用或不能分发的 ID 列入 `serverOnly` 或 `blacklist`。通用入口无法说明模组的用途和分发许可。用途不明时请用单个 ID 授权。命令保留原有可选项，客户端仍需玩家同意安装。[查看跳过规则和撤销方法](docs/SERVER.md)

### 服主

1. 使用对应的 Java 版本启动已配置的 NeoForge 独立服。首次启动会生成 `config/automodsync/server.json` 和私钥文件 `signing.key`，请保密并离线备份私钥。
2. 默认监听所有 IPv4 接口的 TCP 25566，初始没有授权任何 JAR。游戏登录白名单不会限制该接口。只对有分发许可且确认适合玩家安装的文件授权。服务端管理、反作弊、密钥相关的模组应保持不公开。
3. 使用上面的批量命令，或逐个授权，例如先运行 `/automodsync whitelist add examplelib`，再运行 `/automodsync whitelist add examplemod`。请换成实际 ID。用 `/automodsync list` 和 `/automodsync info <模组ID>` 查看分类。也可编辑配置后执行 `/automodsync reload`。
4. 用 `/automodsync status` 检查分发数量、告警与公钥指纹。通过其他可信渠道向玩家发布完整的 64 位公钥指纹。默认地址为游戏主机的 `http://主机:25566/automodsync/v1/manifest`。如使用自定义地址或 HTTPS，请参阅[服务端管理](docs/SERVER.md)。
5. 用一个只装 AutoModSync 的新客户端实例试连。若有依赖未发布，请检查权限和分类。不要为了解决依赖告警而直接发布整个目录。

### 玩家

1. 在启动器中新建或选中相同版本的 NeoForge 实例，建议一个整合包使用一个独立实例。安装 AutoModSync 后启动，像平常一样加入服务器。
2. 完全匹配时直接继续。需要变更时，可在「查看详情」中检查模组 ID、版本、旧文件、依赖、下载来源和 SHA-256。可选模组由玩家选择，已授权的必要依赖会自动加入。
3. **安装 JAR 等于允许其在下次启动时运行代码。** 首次授权前请逐位核对服主另行发布的公钥指纹。无法核实时请取消。签名和文件哈希不保证代码无害。
4. 点击「核对并安装」，核对身份后点击「信任公钥并安装」。下载时可以暂停、继续或取消。出错后，可在重试时复用已校验的缓存和可续传的片段。
5. 出现完成提示后点击「退出游戏以重启」。等待进程退出，再用原启动器启动同一实例。Windows 若提示退出后安装，请等[事务完成标记](docs/RECOVERY.md)出现。重启后会尝试自动重连。按钮会正常退出游戏，启动器负责再次启动。
6. 已经匹配时，可按住 Shift 加入以查看可选项。触屏启动器可设置 `showOptionalOnJoin` 为 `true`。取消选择会停止同步该项，已安装的额外模组会保留。

## 客户端配置

首次启动自动生成 `config/automodsync/client.json`。也可复制[客户端默认文件](defaults/client.json)和[服务端默认文件](defaults/server.json)到对应实例的 `config/automodsync/`。编辑 JSON 时保留双引号和正确的布尔值。以实例实际的游戏目录为准。

| 字段 | 默认值 | 作用 |
| --- | --- | --- |
| `enabled` | true | 开启加入前检查。关闭后走普通连接 |
| `autoUpdate` | true | 自动把需要升级、降级、替换或处理重复的文件纳入本次安装。关闭后有旧文件变更时还需点击「本次允许更新」，不会持久开启。所有安装均需确认 |
| `autoReconnect` | true | 成功安装后保存一次性重连目标，最长 24 小时 |
| `showOptionalOnJoin` | false | 已匹配但有可选项时也显示选择入口 |
| `port` | 25566 | 同步端口，与 Minecraft 游戏端口独立 |
| `requireHttps` | false | 开启后只允许 HTTPS 清单，下载也使用 HTTPS |
| `endpoints` | {} | 按小写游戏主机和游戏端口指定完整清单 URL |
| `trustedServers` | {} | 按游戏地址记录公钥 SHA-256 指纹，不自动信任密钥变化 |
| `selectedOptionalIds` | {} | 按地址记录主动选择的可选模组 ID 数组 |
| `probeTimeoutMillis` | 3500 | 清单请求超时，允许 500 到 60000 毫秒 |
| `parallelism` / `retries` | 4 / 3 | 并行下载数和失败后重试次数 |
| `bytesPerSecond` | 0 | 客户端总限速，单位 B/s，0 不限速 |
| `maxDownloadBytes` | 17179869184 | 单次计划下载上限，默认 16 GiB |
| `allowDeferred` | true | Windows 上遇到占用时允许退出后安装 |
| `archiveBackups` | false | 另存备份 ZIP，始终保留被替换的原 JAR |
| `rollbackOnNextLaunch` | false | 一次性撤销最近一次成功安装，完成后需要再启动一次 |

自定义 HTTPS 入口可将下列字段合并进客户端配置。游戏使用 SRV 记录且同步服务在另一台主机时，也需显式指定。

```json
{
  "requireHttps": true,
  "endpoints": {
    "play.example.org:25565": "https://sync.example.org/pack/automodsync/v1/manifest"
  }
}
```

## 排查

- **没有出现同步界面，原版连接提示缺模组**。先核对游戏实例、服务端的授权数量、主机和端口。未绑定且未指定地址的服务器若无法响应探测，客户端会继续普通连接，以兼容未安装本模组的服务器。可配置完整端点，令探测失败直接显示错误。
- **密钥变化**。停止安装，确认服务器是否更换身份。通过独立可信渠道核实新公钥后再更新 `trustedServers` 里对应的值。不要删除整个信任列表来忽略告警。
- **客户端启动前就报错**。如果已有重复模组、坏 JAR、错误版本或缺失前置导致 NeoForge 无法启动到主菜单，本模组也没有运行机会。请先在干净实例中测试，或将有问题的旧文件移至实例外的备份目录。若刚做过安装，按[离线恢复说明](docs/RECOVERY.md)还原。
- **第三方兼容性**。只依据可读取的元数据、显式冲突、版本范围和哈希作预检。权限未授予的前置不能下载。无法推断所有代码行为、第三方网络通道、服务端启动参数和未声明的冲突。实际入服仍须通过 NeoForge 检查。
- **平台差异**。使用对应 JDK 自带的 HTTP、加密和文件 API。Android 版启动器需要完整的相应模块、可写实例目录以及可用的 NeoForge。未测试的平台和启动器见[多版本测试](docs/TEST_1.1.0.md) · [原版 1.0.0 测试](docs/TEST_REPORT.md)。

## 从源码构建

使用对应的 64 位 JDK 21 或 25。项目带 Gradle Wrapper 9.8.2 和 ModDevGradle 2.0.150。默认目标是 1.21.1，其他版本通过 `-Pmc` 选择，例如 `.\gradlew.bat "-Pmc=1.21" clean build` 和 `sh gradlew -Pmc=26.4 clean build`。支持的目标及对应 NeoForge 版本列在 [targets.json](gradle/targets.json)。首次构建需要联网。产物位于 `build/targets/<游戏版本>/libs/`。

| 操作 | Windows PowerShell | Linux / macOS |
| --- | --- | --- |
| 构建并测试 | `.\gradlew.bat clean build` | `sh gradlew clean build` |
| 运行独立服 GameTest | `.\gradlew.bat -Psmoke runGameTestServer` | `sh gradlew -Psmoke runGameTestServer` |
| 开发客户端 | `.\gradlew.bat runClient` | `sh gradlew runClient` |
| 开发独立服 | `.\gradlew.bat runServer` | `sh gradlew runServer` |

GameTest 使用 `build/gametest/<游戏版本>/smoke-run/` 和回环端口 38566，临时配置只用于测试。发布请使用不带 `-Psmoke` 的常规构建。单元测试结果见 `build/targets/<游戏版本>/reports/tests/test/index.html`。开发独立服需要按 Minecraft 自身要求阅读并接受相应许可。

## 其他文档

[管理指令、TLS 和代理](docs/SERVER.md) · [分类与依赖](docs/CATALOG.md) · [同步协议](docs/PROTOCOL.md) · [备份与回滚](docs/RECOVERY.md) · [多版本测试](docs/TEST_1.1.0.md) · [原版 1.0.0 测试](docs/TEST_REPORT.md)

## 图标许可

同步图标采用 Microsoft [Fluent Emoji](https://github.com/microsoft/fluentui-emoji/tree/main/assets/Counterclockwise%20arrows%20button) 的 Counterclockwise Arrows Button 3D 原图。© Microsoft Corporation。[MIT 许可](src/main/resources/LICENSE-FluentEmoji.txt)随 JAR 分发，仅适用于图标。
