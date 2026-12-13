# AutoModSync 1.1 系列独立服管理

## 首次开服

1. 从[版本下载页](VERSIONS.md)选择与 Minecraft 完整版本一致的 AutoModSync JAR，放入 NeoForge 独立服务端的 `mods/`。客户端安装同一份 JAR。每个实例只保留一份 AutoModSync。Minecraft 1.21 至 1.21.11 使用 Java 21，26.1 至 26.4 使用 Java 25。启动后等控制台出现 `AutoModSync HTTP` 或 `AutoModSync HTTPS`。
2. 查看 `config/automodsync/server.json`。默认监听所有 IPv4 网卡的 TCP 25566 端口，**初始分发清单为空**。确认有权分发后，可单独或批量授权模组和前置依赖。此接口在游戏登录前工作，能访问它的人均可下载已发布文件。Minecraft 玩家白名单不会限制下载。
3. 在游戏中用 4 级管理员账号执行下列指令。控制台输入时去掉开头的 `/`。将示例中的 ID 换成实际的模组 ID，输入时可按 Tab 补全。

```text
/automodsync info examplemod
/automodsync whitelist add examplelib
/automodsync whitelist add examplemod
/automodsync list 1
/automodsync status
```

4. 确认清单、依赖警告和监听端口。通过独立可信渠道向玩家公布 `status` 中 64 位十六进制 Ed25519 公钥 SHA-256 指纹。默认客户端向游戏地址同一主机的 `http://主机:25566/automodsync/v1/manifest` 发起预检。自定义地址见下文。

## 一次授权当前整合包

AutoModSync 1.1.2 支持下列命令，控制台输入时去掉开头的 `/`。

```text
/automodsync whitelist add *
```

执行前备份 `server.json` 并检查分发许可。某些管理工具也带通用入口，请先把它们写入 `serverOnly` 或 `blacklist`。命令读取最新配置，重启下载服务并在后台扫描。已有下载可能短暂中断，玩家可续传。若手动关闭了服务，需在配置中将 `enabled` 改回 `true` 才会提供下载。

- 对未授权的 ID，要求能从 NeoForge 入口识别出客户端支持，或由服主显式标为 `clientOnly`。未确认的内嵌模组会使所属 JAR 整包跳过。黑名单、服务端专用、受保护、重复、明确不兼容和无法安全读取的文件继续排除。
- 本次新增的顶层 ID 持久保存到 `whitelist`，`*` 只用在命令中。原有强制和可选设置继续生效。新增 ID 需要再次执行，已授权 ID 后续更新仍按原策略检查。玩家仍须确认安装。
- 返回的 `added` 表示新增 ID 数，`skipped` 表示未分发的 JAR 数，可能包含 AutoModSync 自身。用 `/automodsync list` 查看结果，用 `/automodsync info <modid>` 排查缺少的依赖。无法读取的文件请查看日志。
- 要撤销，删除白名单中本次添加的 ID 或恢复之前备份的白名单，然后执行 `/automodsync reload`。若该 ID 同时由其他列表授权，需要一并处理。也可直接加入黑名单停止分发。已经下载到玩家设备的文件会保留。

## 升级与多版本部署

仅 Minecraft 1.21.1 分支沿用协议 1，可与 AutoModSync 1.0.0 交换清单。其他分支采用协议 2，并在签名清单中写入游戏版本。所有分支继续使用 `/automodsync/v1/`，保留原反向代理路径即可。详见[同步协议](PROTOCOL.md)。

同一主机运行多个实例时，请为每个实例分配独立同步端口或代理路径，并在客户端 `endpoints` 中按游戏地址和游戏端口分别指定清单。出现 `Minecraft version mismatch` 时，先核对玩家实例和服务端的完整版本，再检查端点是否指向正确的实例。升级游戏时请停服备份，更新双端的 Minecraft、NeoForge、AutoModSync 和整合包，再重启并核查清单。

