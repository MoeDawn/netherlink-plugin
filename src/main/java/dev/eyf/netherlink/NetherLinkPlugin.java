package dev.eyf.netherlink;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerAdvancementDoneEvent;
import org.bukkit.plugin.java.JavaPlugin;

import com.google.gson.Gson;
import com.google.gson.JsonObject;

import io.papermc.paper.event.player.AsyncChatEvent;

/**
 * NetherLink MC 端（Paper 插件）。
 *
 * 职责：
 *   1. 维护与 AstrBot 的 WebSocket 连接（见 AstrBotWsClient）
 *   2. MC -> QQ：聊天/进服/退服/死亡事件上报；
 *      唤醒词开头的聊天作为 bot_chat 上报（由 AstrBot 侧 LLM 处理）
 *   3. QQ -> MC：收到 chat/bot_reply 下行消息（AstrBot 已按模板渲染好含
 *      § 染色码的整行文本），用 LegacyComponentSerializer 渲染后广播到公屏；
 *      收到 command 以控制台身份执行并回传输出
 *   4. 防循环由 AstrBot 侧通过 OneBot self_id 识别机器人自身消息，
 *      MC 侧不做任何文本匹配判断
 */
public final class NetherLinkPlugin extends JavaPlugin implements Listener {

    private static final net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer LEGACY =
            net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer.legacySection();
    private static final net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer PLAIN =
            net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();

    private AstrBotWsClient wsClient;
    private final Gson gson = new Gson();
    private String serverName = "mc";

    // 游戏内机器人唤醒词（逗号分隔）。以唤醒词开头的消息交给 AI
    private final java.util.List<String> wakePrefixes = new java.util.ArrayList<>();

    // ---- 本地菜单（不经 AstrBot，全在 MC 端完成）----
    // 菜单本体在 MenuFlow：配置、冷却、点击回调都在那边，这里只留调用点。
    // 来自 AstrBot 的确认卡同样走点击回调（见下方确认卡一节），不经过计分板。
    private MenuFlow menuFlow;

    // ---- 组队（本地菜单的一项，2026-12-28）：规则与文案在 TeamData（三端逐字相同），界面在 TeamFlow ----
    private TeamFlow teamFlow;

    @Override
    public void onEnable() {
        saveDefaultConfig();   // 没有 config.yml 就写一份；有就升级到这一版（缺的补、没用的删）
        loadSettings();

        menuFlow = new MenuFlow(this);
        menuFlow.load(getConfig());
        menuFlow.loadData();          // 谁隐藏了自己的好感（menu-data.yml）

        teamFlow = new TeamFlow(this);
        teamFlow.load(getConfig());
        teamFlow.loadData();          // 队伍（team-data.yml）；顺手把队伍镜像到记分板，给成员名字上色
        teamFlow.setLabel(menuFlow.config().itemTeam);
        teamFlow.setMainMenu(menuFlow::openMainMenu);
        teamFlow.setSounds(menuFlow::playClick, menuFlow::playSuccess, menuFlow::playFail);
        teamFlow.setDialogHost(menuFlow);   // 队伍页面是弹窗，画法与按钮回调用 MenuFlow 那一套
        if (teamFlow.enabled()) {
            menuFlow.setTeamOpener(teamFlow::openTeamMenu);   // 功能关着就不显示「组队」按钮
            menuFlow.setTeamProbe(teamFlow::hasTeam);         // 有队伍的人，主菜单那颗按钮叫「我的队伍」
        }

        String url = getConfig().getString("url", "");
        String host = getConfig().getString("host", "127.0.0.1");
        int port = getConfig().getInt("port", 8765);
        String token = getConfig().getString("token", "change-me");

        // 地址怎么定在 WsAddress 里（三端逐字相同）：url 优先，没填才按 host / port 拼。
        // 配置写错时**不连、不重试**，把原因明说在启动日志里 —— 重试一百次也不会变成合法地址。
        java.util.List<String> hints = WsFailure.untouched(url, host, token, serverName);
        for (String hint : hints) {
            getLogger().warning("NetherLink 配置提醒：" + hint);
        }
        WsAddress.Result address = WsAddress.resolve(url, host, port);
        if (address.valid()) {
            wsClient = new AstrBotWsClient(this, address.uri, token, hints);
            wsClient.connect();
        } else {
            wsClient = null;
            getLogger().severe("NetherLink: 配置无效（" + address.error
                    + "），不连接 AstrBot。url 要以 ws:// 或 wss:// 开头，留空则按 host / port 连");
        }

        Bukkit.getPluginManager().registerEvents(this, this);
        Bukkit.getPluginManager().registerEvents(new DialogMenu(this, menuFlow), this);   // G 键根菜单的点击
        // 过期清理：确认卡点不点都不能让 steps + ItemStack 克隆永久驻留。
        Bukkit.getAsyncScheduler().runAtFixedRate(this, t -> pruneExpiredPending(),
                60, 60, java.util.concurrent.TimeUnit.SECONDS);
        getLogger().info("NetherLink MC 端已启用，目标 AstrBot: "
                + (address.valid() ? address.uri : "（配置无效，未连接）"));
    }

    @Override
    public void onDisable() {
        if (menuFlow != null) {
            menuFlow.clear();
        }
        if (teamFlow != null) {
            teamFlow.clear();         // 撤掉记分板上的颜色镜像，不留一服带颜色的名字
        }
        if (wsClient != null) {
            wsClient.shutdown();
        }
        getLogger().info("NetherLink MC 端已卸载");
    }

    private void loadSettings() {
        serverName = getConfig().getString("server-name", "mc");
        // 本地菜单的 menu-* 键由 MenuFlow.load(getConfig()) 读
        wakePrefixes.clear();
        for (String p : getConfig().getString("wake-prefixes", "ai,助手").split(",")) {
            if (!p.isBlank()) {
                wakePrefixes.add(p.strip());
            }
        }
    }

    /** config.yml 模板：每行要么是注释，要么是「键: 值」。默认值只写在这里；升级配置时按它重画（见 {@link #saveDefaultConfig()}）。 */
    private static final String CONFIG_TEMPLATE = """
            # NetherLink MC 端配置
            # config-version 是配置格式版本：插件升级配置时自动改写，不用手改
            config-version: 2
            # AstrBot 的地址和端口（AstrBot 侧 ws_ports 里的一个端口）
            host: "127.0.0.1"
            port: 8765
            # 可选：整条连接地址，填了就不看上面的 host 和 port。
            # 面板服（如简幻欢）只放行 443 时用它，走 wss:// 经反向代理，例：
            # url: "wss://astrbot.example.com/netherlink/8765/ws"
            url: ""
            # 必须与 AstrBot 侧的 auth_token 一致
            token: "change-me"
            # 本服的上报名：握手时报给 AstrBot，只用来区分服务器，每台服要不一样
            # 上报名不是显示名。群里的名字、AstrBot 配置里要填的服务器名，
            # 都是 AstrBot 侧 ws_ports 里端口前面的显示名
            server-name: "mc"
            # 游戏内唤醒词，逗号分隔
            wake-prefixes: "ai,助手"
            # ---- 本地菜单（不经 AstrBot）----
            # 总开关
            menu-enable: true
            # 触发词，逗号分隔；整条消息等于其中之一才触发
            menu-triggers: "\u83dc\u5355,menu,\u30e1\u30cb\u30e5\u30fc"
            menu-title: "\u2726 \u83dc\u5355 \u2726"
            menu-item-teleport-player: "\u4f20\u9001\u5230\u73a9\u5bb6"
            menu-item-teleport-death: "\u4f20\u9001\u5230\u6b7b\u4ea1\u70b9"
            menu-item-teleport-respawn: "\u4f20\u9001\u5230\u91cd\u751f\u70b9"
            menu-item-show-item: "\u5c55\u793a\u624b\u4e0a\u7684\u7269\u54c1"
            # 传送、展示、赠送共用的冷却（秒），0 = 无冷却
            menu-teleport-cooldown: 3
            # 玩家列表每页几人，0 = 不分页
            menu-player-page-size: 8
            # 「赠送手上的物品」的开关
            menu-gift-enable: true
            menu-item-gift: "\u8d60\u9001\u624b\u4e0a\u7684\u7269\u54c1"
            # 「功能」页里「末影箱」那一项的名字
            menu-item-ender-chest: "\u672b\u5f71\u7bb1"
            # 不要末影箱那一项就改 false
            menu-ender-chest-enable: true
            # 三个音效：点按钮 / 成功 / 失败；填空 = 不响
            # 可填声音 ID，或 Paper 那种大写名
            menu-sound-click: "minecraft:ui.button.click"
            menu-sound-success: "minecraft:entity.experience_orb.pickup"
            menu-sound-fail: "minecraft:block.vault.reject_rewarded_player"
            # 整活：领取免费铁砧，默认关；打开后「福利」页里多一项
            menu-anvil-enable: false
            menu-item-anvil: "\u9886\u53d6\u514d\u8d39\u94c1\u7827"
            # 铁砧从头顶上方 20 格掉下来；下面是冷却秒数，0 = 无冷却
            menu-anvil-cooldown: 120
            # 「福利」页里的免费福利，默认关；冷却单位秒，0 = 无冷却
            menu-food-enable: false
            menu-food-cooldown: 120
            menu-bow-enable: false
            menu-bow-cooldown: 120
            menu-arrow-enable: false
            menu-arrow-cooldown: 120
            menu-weapon-enable: false
            menu-weapon-cooldown: 120
            # ---- 组队（本地菜单，不经 AstrBot）----
            menu-item-team: "\u7ec4\u961f"
            team-enable: true
            team-max-size: 20
            team-max-teams: 20
            team-pvp-default: true
            team-name-color: true
            team-default-name: "\u76f8\u4eb2\u76f8\u7231\u4e00\u5bb6\u4eba"
            """;

    /** 模板里「键: 值」的行（注释行以 # 开头，配不上）。 */
    private static final Pattern CONFIG_KEY_LINE = Pattern.compile("^(\\s*)([a-z0-9-]+):\\s.*$");

    /**
     * 没有 config.yml 就写一份默认的；有就升级到这一版（2026-12-30，算法在 ConfigUpgrade）：缺的键补上、新版不认的键删掉、
     * 开头记版号，老文件先备份成 config.yml.bak。已经是这一版就一个字不写；配置读不懂（不是合法 YAML）也不动，只报错。
     * 启动时在主线程跑一次，和原来写默认配置是同一处；之后 {@link #getConfig()} 读到的就是升级后的文件。
     */
    @Override
    public void saveDefaultConfig() {
        File file = new File(getDataFolder(), "config.yml");
        try {
            getDataFolder().mkdirs();
            if (!file.exists()) {
                Files.writeString(file.toPath(), CONFIG_TEMPLATE, StandardCharsets.UTF_8);   // 模板本身就是一整份配置
                return;
            }
            YamlConfiguration yaml = new YamlConfiguration();
            Map<String, Object> existing;
            try {
                yaml.loadFromString(Files.readString(file.toPath(), StandardCharsets.UTF_8));
                existing = new LinkedHashMap<>(yaml.getValues(false));
            } catch (InvalidConfigurationException e) {
                // 读不懂就不改（改不了看不懂的东西）；getConfig() 那边还会照 Bukkit 的说法再报一次
                getLogger().severe("NetherLink: config.yml 读不懂，没有升级配置（请修正后重启）: " + e.getMessage());
                return;
            }
            for (Map.Entry<String, Object> e : existing.entrySet()) {
                // 顶层键都是单个值；写成表或列表的，读配置时本来就按默认值算，这里也当没有
                if (!isScalar(e.getValue())) {
                    e.setValue(null);
                }
            }
            ConfigUpgrade.Result r = ConfigUpgrade.plan(templateDefaults(), existing);
            if (r.from > ConfigUpgrade.VERSION) {
                getLogger().warning("NetherLink: config.yml 是第 " + r.from + " 版，比插件（第 " + ConfigUpgrade.VERSION
                        + " 版）新：没有改它，多出来的键留给新版用");
                return;
            }
            if (!r.write) {
                return;
            }
            String upgraded = renderConfig(r.merged);
            if (!roundTrips(upgraded, r.merged)) {
                getLogger().warning("NetherLink: 升级配置时重画的 config.yml 读回来与预期不一致，没有写入（请反馈给插件作者）");
                return;
            }
            Files.copy(file.toPath(), file.toPath().resolveSibling("config.yml.bak"), StandardCopyOption.REPLACE_EXISTING);
            Files.writeString(file.toPath(), upgraded, StandardCharsets.UTF_8);
            getLogger().info("NetherLink: 配置已升级（" + r.describe() + "）。原文件备份在 config.yml.bak");
        } catch (IOException e) {
            getLogger().warning("升级配置失败（按原文件继续）: " + e.getMessage());
        }
    }

    /** 模板里每个键的默认值（去掉版号那一行），给 {@link ConfigUpgrade#plan} 当「新版模板」。 */
    private static Map<String, Object> templateDefaults() {
        YamlConfiguration yaml = new YamlConfiguration();
        try {
            yaml.loadFromString(CONFIG_TEMPLATE);
        } catch (InvalidConfigurationException e) {
            // 模板是插件自带的：解析不了就是开发错误（守卫先抓），不该带着错模板去改用户的文件
            throw new IllegalStateException("config.yml 模板不是合法 YAML", e);
        }
        Map<String, Object> defaults = new LinkedHashMap<>(yaml.getValues(false));
        defaults.remove(ConfigUpgrade.VERSION_KEY);
        return defaults;
    }

    /** 自检：重画出来的 config.yml 再读一遍，应与要写的内容一模一样；不一样就不写（宁可留着老文件）。 */
    private static boolean roundTrips(String text, Map<String, Object> merged) {
        YamlConfiguration yaml = new YamlConfiguration();
        try {
            yaml.loadFromString(text);
        } catch (InvalidConfigurationException e) {
            return false;
        }
        return yaml.getValues(false).equals(merged);
    }

