# NetherLink MC 端 · Paper / Purpur / Folia 版

Minecraft 服务端插件（Paper / Purpur / Folia），与 [AstrBot 侧的 NetherLink 插件](https://github.com/MoeDawn/astrbot_plugin_netherlink_v2)建立 WebSocket 长连接，实现服务器与 QQ 群的双向消息互通。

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
| 本地菜单 | 公屏发 `菜单` 弹出可点击菜单，一共四行：「传送到玩家」（列表分页，每人后面跟着他的好感）、「传送到死亡点」「传送到重生点」并排一行（重生点就是死了会复活的地方，没设床 / 重生锚就是世界出生点）；「组队」和「功能与福利」一行；最后一行是你自己的好感和「隐藏 / 公开」开关。不经 AstrBot、离线可用；好感来自 AstrBot |
| 组队 | 主菜单里的「组队」（已经有队伍时叫「我的队伍」，点进去就是队伍面板）：没有队伍时直接看到全服的队伍列表，每支后面标「允许加入 / 无法加入」，点队名看成员和职位，能加的点「加入队伍」，最下面「创建队伍」（起名字、选颜色）；邀请（**所有队员都能邀请**）、转让队长、任命管理员、开关队内 PVP 与加入、移出成员、解散；同队的人名字变成队伍颜色。全在 MC 端完成，不经 AstrBot、不花好感，详见下面「组队」一节 |
| 末影箱 | 「功能与福利」里的「末影箱」：点一下打开原版的末影箱界面，里面就是你自己放进去的东西。不设冷却、不花好感、不看权限；不想要就把 `menu-ender-chest-enable` 关掉 |
| 功能与福利 | 主菜单第二行的入口：末影箱、展示手上的物品、赠送手上的物品都在这一页，开了的免费福利跟在后面，每行三个按钮 |
| 免费福利 | 「免费食物」「免费弓」「免费箭矢」「免费武器」四项，整活，**默认关**（`menu-food-enable` / `menu-bow-enable` / `menu-arrow-enable` / `menu-weapon-enable`）。打开后「功能与福利」里各多一个按钮，点一下领一份（「免费食物」一次发两样），注意查收；冷却各 120 秒（`menu-food-cooldown` 等，0 = 无冷却），领到了才开始计时，退服重进不重置；背包满了掉在脚边 |
| 领取免费铁砧 | 整活项，**默认关**（`menu-anvil-enable`）。打开后「功能与福利」里多一项：点一下从头顶上方 20 格掉一个铁砧下来，落到地上就是真的铁砧，注意查收。头顶那 20 格里有方块挡着、或者落点高出世界顶，就提示「投递服务不可达，请移动至开阔地带尝试」；冷却单独算（`menu-anvil-cooldown`，默认 120 秒），领到了才开始计时，退服重进不重置 |
| 整包清单 / 即时执行 | AI 收玩家东西之前，AstrBot 先要一份背包清单（`inventory`，只读），由它那边认物品、挑槽位；送礼收下时发 `action_run` 立即执行，复核口径与玩家点确认完全相同 |

---

## 环境要求

- Minecraft 服务端：**Paper 26.3 / Purpur 26.3 / Folia**
- **Java 25**
- 已装好并运行 [AstrBot 侧插件](https://github.com/MoeDawn/astrbot_plugin_netherlink_v2)

| 核心 | 状态 | 说明 |
|---|---|---|
| **Paper** | ✅ 已验证 | 当前实机运行的就是它 |
| **Purpur** | ✅ 可运行 | Paper 的分支，API 与事件完全一致 |
| **Folia** | ✅ 已实机验证（Folia 26.2） | 已改用 Paper / Folia 共用的调度器，并声明 `folia-supported` |
| Spigot | ❌ 不支持 | 缺少 Paper 专有的扩展接口（用于捕获指令输出） |
| NeoForge | — | 见 [NeoForge 版](https://github.com/MoeDawn/netherlink-neoforge) |
| Fabric | — | 见 [Fabric 版](https://github.com/MoeDawn/netherlink-fabric) |

> ⚠️ 只支持 **Minecraft 26.3**，其他 MC 版本暂未适配。

---

## 安装

1. **下载 Release**
   从 [Releases](https://github.com/MoeDawn/netherlink-plugin/releases) 下载 `netherlink-plugin-0.1.12.jar`

2. **放入服务端**
   把 jar 放进服务器的 `plugins/` 目录，重启服务器

3. **填配置**
   首次启动会生成 `plugins/netherlink/config.yml`：

   ```yaml
   host: "AstrBot机器的IP"
   port: 8765
   url: ""    # 可选：填整条地址（如 wss://…），写了就不看 host / port
   token: "与 AstrBot 侧 auth_token 完全一致"
   server-name: "survival"    # 上报名：只用来区分服务器（显示名在 AstrBot 侧的 ws_ports 里）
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
| `server-name` | 本服的**上报名**：握手时报给 AstrBot，只用来区分服务器，每台服要不一样。它**不是**显示名 —— 群里显示的名字，以及 AstrBot 配置里要填的服务器名（快捷指令的服务器、AI 工具的 `server` 参数），都是 AstrBot 侧 `ws_ports` 里端口前面的显示名 |
| `wake-prefixes` | 游戏内唤醒词（逗号分隔）。以唤醒词开头的消息交给 AI |
| `menu-enable` | 本地菜单总开关。关掉后触发词不生效，那条话照常作为聊天上报 |
| `menu-triggers` | 菜单触发词（逗号分隔）。**整条消息**等于其中之一才触发，英文不分大小写（唤醒词是前缀匹配，两者不同）|
| `menu-title` | 菜单抬头 |
| `menu-item-teleport-player` / `menu-item-teleport-death` / `menu-item-show-item` / `menu-item-gift` / `menu-item-teleport-respawn` | 各菜单项的名字 |
| `menu-item-welfare` | 「功能与福利」入口（和那一页抬头）的名字 |
| `menu-gift-enable` | 「赠送手上的物品」开关（默认开）。关掉后菜单里没有这一项 |
| `menu-teleport-cooldown` | 菜单动作冷却（秒）：传送、展示与赠送共用，防连点。0 = 无冷却 |
| `menu-player-page-size` | 玩家列表每页几人（默认 8）。0 或负数 = 不分页 |
| `menu-item-ender-chest` | 「功能与福利」页「末影箱」按钮的名字 |
| `menu-ender-chest-enable` | 「末影箱」开关（默认开）。关掉后菜单里没有这一项 |
| `menu-sound-click` / `menu-sound-success` / `menu-sound-fail` | 点按钮 / 办成了 / 没办成 三种音效。填声音 ID（`minecraft:ui.button.click`）或 Paper 那种大写名（`UI_BUTTON_CLICK`）都行，填空 = 不响，认不出的按默认值。默认依次是 `ui.button.click` / `entity.experience_orb.pickup` / `block.vault.reject_rewarded_player` |
| `menu-item-anvil` | 「功能与福利」页「领取免费铁砧」按钮的名字 |
| `menu-anvil-enable` | 「领取免费铁砧」开关（**默认关**）。打开后「功能与福利」里多一项：点一下从头顶上方 20 格掉一个铁砧下来，落到地上就是真的铁砧；头顶那 20 格里有方块挡着、或者落点高出世界顶，就提示「投递服务不可达，请移动至开阔地带尝试」。点的同时有 1.5 秒缓慢 IV（不显示粒子和图标） |
| `menu-anvil-cooldown` | 领铁砧的冷却（秒，默认 120），与菜单动作冷却分开算；领到了才开始计时，退服重进不清零。0 = 无冷却 |
| `menu-food-enable` / `menu-bow-enable` / `menu-arrow-enable` / `menu-weapon-enable` | 「免费食物」「免费弓」「免费箭矢」「免费武器」的开关（**默认关**）。打开后「功能与福利」里各多一个按钮，点了领一份，注意查收 |
| `menu-food-cooldown` / `menu-bow-cooldown` / `menu-arrow-cooldown` / `menu-weapon-cooldown` | 四项福利各自的冷却（秒，默认 120），与菜单动作冷却分开算；领到了才开始计时，退服重进不清零。0 = 无冷却 |
| `menu-item-team` | 主菜单「组队」按钮的名字（已经有队伍时那颗按钮显示「我的队伍」，不在这里改） |
| `team-enable` | 组队总开关（默认开）。关掉后主菜单没有「组队」按钮，已有的队伍数据原样保留 |
| `team-max-size` | 每队人数上限（默认 20）。0 或负数 = 不限 |
| `team-max-teams` | 全服最多几支队伍（默认 20）。0 或负数 = 不限 |
| `team-pvp-default` | 新建的队伍默认能不能打队友（默认开 = 能打）。队长 / 管理员随时能在队伍面板里改 |
| `team-name-color` | 给同队玩家的名字上队伍颜色（默认开）。走原版记分板队伍（`nl_` 开头）；关掉后不碰记分板 |
| `team-default-name` | 新建队伍时对话框里预填的队伍名（默认「相亲相爱一家人」） |

> 显示名不在这里控制——QQ 群前缀、`{server}` 占位符、AI 上下文里的服务器名
> 统一由 AstrBot 侧的 `ws_ports` 决定，取冒号前那段（没配则显示 `MC`）。
>
> 旧配置文件里残留的 `menu-objective` / `menu-poll-interval` 会被忽略，可以删掉：
> 确认卡与本地菜单都走点击回调，不经过计分板。
>
> 谁隐藏了自己的好感记在 `menu-data.yml`（按玩家 UUID，重启不丢）。
> 队伍数据记在 `plugins/netherlink/team-data.yml`（按玩家 UUID，重启不丢）；邀请只在内存里。
>
> 菜单里的按钮一小时内有效，过期后重新发「菜单」即可。
>
> 菜单音效：取消赠送、隐藏 / 公开好感这类中性操作只有点击音；AstrBot 发来的确认卡也一样（点「确认」「取消」有点击音，办成了有成功音，被拒有失败音，取消只有点击音）；原版对话框里的按钮不在此列（原版自己有声音）。
>
> ⚠️ 整包清单、即时执行、好感同步、加减附魔这四样要求 AstrBot 侧的 NetherLink 插件也是同一轮更新的版本。
> 配旧版时前三样不生效（AI 收礼会失败并把原因告诉玩家，菜单里好感显示「还没同步」），其余功能照常；
> 加减附魔反过来要求 MC 端也是新版：握手里没有 `enchant_merge` 的服务器，AstrBot 会拒绝加减附魔并说明要升级，改名、写说明、给新东西不受影响。

**键名与默认值与 Fabric / NeoForge 端的 `config/netherlink.json` 逐字对齐**——
换端时配置直接照搬。

---

## 组队（本地菜单）

公屏发 `菜单`，点「组队」进去。**全在 MC 端完成：不经 AstrBot、不花好感、AstrBot 没连上也能用。**

| 你的身份 | 能做什么 |
|---|---|
| 没有队伍 | 点「组队」直接看到全服的队伍列表：每支队伍后面标「允许加入 / 无法加入」（原因在悬停里），点队名查看成员和职位，能加的点「加入队伍」；最下面「创建队伍」弹出对话框，给队伍起个名字（最多 16 个字，不能带颜色代码）、点一个颜色（16 种，就是原版的那 16 种颜色） |
| 队员 | 邀请玩家（任何队员都能邀请，被邀请的人 60 秒内点「同意」才进）、退出队伍 |
| 管理员 | 队员能做的，加上：开关队内 PVP、开关加入、移出成员（动不了队长；管理员也动不了管理员） |
| 队长 | 管理员能做的，加上：转让队长、任命 / 取消管理员、改队伍名字、改队伍颜色、解散队伍。队长要退出得先转让 |

规则：

- 每个人最多在一支队伍里。每队最多 20 人、全服最多 20 队（`team-max-size` / `team-max-teams`）。
- **「关闭加入」后，别人不能自己加入，队员也邀请不了人**；队伍满了同样两种都进不来。
- 队内 PVP 默认开，能打队友（`team-pvp-default`）。队长或管理员在队伍面板里点一下按钮关掉后，队员之间打不到，近战、箭、药水都按「伤害是谁造成的」来判断。
- 只有队长一个人的队伍照常存在，别人照样能加入。
- 颜色是原版的那 16 种。黑色、深灰、深蓝、深绿、深红、深紫在聊天栏和 Tab 列表里很暗，是原版颜色本身的样子。
- 邀请只记在内存里：60 秒没人回应就作废，重启清空。

配置都有默认值，不填也行：`menu-item-team` 是按钮文字，`team-enable` 是总开关，`team-max-size` / `team-max-teams` 是人数与队伍数上限，`team-pvp-default` 是新队伍默认能不能打队友，`team-name-color` 管名字上不上色，`team-default-name` 是预填的队伍名。

> 建队伍、改名字、改颜色走**原版的对话框**（1.21.6 加入的）。直连 26.3 的客户端都在 1.21.6 以上，不用管；用 ViaVersion 之类让老版本客户端进来的服，老客户端点「创建队伍」不会弹出对话框。
>
> `team-name-color`（默认开）会把每支队伍同步成原版记分板上的一支队伍（名字以 `nl_` 开头），同队玩家的名字（Tab 列表、聊天里）变成队伍颜色；它同时就是原版的「队伍友好伤害」开关，队内 PVP 关了原版自己也会拦。关掉后本插件不碰记分板，队内 PVP 开关照样有效。注意原版队伍的默认行为：同队的人能看见彼此隐身时的名字牌。
>
> 队伍数据存在 `plugins/netherlink/team-data.yml`（按玩家 UUID）：重启不丢，离线的队员也能被移出、被转让。
> 菜单和对话框里的按钮一小时内有效，过期后重新发「菜单」即可。
>
> 从旧版升级：已有的配置文件不会自动长出这几个键，缺的按默认值生效，想改就手动加上。

---

## 连不上 AstrBot 时怎么排查

从 Paper 0.1.6 / Fabric 0.0.7 / NeoForge 0.0.5 起，这些原因和办法插件会直接写在日志里，下表供对照；「握手被打断」「对方没回应」和 `1006` 的说明是 Paper 0.1.8 / Fabric 0.0.9 / NeoForge 0.0.7 起才有的。日志里 `连接 AstrBot 失败（…）:` 后面就是原因和办法，认不出来的报错才原样打出来：

| 日志里出现 | 意思 | 怎么办 |
|---|---|---|
| `HttpConnectTimeoutException: HTTP connect timed out`（日志里是「连不上」或「10 秒内连不上，或者 TCP 连上了、加密握手却没人回」） | 10 秒内 TCP 没连上，或者连上了、加密握手没人回：端口被拦（面板服常只放行 443 出站）、出口不放行这个地址、线路丢包严重 | 还在用 `ws://`：改走 `url`（`wss://`，443 端口），或让机房 / 云厂商放行端口；已经是 `wss://`：找面板服客服，或换一条线路 |
| `ConnectException: Connection refused` | 连到了那台机器，但端口上没人听 | AstrBot 插件没在监听：查 AstrBot 侧 `ws_ports`、容器端口映射 |
| `HTTP/1.1 header parser received no bytes` | 拿明文 `ws://` 去连了加密端口（443） | 改用 `wss://` |
| `SSLHandshakeException`，报错里有 `PKIX` / `certificate` / `subject alternative`（日志里是「证书不被信任」） | 真的是证书的问题：自签名、过期、或不是签给这个域名的 | 用正规证书；`url` 里写证书签给的那个域名 |
| `SSLHandshakeException: Remote host terminated the handshake`、`SSLException: Received fatal alert` / `Connection reset`（日志里是「握手被打断」） | **不是证书的问题**：握手到一半被对方或线路上的网关、防火墙掐了（面板服的出口网关会这样） | 会自动重试；一直这样，找面板服客服确认出站 443 有没有被限制 |
| `HttpTimeoutException: request timed out`（日志里是「对方没回应」） | 连上了、请求也发了，但 10 秒内没等到回应：线路很慢或在丢包，或中间的网关没把回包转回来 | 会自动重试；一直这样，换一条线路 |
| `403` / `404`、`WebSocketHandshakeException` | 连到了网页服务，但路径不对 | 检查反向代理：路径要转到 AstrBot 插件端口上的 `/ws` |
| 启动时 `配置提醒：…` | `host` / `token` / `server-name` 还是默认值 | 按提醒改配置 |
| `与 AstrBot 的连接关闭: 4001`（4003 / 4004 / 4009 同理） | 连上后被 AstrBot 断开：token 不对、端口分给了另一台服、server-name 重复、心跳超时 | 按日志里跟着的那句说明改 |
| `与 AstrBot 的连接关闭: 1006` | 没收到关闭帧就断了：网络中断，或线路上的网关 / 防火墙掐了连接（不是 AstrBot 主动断的） | 会自动重连；频繁出现就查面板服的出口和线路 |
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
| **本地菜单（公屏发触发词 → 点击传送）** | ✅ 已实现 |
| 本地菜单的分页 / 动态悬停 / 触发词不分大小写（2026-12-25） | ✅ 已实现 |
| 本地菜单的好感行 / 隐藏开关 / 赠送（2026-12-26） | ✅ 已实现 |
| 整包清单 / 即时执行 / 好感同步三类帧（2026-12-26） | ✅ 已实现（要配 AstrBot 侧的 NetherLink v2） |
| 加减附魔（2026-12-27） | ✅ 已实现（要配 AstrBot 侧的 NetherLink v2） |
| 菜单音效 / 末影箱（2026-12-28） | ✅ 已实现 |
| 领取免费铁砧（2026-12-28） | ✅ 已实现 |
| 主菜单四行 / 传送到重生点 / 功能与福利 / 免费福利（2026-12-29） | ✅ 已实现 |
| 组队一页列出 / 「我的队伍」（2026-12-29） | ✅ 已实现 |
| 免费武器 / 铁砧按钮绿色 / 「返回」红色（2026-12-30） | ✅ 已实现 |
| **Folia 核心** | ✅ **已实机验证**（Folia 26.2） |
| Purpur | ✅ 可运行（Paper 分支，API 与事件一致） |

---

## 从源码构建

需要 **JDK 25** 与 **Gradle 9.x**。

```bash
cd netherlink-plugin
./build.cmd          # Windows
```

产物：`build/libs/netherlink-plugin-0.1.12.jar`

---

## 许可

[MIT License](LICENSE)
