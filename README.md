# NetherLink MC 端 · Paper / Purpur / Folia 版

Minecraft 服务端插件（Paper / Purpur / Folia），与 [AstrBot 侧的 NetherLink 插件](https://github.com/MoeDawn/astrbot_plugin_netherlink)建立 WebSocket 长连接，实现服务器与 QQ 群的双向消息互通。

**必须先装好 AstrBot 侧插件**，本插件才能工作（它是客户端，主动连入 AstrBot）。

> 📌 另有 [Fabric 版](https://github.com/MoeDawn/netherlink-fabric) 与
> [NeoForge 版](https://github.com/MoeDawn/netherlink-neoforge)。
> 两个版本**协议完全相同**，接同一个 AstrBot 插件，服务端不用改配置。

---

## 功能

| 方向 | 说明 |
|---|---|
| 游戏 → QQ | 聊天 / 进服 / 退服 / 死亡推送到群；唤醒词开头的话作为对话交给 AI |
| 成就上报 | 玩家获得成就时通知 AI（已过滤配方解锁与根成就） |
| QQ → 游戏 | 群消息渲染 § 染色码后广播到公屏；播报里提到的物品可悬停看详情 |
| 指令执行 | 以控制台身份执行 AI 下发的指令，并把服务器**真实输出**回传给 AI |
| 动作确认卡 | 给物品 / 交换 / 升级 / 改物品 / 传送先发可点击卡片，点「确认」才执行（材料不够整体中止；改物品保留原有组件，附魔按「加 / 删」逐条合并） |
| 查背包 | AI 改 / 换 / 送东西前先查你身上有什么（只读、不扣好感） |
| 本地菜单 | 公屏发 `菜单` 弹出可点击菜单：传送到玩家（列表分页，每人后面跟着他的好感）、传送死亡点、展示手上的物品、把手上的东西送给某个玩家；最后一行是你自己的好感和「隐藏 / 公开」开关。传送、展示、赠送不经 AstrBot、离线可用；好感来自 AstrBot |
| 整包清单 / 即时执行 | AI 收玩家东西之前，AstrBot 先要一份背包清单（`inventory`，只读），由它那边认物品、挑槽位；送礼收下时发 `action_run` 立即执行，复核口径与玩家点确认完全相同 |

---

## 环境要求

- Minecraft 服务端：**Paper 26.3 / Purpur 26.3 / Folia**
- **Java 25**
- 已装好并运行 [AstrBot 侧插件](https://github.com/MoeDawn/astrbot_plugin_netherlink)

| 核心 | 状态 | 说明 |
|---|---|---|
| **Paper** | ✅ 已验证 | 当前实机运行的就是它 |
| **Purpur** | ✅ 可运行 | Paper 的分支，API 与事件完全一致 |
| **Folia** | ⚠️ 已适配，未实机验证 | 已改用 Paper / Folia 共用的调度器，并声明 `folia-supported`。⚠️ 但没有在真 Folia 上跑过 |
| Spigot | ❌ 不支持 | 缺少 Paper 专有的扩展接口（用于捕获指令输出） |
| NeoForge | — | 见 [NeoForge 版](https://github.com/MoeDawn/netherlink-neoforge) |
| Fabric | — | 见 [Fabric 版](https://github.com/MoeDawn/netherlink-fabric) |

> ⚠️ 只支持 **Minecraft 26.3**，其他 MC 版本暂未适配。

---

## 安装

1. **下载 Release**
   从 [Releases](https://github.com/MoeDawn/netherlink-plugin/releases) 下载 `netherlink-plugin-0.1.4.jar`

2. **放入服务端**
   把 jar 放进服务器的 `plugins/` 目录，重启服务器

3. **填配置**
   首次启动会生成 `plugins/netherlink/config.yml`：

   ```yaml
   host: "AstrBot机器的IP"
   port: 8765
   url: ""    # 可选：填整条地址（如 wss://…），写了就不看 host / port
   token: "与 AstrBot 侧 auth_token 完全一致"
   server-name: "survival"    # 本服务器的标识：AstrBot 侧用它区分不同服务器
   wake-prefixes: "ai,助手"    # 唤醒词，以它开头的消息交给 AI
   ```

4. **重启服务器**使配置生效

连接成功后，AstrBot 日志会显示握手成功，游戏内事件即开始推送到群。

---

## 配置项

| 配置项 | 说明 |
|---|---|
| `host` / `port` | AstrBot 侧监听的 WebSocket 地址与端口 |
| `url` | 整条连接地址（可选）。面板服只放行 443 出站时填 `wss://你的域名/路径`，经反向代理转到 AstrBot 插件的端口；留空则按 `host` / `port` 连 `ws://host:port/ws`。写了它就不看 `host` / `port` |
| `token` | 握手鉴权密钥，两侧必须一致 |
| `server-name` | 本服务器的**身份**，握手时上报。AstrBot 侧用它区分各台服务器。它**不是**显示名 |
| `wake-prefixes` | 游戏内唤醒词（逗号分隔）。以唤醒词开头的消息交给 AI |
| `menu-enable` | 本地菜单总开关。关掉后触发词不生效，那条话照常作为聊天上报 |
| `menu-triggers` | 菜单触发词（逗号分隔）。**整条消息**等于其中之一才触发，英文不分大小写（唤醒词是前缀匹配，两者不同）|
| `menu-title` | 菜单抬头 |
| `menu-item-teleport-player` / `menu-item-teleport-death` / `menu-item-show-item` / `menu-item-gift` | 各菜单项的名字 |
| `menu-gift-enable` | 「赠送手上的物品」开关（默认开）。关掉后菜单里没有这一项 |
| `menu-teleport-cooldown` | 菜单动作冷却（秒）：传送、展示与赠送共用，防连点。0 = 无冷却 |
| `menu-player-page-size` | 玩家列表每页几人（默认 8）。0 或负数 = 不分页 |

> 显示名不在这里控制——QQ 群前缀、`{server}` 占位符、AI 上下文里的服务器名
> 统一由 AstrBot 侧的 `ws_ports` 决定，取冒号前那段（没配则显示 `MC`）。
>
> 旧配置文件里残留的 `menu-objective` / `menu-poll-interval` 会被忽略，可以删掉：
> 确认卡与本地菜单都走点击回调，不经过计分板。
>
> 谁隐藏了自己的好感记在 `menu-data.yml`（按玩家 UUID，重启不丢）。
>
> 菜单里的按钮一小时内有效，过期后重新发「菜单」即可。
>
> ⚠️ 整包清单、即时执行、好感同步、加减附魔这四样要求 AstrBot 侧的 NetherLink 插件也是同一轮更新的版本。
> 配旧版时前三样不生效（AI 收礼会失败并把原因告诉玩家，菜单里好感显示「还没同步」），其余功能照常；
> 加减附魔反过来要求 MC 端也是新版：握手里没有 `enchant_merge` 的服务器，AstrBot 会拒绝加减附魔并说明要升级，改名、写说明、给新东西不受影响。

**键名与默认值与 Fabric / NeoForge 端的 `config/netherlink.json` 逐字对齐**——
换端时配置直接照搬。

---

## 连不上 AstrBot 时怎么排查

从 Paper 0.1.6 / Fabric 0.0.7 / NeoForge 0.0.5 起，这些原因和办法插件会直接写在日志里，下表供对照。原始报错在日志里 `连接 AstrBot 失败（…）:` 的后面：

| 日志里出现 | 意思 | 怎么办 |
|---|---|---|
| `HttpConnectTimeoutException: HTTP connect timed out` | TCP 根本连不上：端口被拦（面板服常只放行 443 出站）、防火墙或安全组没开 | 改走 `url`（`wss://`，443 端口）；或让机房 / 云厂商放行端口 |
| `ConnectException: Connection refused` | 连到了那台机器，但端口上没人听 | AstrBot 插件没在监听：查 AstrBot 侧 `ws_ports`、容器端口映射 |
| `HTTP/1.1 header parser received no bytes` | 拿明文 `ws://` 去连了加密端口（443） | 改用 `wss://` |
| `SSLHandshakeException` | 证书不被信任：自签名证书，或地址写了 IP 而证书签给域名 | 用正规证书；`url` 里写域名 |
| `403` / `404`、`WebSocketHandshakeException` | 连到了网页服务，但路径不对 | 检查反向代理：路径要转到 AstrBot 插件端口上的 `/ws` |
| 启动时 `配置提醒：…` | `host` / `token` / `server-name` 还是默认值 | 按提醒改配置 |
| `与 AstrBot 的连接关闭: 4001`（4003 / 4004 / 4009 同理） | 连上后被 AstrBot 断开：token 不对、端口分给了另一台服、server-name 重复、心跳超时 | 按日志里跟着的那句说明改 |
| 启动时 `配置无效（url 必须…` | `url` 不是以 `ws://` / `wss://` 开头，或 `host` 为空 | 按日志里的提示改配置 |
| `已连接 AstrBot` 之后马上被断开 | 握手通了，token 不对 | 两边的 `token` / `auth_token` 改成一样 |

**面板服走 443 的做法**（反向代理每台 MC 服一条，以 Nginx / 1Panel 为例）：

```nginx
location ^~ /netherlink/8765/ {
    proxy_pass http://127.0.0.1:8765/;     # 末尾的 / 不能少：把 /netherlink/8765/ws 换成 /ws
    proxy_http_version 1.1;
    proxy_set_header Host $host;
    proxy_set_header Upgrade $http_upgrade;   # WebSocket 升级头要转过去
    proxy_set_header Connection "upgrade";
    proxy_read_timeout 300s;
}
```

然后配置里填 `url: "wss://你的域名/netherlink/8765/ws"`（8760 的服把两处 8765 换成 8760）。证书必须是浏览器不报警的正规证书。

---

## 可靠性

- 断线**自动重连**，指数退避（3 秒起，最多 60 秒）
- **15 秒心跳**保活，同时清理超时未回执的指令
- 重连与心跳都在异步线程执行，**不阻塞服务器主线程**

---

## 状态

| 功能 | 状态 |
|---|---|
| WebSocket 连接 / 握手 / 重连 / 心跳 | ✅ 已验证 |
| 指令执行 + 输出捕获 | ✅ 已验证（Paper 与 Folia 各跑一遍，5 条指令一致） |
| 聊天 / 进服 / 退服 / 死亡上报 | ✅ 已验证（含**真人玩家**） |
| 成就上报 | ✅ 已验证 |
| QQ → 游戏广播（§ 染色码渲染） | ✅ 已验证 |
| **游戏内机器人对话（唤醒词）** | ✅ 已验证（含**真人玩家**） |
| **本地菜单（公屏发触发词 → 点击传送）** | ⚠️ 已实现，**未真人验证**（点击无法自动化）|
| 本地菜单的分页 / 动态悬停 / 触发词不分大小写（2026-12-25） | ⚠️ 已实现，仅编译 + 源码守卫验证，待真人回归 |
| 本地菜单的好感行 / 隐藏开关 / 赠送（2026-12-26） | ⚠️ 已实现，仅编译 + 源码守卫验证，待真人回归 |
| 整包清单 / 即时执行 / 好感同步三类帧（2026-12-26） | ⚠️ 已实现，仅编译验证，待与同一轮的 AstrBot 插件联调 |
| 加减附魔（2026-12-27） | ⚠️ 已实现，仅编译 + 源码守卫验证，待与同一轮的 AstrBot 插件联调 |
| **Folia 核心** | ✅ **已实机验证**（Folia 26.2） |
| Purpur | ✅ 可运行（Paper 分支，API 与事件一致） |

---

## 从源码构建

需要 **JDK 25** 与 **Gradle 9.x**。

```bash
cd netherlink-plugin
./build.cmd          # Windows
```

产物：`build/libs/netherlink-plugin-0.1.4.jar`

---

## 许可

[MIT License](LICENSE)
