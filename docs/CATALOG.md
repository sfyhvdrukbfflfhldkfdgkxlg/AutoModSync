# AutoModSync 1.1 系列模组分类与同步规则

按[版本下载页](VERSIONS.md)选择与 Minecraft 完整版本相符的双端 JAR。1.21 至 1.21.11 使用 Java 21，26.1 至 26.4 使用 Java 25。只有通过[清单签名与游戏版本校验](PROTOCOL.md)后，客户端才会比较本地文件。即使某个模组同时支持多个游戏版本，双端也必须运行相同版本的 Minecraft。

## 开服前先确认分发范围

扫描器只处理 `mods/` 顶层的普通 JAR，读取 `META-INF/neoforge.mods.toml`、清单版本与已声明的 JarJar 内嵌模组。它在服务端用 ASM 读取 `@Mod` 入口的物理端声明，全程不加载受检类。[NeoForge 的依赖说明](https://docs.neoforged.net/docs/1.21.1/gettingstarted/modfiles/)中，`side` 限定该项依赖在哪一端生效。[物理端说明](https://docs.neoforged.net/docs/1.21.1/concepts/sides/)允许同一模组有多个入口。因此，仅凭 `side="BOTH"` 或共用入口无法判断玩家是否必须安装。

管理员可用 `/automodsync info <modid>` 查看判断结果。默认没有授权的 JAR。检查分发许可、文件来源和内嵌内容后，可在 1.1.2 执行 [`/automodsync whitelist add *`](SERVER.md) 批量确认当前具有客户端入口或明确客户端标记的模组。所有未授权的顶层和内嵌 ID 都要满足条件，黑名单和仅服务端限制始终优先。也可以把对应 ID 写入 `config/automodsync/server.json`，再执行 `/automodsync reload`。下例使用虚构 ID，可将这些字段合并到[默认配置](../defaults/server.json)。

```json
{
  "whitelist": ["skylands", "skybase", "mapui"],
  "optional": ["minimap", "weatherfx"],
  "forced": ["packrules"],
  "clientOnly": ["mapui"],
  "serverOnly": ["adminlog"],
  "blacklist": ["privateapi"]
}
```

| 判断顺序 | 结果 |
| --- | --- |
| 包含受保护 ID、黑名单 ID、服务端专用 ID，或确认有仅服务端的模组入口 | 整个 JAR 禁止发布，内嵌模组也检查。强制列表无法覆盖。 |
| 客户端生效的依赖声明排除了当前 Minecraft 版本 | 整个 JAR 禁止发布。`info` 会显示 `incompatible with Minecraft` 及当前版本。仅标为 `discouraged` 时保留警告。 |
| 顶层 ID 重复、元数据无法安全读取，或任一顶层 ID 未获授权 | 暂不发布。检查扫描日志和 `info`。 |
| 所有顶层 ID 均在 `whitelist`、`forced`、`optional` 三者的并集中 | 允许分发整个 JAR，包括它携带的内嵌依赖。 |
| 任一顶层 ID 命中 `forced` | 按必需文件处理，安装仍需玩家确认。 |
| 全部顶层 ID 均为可选或客户端专用，或所有入口都仅在客户端运行 | 默认由玩家选择。其余已授权文件按必需处理。 |
| 必需模组声明了客户端生效的必需依赖 | 递归纳入对应的已授权文件。该文件原为可选时提升为必需。 |

例如 `skylands` 依赖 `skybase`，两个 ID 都已授权，玩家会收到两者。若从白名单移除 `skybase`，服务器会提示依赖未发布。玩家本地已有符合版本范围的依赖仍可通过检查。否则计划会列出冲突，管理员须补充有权分发的前置依赖。`mapui` 只在玩家选择时安装。`clientOnly` 单独使用不会授权分发。

## 客户端怎样比较

- 检查模组声明的 Minecraft 和 NeoForge 版本范围时，优先使用实际加载的版本。若加载器未提供某项版本，则使用该 JAR 的对应构建版本。AutoModSync 不会自动安装或替换 Minecraft、NeoForge 或自身。
- 安装单位是 JAR，匹配依据是模组 ID。版本先按 Maven 规则比较，再核对 SHA-256。版本相同且内容不同会要求替换。已有文件完全匹配时无需下载。
- 保留未被选中目标覆盖的本地文件。旧 JAR 同时提供 `alpha` 和 `beta`，新 JAR 只提供 `alpha` 时，计划会阻止这次替换，避免丢失 `beta`。已加载的 ID 缺少可识别的顶层来源时，也会阻止重复安装。
- 玩家选择可选文件后，重新计算所有必需依赖，循环依赖不会导致重复下载。内嵌模组随外层文件一起交付，不会单独解压到 `mods/`，也不会为某个内嵌库擅自勾选无关可选模组。
- 检查安装后的预计模组集合，包括保留的本地模组及其依赖。缺少必需项、已安装的可选依赖不满足范围、命中 `incompatible` 时阻止安装。`discouraged` 只产生警告。忽略仅服务端生效的依赖。

## 限制与排查

只读扫描无法证明第三方代码安全。模组自定义握手、未声明的冲突、动态加载器和多份内嵌库的实际取舍，由重启后的 NeoForge 处理。多份内嵌模组同名时预检取较高版本，独立顶层版本优先。若重复模组已导致游戏在加载阶段退出，请先把重复文件移至备份目录，游戏进入主菜单后才能执行连接预检。

扫描上限为每份元数据 1 MiB、单个内嵌 JAR 32 MiB、内嵌读取累计 128 MiB、4 层和 256 个内嵌归档。外层 ZIP 中央目录最多 32 MiB、25 万个条目。服务端入口检查限制为单个类 4 MiB、外层类累计 128 MiB。异常、超限或仅含其他加载器元数据的文件会跳过或禁止发布，请检查日志。只识别 JarJar 元数据中声明的 `META-INF/jarjar/*.jar`。

## 复核

`CatalogTest` 使用临时 JAR 和合成入口测试分类、游戏版本不符时的发布与安装拦截、依赖提升、版本方向、重复与共享文件、内嵌黑名单、异常目录和路径。项目根目录执行 `./gradlew test --tests dev.automodsync.catalog.CatalogTest`，Windows 使用 `.\gradlew.bat`。默认目标是 1.21.1，可加 `-Pmc=26.1.2` 等参数指定目标版本。开服和代理配置见[独立服管理](SERVER.md)。
