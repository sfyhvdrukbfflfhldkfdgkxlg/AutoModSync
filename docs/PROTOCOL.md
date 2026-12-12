# AutoModSync 同步协议 v1

本协议独立于 Minecraft 游戏端口。游戏版本固定为 1.21.1，NeoForge 使用 21.1 系列。服务端和客户端都需要 AutoModSync，清单中的 `protocol` 必须是整数 1。

## 发现与放行

客户端在原版 `ConnectScreen.startConnecting` 的方法入口截取玩家主动发起的连接，保留原目标，在后台做下列检查。它没有注册替代的登录协议，也不改写模组网络通道。已携带 `TransferState` 的服务端转服仍交给游戏处理，不会自动探测第三方地址。

1. 以小写主机与游戏端口构成身份键，例如 `play.example.org:25565`、`[::1]:25565`。以玩家输入的主机为准。Minecraft SRV 记录不会自动重定向同步服务。
2. 优先读取 `endpoints` 下的完整清单 URL，否则向同一主机的 `port` 端口请求 `/automodsync/v1/manifest`。默认 HTTP 25566，启用 `requireHttps` 后只允许 HTTPS。请求无正文，客户端不发送本地模组清单、文件或游戏凭据。
3. 未绑定且未指定端点的普通服务器若无法连接同步接口、超时、返回 404 或 204，继续原版连接。已固定公钥或指定端点时，接口不可用会提示错误。收到无效签名、过期清单、密钥变化等，停止此次同步。不会自动接受新密钥。
4. 有下载或替换、冲突，或玩家主动请求可选项时显示界面。无差异时继续原版连接。玩家在安装界面确认后才记录公钥指纹和可选项，开始下载。即使公钥已保存，后续安装也需要玩家确认。
5. 安装完成后将待重连记录写入当前实例的 `config/automodsync/rejoin.json`。下次启动只消费一次，有效期 24 小时，须启用自动重连且公钥与本地记录一致。重新预检通过后，使用一次性放行标记回到原版入口。第三方握手和加载器验证继续生效。

## 已签名的清单

请求 `GET /automodsync/v1/manifest`。HTTP 200 响应是 UTF-8 JSON，最大 12 MiB。所有二进制字段使用标准 Base64，含常规填充。客户端不跟随重定向。

| 外层字段 | 定义 |
| --- | --- |
| `payload` | 原始 UTF-8 清单字节的 Base64 |
| `publicKey` | Ed25519 公钥的 X.509 SubjectPublicKeyInfo DER 字节的 Base64 |
| `signature` | 对解码后的 payload 原始字节执行 Ed25519 签名，再 Base64 编码 |

指纹为公钥 DER 的 SHA-256 小写十六进制。接收端解码公钥、比较已固定指纹，验证签名，最后解析 payload。验签前不要重新排版 JSON、调整键序或转换换行。以下为解码后的结构示意，示意哈希不对应实际文件。

```json
{
  "protocol": 1,
  "serverName": "Willow Lake",
  "generatedAt": 1797095200000,
  "baseUrl": "",
  "files": [
    {
      "mods": {"riversample": "1.1.0"},
      "dependencies": [{"id": "minecraft", "range": "[1.21.1]", "incompatible": false, "optional": false}],
      "size": 102820,
      "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
      "optional": false,
      "provides": {}
    }
  ],
  "warnings": []
}
```

- `generatedAt` 为 Unix 毫秒时间戳。接受过去 24 小时至未来 5 分钟。服务端自动定期重签。签名只能证明来源和完整性，在窗口期内仍可能重放旧清单，公网部署建议启用 HTTPS。
- `serverName` 最长 128 字符。`warnings` 最多 128 条，每条最长 256 字符。客户端会重新核对依赖，不以远端诊断作为授权依据。
- `files` 最多 4096 个顶层 JAR。每项 `mods` 为该 JAR 声明的顶层 ID 与版本，最多 128 个。顶层 ID 及 SHA-256 不得重复。`provides` 列出内嵌模组 ID 和版本，最多 256 个。保留 ID 不能作为同步目标。
- ID 须匹配 `[a-z][a-z0-9_]{1,63}`，版本最长 128 字符。文件长度为 1 到 4294967296 字节。哈希为 64 位小写十六进制。客户端另有单次下载总量上限。
- 文件的 `optional` 表示可由玩家选择。依赖条目最多 512 个，使用 Maven 版本范围，最长 256 字符。依赖字段 `incompatible / optional` 的四种组合依次为 `false / false` 必需、`false / true` 已安装时校验、`true / false` 禁止匹配、`true / true` 匹配时警告。
- `baseUrl` 为空则相对清单 URI 解析 `files/`，例如 `https://example.org/p/manifest` 对应 `https://example.org/p/files/`。非空则必须是完整 HTTPS 目录，末尾含斜线，不接受用户信息、查询串、片段或编码路径。服务器配置的 `externalBaseUrl` 是更上层的部署前缀，参见[服务端说明](SERVER.md)。

## 文件传输

默认路径为 `GET /automodsync/v1/files/{sha256}`。只允许索引中获授权的摘要。服务端不解析来自玩家的文件名。支持 HEAD、单段 Range、ETag 和 If-Range。外部镜像须提供原始 JAR 字节，不启用内容压缩、HTML 下载页或 30x 跳转。

| 状态 | 客户端处理 |
| --- | --- |
| 200 | 从零开始接收并核对长度 |
| 206 | 校验 `Content-Range: bytes 起始-末尾/总长` 后续传 |
| 416 | 放弃无效的本地片段，按预算重试 |
| 其他错误 | 显示错误，依据重试设置重试或中止 |

客户端校验实际字节数、SHA-256、顶层 ID、版本、依赖、内嵌模组表。全部通过后才进入安装事务。旧文件和新文件的本地路径不由远端指定。详见[备份与回滚](RECOVERY.md)。

## 安全边界

Ed25519 不会检查 JAR 的行为。首次使用的服务若被冒充，攻击者可以同时提供自己的公钥和签名。玩家应向服主独立核对指纹，或使用预配置的公钥指纹及 HTTPS。下载接口在游戏登录前公开，无 Minecraft 玩家鉴权。只应授权可以公开分发的内容。