## 管理指令

| 指令 | 用途 |
|---|---|
| `/automodsync reload` | 重新读取配置及密钥，重启下载服务并扫描。重载会中断当前下载，客户端可续传。失败时停止发布，请修正配置后重试。 |
| `/automodsync scan` | 按当前生效的配置重新读取元数据并计算哈希。 |
| `/automodsync status` | 查看协议、监听端口、发布数量、缓存字节数、发布警告数、公钥指纹或故障信息。 |
| `/automodsync list [页码]` | 查看已发布文件，每页 10 条，页码从 1 开始。 |
| `/automodsync whitelist add <modid>` | 将 ID 写入白名单并重载。显式黑名单和服务端专用限制优先。 |
| `/automodsync whitelist add *` | 1.1.2 起，批量授权当前符合条件的文件，保存白名单并更新清单。支持 Tab 补全。 |
| `/automodsync blacklist add <modid>` | 将 ID 写入黑名单并重载，禁止继续分发所在 JAR。 |
| `/automodsync info <modid>` | 查看分类、文件名、版本、哈希、依赖及内嵌模组。 |

执行结果由后台任务返回。使用 `info` 的 Tab 提示查找本地已识别的 ID。要移出列表，编辑配置后执行 `reload`。加黑会保留原有白名单条目，解禁前请一并检查。

## 配置字段

使用 UTF-8 JSON。可直接从 [默认配置](../defaults/server.json) 复制。字段名区分大小写，不支持未知字段。

| 字段 | 默认值 | 含义 |
|---|---|---|
| `enabled` | `true` | 是否启动内置服务。 |
| `serverName` | `"Minecraft"` | 清单显示名称，1 至 64 个字符，不含格式码。 |
| `bind` | `"0.0.0.0"` | 监听地址。同机反向代理建议使用 `127.0.0.1`。 |
| `port` | `25566` | 独立 TCP 端口，1 至 65535，避开游戏及其他服务端口。 |
| `externalBaseUrl` | `""` | 文件下载 HTTPS 前缀。留空时使用清单所在目录下的 `files/`。此字段只改变清单中声明的文件地址。 |
| `tlsKeyStore` | `""` | 留空使用 HTTP。配置为同一配置目录下的 PKCS#12 文件名，扩展名 `.p12` 或 `.pfx`。 |
| `tlsPasswordEnv` | `"AUTOMODSYNC_TLS_PASSWORD"` | 保存密钥库口令的环境变量名。 |
| `maxConcurrentDownloads` | `16` | 全服同时下载数，范围 1 至 128。繁忙时可返回 HTTP 503。 |
| `bytesPerSecond` | `0` | 全服文件流合计字节数上限，0 表示不限速。 |
| `cacheMiB` | `64` | 内存文件缓存总预算，范围 0 至 1024。仅缓存 8 MiB 以内且预算允许的文件，其他文件流式读取。 |
| `scanIntervalSeconds` | `60` | 自动检测文件变动的间隔，5 至 86400 秒，0 关闭。每 5 秒检查定时任务。 |
| `whitelist` | `[]` | 授权分发，通常按必需模组处理。 |
| `blacklist` | `[]` | 绝对禁止分发，覆盖强制和白名单。 |
| `forced` | `[]` | 授权分发并标为必需，仍需玩家同意安装。 |
| `serverOnly` | `[]` | 仅供服务端，禁止分发。 |
| `clientOnly` | `[]` | 标记客户端专用。单独标记不会发布，配合白名单可选发布，配合 `forced` 按必需发布。 |
| `optional` | `[]` | 授权玩家自选。被必需模组依赖时可提升为必需。 |