    /** 按模板重画 config.yml：注释照抄，「键: 值」的行换成合并后的值。 */
    private static String renderConfig(Map<String, Object> merged) {
        StringBuilder out = new StringBuilder();
        String[] lines = CONFIG_TEMPLATE.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty() && i == lines.length - 1) {
                break;   // 末尾换行切出来的空段
            }
            Matcher m = CONFIG_KEY_LINE.matcher(line);
            if (m.matches() && merged.containsKey(m.group(2))) {
                out.append(m.group(1)).append(m.group(2)).append(": ").append(yamlScalar(merged.get(m.group(2)))).append('\n');
            } else {
                out.append(line).append('\n');
            }
        }
        return out.toString();
    }

    /** config.yml 里的值只有三种写法：带引号的字符串、数字、true / false。字符串一律双引号，引号、反斜杠、换行在里面转义，中文照写。 */
    private static String yamlScalar(Object value) {
        if (value instanceof Boolean || value instanceof Number) {
            return value.toString();
        }
        StringBuilder b = new StringBuilder("\"");
        for (char c : value.toString().toCharArray()) {
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (c < 0x20) {
                        b.append(String.format("\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
                }
            }
        }
        return b.append('"').toString();
    }

    /** 顶层配置值的三种类型：字符串、数字、布尔。 */
    private static boolean isScalar(Object value) {
        return value instanceof String || value instanceof Number || value instanceof Boolean;
    }

    public String serverName() {
        return serverName;
    }

    // ------------------------------------------------------------------
    // MC -> QQ 事件上报（异步线程执行网络发送）
    // ------------------------------------------------------------------
    private void report(JsonObject payload) {
        // url 配置无效时 wsClient 是 null：这条消息丢掉即可，别在异步线程上抛空指针
        Bukkit.getAsyncScheduler().runNow(this, t -> {
            AstrBotWsClient c = wsClient;
            if (c != null) {
                c.send(payload.toString());
            }
        });
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChat(AsyncChatEvent event) {
        String plain = PLAIN.serialize(event.message());

        // ---- 本地菜单优先 ----
        // 🔴 **整条相等**，不是前缀：唤醒词是「以它开头」（后面还要跟内容，
        //    如「ai 帮我挖钻石」），而菜单触发词必须是**整句**，否则
        //    「菜单怎么做」这种正常聊天会被吃掉。
        // 必须排在唤醒词之前：两者可能配成同一个词，而整条相等更具体。
        // 触发后**就地消费，不上报** —— 这正是「菜单不经 LLM」的意义。
        if (menuFlow != null && menuFlow.isTrigger(plain)) {
            Player p = event.getPlayer();
            Bukkit.getGlobalRegionScheduler().execute(this, () -> menuFlow.openMainMenu(p));
            return;
        }

        // 唤醒词开头 → 机器人对话（bot_chat），AstrBot 侧走 LLM
        for (String prefix : wakePrefixes) {
            if (plain.startsWith(prefix)) {
                JsonObject bot = new JsonObject();
                bot.addProperty("type", "bot_chat");
                bot.addProperty("player", event.getPlayer().getName());
                bot.addProperty("text", plain);
                report(bot);
                return;
            }
        }
        JsonObject o = new JsonObject();
        o.addProperty("type", "chat");
        o.addProperty("player", event.getPlayer().getName());
        o.addProperty("text", plain);
        report(o);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "join");
        o.addProperty("player", event.getPlayer().getName());
        report(o);
        // 问一声好感：本地菜单要显示（AstrBot 答一条 karma_update）
        queryKarma(java.util.List.of(event.getPlayer().getName()));
        // 组队：记下现在的名字。队伍数据只在 global region 线程上改
        Player joined = event.getPlayer();
        if (teamFlow != null) {
            Bukkit.getGlobalRegionScheduler().execute(this, () -> teamFlow.onJoin(joined));
        }
    }

    /**
     * 队内 PVP 关着时，队员打队员的伤害取消（近战、箭 / 三叉戟 / 药水都算；只拦队员之间，
     * 不影响打别人）。这个事件在受害者所在的 region 线程上 —— TeamFlow 里只读一份不可变的视图。
     */
    @EventHandler(ignoreCancelled = true)
    public void onEntityDamage(EntityDamageByEntityEvent event) {
        if (teamFlow != null && teamFlow.blocksPvp(event)) {
            event.setCancelled(true);
        }
    }

    // ------------------------------------------------------------------
    // 本地菜单在 MenuFlow（不经 AstrBot、不消耗好感）；来自 AstrBot 的确认卡走点击回调。
    // ------------------------------------------------------------------

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        if (menuFlow != null) {
            menuFlow.onQuit(event.getPlayer());
        }
        if (teamFlow != null) {
            teamFlow.onQuit(event.getPlayer());
        }
        karmaByName.remove(event.getPlayer().getName().toLowerCase(java.util.Locale.ROOT));
        JsonObject o = new JsonObject();
        o.addProperty("type", "leave");
        o.addProperty("player", event.getPlayer().getName());
        report(o);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent event) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "death");
        o.addProperty("player", event.getPlayer().getName());
        String deathMessage = event.deathMessage() == null ? ""
                : net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
                        .plainText().serialize(event.deathMessage());
        o.addProperty("message", deathMessage);
        report(o);
    }

    /**
     * 玩家获得成就 → 上报给 AstrBot，由那边组装提示词交给 AI 处理好感与回复。
     *
     * 只上报「有展示信息的」成就：配方解锁（minecraft:recipes/*）与根成就
     * 也会触发本事件，但那些不是玩家眼里的"获得成就"，
     * 报上去会让 AI 频繁无意义地加好感。
     *
     * ⚠️ 根成就的判据是「**有没有父成就**」，**不是**「display 是否为 null」。
     * 实测（2026-09-28，NeoForge 端跑真服验证）：`minecraft:story/root`
     * **是有 display 的**——那正是成就页签的图标与标题。所以 `display == null`
     * 根本过滤不掉它，NeoForge 端实测收到了 `key='minecraft:story/root'`。
     * Paper 的 {@code getDisplay()} 与 Fabric 的 {@code value().display()} 是同一个值。
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onAdvancement(PlayerAdvancementDoneEvent event) {
        var advancement = event.getAdvancement();
        // 根成就：没有父成就（是某个分类的页签标题）
        if (advancement.getParent() == null) {
            return;
        }
        var display = advancement.getDisplay();
        if (display == null) {
            return;  // 没有展示信息，玩家看不到，不该上报
        }
        String key = advancement.getKey().getKey();   // 如 "story/mine_diamond"
        if (key.startsWith("recipes/")) {
            return;  // 配方解锁，不算成就
        }
        net.kyori.adventure.text.Component titleComp = display.title();
        String title = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
                .plainText().serialize(titleComp);

        JsonObject o = new JsonObject();
        o.addProperty("type", "advancement");
        o.addProperty("player", event.getPlayer().getName());
        o.addProperty("advancement", title);
        o.addProperty("advancement_key", key);
        report(o);
    }

    // ------------------------------------------------------------------
    // QQ -> MC（来自 AstrBot 的下行消息，异步线程调用）
    // ------------------------------------------------------------------
    public void onWsMessage(String raw) {
        try {
            JsonObject data = gson.fromJson(raw, JsonObject.class);
            String type = data.has("type") ? data.get("type").getAsString() : "";
            switch (type) {
                case "chat", "bot_reply" -> handleLineDown(data);
                case "command" -> handleCommandDown(data);
                case "action_offer" -> handleActionOffer(data);
                // 即时执行（送礼收下）：不等玩家点，复核后直接执行；不私聊玩家，只回报结果
                case "action_run" -> handleActionRun(data);
                // 好感同步：AstrBot 答复 karma_query、好感一变就推；本地菜单显示用
                case "karma_update" -> handleKarmaUpdate(data);
                // 🔴 **查玩家物品**（用户 2026-10-12 定案）：只读、把组件序列化成
                //    **给 AI 看的文本**回上去 —— 这样 AI 不用再手写 `data get`
                //    （它没有 26.3 的训练数据，那正是坑 13 要消灭的事）。
                //    ⚠️ 结果**不给玩家看**：AI 拿到后自己组织回话。
                case "inspect" -> handleInspect(data);
                // 发卡前的快照：读槽位真实物品 + 试造物品（玩家还没看到卡）。
                case "item_snapshot" -> handleItemSnapshot(data);
                // 整包清单：AstrBot 那边认物品、挑槽位，本端只如实报每一格是什么（只读）
                case "inventory" -> handleInventory(data);
                default -> {
                    // hello 应答/未知类型忽略
                }
            }
        } catch (Exception e) {
            getLogger().warning("处理 WS 消息失败: " + e.getMessage());
        }
    }

    /**
     * AstrBot 下行的 chat / bot_reply：line 字段已是模板渲染完成的整行文本，
     * 可含 § 染色码。渲染成 Adventure 组件后广播到公屏。
     * 防循环完全由 AstrBot 侧负责（OneBot self_id 识别机器人自身消息），
     * MC 侧不做文本匹配——避免误伤复读机器人消息的真人玩家。
     */
    private void handleLineDown(JsonObject data) {
        String line = data.has("line") ? data.get("line").getAsString() : "";
        // 🔴 `parts` 是**结构化**的那份（可选）：`[{type:text,text}, {type:items,items}]`。
        //    有它就按它建组件 —— 那样提到的物品能**染色 + 带 show_item 悬停**
        //    （用户 2026-07-11 要求）；没有就照旧吃 legacy 文本（向后兼容，
        //    推群那条模板、以及别的 `bot_reply` 发送方都不带 parts）。
        if (data.has("parts")) {
            // 🔴 `player` 是**被服务的玩家名**（2026-10-16 加）：播报里的槽位
            //    条目（如 `modify_item` 的 `⌜旧剑⌝`）只有槽位名，本端得知道
            //    是谁的槽位才能把那件**真实物品**读出来造 hover。
            String who = data.has("player") ? data.get("player").getAsString() : "";
            renderParts(data.getAsJsonArray("parts"), who);
            return;
        }
        if (line.isEmpty()) {
            return;
        }
        net.kyori.adventure.text.Component rendered = LEGACY.deserialize(line);
        // getServer().broadcast(...) 是 Server 接口上的 default 方法，Folia 可用
        // （Bukkit.broadcast 这个静态门面则不一定）。
        Bukkit.getGlobalRegionScheduler().execute(this, () -> getServer().broadcast(rendered));
    }

    /**
     * 把 AstrBot 下发的**结构化部件**渲染成一个组件并广播。
     *
     * · `text`  部件：走 legacy 反序列化（能带 `§` 色码）
     * · `items` 部件：每个物品染成**蓝色**，并挂 `show_item` 悬停 ——
     *   悬停所见与物品栏里一致（组件一并带上，与确认卡同一口径）
     *   ⚠️ `show_item.count` 上限 99，超了**整条消息发不出去** ⇒ 夹到 99
     */
    private void renderParts(com.google.gson.JsonArray parts, String who) {
        net.kyori.adventure.text.Component out = net.kyori.adventure.text.Component.empty();
        // 玩家名 → Player（读槽位要用）。拿不到就退化成纯文本（老行为）。
        Player owner = (who == null || who.isEmpty()) ? null : getServer().getPlayerExact(who);
        for (com.google.gson.JsonElement pe : parts) {
            if (!pe.isJsonObject()) {
                continue;
            }
            JsonObject p = pe.getAsJsonObject();
            String type = p.has("type") ? p.get("type").getAsString() : "text";
            if ("items".equals(type) && p.has("items")) {
                for (com.google.gson.JsonElement ie : p.getAsJsonArray("items")) {
                    JsonObject it = ie.getAsJsonObject();
                    int n0 = it.has("count") ? it.get("count").getAsInt() : 1;
                    // ⚠️ 条目可能**没有 `id`** —— 那是**槽位寻址**出来的东西
                    //    （播报模板的 `done_items_from` 指到了 `pay` 之类的参数）。
                    //    这时本端**不知道**它是哪件物品，只能当纯文本渲染。
                    //    不加这一支会 NPE ⇒ 整条播报发不出去（静默）。
                    //    ⚠️ 2026-10-16 补：帧里带了 `player` 且条目带 `slot` 时，
                    //    去读那格**真实物品** —— 那样 `modify_item` 的
                    //    `⌜旧剑⌝` 既能拿到真名字，也能挂上真实 hover。
                    if (!it.has("id")) {
                        org.bukkit.inventory.ItemStack real = null;
                        if (owner != null && it.has("slot")) {
                            try {
                                real = readSlot(owner, it.get("slot").getAsString());
                            } catch (Exception e) {
                                real = null;
                            }
                        }
                        String only = it.has("name") && !it.get("name").getAsString().isEmpty()
                                ? it.get("name").getAsString() : "?";
                        if (real != null && !real.getType().isAir()) {
                            String realName = itemDisplayName(real);
                            if (!realName.isEmpty()) {
                                only = realName;
                            }
                            real.setAmount(Math.max(1, Math.min(n0, 99)));
                            out = out.append(net.kyori.adventure.text.Component.text(
                                            "⌜" + only + "⌝ ×" + n0,
                                            net.kyori.adventure.text.format.NamedTextColor.AQUA)
                                    .hoverEvent(real.asHoverEvent()));
                            continue;
                        }
                        out = out.append(net.kyori.adventure.text.Component.text(
                                "⌜" + only + "⌝ ×" + n0,
                                net.kyori.adventure.text.format.NamedTextColor.AQUA));
                        continue;
                    }
                    String id = it.get("id").getAsString();
                    int n = n0;
                    String name = it.has("name") && !it.get("name").getAsString().isEmpty()
                            ? it.get("name").getAsString() : id;
                    String comps = it.has("components") && !it.get("components").isJsonNull()
                            ? it.get("components").getAsString() : "";
                    org.bukkit.inventory.ItemStack show = null;
                    if (!comps.isEmpty()) {
                        show = buildItem(id.contains(":") ? id : "minecraft:" + id, 1, comps);
                    }
                    if (show == null) {
                        show = buildItem(id.contains(":") ? id : "minecraft:" + id,
                                Math.max(1, Math.min(n, 99)), "");
                    }
                    if (show == null) {
                        // 连裸物品都造不出来（id 写错了）—— 退回纯文本，别整条丢掉
                        out = out.append(net.kyori.adventure.text.Component.text(
                                "⌜" + name + "⌝ ×" + n,
                                net.kyori.adventure.text.format.NamedTextColor.AQUA));
                        continue;
                    }
                    show.setAmount(Math.max(1, Math.min(n, 99)));
                    // 🔴 名字再回落一道（2026-10-16）：AstrBot 没给 name 且物品
                    //    没改过名时用**物品的本地化名**，别在公屏上打英文 ID。
                    {
                        String nicer = itemDisplayName(show);
                        if (!nicer.isEmpty()) {
                            name = nicer;
                        }
                    }
                    out = out.append(net.kyori.adventure.text.Component.text(
                                    "⌜" + name + "⌝ ×" + n,
                                    net.kyori.adventure.text.format.NamedTextColor.AQUA)
                            .hoverEvent(show.asHoverEvent()));
                }
            } else if (p.has("text")) {
                out = out.append(LEGACY.deserialize(p.get("text").getAsString()));
            }
        }
        final net.kyori.adventure.text.Component rendered = out;
        Bukkit.getGlobalRegionScheduler().execute(
                this, () -> getServer().broadcast(rendered));
    }

    /**
     * 查玩家背包，把结果序列化成**给 AI 读的文本**。
     *
     * 入帧 `{type:"inspect", id, player, slot?, match?, limit?}`；
     * 出帧 `{type:"inspect_result", id, text}`。
     *
     * 🔴 **只读** —— 不动任何东西、不消耗好感。四个参数（用户 2026-10-12 定）：
     *    `player` 必填；`slot` / `match` 至少给一个（都给 = 那一格里名字像 X 的）；
     *    `limit` 默认 10。
     * ⚠️ 组件走 Paper 的 `getData(DataComponentTypes.X)` **结构化读**，
     *    不用 `/data get`（那会截断列表）。
     */
    private void handleInspect(JsonObject data) {
        String id = data.has("id") ? data.get("id").getAsString() : "";
        String playerName = data.has("player") ? data.get("player").getAsString() : "";
        String wantSlot = data.has("slot") ? data.get("slot").getAsString().strip() : "";
        String match = data.has("match") ? data.get("match").getAsString().strip() : "";
        int limit = data.has("limit") ? data.get("limit").getAsInt() : 10;
        if (limit <= 0) {
            limit = 10;
        }
        Player p = Bukkit.getPlayerExact(playerName);
        if (p == null) {
            reportInspect(id, "玩家 " + playerName + " 不在线，查不到。");
            return;
        }
        java.util.List<String> slots = new java.util.ArrayList<>(listingSlots(p));
        if (!wantSlot.isEmpty()) {
            if ("inventory".equals(wantSlot)) {
                // 🔴 **整包别名**（2026-10-19）：AI 想查整个主背包时写 `inventory`，
                //    原先会被判「槽位不认识」，它只好反复换写法。
                //    ⚠️ 只含主背包 9~35 —— 不含快捷栏、装备、副手；
                //       要「身上全部」就不给 slot。
                slots.removeIf(sl -> !sl.startsWith("inventory."));
            } else {
                if (!allSlots().contains(wantSlot)) {
                    reportInspect(id, "槽位 " + wantSlot + " 不认识。可用："
                            + String.join(" / ", allSlots())
                            + "（另可用 inventory 表示整个主背包）");
                    return;
                }
                slots.clear();
                slots.add(wantSlot);
            }
        }
        java.util.List<String> lines = new java.util.ArrayList<>();
        for (String slot : slots) {
            org.bukkit.inventory.ItemStack it = readSlot(p, slot);
            if (it == null || it.getType().isAir()) {
                continue;
            }
            if (!match.isEmpty() && !matchesName(it, match)) {
                continue;
            }
            lines.add(formatItemForAi(it, slot));
            if (lines.size() >= limit) {
                break;
            }
        }
        if (lines.isEmpty()) {
            StringBuilder q = new StringBuilder();
            q.append("槽位=").append(wantSlot.isEmpty() ? "全部" : wantSlot);
            if (!match.isEmpty()) {
                q.append("，名字含「").append(match).append("」");
            }
            reportInspect(id, playerName + " 那里没查到符合的物品（" + q + "）。");
            return;
        }
        StringBuilder sb = new StringBuilder();
        sb.append(playerName).append(" 查到 ").append(lines.size()).append(" 件：\n");
        for (int i = 0; i < lines.size(); i++) {
            sb.append(i + 1).append(". ").append(lines.get(i)).append('\n');
        }
        if (lines.size() >= limit) {
            sb.append("（只列了前 ").append(limit)
              .append(" 件 —— 要更多就加 slot 或 match 把范围收窄）");
        }
        reportInspect(id, sb.toString().strip());
    }

    private static java.util.List<String> ALL_SLOTS_CACHE = null;

    /** 身上 + 背包的全部槽位名（手上 → 装备 → 快捷栏 → 背包）。 */
    private java.util.List<String> allSlots() {
        if (ALL_SLOTS_CACHE == null) {
            java.util.List<String> out = new java.util.ArrayList<>();
            out.add("weapon.mainhand");
            out.add("weapon.offhand");
            out.add("armor.head");
            out.add("armor.chest");
            out.add("armor.legs");
            out.add("armor.feet");
            for (int i = 0; i < 9; i++) {
                out.add("hotbar." + i);
            }
            for (int i = 9; i < 36; i++) {
                out.add("inventory." + i);
            }
            ALL_SLOTS_CACHE = java.util.Collections.unmodifiableList(out);
        }
        return ALL_SLOTS_CACHE;
    }

    /**
     * **枚举**用：手持那一格只以 `weapon.mainhand` 出现。
     *
     * 🔴 2026-10-14 修：原先枚举直接用 `allSlots()`，而 `weapon.mainhand` 与
     *    `hotbar.<手持格>` 在 Bukkit 里**是同一格**
     *    （`getEquipment().getItem(HAND)` ≡ `getInventory().getItem(getHeldItemSlot())`）
     *    ⇒ 玩家手上那件被**列两次**，AI 以为有两把。实测：玩家只有一把钻石剑，
     *    `inspect_items` 返回了 `weapon.mainhand` 与 `hotbar.1` 两条。
     *
     *    ⇒ 枚举时跳过手持格的**原始**名字。`allSlots()` 仍保留两个名字供**校验**用 ——
     *    AI 明确写 `hotbar.N` 也照样读得到那一格，只是不再主动列它第二次。
     */
    private java.util.List<String> listingSlots(Player player) {
        int held = player.getInventory().getHeldItemSlot();   // 0..8
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String slot : allSlots()) {
            if (!slot.equals("hotbar." + held)) {
                out.add(slot);
            }
        }
        return out;
    }

    /** 名字或物品 ID 里含 `match`（不区分大小写）就算命中。 */
    private boolean matchesName(org.bukkit.inventory.ItemStack it, String match) {
        String m = match.toLowerCase();
        if (it.getType().getKey().toString().toLowerCase().contains(m)) {
            return true;
        }
        return PLAIN.serialize(it.effectiveName()).toLowerCase().contains(m);
    }

    /**
     * 一件物品 → **给 AI 读的一段**（首行带**物品 ID**，AI 拿它去填别的动作参数）。
     */
    private String formatItemForAi(org.bukkit.inventory.ItemStack it, String slot) {
        StringBuilder sb = new StringBuilder();
        sb.append("⌜").append(PLAIN.serialize(it.effectiveName())).append("⌝ (")
          .append(it.getType().getKey()).append(") ×").append(it.getAmount())
          .append("   [").append(slot).append(']');
        // 🔴 **只报「显式写上去的」组件**（`isDataOverridden`）—— 真机实测：
        //    钻石剑自带 `attack_speed -2.4`，若一并报出去，AI 会把它照抄进
        //    `components`，**把物品类型的默认值写死**。
        //    而且这个工具的返回值要能**直接填回**别的动作参数，所以只报
        //    「玩家/服主真加过的那部分」才对。
        // 附魔（整套）
        if (isOverridden(it, io.papermc.paper.datacomponent.DataComponentTypes.ENCHANTMENTS)) {
            java.util.List<String> es = new java.util.ArrayList<>();
            for (java.util.Map.Entry<org.bukkit.enchantments.Enchantment, Integer> e
                    : it.getData(io.papermc.paper.datacomponent.DataComponentTypes.ENCHANTMENTS)
                            .enchantments().entrySet()) {
                es.add(e.getKey().getKey().getKey() + " " + e.getValue());
            }
            if (!es.isEmpty()) {
                sb.append("\n   附魔: ").append(String.join(", ", es));
            }
        }
        // 属性 —— ⚠️ 必须给 **slot** 与**原版 operation 名**，否则 AI 填不回
        if (isOverridden(it, io.papermc.paper.datacomponent.DataComponentTypes
                .ATTRIBUTE_MODIFIERS)) {
            java.util.List<String> as = new java.util.ArrayList<>();
            for (io.papermc.paper.datacomponent.item.ItemAttributeModifiers.Entry e
                    : it.getData(io.papermc.paper.datacomponent.DataComponentTypes
                            .ATTRIBUTE_MODIFIERS).modifiers()) {
                as.add(fmtAmount(e.modifier().getAmount()) + " "
                        + e.attribute().getKey().getKey() + " ("
                        + vanillaOperation(e.modifier().getOperation())
                        + ", slot=" + e.getGroup().toString().toLowerCase() + ")");
            }
            if (!as.isEmpty()) {
                sb.append("\n   属性: ").append(String.join(", ", as));
            }
        }
        if (isOverridden(it, io.papermc.paper.datacomponent.DataComponentTypes.LORE)) {
            java.util.List<String> ls = new java.util.ArrayList<>();
            for (net.kyori.adventure.text.Component c
                    : it.getData(io.papermc.paper.datacomponent.DataComponentTypes.LORE)
                            .lines()) {
                ls.add(PLAIN.serialize(c));
            }
            if (!ls.isEmpty()) {
                sb.append("\n   说明: ").append(String.join(" / ", ls));
            }
        }
        if (isOverridden(it, io.papermc.paper.datacomponent.DataComponentTypes.UNBREAKABLE)) {
            sb.append("\n   不可破坏");
        }
        if (isOverridden(it, io.papermc.paper.datacomponent.DataComponentTypes.RARITY)) {
            Object r = it.getData(io.papermc.paper.datacomponent.DataComponentTypes.RARITY);
            sb.append("\n   稀有度: ").append(r);
        }
        return sb.toString();
    }

    /** 这个组件是**显式写上去的**吗（与「物品类型自带的默认值」区分）。 */
    private boolean isOverridden(org.bukkit.inventory.ItemStack it,
                                 io.papermc.paper.datacomponent.DataComponentType type) {
        return it.hasData(type) && it.isDataOverridden(type);
    }

    /**
     * 属性修饰符的 operation → **原版 SNBT 名**。
     *
     * 🔴 真机实测：`Operation.name()` 是 `ADD_NUMBER`，而 26.3 的组件语法要
     *    **`add_value`** —— 照抄枚举名填回 `components` 会失败。
     *    （与坑 12「26.3 把标识符改了」同族。）
     */
    private String vanillaOperation(org.bukkit.attribute.AttributeModifier.Operation op) {
        switch (op) {
            case ADD_NUMBER:
                return "add_value";
            case ADD_SCALAR:
                return "add_multiplied_base";
            case MULTIPLY_SCALAR_1:
                return "add_multiplied_total";
            default:
                return op.name().toLowerCase();
        }
    }

    /** 数字去掉浮点尾巴（`-2.4000000953674316` → `-2.4`）。 */
    private String fmtAmount(double v) {
        String s = String.format(java.util.Locale.ROOT, "%.2f", v);
        while (s.endsWith("0")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.endsWith(".")) {
            s = s.substring(0, s.length() - 1);
        }
        return (v >= 0 ? "+" : "") + s;
    }

    private void reportInspect(String id, String text) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "inspect_result");
        o.addProperty("id", id);
        o.addProperty("text", text);
        report(o);
    }

    private void handleCommandDown(JsonObject data) {
        String id = data.has("id") ? data.get("id").getAsString() : UUID.randomUUID().toString();
        String rawCmd = data.has("cmd") ? data.get("cmd").getAsString() : "";
        final String cmd = rawCmd.startsWith("/") ? rawCmd.substring(1) : rawCmd;

        // 控制台身份执行：权限等同 OP，切主线程
        Bukkit.getGlobalRegionScheduler().execute(this, () -> {
            StringBuilder output = new StringBuilder();
            // 必须用 Bukkit.createCommandSender 造发送器，**不能**自己用 Proxy 包控制台。
            // Paper 的 VanillaCommandWrapper.getListener 只认 6 种具体类型
            // （CraftEntity / BlockCommandSender / RemoteConsoleCommandSender /
            //   ConsoleCommandSender / ProxiedCommandSender / FeedbackForwardingSender），
            // 动态 Proxy 一个都不沾，于是任何原生指令（give/tp/list/time …）在解析之前
            // 就直接抛 IllegalArgumentException: Cannot make ... a vanilla command listener。
            // 该工厂返回的正是 FeedbackForwardingSender：权限等同控制台
            // （isOp=true、hasPermission("*")=true），并且把两类反馈统一成 Component
            // 送进这个 lambda —— 原生指令的反馈，以及 Bukkit 插件指令经
            // sendMessage(String) 输出的文本（实测两者都能收到；真实控制台则一条都收不到）。
            CommandSender console = Bukkit.createCommandSender(
                    (net.kyori.adventure.text.Component component) ->
                            output.append(PLAIN.serialize(component)).append('\n'));
            boolean ok = false;
            try {
                ok = Bukkit.dispatchCommand(console, cmd);
                if (output.length() == 0) {
                    output.append(ok
                            ? "（指令已执行，无返回输出）"
                            : "指令执行失败（服务器返回 false）");
                }
                sendCommandResult(id, ok, output.toString());
            } catch (Exception e) {
                // 抛异常 = 明确失败。必须如实上报，否则 Python 侧会当成功照扣好感
                sendCommandResult(id, false, "执行异常: " + e.getMessage());
            }
        });
    }

    // ------------------------------------------------------------------
    // 确认卡（来自 AstrBot 的 action_offer）
    //
    // 🔴 **卡片由本端渲染**（不是 AstrBot 拼好的 tellraw JSON）—— 这样才能把
    //    token 捕获进点击回调的闭包，从而**不需要计分板**：
    //    无 /trigger 回显、无轮询延迟、无需 players enable、也不会「用完自锁」。
    //    用户 2026-10-11 真人验证过这套回调可用。
    //
    // 🔴 **steps 由 AstrBot 展开**，本端**不认识动作名**，只认三种原子操作：
    //      check = 只数（不动手）  clear = 扣掉  give = 发放
    //    加新动作不用改这里。
    // ------------------------------------------------------------------

    /**
     * 一个待确认的动作：steps 原文 + **发卡时**读到的槽位快照。
     *
     * 🔴 快照里的 ItemStack 必须 `clone()`：`readSlot` 返回的是玩家背包里
     *    那个 ItemStack 的引用，玩家一改物品，引用内容会跟着变 —— 快照就
     *    失去意义了。点击时用快照与当前物品比对，防止「发卡后换货再确认」。
     */
    private static final class Pending {
        final String steps;
        final java.util.Map<String, org.bukkit.inventory.ItemStack> snapshot;
        /** epoch millis；过期后点击一律拒绝，并由定时任务清出内存。 */
        final long deadline;

        Pending(String steps,
                java.util.Map<String, org.bukkit.inventory.ItemStack> snapshot,
                long deadline) {
            this.steps = steps;
            this.snapshot = snapshot;
            this.deadline = deadline;
        }
    }

    /**
     * 待确认的卡片：token → Pending。
     *
     * 🔴 **必须并发安全**：`put` / `remove` 在**主线程**（全局调度器 /
     *    点击回调 / 取消按钮），定时过期清理在**异步线程**，发卡前还会在
     *    WS 线程顺手懒清理。2026-10-11 评审发现这里是普通 Map ⇒
     *    并发改结构，症状是**玩家点了确认什么都没发生、也不报错**（条目丢了）。
     */
    private final java.util.Map<Integer, Pending> pendingActions =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 最近进入执行路径的 token → 时间戳（epoch millis）。
     *
     * 只用于区分「已经处理过」与「过期被清理」两种点不到条目的情况；
     * 5 分钟后由 `pruneExpiredPending` 清掉（连点窗口远小于它）。
     */
    private final java.util.Map<Integer, Long> usedActions =
            new java.util.concurrent.ConcurrentHashMap<>();

    private void handleActionOffer(JsonObject data) {
        final int token = data.has("token") ? data.get("token").getAsInt() : 0;
        final String playerName = data.has("player") ? data.get("player").getAsString() : "";
        final JsonObject card = data.has("card") ? data.getAsJsonObject("card") : new JsonObject();
        final com.google.gson.JsonArray steps = data.has("steps")
                ? data.getAsJsonArray("steps") : new com.google.gson.JsonArray();
        if (token == 0 || playerName.isEmpty()) {
            getLogger().warning("NetherLink: action_offer 缺 token 或 player，忽略");
            return;
        }
        // TTL 由 AstrBot 的 action_offer 携带（缺省 120 秒），与它自己的
        // `_pending_actions` 同口径。过期后点击一律拒绝 —— 否则 AstrBot
        // 已经认不出 token（不扣好感），MC 却照给东西 = 白嫖。
        long ttl = 120L;
        try {
            if (data.has("ttl_seconds")) {
                // AstrBot 的 TTL 是 float（JSON 里是 `120.0`）—— 必须按
                // double 读：Gson 对 `120.0` 调 getAsLong 会抛 NumberFormat。
                double sec = data.get("ttl_seconds").getAsDouble();
                if (Double.isFinite(sec)) {
                    // 上限 7 天：防止畸形大数把 deadline 算溢出
                    ttl = Math.max(1L, Math.min((long) Math.ceil(sec),
                            7L * 24L * 3600L));
                }
            }
        } catch (Exception e) {
            ttl = 120L;
        }
        // 少 1 秒：保证 MC 先过期，不留「AstrBot 已认不出 token、MC 还能执行」的窗口
        final long deadline = System.currentTimeMillis()
                + Math.max(1_000L, ttl * 1_000L - 1_000L);
        // 顺手清掉过期没人点的，别让队列无限涨
        pruneExpiredPending();
        // steps 存成字符串，回调里再解析 —— 闭包只捕获不可变值
        Bukkit.getGlobalRegionScheduler().execute(this, () -> {
            Player p = Bukkit.getPlayerExact(playerName);
            if (p == null) {
                // 玩家不在线就没法发卡；回报失败让 AstrBot 不扣好感
                reportActionResult(token, playerName, false, "玩家不在线");
                return;
            }
            // 发卡前的槽位快照（**必须在主线程读**）。
            // 只存 steps 里点名的槽位：take（check / clear）与 keep（modify）。
            java.util.Map<String, org.bukkit.inventory.ItemStack> snapshot = snapshotSlots(p, steps);
            pendingActions.put(token,
                    new Pending(steps.toString(), snapshot, deadline));
            sendConfirmCard(p, token, card);
        });
    }

    /**
     * 丢掉已过期、没人点的 Pending。
     *
     * 定时任务每分钟扫一次；`handleActionOffer` 发新卡前也顺手扫一次。
     * 扫描只负责**释放** steps + ItemStack 克隆 —— 点击时的拒绝由
     * `runSteps` 单独查 deadline，两者缺一不可。
     */
    private void pruneExpiredPending() {
        long now = System.currentTimeMillis();
        pendingActions.entrySet().removeIf(e -> now > e.getValue().deadline);
        // 已处理 token 只留 5 分钟：连点窗口远小于它，再久也没人会点
        usedActions.entrySet().removeIf(e -> now - e.getValue() > 5L * 60L * 1000L);
    }

    /** steps 里点名的槽位 → 此刻那一格的物品（克隆；空格存 null）。发卡与即时执行共用。 */
    private java.util.Map<String, org.bukkit.inventory.ItemStack> snapshotSlots(
            Player p, com.google.gson.JsonArray steps) {
        java.util.Map<String, org.bukkit.inventory.ItemStack> snapshot =
                new java.util.LinkedHashMap<>();
        for (com.google.gson.JsonElement se : steps) {
            JsonObject st = se.getAsJsonObject();
            if (!st.has("slot")) {
                continue;
            }
            String slot = st.get("slot").getAsString();
            if (snapshot.containsKey(slot)) {
                continue;
            }
            org.bukkit.inventory.ItemStack it = readSlot(p, slot);
            // 🔴 clone：readSlot 给的是背包里那个实例的引用。
            // 🔴 空槽也存一条 null —— 否则复核遍历不到它，玩家在
            //    发卡后往空格里放东西就不会被判「已变动」。
            snapshot.put(slot,
                    it == null || it.getType().isAir() ? null : it.clone());
        }
        return snapshot;
    }

    /**
     * 即时执行（AstrBot 的 `action_run{token, player, steps, ttl_seconds}`）：送礼收下时用。
     *
     * <p>与玩家点确认走**同一条**执行路径（{@link #executePending}）：复核、预校验、歧义检查
     * 一个不少，只是不发卡、不私聊玩家。任何一步没过都如实回报，AstrBot 那边不动好感、不播报。
     */
    private void handleActionRun(JsonObject data) {
        final int token = data.has("token") ? data.get("token").getAsInt() : 0;
        final String playerName = data.has("player") ? data.get("player").getAsString() : "";
        final com.google.gson.JsonArray steps = data.has("steps")
                ? data.getAsJsonArray("steps") : new com.google.gson.JsonArray();
        if (token == 0 || playerName.isEmpty()) {
            getLogger().warning("NetherLink: action_run 缺 token 或 player，忽略");
            return;
        }
        long ttl = 8L;
        try {
            if (data.has("ttl_seconds")) {
                // AstrBot 的 TTL 是 float（JSON 里是 `8.0`）—— 按 double 读，getAsLong 会抛
                double sec = data.get("ttl_seconds").getAsDouble();
                if (Double.isFinite(sec)) {
                    ttl = Math.max(1L, Math.min((long) Math.ceil(sec), 60L));
                }
            }
        } catch (Exception e) {
            ttl = 8L;
        }
        // 没有「MC 先过期」的余地：玩家点不了任何东西，不留那个窗口
        final long deadline = System.currentTimeMillis() + ttl * 1_000L;
        Bukkit.getGlobalRegionScheduler().execute(this, () -> {
            Player p = Bukkit.getPlayerExact(playerName);
            if (p == null) {
                reportActionResult(token, playerName, false, "玩家不在线");
                return;
            }
            try {
                // 快照现在读：从 AstrBot 挑槽位到执行之间，玩家可能动过背包
                executePending(p, new Pending(steps.toString(), snapshotSlots(p, steps), deadline),
                        token, true);
            } catch (Throwable t) {
                getLogger().warning("NetherLink: 处理 action_run 失败（" + playerName + "）: " + t);
                reportActionResult(token, playerName, false, "执行异常："
                        + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
            }
        });
    }

    /**
     * 整包清单（AstrBot 的 `inventory{id, player}` → `inventory_result`）：所有非空槽位，
     * 每格报「是什么、几个、叫什么、是不是普通的、显式组件」。挑槽位在 AstrBot 那边做，
     * 本端只如实报。**只读**。
     *
     * <p>`name` 只报改过的名字（custom_name）：没改名的留空，AstrBot 那边按 ID 兜底、
     * 显示时用 MC 自己的本地化名。`plain` = 没有任何显式写上去的组件（没改名、附魔、属性、说明…）。
     */
    private void handleInventory(JsonObject data) {
        final String id = data.has("id") ? data.get("id").getAsString() : "";
        final String playerName = data.has("player") ? data.get("player").getAsString() : "";
        Bukkit.getGlobalRegionScheduler().execute(this, () -> {
            JsonObject out = new JsonObject();
            out.addProperty("type", "inventory_result");
            out.addProperty("id", id);
            com.google.gson.JsonArray items = new com.google.gson.JsonArray();
            out.add("items", items);
            try {
                Player p = Bukkit.getPlayerExact(playerName);
                out.addProperty("online", p != null);
                if (p != null) {
                    for (String slot : listingSlots(p)) {
                        org.bukkit.inventory.ItemStack it = readSlot(p, slot);
                        if (it == null || it.getType().isAir()) {
                            continue;
                        }
                        JsonObject e = new JsonObject();
                        e.addProperty("slot", slot);
                        e.addProperty("id", it.getType().getKey().toString());
                        e.addProperty("count", it.getAmount());
                        e.addProperty("name", itemCustomName(it));
                        e.addProperty("plain", isPlainStack(it));
                        e.addProperty("components", componentsSnbt(it));
                        items.add(e);
                    }
                }
            } catch (Throwable t) {
                getLogger().warning("NetherLink: 处理 inventory 失败（" + playerName + "）: " + t);
                out.addProperty("error", "读背包失败："
                        + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()));
            }
            report(out);
        });
    }

    /** 这一组是不是「普通的」：没有任何显式写上去的组件。 */
    private boolean isPlainStack(org.bukkit.inventory.ItemStack it) {
        for (io.papermc.paper.datacomponent.DataComponentType type : it.getDataTypes()) {
            if (it.isDataOverridden(type)) {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------
    // 好感（数只有 AstrBot 有；这里是它推来的一份副本，给本地菜单显示用）
    // ------------------------------------------------------------------

    /** 游戏名（小写）→ 好感。AstrBot 推来 / 答复过才有；玩家退服就忘。 */
    private final java.util.Map<String, Integer> karmaByName =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 问 AstrBot：这些玩家现在好感是多少（它逐个回一条 `karma_update`）。 */
    private void queryKarma(java.util.List<String> players) {
        if (players.isEmpty()) {
            return;
        }
        JsonObject o = new JsonObject();
        o.addProperty("type", "karma_query");
        com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
        for (String p : players) {
            arr.add(p);
        }
        o.add("players", arr);
        report(o);
    }

    /** 与 AstrBot 的握手发完了：把在线玩家的好感问一遍（重启 / 重连后本地是空的）。 */
    public void onAstrBotReady() {
        Bukkit.getGlobalRegionScheduler().execute(this, () -> {
            java.util.List<String> names = new java.util.ArrayList<>();
            for (Player p : Bukkit.getOnlinePlayers()) {
                names.add(p.getName());
            }
            queryKarma(names);
        });
    }

    /** 某个玩家现在的好感；AstrBot 还没说过就是 null（连着时菜单显示「还没同步」，没连上显示「未连接服务器无法查询」）。 */
    Integer karmaOf(String playerName) {
        if (playerName == null || playerName.isEmpty()) {
            return null;
        }
        return karmaByName.get(playerName.toLowerCase(java.util.Locale.ROOT));
    }

    /** 现在是否连着 AstrBot（菜单的好感一行用：没连上就说查不了，别让玩家白等「稍后更新」）。 */
    boolean connectedToAstrBot() {
        return wsClient != null && wsClient.isConnected();
    }

    private void handleKarmaUpdate(JsonObject data) {
        if (!data.has("player") || !data.has("karma")
                || !data.get("karma").getAsJsonPrimitive().isNumber()) {
            return;
        }
        String name = data.get("player").getAsString();
        if (name.isEmpty()) {
            return;
        }
        karmaByName.put(name.toLowerCase(java.util.Locale.ROOT), data.get("karma").getAsInt());
    }

    /**
     * 发卡前的快照：读槽位真实物品 + 试造物品。
     * 任一失败都如实回报，让 AstrBot 把原因回给 LLM（玩家还没看到卡）。
     *
     * 🔴 **整个读取循环在主线程**：`readSlot` / `createItemStack` 都碰
     *    玩家背包与注册表，WS 线程直接读是未定义行为。
     */
    private void handleItemSnapshot(JsonObject data) {
        final String id = data.has("id") ? data.get("id").getAsString() : "";
        final String playerName = data.has("player") ? data.get("player").getAsString() : "";
        // 🔴 兜底必须包在**调度任务内部**：畸形请求（`slots:null`、条目缺 key）
        //    的异常发生在全局调度线程，`onWsMessage` 的 catch 接不住 —— 不自己
        //    回一条带 error 的回执，AstrBot 只能干等 8 秒超时。
        Bukkit.getGlobalRegionScheduler().execute(this, () -> {
            JsonObject out;
            try {
                out = buildSnapshotResult(data, id, playerName);
            } catch (Throwable t) {
                getLogger().warning("NetherLink: 处理 item_snapshot 失败（"
                        + playerName + "）: " + t);
                out = new JsonObject();
                out.addProperty("type", "item_snapshot_result");
                out.addProperty("id", id);
                out.addProperty("online", true);
                out.addProperty("error", "快照处理失败："
                        + (t.getMessage() == null
                           ? t.getClass().getSimpleName() : t.getMessage()));
                out.add("slots", new com.google.gson.JsonArray());
                out.add("builds", new com.google.gson.JsonArray());
            }
            report(out);
        });
    }

    /** 在主线程构造 `item_snapshot_result`；畸形数据抛出的异常由调度任务兜底。 */
    private JsonObject buildSnapshotResult(JsonObject data, String id, String playerName) {
        JsonObject out = new JsonObject();
        out.addProperty("type", "item_snapshot_result");
        out.addProperty("id", id);
        Player p = Bukkit.getPlayerExact(playerName);
        if (p == null) {
            out.addProperty("online", false);
            out.add("slots", new com.google.gson.JsonArray());
            out.add("builds", new com.google.gson.JsonArray());
            return out;
        }
        out.addProperty("online", true);
        com.google.gson.JsonArray slots = new com.google.gson.JsonArray();
        com.google.gson.JsonArray reqSlots = data.has("slots")
                ? data.getAsJsonArray("slots") : new com.google.gson.JsonArray();
        for (com.google.gson.JsonElement se : reqSlots) {
            String slot = se.getAsJsonObject().get("slot").getAsString();
            JsonObject e = new JsonObject();
            e.addProperty("slot", slot);
            org.bukkit.inventory.ItemStack it = readSlot(p, slot);
            boolean present = it != null && !it.getType().isAir();
            e.addProperty("ok", present);
            if (!present) {
                e.addProperty("error", "那一格是空的");
            } else {
                e.addProperty("id", it.getType().getKey().toString());
                e.addProperty("count", it.getAmount());
                e.addProperty("components", componentsSnbt(it));
            }
            slots.add(e);
        }
        out.add("slots", slots);
        com.google.gson.JsonArray builds = new com.google.gson.JsonArray();
        com.google.gson.JsonArray reqBuilds = data.has("builds")
                ? data.getAsJsonArray("builds") : new com.google.gson.JsonArray();
        for (com.google.gson.JsonElement be : reqBuilds) {
            JsonObject b = be.getAsJsonObject();
            String key = b.get("key").getAsString();
            String comps = b.has("components") && !b.get("components").isJsonNull()
                    ? b.get("components").getAsString() : "";
            JsonObject e = new JsonObject();
            e.addProperty("key", key);
            String err;
            if (key.startsWith("merge:")) {
                String slot = key.substring(6);
                org.bukkit.inventory.ItemStack cur = readSlot(p, slot);
                if (cur == null || cur.getType().isAir()) {
                    err = "那一格是空的：" + slot;
                } else {
                    // 原有的附魔随结果回报：AstrBot 据此算「新加了哪几级」、给卡片做悬停
                    //（它自己读不到 Fabric / NeoForge 端物品上的附魔）
                    e.add("before", enchantmentsOf(cur));
                    org.bukkit.inventory.ItemStack merged = buildMergedItem(cur, comps);
                    String[] why = new String[1];
                    err = merged == null ? "组件写法有问题，服务器造不出来"
                            : (applyEnchants(merged, b, why) == null ? why[0] : null);
                }
            } else {
                err = buildItem(b.get("id").getAsString(), 1, comps) == null
                      ? "物品写法有问题，服务器造不出来" : null;
            }
            e.addProperty("ok", err == null);
            if (err != null) {
                e.addProperty("error", err);
            }
            builds.add(e);
        }
        out.add("builds", builds);
        return out;
    }

    /**
     * 把**显式组件**（`isDataOverridden` 为真）序列化成 SNBT 串，供 AstrBot
     * 在卡片上回显「这一格到底是什么」。
     *
     * 🔴 不能用 `getItemFactory().serialize()`：它会把物品类型自带的默认值
     *    （`max_stack_size`、`damage:0` 之类）一起带出来 —— 玩家会以为那件
     *    装备「被改过」。这里只遍历 `getDataTypes()` 里真正 overridden 的项。
     *
     * ⚠️ 只做**展示**用，不保证能原样喂回 `createItemStack`。
     *    遇到不认识的组件值类型（Paper 有几十种组件值接口，逐个映射不可靠）
     *    ⇒ **整串返回空串**：快照仍然有效，只是卡片少一段 hint。
     *    宁可少一段，也不拼半截/错误的组件串给 LLM 抄。
     */
    private String componentsSnbt(org.bukkit.inventory.ItemStack it) {
        if (it == null || it.getType().isAir()) {
            return "";
        }
        try {
            StringBuilder sb = new StringBuilder("{");
            for (io.papermc.paper.datacomponent.DataComponentType type
                    : it.getDataTypes()) {
                if (!it.isDataOverridden(type)) {
                    continue;
                }
                String value =
                        type instanceof io.papermc.paper.datacomponent.DataComponentType.NonValued
                        ? "{}" : snbtValue(componentValue(it, type));
                if (value == null) {
                    return "";
                }
                if (sb.length() > 1) {
                    sb.append(',');
                }
                sb.append(type.getKey().getKey()).append(':').append(value);
            }
            return sb.append('}').toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** `getData` 的泛型擦除绕过：调用方已确认 `type` 不是 NonValued。 */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object componentValue(
            org.bukkit.inventory.ItemStack it,
            io.papermc.paper.datacomponent.DataComponentType type) {
        return it.getData((io.papermc.paper.datacomponent.DataComponentType.Valued) type);
    }

    /**
     * 一个组件值 → SNBT 字面量；认不出来返回 null（调用方据此把整串作废）。
     *
     * 覆盖常见值类型：
     *   Component（custom_name 等）→ JSON（SNBT 接受双引号字符串/对象）
     *   ItemLore / ItemEnchantments / CustomModelData 有专用映射
     *   数字 / 布尔 / 字符串 / Keyed / Color / List / Map 递归
     */
    private String snbtValue(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof net.kyori.adventure.text.Component c) {
            return net.kyori.adventure.text.serializer.gson.GsonComponentSerializer
                    .gson().serialize(c);
        }
        if (v instanceof Boolean || v instanceof Byte || v instanceof Short
                || v instanceof Integer || v instanceof Long) {
            return v.toString();
        }
        if (v instanceof Float f) {
            return Float.isFinite(f) ? v + "f" : null;
        }
        if (v instanceof Double d) {
            return Double.isFinite(d) ? v + "d" : null;
        }
        if (v instanceof String s) {
            return snbtString(s);
        }
        if (v instanceof org.bukkit.Keyed k) {
            return snbtString(k.getKey().toString());
        }
        if (v instanceof org.bukkit.Color c) {
            return String.valueOf(c.asRGB());
        }
        if (v instanceof io.papermc.paper.datacomponent.item.ItemLore lore) {
            return snbtList(lore.lines());
        }
        if (v instanceof io.papermc.paper.datacomponent.item.ItemEnchantments en) {
            String levels = snbtMap(en.enchantments());
            return levels == null ? null : "{levels:" + levels + "}";
        }
        if (v instanceof io.papermc.paper.datacomponent.item.CustomModelData cmd) {
            String floats = snbtList(cmd.floats());
            String flags = snbtList(cmd.flags());
            String strings = snbtList(cmd.strings());
            String colors = snbtList(cmd.colors());
            if (floats == null || flags == null || strings == null || colors == null) {
                return null;
            }
            return "{floats:" + floats + ",flags:" + flags
                    + ",strings:" + strings + ",colors:" + colors + "}";
        }
        if (v instanceof java.util.Collection<?> col) {
            return snbtList(col);
        }
        if (v instanceof java.util.Map<?, ?> map) {
            return snbtMap(map);
        }
        return null;
    }

    private String snbtList(java.util.Collection<?> col) {
        StringBuilder sb = new StringBuilder("[");
        for (Object o : col) {
            String s = snbtValue(o);
            if (s == null) {
                return null;
            }
            if (sb.length() > 1) {
                sb.append(',');
            }
            sb.append(s);
        }
        return sb.append(']').toString();
    }

    private String snbtMap(java.util.Map<?, ?> map) {
        StringBuilder sb = new StringBuilder("{");
        for (java.util.Map.Entry<?, ?> e : map.entrySet()) {
            String k = e.getKey() instanceof org.bukkit.Keyed keyed
                    ? snbtString(keyed.getKey().toString())
                    : snbtString(String.valueOf(e.getKey()));
            String v = snbtValue(e.getValue());
            if (k == null || v == null) {
                return null;
            }
            if (sb.length() > 1) {
                sb.append(',');
            }
            sb.append(k).append(':').append(v);
        }
        return sb.append('}').toString();
    }

    private static String snbtString(String s) {
        return "'" + s.replace("\\", "\\\\").replace("'", "\\'") + "'";
    }

    /** 分隔线（16 个 ━）。 */
    private net.kyori.adventure.text.Component cardRule() {
        return net.kyori.adventure.text.Component.text(
                "━━━━━━━━━━━━━━━━",
                net.kyori.adventure.text.format.NamedTextColor.DARK_GRAY);
    }

    /**
     * 私聊渲染确认卡。
     *
     * 版式（用户 2026-10-11 定）：只保留**横线 + 表头**，不用竖线/制表符
     * —— 内容长短不一，制表符会撑破排版。
     */
    /**
     * 从 `ItemStack` 上取一个**给人看的中文名**，取不到返回空串。
     *
     * 优先级（2026-10-16 加的回落链的最后一环）：
     *   ① `custom_name` 组件（玩家/插件改过的名字）
     *   ② **物品类型的本地化名**（`translationKey`，如「钻石剑」）——
     *      这样**没改过名的普通物品也不会显示 `minecraft:diamond_sword`**
     *
     * 🔴 不能用 `getType().getKey().getKey()`：那给的是 `diamond_sword`，
     *    正是用户要消灭的英文 ID。
     */
    private String itemDisplayName(org.bukkit.inventory.ItemStack stack) {
        if (stack == null || stack.getType().isAir()) {
            return "";
        }
        try {
            if (stack.hasData(io.papermc.paper.datacomponent.DataComponentTypes.CUSTOM_NAME)) {
                String cn = PLAIN.serialize(stack.getData(
                        io.papermc.paper.datacomponent.DataComponentTypes.CUSTOM_NAME));
                if (cn != null && !cn.isEmpty()) {
                    return cn;
                }
            }
            return PLAIN.serialize(net.kyori.adventure.text.Component
                    .translatable(stack.getType().translationKey()));
        } catch (Exception e) {
            return "";
        }
    }

    /** 只取物品的 `custom_name`（没有就空串）—— 它是回落链里**独立的一层**。 */
    private String itemCustomName(org.bukkit.inventory.ItemStack stack) {
        if (stack == null || stack.getType().isAir()) {
            return "";
        }
        try {
            if (!stack.hasData(io.papermc.paper.datacomponent.DataComponentTypes.CUSTOM_NAME)) {
                return "";
            }
            String cn = PLAIN.serialize(stack.getData(
                    io.papermc.paper.datacomponent.DataComponentTypes.CUSTOM_NAME));
            return cn == null ? "" : cn;
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 卡片上一个物品条目的显示名（回落链）。
     *
     * ① frame 里的 `name`（AstrBot 已解析过 display_name / fallback_display_name）
     * ② 物品自己的 `custom_name`（它才是「这件东西叫什么」的真源）
     * ③ frame 里的 `fallback_display_name`（本端读不到物品时 AI 给的中文兜底）
     * ④ 物品类型的本地化名（MC 自己算，如「钻石剑」）
     * ⑤ 原始 id（最后兜底）
     *
     * ⚠️ 顺序是用户 2026-10-16 定的：**有 custom_name 就用 custom_name**，
     *    没有才用 AI 给的兜底名。
     */
    private String cardItemName(JsonObject it, org.bukkit.inventory.ItemStack stack,
                                String id) {
        // ① 物品自己的 custom_name —— **最高优先**：用户规格「有 custom_name
        //    就用 custom_name，没有才用 fallback_display_name」。
        //    ⚠️ 排在 AI 给的 `name` **之前**：改过名的剑该显示真名「龙鳞」，
        //    而不是 AI 随口给的「钻石剑」。
        String cn = itemCustomName(stack);
        if (!cn.isEmpty()) {
            return cn;
        }
        // ② AI 给的名字（`display_name`，给**新物品**起的名字）
        String nm = it.has("name") && !it.get("name").getAsString().isEmpty()
                ? it.get("name").getAsString() : "";
        if (!nm.isEmpty()) {
            return nm;
        }
        // ③ AI 给的兜底中文名
        String fb = it.has("fallback_display_name")
                && !it.get("fallback_display_name").getAsString().isEmpty()
                ? it.get("fallback_display_name").getAsString() : "";
        if (!fb.isEmpty()) {
            return fb;
        }
        // ④ 本地化名（保证不出现 minecraft:xxx）
        String real = itemDisplayName(stack);
        if (!real.isEmpty()) {
            return real;
        }
        return id;
    }

    /**
     * 卡片上要显示的那件物品 —— **带完整组件**，供 `asHoverEvent()` 造 hover。
     *
     * 取值优先级：
     *   ① 卡片的项带 `components` ⇒ 当场造 `id[组件]`
     *   ② **上一行**（同一行）标了 `slots` ⇒ 去读玩家那个**真实物品**
     *      （`modify_item` 改的是他身上那件，组件只有服务器知道）
     *   ③ 都没有 ⇒ 裸物品
     *
     * ⚠️ `show_item.count` 有 `intRange(1,99)`（`ItemStackTemplate.MAP_CODEC`），
     *    超上限整张卡都发不出去 ⇒ 夹到 99。数量本来就另有 `×n` 文本展示，
     *    组件才是 hover 要的东西。
     */
    private org.bukkit.inventory.ItemStack cardItemStack(
            Player player, JsonObject line, JsonObject it, String id, int n,
            java.util.Map<String, org.bukkit.inventory.ItemStack> slotCache) {
        String comps = it.has("components") && !it.get("components").isJsonNull()
                ? it.get("components").getAsString() : "";
        // 🔴 项自带 `slot`（`modify_item` 的两行都用它）：
        //    · 没有 `components` ⇒ 直接是玩家那个格子上**真实的那件**
        //      （「当前」那行）
        //    · 有 `components`   ⇒ 以真实那件为**基底**合并出改完的样子
        //      （「改成」那行）—— 走 `buildMergedItem`，与真正执行**同口径**，
        //      所以卡片上看到的就是点确认之后到手的东西。
        if (it.has("slot")) {
            String slot = it.get("slot").getAsString();
            org.bukkit.inventory.ItemStack real = slotCache.get(slot);
            if (real == null) {
                real = readSlot(player, slot);
                slotCache.put(slot, real);
            }
            if (real != null && !real.getType().isAir()) {
                org.bukkit.inventory.ItemStack shown =
                        comps.isEmpty() ? real : buildMergedItem(real, comps);
                if (shown != null) {
                    shown.setAmount(Math.max(1, Math.min(shown.getAmount(), 99)));
                    return shown;
                }
                getLogger().warning("NetherLink: 卡片的合并预览造不出来，"
                        + "退回原物品 | slot=" + slot + " components=" + comps);
                real.setAmount(Math.max(1, Math.min(real.getAmount(), 99)));
                return real;
            }
            // 槽位空着 —— 由预校验去报错，卡片给个占位免得整条消息发不出去
            return new org.bukkit.inventory.ItemStack(org.bukkit.Material.BARRIER);
        }
        if (comps.isEmpty() && line.has("slots")) {
            // 老形态（整行带 slots、项里没有）—— 留着兼容
            for (com.google.gson.JsonElement se : line.getAsJsonArray("slots")) {
                String slot = se.getAsString();
                org.bukkit.inventory.ItemStack real = slotCache.get(slot);
                if (real == null) {
                    real = readSlot(player, slot);
                    slotCache.put(slot, real);
                }
                if (real != null && !real.getType().isAir()) {
                    return real;
                }
            }
        }
        // 组件可能写得不合法 —— 那就退回裸物品（卡片宁可少点信息也不能发不出去）
        org.bukkit.inventory.ItemStack one = comps.isEmpty() ? null : buildItem(
                id.contains(":") ? id : "minecraft:" + id, 1, comps);
        if (one == null) {
            // 组件写错时 **响亮留痕** —— 否则玩家悬停看到的是普通物品，
            // 而卡片上的名字却是「绝影」，两者对不上、没人查得出为什么。
            getLogger().warning("NetherLink: 卡片物品的组件造不出来，悬停退回裸物品 | id="
                    + id + " components=" + comps);
            one = buildItem(id.contains(":") ? id : "minecraft:" + id,
                    Math.max(1, Math.min(n, 99)), "");
        }
        if (one == null) {
            // 连裸物品都造不出来（id 写错了）—— 极罕见，给个石头占位
            one = new org.bukkit.inventory.ItemStack(org.bukkit.Material.STONE);
        }
        one.setAmount(Math.max(1, Math.min(n, 99)));
        return one;
    }

    /** 读玩家某个槽位上的物品（`weapon.mainhand` / `armor.head` / `hotbar.3` …）。 */
    private org.bukkit.inventory.ItemStack readSlot(Player player, String slot) {
        org.bukkit.inventory.EquipmentSlot es = toEquipSlot(slot);
        if (es != null) {
            return player.getEquipment().getItem(es);
        }
        Integer idx = toInventoryIndex(slot);
        return idx == null ? null : player.getInventory().getItem(idx);
    }

    private void sendConfirmCard(Player player, int token, JsonObject card) {
        try {
            String title = card.has("title") ? card.get("title").getAsString() : "确认请求";
            // ① 横线
            player.sendMessage(cardRule());
            // ② 表头（居中靠前置空格）
            player.sendMessage(net.kyori.adventure.text.Component.text()
                    .append(net.kyori.adventure.text.Component.text("      ✦ "))
                    .append(net.kyori.adventure.text.Component.text(title,
                            net.kyori.adventure.text.format.NamedTextColor.GOLD,
                            net.kyori.adventure.text.format.TextDecoration.BOLD))
                    .append(net.kyori.adventure.text.Component.text(" ✦"))
                    .build());
            player.sendMessage(net.kyori.adventure.text.Component.empty());
            // ③ 主体：每个 line 一行
            com.google.gson.JsonArray lines = card.has("lines")
                    ? card.getAsJsonArray("lines") : new com.google.gson.JsonArray();
            for (com.google.gson.JsonElement le : lines) {
                JsonObject line = le.getAsJsonObject();
                net.kyori.adventure.text.Component row = net.kyori.adventure.text.Component.text()
                        .append(net.kyori.adventure.text.Component.text("  "))
                        .append(net.kyori.adventure.text.Component.text(
                                line.get("label").getAsString() + ": ",
                                net.kyori.adventure.text.format.NamedTextColor.GRAY))
                        .build();
                // 逐项：显示名 + **真物品 hover**。
                // 🔴 2026-10-11 改：原先是 `HoverEvent.showItem(Key, n)`，那只带
                //    物品 id，玩家悬停看到的是**普通版本**（真服实测 dataComponents(0)）。
                //    现在用 `ItemStack.asHoverEvent()`，带完整组件（实测 4 个），
                //    悬停所见与玩家在物品栏里一致。
                if (line.has("items")) {
                    // 这一行若标了槽位（modify_item：改玩家自己那件），
                    // 组件只能从**真实物品**上取 —— 建一次读缓存，别每个都读。
                    java.util.Map<String, org.bukkit.inventory.ItemStack> slotCache =
                            new java.util.HashMap<>();
                    for (com.google.gson.JsonElement ie : line.getAsJsonArray("items")) {
                        JsonObject it = ie.getAsJsonObject();
                        // ⚠️ `id` 可能**没有** —— `modify_item` 的两行只给 `slot`
                        //    （物品由本端按槽位去读），这时拿 `name` 当显示兜底。
                        String id = it.has("id") ? it.get("id").getAsString() : "";
                        int n = it.has("count") ? it.get("count").getAsInt() : 1;
                        org.bukkit.inventory.ItemStack show =
                                cardItemStack(player, line, it, id, n, slotCache);
                        // 名字回落链（2026-10-16）：有 custom_name 就用它，
                        // 没有才用 AI 给的兜底名，再没有就用物品的本地化名。
                        String disp = cardItemName(it, show, id);
                        net.kyori.adventure.text.Component chunk =
                                net.kyori.adventure.text.Component.text("[" + disp + "]",
                                        net.kyori.adventure.text.format.NamedTextColor.AQUA);
                        chunk = chunk.hoverEvent(show.asHoverEvent());
                        if (!it.has("count")) {
                            n = Math.max(1, Math.min(show.getAmount(), 99));
                        }
                        row = row.append(chunk).append(
                                net.kyori.adventure.text.Component.text(" ×" + n + "  "));
                    }
                }
                if (line.has("text")) {
                    row = row.append(net.kyori.adventure.text.Component.text(
                            line.get("text").getAsString(),
                            net.kyori.adventure.text.format.NamedTextColor.WHITE));
                }
                player.sendMessage(row);
            }
            // ④ 花费
            if (card.has("cost_value") && card.get("cost_value").getAsInt() > 0) {
                player.sendMessage(net.kyori.adventure.text.Component.text()
                        .append(net.kyori.adventure.text.Component.text("  花费 "))
                        .append(net.kyori.adventure.text.Component.text(
                                String.valueOf(card.get("cost_value").getAsInt()),
                                net.kyori.adventure.text.format.NamedTextColor.YELLOW))
                        .append(net.kyori.adventure.text.Component.text(" 好感"))
                        .build());
            }
            player.sendMessage(net.kyori.adventure.text.Component.empty());
            // ⑤ 两个按钮，**单独一行**，各自带 hover
            String ch = card.has("confirm_hover") ? card.get("confirm_hover").getAsString()
                    : "同意";
            String xh = card.has("cancel_hover") ? card.get("cancel_hover").getAsString()
                    : "否决，无消耗";
            player.sendMessage(net.kyori.adventure.text.Component.text()
                    .append(net.kyori.adventure.text.Component.text("  "))
                    .append(actionButton("[ 确认 ]",
                            net.kyori.adventure.text.format.NamedTextColor.GREEN, ch,
                            () -> runSteps(player, token, true)))
                    .append(net.kyori.adventure.text.Component.text("    "))
                    .append(actionButton("[ 取消 ]",
                            net.kyori.adventure.text.format.NamedTextColor.RED, xh,
                            () -> {
                                pendingActions.remove(token);
                                player.sendMessage(net.kyori.adventure.text.Component.text(
                                        "已取消。",
                                        net.kyori.adventure.text.format.NamedTextColor.GRAY));
                                reportActionResult(token, player.getName(), false, "玩家取消");
                            }))
                    .build());
            player.sendMessage(cardRule());
        } catch (Exception e) {
            getLogger().warning("NetherLink: 渲染确认卡失败（" + player.getName() + "）: " + e);
        }
    }

    /** 一个带 hover 的可点击按钮；点了在主线程跑 `action`。 */
    private net.kyori.adventure.text.Component actionButton(
            String label, net.kyori.adventure.text.format.TextColor color,
            String hover, Runnable action) {
        return net.kyori.adventure.text.Component.text(label)
                .color(color)
                .decorate(net.kyori.adventure.text.format.TextDecoration.BOLD)
                .hoverEvent(net.kyori.adventure.text.event.HoverEvent.showText(
                        net.kyori.adventure.text.Component.text(hover)))
                .clickEvent(net.kyori.adventure.text.event.ClickEvent.callback(
                        (net.kyori.adventure.audience.Audience audience) -> {
                            if (!(audience instanceof Player)) {
                                return;
                            }
                            // 🔴 **点击到达日志**（2026-10-17 诊断）：
                            //    玩家报「拿着物品时卡片点不动、放下能点」。
                            //    有这一行就能分清两种完全不同的原因：
                            //      · 复现时**没有**这一行 ⇒ 点击包没到服务端（客户端问题）
                            //      · 有这一行但业务没跑 ⇒ 回调没绑定/被丢（服务端问题）
                            getLogger().info("NetherLink: 收到卡片点击 | 玩家="
                                    + ((org.bukkit.entity.Player) audience).getName());
                            cardSound(true, p -> menuFlow.playClick(p), (Player) audience);
                            Bukkit.getGlobalRegionScheduler().execute(this, action);
                        },
                        opts -> opts
                                .uses(net.kyori.adventure.text.event.ClickCallback.UNLIMITED_USES)
                                .lifetime(java.time.Duration.ofHours(1))));
    }

    /**
     * 确认卡这一路的音效（2026-12-28，与本地菜单同三种）：点按钮先「咔」一声，办成了 / 没办成在结果处再响。
     * {@code audible} 传 false 就不响 —— AstrBot 直接执行（没发过卡）的那一路不该出声；菜单没起来时也不响。
     * 真放音在 {@link MenuFlow#playClick} 那边交给玩家自己的调度器，这里在哪个线程上调都行。
     */
    private void cardSound(boolean audible, java.util.function.Consumer<Player> sound, Player player) {
        if (audible && menuFlow != null) {
            sound.accept(player);
        }
    }

    /**
     * 玩家点了确认：按 steps 执行。
     *
     * 🔴 **全部走 Bukkit API，不下发 `/clear` `/give` 指令**（2026-10-11 全换）。
     *    理由是 `/data get` 读物品组件那层嵌套结构会被折叠，而插件是 Java 的、
     *    能原生读写物品 —— 那条路本来就是自己绕的远路。
     *
     * 🔴 **先全部 check，通过才开始动手**：这是**语义**要求（材料不足就整体
     *    拒绝），不是实现补丁。真服实测 `clear <玩家> <物品> 5` 在只有 2 个时
     *    **会把 2 个全清掉** —— 所以「够不够」必须先问清，否则会「扣了一半」。
     */
    private void runSteps(Player player, int token, boolean confirmed) {
        Pending pending = pendingActions.remove(token);
        if (pending == null) {
            // 🔴 这里**只私聊、绝不回报 AstrBot**：token 已经从 map 里消失，
            //    没有消费方能正确接它；而且同一 token 的 true/false 两条异步
            //    回执没有顺序保证，false 抢先到达会让 AstrBot 按失败处理 ——
            //    「物品已给、好感不扣」。不发就消除了这个竞态。
            //    两种来源：成功执行后连点第二次 / 过期被清理后第一次点。
            String msg = usedActions.containsKey(token)
                    ? "这条确认已经处理过了。"
                    : "确认已失效，请重新发起。本次没有扣任何东西。";
            cardSound(true, p -> menuFlow.playFail(p), player);
            player.sendMessage(net.kyori.adventure.text.Component.text(
                    msg, net.kyori.adventure.text.format.NamedTextColor.RED));
            return;
        }
        String rawSteps = pending.steps;
        executePending(player, pending, token, false);
    }

    /**
     * 执行一条待办的 steps：过期检查 → 复核快照 → 预校验 → 歧义检查 → 动手 → 回报。
     *
     * <p>玩家点确认（{@link #runSteps}）与 AstrBot 的即时执行（{@link #handleActionRun}）
     * 都走这里 —— **同一套复核**。{@code silent} = 不私聊玩家：即时执行的玩家没看到过卡片，
     * 突然冒出一句「物品已变动」只会莫名其妙；原因回报给 AstrBot，由 AI 决定怎么跟他说。
     */
    private void executePending(Player player, Pending pending, int token, boolean silent) {
        java.util.function.Consumer<String> tell = msg -> {
            cardSound(!silent, p -> menuFlow.playFail(p), player);
            if (!silent) {
                player.sendMessage(net.kyori.adventure.text.Component.text(
                        msg, net.kyori.adventure.text.format.NamedTextColor.RED));
            }
        };
        String rawSteps = pending.steps;
        // 🔴 **过期检查**：卡片点击回调的 lifetime 是 1 小时，而 AstrBot 的
        //    action_confirm_ttl 默认只有 120 秒。AstrBot 认不出 token 时不会
        //    结算好感 —— 这里若还照做，就是「物品照给、好感不扣」。
        if (System.currentTimeMillis() > pending.deadline) {
            String msg = "确认已过期，请重新发起。本次没有扣任何东西。";
            tell.accept(msg);
            reportActionResult(token, player.getName(), false, msg);
            return;
        }
        if (!silent) {
            // 记下 token 已进入执行：连点第二次时给「已经处理过了」，不再重复执行
            usedActions.put(token, System.currentTimeMillis());
        }
        try {
            // ⓪ **复核发卡时的快照**：玩家可能在「看到卡」与「点确认」之间
            //    把那一格的物品换掉/拿走。换货后仍按卡片执行 = 扣错东西，
            //    所以这里先逐槽比对，任一不符就整体拒绝、一个都不动。
            for (java.util.Map.Entry<String, org.bukkit.inventory.ItemStack> e
                    : pending.snapshot.entrySet()) {
                String slot = e.getKey();
                org.bukkit.inventory.ItemStack now = readSlot(player, slot);
                String problem = snapshotProblem(
                        e.getValue(), now, needForSlot(rawSteps, slot));
                if (problem != null) {
                    String msg = "槽位 " + slot + "：" + problem;
                    tell.accept(msg);
                    reportActionResult(token, player.getName(), false, msg);
                    return;
                }
            }
            com.google.gson.JsonArray steps = com.google.gson.JsonParser
                    .parseString(rawSteps).getAsJsonArray();
            // ① **预校验**：把所有会失败的东西先干跑一遍，任一不过就整体中止。
            //    ⚠️ 这一步是 2026-10-11 真服实测逼出来的：组件写错是**确定性**的，
            //    原先只查了材料够不够 ⇒ 材料被扣了、东西没给（半成品状态）。
            //    `buildItem` 无副作用，所以干跑是安全的。
            for (com.google.gson.JsonElement se : steps) {
                JsonObject st = se.getAsJsonObject();
                String op = st.get("op").getAsString();
                String problem = null;
                if ("check".equals(op)) {
                    // 槽位寻址的 check：只看那一格
                    if (st.has("slot")) {
                        String slot = st.get("slot").getAsString();
                        int need = st.get("count").getAsInt();
                        int have = countSlot(player, slot);
                        if (have < need) {
                            problem = (have == 0
                                    ? "那一格是空的：" + slot + "（" + stepLabel(st, slot) + "）"
                                    : "槽位 " + slot + " 上只有 " + have + " 个，不够 " + need);
                        } else if (st.has("id")) {
                            // check 带 id = AstrBot 挑槽位时看到的就是这个东西。没有确认卡，
                            // 玩家没机会看一眼再换：那一格现在换了别的东西就一个都不拿
                            String want = st.get("id").getAsString();
                            if (!want.contains(":")) {
                                want = "minecraft:" + want;
                            }
                            org.bukkit.inventory.ItemStack cur = readSlot(player, slot);
                            if (cur == null || !want.equalsIgnoreCase(
                                    cur.getType().getKey().toString())) {
                                problem = "槽位 " + slot + " 上现在不是「" + stepLabel(st, want)
                                        + "」，东西被动过了，一个都没拿";
                            }
                        }
                    } else {
                        String id = st.get("item").getAsString();
                        int need = st.get("count").getAsInt();
                        int have = countItem(player, id);
                        if (have < need) {
                            problem = "材料不足：⌜" + stepLabel(st, id) + "⌝ 需要 "
                                    + need + "，你有 " + have;
                        }
                    }
                } else if ("give".equals(op)) {
                    // 干跑：造不出来 = 组件写法有问题，现在就该拒绝
                    String id = st.get("item").getAsString();
                    String comps = stepComponents(st);
                    if (buildItem(id, 1, comps) == null) {
                        problem = "物品写法有问题，服务器造不出来：" + id
                                + (comps.isEmpty() ? "" : "[" + comps + "]");
                    }
                } else if ("modify".equals(op)) {
                    problem = validateModify(player, st);
                }
                if (problem != null) {
                    // 用户 2026-10-11：失败由 **MC 端私聊**（不经 AstrBot，要立刻看到）
                    tell.accept(problem);
                    reportActionResult(token, player.getName(), false, problem);
                    return;   // ⚠️ 一个都不动
                }
            }
            // ①b **歧义检查**：按类型扣时，背包里同一种物品**散落在多格**，
            //     分不清要扣哪一件。宁可现在拒绝，也不要猜着扣 ——
            //     猜错就是**销毁玩家的东西**。
            //     ⚠️ 报错要**列出具体是哪几格**（用户 2026-10-12）：那样 AI
            //        才能问得具体（「第 1 格还是第 13 格？」），而不是让玩家
            //        去改参数。用了槽位寻址的条目不受影响（本来就指明了一格）。
            for (com.google.gson.JsonElement se : steps) {
                JsonObject st = se.getAsJsonObject();
                if (!"clear".equals(st.get("op").getAsString()) || st.has("slot")) {
                    continue;
                }
                String id = st.get("item").getAsString();
                java.util.List<String> where = slotsHolding(player, id);
                if (where.size() >= 2) {
                    String problem = "⌜" + stepLabel(st, id) + "⌝ 在你背包里有 "
                            + where.size() + " 件，分散在 " + String.join("、", where)
                            + " —— 要交哪一件？请说清（或用槽位写法，如 "
                            + where.get(0) + "=名字）。本次没有扣任何东西。";
                    tell.accept(problem);
                    reportActionResult(token, player.getName(), false, problem);
                    return;
                }
            }
            // ② 全通过才开始动手
            for (com.google.gson.JsonElement se : steps) {
                JsonObject st = se.getAsJsonObject();
                String op = st.get("op").getAsString();
                if ("check".equals(op)) {
                    continue;
                }
                String err = applyStep(player, st);
                if (err != null) {
                    tell.accept(err);
                    reportActionResult(token, player.getName(), false, err);
                    return;
                }
            }
            cardSound(!silent, p -> menuFlow.playSuccess(p), player);
            reportActionResult(token, player.getName(), true, "");
        } catch (Exception e) {
            getLogger().warning("NetherLink: 执行 steps 失败（" + player.getName() + "）: " + e);
            cardSound(!silent, p -> menuFlow.playFail(p), player);
            reportActionResult(token, player.getName(), false, "执行异常：" + e.getMessage());
        }
    }

    /**
     * 该槽位在 steps 里要求的最少数量：找它的 `check` 步取 `count`；
     * 没有 `check`（keep / modify 只要求那一格非空）按 1 算。
     *
     * 解析失败也返回 1：复核只是**额外**的下界保护，真正的错误留给预校验报。
     */
    private int needForSlot(String rawSteps, String slot) {
        try {
            com.google.gson.JsonArray steps = com.google.gson.JsonParser
                    .parseString(rawSteps).getAsJsonArray();
            for (com.google.gson.JsonElement se : steps) {
                JsonObject st = se.getAsJsonObject();
                if ("check".equals(st.has("op") ? st.get("op").getAsString() : "")
                        && st.has("slot")
                        && slot.equals(st.get("slot").getAsString())
                        && st.has("count")) {
                    return st.get("count").getAsInt();
                }
            }
        } catch (Exception e) {
            // 见 javadoc：宁可按 1，也不在这里阻断
        }
        return 1;
    }

    /**
     * 点击复核的**判据**（静态、不依赖 `Player` —— 真机探针可以直接调）。
     *
     * @param snapshot 发卡时克隆下来的物品；**null = 发卡时那一格是空的**
     * @param now      点击时那一格的物品
     * @param need     至少要有多少（见 `needForSlot`）
     * @return null = 通过；否则是给玩家看的原因
     */
    static String snapshotProblem(org.bukkit.inventory.ItemStack snapshot,
                                  org.bukkit.inventory.ItemStack now, int need) {
        if (snapshot == null || now == null || now.getType().isAir()
                || !now.isSimilar(snapshot)) {
            return "物品已变动，请重新下单。本次没有扣任何东西。";
        }
        if (now.getAmount() < need) {
            return "数量不够了，请重新下单。";
        }
        return null;
    }

    /** 步骤里的组件串（缺了给空串）。 */
    private String stepComponents(JsonObject st) {
        return st.has("components") && !st.get("components").isJsonNull()
                ? st.get("components").getAsString() : "";
    }

    /**
     * 干跑一次 modify：槽位非空 + 组件造得出来。返回 null = 没问题。
     *
     * ⚠️ 与 `applyModify` **必须同一口径** —— 这里放过、执行时失败，
     *    就会留下「扣了材料、东西没改」的半成品。
     */
    private String validateModify(Player player, JsonObject st) {
        String slot = st.get("slot").getAsString();
        org.bukkit.inventory.EquipmentSlot es = toEquipSlot(slot);
        org.bukkit.inventory.ItemStack cur;
        if (es != null) {
            cur = player.getEquipment().getItem(es);
        } else {
            Integer idx = toInventoryIndex(slot);
            if (idx == null) {
                return "槽位写法不认识：" + slot;
            }
            cur = player.getInventory().getItem(idx);
        }
        if (cur == null || cur.getType().isAir()) {
            return "那个槽位是空的：" + slot;
        }
        String spec = st.get("raw").getAsString();
        org.bukkit.inventory.ItemStack built = buildMergedItem(cur, spec);
        if (built == null) {
            return "组件写法有问题，服务器造不出来：" + spec;
        }
        String[] why = new String[1];
        return applyEnchants(built, st, why) == null ? why[0] : null;
    }

    /** 步骤的显示名（step 里的 name，缺了就用物品 id）。 */
    private String stepLabel(JsonObject st, String id) {
        return st.has("name") && !st.get("name").getAsString().isEmpty()
                ? st.get("name").getAsString() : id;
    }

    /** 执行一个非 check 的步骤。返回 null = 成功，否则是给玩家看的失败原因。 */
    private String applyStep(Player player, JsonObject st) {
        String op = st.get("op").getAsString();
        // ---- command：动作自带的整条命令（模板已在 AstrBot 侧渲染好）----
        // ⚠️ 必须排在下面 `st.get("item")` **之前** —— command 步没有 `item` 键，
        //    先读它会 NoSuchElementException。
        if ("command".equals(op)) {
            String cmd = st.has("cmd") ? st.get("cmd").getAsString() : "";
            if (cmd.isEmpty()) {
                return "命令是空的（动作模板没渲染出东西）";
            }
            return runConsoleCommand(cmd);
        }
        // modify 走槽位、不叫 item
        if ("modify".equals(op)) {
            return applyModify(player, st);
        }
        // ---- 槽位寻址的 clear：`{op:clear, slot:"weapon.mainhand", count:1} ----
        // 由 MC 端**读那一格真实的物品**再扣（LLM 读不到玩家物品的组件，
        // 见 takeSlot 的说明）。check 在预校验里就处理掉了，走不到这儿。
        if (st.has("slot")) {
            String slot = st.get("slot").getAsString();
            int n = st.get("count").getAsInt();
            if ("clear".equals(op)) {
                return takeSlot(player, slot, n);
            }
            return "槽位寻址只支持 check / clear，实际：" + op;
        }
        String id = st.get("item").getAsString();
        int n = st.get("count").getAsInt();
        String comps = stepComponents(st);
        if ("clear".equals(op)) {
            // 🔴 **按类型扣**（2026-10-12 推演改回来）：
            //    LLM **读不到**玩家物品的组件，`pay` 里写的组件是**猜**的
            //    ⇒ 精确匹配必然失败、「升级我这把剑」必挂。
            //    歧义不靠精确匹配防，靠预校验**拒绝**（见 runSteps）。
            return takeItems(player, id, n);
        }
        if ("give".equals(op)) {
            return giveItems(player, id, n, comps);
        }
        return "未知的步骤类型：" + op;
    }

    /**
     * 以控制台身份跑一条命令。返回 null = 成功，否则是给玩家看的失败原因。
     *
     * ⚠️ 与 `handleCommandDown` **同一口径**：必须用 `Bukkit.createCommandSender`
     *    造发送器，不能自造 Proxy（`VanillaCommandWrapper` 只认 6 种具体类型）。
     *    复用它返回的 `FeedbackForwardingSender`：权限等同控制台。
     *
     * 🔴 `command` 步**无法预校验**（命令成不成只有跑了才知道）⇒
     *    `parse_actions` 规定含 command 的动作**只能有这一步**，
     *    否则「前面扣了材料、这一步失败」会留下半成品。
     */
    private String runConsoleCommand(String cmd) {
        try {
            StringBuilder output = new StringBuilder();
            CommandSender console = Bukkit.createCommandSender(
                    (net.kyori.adventure.text.Component component) ->
                            output.append(PLAIN.serialize(component)).append('\n'));
            boolean ok = Bukkit.dispatchCommand(console, cmd);
            if (ok) {
                return null;
            }
            String out = output.toString().trim();
            return "命令执行失败：" + cmd + (out.isEmpty() ? "" : "（" + out + "）");
        } catch (Exception e) {
            return "命令执行出错：" + cmd + "（" + e.getMessage() + "）";
        }
    }

    /** 把 `id[组件]` 造成 ItemStack。造不出来返回 null（**不抛**）。 */
    private org.bukkit.inventory.ItemStack buildItem(String id, int n, String components) {
        String spec = components == null || components.isEmpty()
                ? id : id + "[" + components + "]";
        try {
            org.bukkit.inventory.ItemStack one =
                    Bukkit.getItemFactory().createItemStack(spec);
            one.setAmount(Math.max(1, Math.min(n, one.getMaxStackSize())));
            return one;
        } catch (Exception e) {
            return null;
        }
    }

    /** 发物品；超出一组的按组补。 */
    private String giveItems(Player player, String id, int n, String components) {
        org.bukkit.inventory.ItemStack proto = buildItem(id, 1, components);
        if (proto == null) {
            return "物品写法有问题，服务器造不出来：" + id
                    + (components.isEmpty() ? "" : "[" + components + "]");
        }
        int max = Math.max(1, proto.getMaxStackSize());
        int left = n;
        while (left > 0) {
            int chunk = Math.min(left, max);
            org.bukkit.inventory.ItemStack part = proto.clone();
            part.setAmount(chunk);
            var leftover = player.getInventory().addItem(part);
            if (!leftover.isEmpty()) {
                // 背包满了就掉在地上 —— 与 /give 的行为一致，不算失败
                for (org.bukkit.inventory.ItemStack drop : leftover.values()) {
                    player.getWorld().dropItemNaturally(player.getLocation(), drop);
                }
            }
            left -= chunk;
        }
        return null;
    }

    /** 扣物品（**原子**：不够就一个都不扣）。 */
    /**
     * 从背包扣掉 `n` 个**按类型**（不看组件）。
     *
     * 🔴 2026-10-12 改回只比类型：LLM **读不到**玩家物品的组件，它在
     *    `pay` 里写的组件是**猜**的 ⇒ 按组件精确匹配必然失败，
     *    「升级我手上这把剑」这类请求**必挂**（推演实测确认）。
     *    歧义改由 `runSteps` 的预校验**拒绝**（该类型有 ≥2 种组件形态就报错）。
     *
     * ⚠️ 判据必须与 `countItem` **完全一致** —— 两处不一致会出现
     *    「check 说有、clear 说没有」，或者 check 放过而 clear 多拿。
     */
    private String takeItems(Player player, String id, int n) {
        org.bukkit.inventory.ItemStack proto = buildItem(id, 1, "");
        if (proto == null) {
            return "物品 ID 有问题：" + id;
        }
        int have = countItem(player, id);
        if (have < n) {
            return "材料不足：⌜" + id + "⌝ 需要 " + n + "，你有 " + have;
        }
        int left = n;
        org.bukkit.inventory.ItemStack[] contents = player.getInventory().getContents();
        for (int i = 0; i < contents.length && left > 0; i++) {
            org.bukkit.inventory.ItemStack it = contents[i];
            if (it == null || it.getType() != proto.getType()) {
                continue;
            }
            int take = Math.min(left, it.getAmount());
            it.setAmount(it.getAmount() - take);
            left -= take;
            if (it.getAmount() <= 0) {
                player.getInventory().setItem(i, null);
            }
        }
        return null;
    }

    /**
     * 把「原物品」与「LLM 写的组件」合并成一件新物品 ——
     * **原物品没被 LLM 点名的组件一律原样保留**。
     *
     * 🔴 2026-10-11 改：原先是 `buildItem(原id, 原数量, spec)` **整体替换**，
     *    于是玩家那把剑原有的附魔 / 名字 / lore 全没了（真服实测到过，
     *    用户说这是「改个名把附魔改没了」）。
     *
     * 机制（真 Paper 26.3 实测 + 反编译源码确认）：
     *    `ItemStack.isDataOverridden(type)` 精确区分「**显式写上去的**组件」
     *    与「物品类型自带的默认值」。所以把 `spec` 里 overridden 的那些
     *    拷到原物品上，就正好等于「只改他要改的」。
     *
     * ⚠️ 附魔是**整体替换**（写 enchantments 就是换掉整套），
     *    不是「往里加一条」。这与原版 `/item modify` 一致 —— 所以加减附魔
     *    不走组件串，走步骤上的 `enchant_add` / `enchant_remove`
     *    （见 {@link #applyEnchants}）。这里只管卡片预览那一条。
     *
     * @param cur  玩家原有的物品（读，不改）
     * @param spec LLM 写的组件串，如 `custom_name={text:"龙鳞"}`
     * @return 合并后的新物品；`spec` 造不出来时返回 null
     */
    private org.bukkit.inventory.ItemStack buildMergedItem(
            org.bukkit.inventory.ItemStack cur, String spec) {
        org.bukkit.inventory.ItemStack temp =
                buildItem(cur.getType().getKey().toString(), cur.getAmount(), spec);
        if (temp == null) {
            return null;
        }
        org.bukkit.inventory.ItemStack merged = cur.clone();
        // 只把 LLM 显式写的那几个组件套上去；其余保持玩家物品原样。
        merged.copyDataFrom(temp, temp::isDataOverridden);
        // 显式写的空附魔（`enchantments={}`，附魔删光时卡片预览就这么拼）与「没写」
        // 是同一个值，isDataOverridden 分不出来 → 预览里旧附魔还挂着。那一条手工清掉。
        if (EMPTY_ENCHANTS.matcher(spec).find() && !merged.getEnchantments().isEmpty()
                && !temp.isDataOverridden(
                        io.papermc.paper.datacomponent.DataComponentTypes.ENCHANTMENTS)) {
            merged.setData(io.papermc.paper.datacomponent.DataComponentTypes.ENCHANTMENTS,
                    io.papermc.paper.datacomponent.item.ItemEnchantments.itemEnchantments(
                            java.util.Map.of()));
        }
        merged.setAmount(cur.getAmount());
        return merged;
    }

    /** 组件串里显式写的空附魔：`enchantments={}`（中间允许空白）。 */
    private static final java.util.regex.Pattern EMPTY_ENCHANTS =
            java.util.regex.Pattern.compile("enchantments\\s*=\\s*\\{\\s*\\}");

    /**
     * 物品**现有的**附魔 → `{附魔id: 等级}`（id 带命名空间）。
     * 试造（`item_snapshot` 的 `merge:` 试造）时随结果回报：AstrBot 据此算
     * 「新加了哪几级」的钱、给卡片做悬停 —— 它自己读不到，所以由这里报。
     */
    private JsonObject enchantmentsOf(org.bukkit.inventory.ItemStack it) {
        JsonObject out = new JsonObject();
        for (java.util.Map.Entry<org.bukkit.enchantments.Enchantment, Integer> e
                : it.getEnchantments().entrySet()) {
            out.addProperty(e.getKey().getKey().toString(), e.getValue());
        }
        return out;
    }

    /** `minecraft:sharpness` → `sharpness`（报错时用，AI 读着省事）。 */
    private static String shortEnchant(String id) {
        int i = id.indexOf(':');
        return i < 0 ? id : id.substring(i + 1);
    }

    /** 附魔 id → 注册表里的那一项；不认识或写得不合法都算没有。 */
    private static org.bukkit.enchantments.Enchantment lookupEnchant(String id) {
        try {
            return io.papermc.paper.registry.RegistryAccess.registryAccess()
                    .getRegistry(io.papermc.paper.registry.RegistryKey.ENCHANTMENT)
                    .get(org.bukkit.NamespacedKey.fromString(id));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 附魔的增删（步骤 / 试造带 `enchant_add` / `enchant_remove` 时；都不带原样返回）：
     * 以 {@code built} **现有的**附魔为底，列进 remove 的删掉、add 里的**同名覆盖**，
     * 其余一个不动。
     *
     * 🔴 必须在 MC 端、在**真物品**上做：AstrBot 那边读不到物品原有的附魔
     *    （Fabric / NeoForge 端的整包清单不带组件串），让它拼「整套附魔」等于
     *    把原有附魔冲掉 —— 2026-10-11 用户在这里踩过「改个名把附魔改没了」。
     *
     * ⚠️ 走 {@code ItemMeta} 的增删，不走组件串：附魔删光是 `enchantments={}`，
     *    它与「没写」等值，`buildMergedItem` 那条路不认。
     *
     * @param why  失败时 why[0] = 给 AI 看的原因
     * @return 改好的物品（就地改 built）；失败返回 null
     */
    private org.bukkit.inventory.ItemStack applyEnchants(
            org.bukkit.inventory.ItemStack built, JsonObject st, String[] why) {
        JsonObject add = st.has("enchant_add") && st.get("enchant_add").isJsonObject()
                ? st.getAsJsonObject("enchant_add") : null;
        com.google.gson.JsonArray remove = st.has("enchant_remove")
                && st.get("enchant_remove").isJsonArray()
                ? st.getAsJsonArray("enchant_remove") : null;
        if (add == null && remove == null) {
            return built;
        }
        org.bukkit.inventory.meta.ItemMeta meta = built.getItemMeta();
        if (remove != null) {
            for (com.google.gson.JsonElement re : remove) {
                String id = re.getAsString();
                org.bukkit.enchantments.Enchantment en = lookupEnchant(id);
                // 物品上没有的附魔不删：收了「删附魔」的钱却什么都没发生，AI 还以为删掉了
                if (en == null || !meta.hasEnchant(en)) {
                    why[0] = "这件物品上没有附魔 " + shortEnchant(id);
                    return null;
                }
                meta.removeEnchant(en);
            }
        }
        if (add != null) {
            for (java.util.Map.Entry<String, com.google.gson.JsonElement> ae : add.entrySet()) {
                org.bukkit.enchantments.Enchantment en = lookupEnchant(ae.getKey());
                if (en == null) {
                    why[0] = "没有这种附魔：" + shortEnchant(ae.getKey());
                    return null;
                }
                // true = 不管等级上限与物品是否适用（与 /enchant 不同，和 /give 一致）
                meta.addEnchant(en, ae.getValue().getAsInt(), true);
            }
        }
        built.setItemMeta(meta);
        return built;
    }

    /**
     * 改**玩家已有**物品的组件（**原地替换同一格**，不动别的格子）。
     *
     * 🔴 **不是「清掉再给」** —— 那会有复制窗口。这里读出来、合并组件、写回同一格。
     *    合并由 `buildMergedItem` 做：LLM 没点名的组件一律保留玩家原有的。
     */
    private String applyModify(Player player, JsonObject st) {
        String slot = st.get("slot").getAsString();
        org.bukkit.inventory.EquipmentSlot es = toEquipSlot(slot);
        org.bukkit.inventory.ItemStack cur = null;
        if (es != null) {
            cur = player.getEquipment().getItem(es);
        } else {
            Integer idx = toInventoryIndex(slot);
            if (idx == null) {
                return "槽位写法不认识：" + slot;
            }
            cur = player.getInventory().getItem(idx);
        }
        if (cur == null || cur.getType().isAir()) {
            return "那个槽位是空的：" + slot;
        }
        String spec = st.get("raw").getAsString();
        // 🔴 **合并**，不是替换：LLM 没点名的组件一律保留玩家原有的
        //    （见 buildMergedItem 的说明）。
        org.bukkit.inventory.ItemStack built = buildMergedItem(cur, spec);
        if (built == null) {
            return "组件写法有问题，服务器造不出来：" + spec;
        }
        // 附魔的增删套在**真物品**上（见 applyEnchants 的说明）
        String[] why = new String[1];
        if (applyEnchants(built, st, why) == null) {
            return why[0];
        }
        if (es != null) {
            player.getEquipment().setItem(es, built);
        } else {
            player.getInventory().setItem(toInventoryIndex(slot), built);
        }
        return null;
    }

    /** `weapon.mainhand` / `armor.head` … → EquipmentSlot；不是装备槽返回 null。 */
    private org.bukkit.inventory.EquipmentSlot toEquipSlot(String slot) {
        switch (slot) {
            case "weapon.mainhand":
            case "weapon":
                return org.bukkit.inventory.EquipmentSlot.HAND;
            case "weapon.offhand":
                return org.bukkit.inventory.EquipmentSlot.OFF_HAND;
            case "armor.head":
                return org.bukkit.inventory.EquipmentSlot.HEAD;
            case "armor.chest":
                return org.bukkit.inventory.EquipmentSlot.CHEST;
            case "armor.legs":
                return org.bukkit.inventory.EquipmentSlot.LEGS;
            case "armor.feet":
                return org.bukkit.inventory.EquipmentSlot.FEET;
            default:
                return null;
        }
    }

    /** `hotbar.N` / `inventory.N` → 背包下标；不是这两种返回 null。 */
    private Integer toInventoryIndex(String slot) {
        try {
            if (slot.startsWith("hotbar.")) {
                int i = Integer.parseInt(slot.substring("hotbar.".length()));
                return (i >= 0 && i <= 8) ? i : null;
            }
            if (slot.startsWith("inventory.")) {
                int i = Integer.parseInt(slot.substring("inventory.".length()));
                return (i >= 9 && i <= 35) ? i : null;
            }
        } catch (NumberFormatException ignored) {
            return null;
        }
        return null;
    }

    /**
     * 数玩家身上有多少个该物品（**Bukkit API，不走 `/clear ... 0`**）。
     *
     * ⚠️ 只用 id 匹配、不看组件 —— 与 `clear <玩家> <物品> 0` 的口径一致。
     */
    /**
     * 数背包里**这一种类型**有几个（不看组件）。
     *
     * ⚠️ 与 `takeItems` 同一判据。组件不参与匹配的理由见 `takeItems`。
     */
    private int countItem(Player player, String id) {
        org.bukkit.inventory.ItemStack proto = buildItem(id, 1, "");
        if (proto == null) {
            return 0;
        }
        int total = 0;
        for (org.bukkit.inventory.ItemStack it : player.getInventory().getContents()) {
            if (it != null && it.getType() == proto.getType()) {
                total += it.getAmount();
            }
        }
        return total;
    }

    /** 数某个槽位上有几个（空格 / 槽位名不认识都算 0）。 */
    private int countSlot(Player player, String slot) {
        org.bukkit.inventory.ItemStack it = readSlot(player, slot);
        if (it == null || it.getType().isAir()) {
            return 0;
        }
        return it.getAmount();
    }

    /**
     * 从**指定槽位**扣掉 `n` 个。
     *
     * 🔴 **为什么需要它**（2026-10-12 用户要求）：LLM 读不到玩家物品的组件，
     *    所以「升级我手上这把剑」它只能**猜**物品与组件 —— 猜不准就扣不到。
     *    改用槽位寻址后，由**服务器**去读那一格真实的物品，不用猜；
     *    同一件物品在背包里有多把时也能说清是哪一把。
     */
    private String takeSlot(Player player, String slot, int n) {
        org.bukkit.inventory.ItemStack it = readSlot(player, slot);
        if (it == null || it.getType().isAir()) {
            return "那个槽位是空的：" + slot;
        }
        if (it.getAmount() < n) {
            return "槽位 " + slot + " 上只有 " + it.getAmount() + " 个，不够 " + n + " 个";
        }
        it.setAmount(it.getAmount() - n);
        org.bukkit.inventory.EquipmentSlot es = toEquipSlot(slot);
        if (es != null) {
            player.getEquipment().setItem(es, it.getAmount() <= 0 ? null : it);
        } else {
            Integer idx = toInventoryIndex(slot);
            if (idx != null) {
                player.getInventory().setItem(idx, it.getAmount() <= 0 ? null : it);
            }
        }
        return null;
    }

    /**
     * 背包里这一种类型**散落在哪些槽位**（用于把「扣哪件」讲清楚）。
     *
     * 用户 2026-10-12：不要报「你有 2 种不同的剑」让 AI 去猜参数 ——
     * 要报**具体是哪几格**，那样问玩家才问得具体。
     */
    private java.util.List<String> slotsHolding(Player player, String id) {
        org.bukkit.inventory.ItemStack proto = buildItem(id, 1, "");
        java.util.List<String> out = new java.util.ArrayList<>();
        if (proto == null) {
            return out;
        }
        // 🔴 **跳过手持格**（2026-10-17）：`weapon.mainhand` 与 `hotbar.<选中格>`
        //    在原版里是**同一格**（PlayerEquipment.java:21 —— MAINHAND 直接读
        //    `inventory.getSelectedItem()`）。不跳的话，玩家手里只有**一把**斧子，
        //    本函数会返回 `hotbar.3` + `weapon.mainhand` 两条 ⇒ 触发「你有 2 件，
        //    要交哪一件？」的歧义分支 —— AI 就会反问玩家「是哪一把」。
        //    ⚠️ 与 `listingSlots`（inspect 枚举去重，2026-10-14）同一口径：
        //       手持格只以 `weapon.mainhand` 出现一次。
        int held = player.getInventory().getHeldItemSlot();
        for (int i = 0; i < 36; i++) {
            if (i == held) {
                continue;   // 交给下面的 equipment 分支报 weapon.mainhand
            }
            org.bukkit.inventory.ItemStack it = player.getInventory().getItem(i);
            if (it != null && it.getType() == proto.getType()) {
                out.add(i <= 8 ? "hotbar." + i : "inventory." + i);
            }
        }
        for (org.bukkit.inventory.EquipmentSlot es : new org.bukkit.inventory.EquipmentSlot[]{
                org.bukkit.inventory.EquipmentSlot.HAND,
                org.bukkit.inventory.EquipmentSlot.OFF_HAND,
                org.bukkit.inventory.EquipmentSlot.HEAD,
                org.bukkit.inventory.EquipmentSlot.CHEST,
                org.bukkit.inventory.EquipmentSlot.LEGS,
                org.bukkit.inventory.EquipmentSlot.FEET}) {
            org.bukkit.inventory.ItemStack it = player.getEquipment().getItem(es);
            if (it != null && it.getType() == proto.getType()) {
                out.add(es == org.bukkit.inventory.EquipmentSlot.HAND ? "weapon.mainhand"
                        : es == org.bukkit.inventory.EquipmentSlot.OFF_HAND ? "weapon.offhand"
                        : "armor." + es.name().toLowerCase());
            }
        }
        return out;
    }

    /** 回报 AstrBot：执行结果（它据此决定扣不扣好感）。 */
    private void reportActionResult(int token, String player, boolean ok, String detail) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "action_result");
        o.addProperty("token", token);
        o.addProperty("player", player);
        o.addProperty("ok", ok);
        o.addProperty("detail", detail);
        report(o);
    }

    private void sendCommandResult(String id, boolean ok, String output) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "command_result");
        o.addProperty("id", id);
        // ok 是 Python 侧判断「是否退费」的唯一依据：false = 这次执行明确失败，
        // 必须退费。早先这里无条件写 true，而 Python 侧又只读 output 不读 ok，
        // 两边一起把「执行异常」伪装成了成功——玩家白扣好感还被告知「指令已执行」。
        o.addProperty("ok", ok);
        o.addProperty("output", output);
        Bukkit.getAsyncScheduler().runNow(this, t -> {
            AstrBotWsClient c = wsClient;
            if (c != null) {
                c.send(o.toString());
            }
        });
    }
}