各列表填写模组 ID，例如 `["examplemod", "examplelib"]`。多 ID JAR 的所有顶层 ID 均需授权。内嵌模组命中黑名单、服务端专用或受保护 ID 时整包禁止分发。检测到重复 ID、明确仅服务端运行、声明与当前 Minecraft 版本不兼容或无法安全读取的文件也会被拦截。依赖关系不会自动授予分发权限，缺少前置时请查看日志和 `info`。仅客户端适用的 JAR 必须先确认能安全放在该独立服的 `mods/` 中。详见[模组分类与同步规则](CATALOG.md)。

## HTTPS 接入

**直接启用 HTTPS**。在 `config/automodsync/` 放置包含服务器私钥、域名证书及证书链的 `site.p12`，设置 `tlsKeyStore` 为 `"site.p12"`。密钥库和其中私钥使用相同口令，由启动服务端的进程环境变量 `AUTOMODSYNC_TLS_PASSWORD` 提供。首次设置进程环境变量后重新启动。客户端需要信任证书签发机构，所用域名必须与证书匹配。在客户端 `endpoints` 中填写完整 HTTPS 清单 URL。所有目标均采用默认端口的 HTTPS 时也可直接启用客户端 `requireHttps`。

**同机反向代理**。例如游戏地址为 `play.example.org:25565`，代理域名为 `sync.example.org`。内置服务设置 `bind` 为 `"127.0.0.1"`，`port` 为 `25566`，`tlsKeyStore` 留空。把下列片段加入已有有效 HTTPS 证书的 Nginx `server` 块，保留末尾的斜线。路径映射见 [Nginx proxy_pass 说明](https://nginx.org/en/docs/http/ngx_http_proxy_module.html#proxy_pass)。

```nginx
location /pack/automodsync/v1/ {
    proxy_pass http://127.0.0.1:25566/automodsync/v1/;
    proxy_http_version 1.1;
    proxy_set_header Range $http_range;
    proxy_set_header If-Range $http_if_range;
    proxy_cache off;
    proxy_buffering off;
}
```

将下列字段合并到客户端 `config/automodsync/client.json` 中。键使用小写游戏主机名和游戏端口，值使用完整的清单地址。

```json
{
  "endpoints": {
    "play.example.org:25565": "https://sync.example.org/pack/automodsync/v1/manifest"
  }
}
```

清单与文件共用代理时，服务端 `externalBaseUrl` 可留空。单独使用文件域名时，例如配置 `"https://cdn.example.org/pack"`，客户端将访问 `https://cdn.example.org/pack/automodsync/v1/files/<sha256>`。文件域名也要提供该路由，支持单段 Range 请求。外部前缀不含查询参数、用户信息和片段。请直接提供最终地址，避免重定向。切勿把整个 `mods/` 或配置目录映射为静态下载目录。

## 维护与排查

- **身份校验**。妥善保管并离线备份 `config/automodsync/signing.key`，仅允许服务账号读取。它包含私钥，禁止发送给玩家。该签名身份独立于 HTTPS 证书。丢失密钥后再次生成会改变指纹，须通过可信渠道重新确认。首次经 HTTP 连接务必逐位核对指纹，单凭对方提供的签名无法确认其身份。签名和哈希也无法证明 JAR 内容安全。
- **更新模组**。扫描只读取 `mods/` 顶层普通 JAR，拒绝符号链接。自动检查文件名、大小、修改时间及可用的文件标识。保留时间戳的替换操作建议手动 `scan`。更换运行中的服务端模组应停服维护，重启后确认清单。扫描本身不会热加载模组。
- **容量与时间**。协议最多 4096 个文件，单文件上限 4 GiB，清单信封上限 12 MiB。客户端一次计划下载总量默认上限 16 GiB。清单每小时重新签名，即使关闭自动扫描也会续签。请保持双端系统时间准确。
- **连接错误**。先确认 `status` 正常，检查端口、防火墙、代理和证书。HTTP 404 常见于路径错误或未授权的哈希，503 可能是扫描尚未完成、文件已更改或下载并发已满。若外部代理仍缓存已撤销的文件，请同步清除缓存。
