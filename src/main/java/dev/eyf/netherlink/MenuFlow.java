package dev.eyf.netherlink;

import java.io.File;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Predicate;

import io.papermc.paper.datacomponent.DataComponentTypes;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.event.ClickCallback;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.Sound;
import org.bukkit.SoundCategory;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

/**
 * 本地菜单（全在 MC 端完成，离线可用；不消耗好感）。
 *
 * <p>三端（Paper / Fabric / NeoForge）同一份行为，文案逐字相同：触发词<b>整条相等</b>
 * （英文不区分大小写，排在唤醒词之前）、触发后就地消费不上报。主菜单四行（2026-12-29 重排）：
 * 表头；「传送到玩家」「传送到死亡点」「传送到重生点」并排一行；「组队」（已经有队伍时叫「我的队伍」，
 * 2026-12-28 起的本地队伍，规则与文案在 TeamData）和「功能与福利」一行；最下面一行是自己的好感
 * 和「隐藏 / 公开」开关。「功能与福利」页里是末影箱（打开原版的末影箱界面）、展示手上的物品、
 * 赠送手上的物品，后面跟着开了的免费福利（{@link Welfare}，整活，默认关，各自冷却）——
 * 「领取免费铁砧」（{@code menu-anvil-enable}）也在这一页，从头顶上方 20 格掉一个铁砧下来，
 * 冷却单独记（{@code menu-anvil-cooldown}，默认 120 秒）。重生点 = 死了会复活的地方：设过床 / 重生锚
 * 就是那儿，没设过就是主世界的世界出生点。玩家列表分页，翻页时重查在线名单，目标按名字捕获（不信序号），
 * 每行后面跟着那个玩家的好感（本人隐藏了的写明「已隐藏好感」）。
 *
 * <p>好感只有 AstrBot 知道（{@code karma_update} 推来的副本，本端只显示）。
 * 「谁隐藏了自己的好感」记在 {@code menu-data.yml}（按 UUID，重进服、重启都记得）。
 *
 * <p>用 Paper 的点击回调（{@link ClickEvent#callback}），不用 {@code /trigger} 计分板：
 * {@code /trigger} 会回显自己的成功/失败消息，而且用一次就自锁。回调由客户端直接回传
 * 一个自定义点击包，无指令、无计分板、无回显。来自 AstrBot 的<b>确认卡也走点击回调</b>。
 *
 * <p>传送、展示与<b>赠送</b>共用冷却闸门（{@code menu-teleport-cooldown}）——
 * 后两个是全服广播，连点会刷屏。赠送先私聊确认（写明送什么、给谁），点「确认赠送」才动东西；
 * 对方不用确认，背包满了掉在他脚边。
 *
 * <p>按钮有三种音效（2026-12-28，{@code menu-sound-click / success / fail}）：点按钮「咔」一声；办成了（传送成功、
 * 展示成功、送出去了、末影箱打开、确认卡办成了）有成功音；没办成（太频繁、对方已下线、手上没东西……、确认卡被拒）
 * 有失败音。取消赠送、确认卡的「取消」、隐藏 / 公开好感这类中性操作只有点击音。AstrBot 发来的确认卡也用这三个
 * （主类的 {@code cardSound}）。配置里填声音 ID 或 Paper 的大写名都行（见 {@link SoundId}），填空 = 不响；
 * 放音效要在玩家自己所在的线程上（Folia），所以交给玩家的调度器，最多晚一拍。
 */
final class MenuFlow {

    private static final PlainTextComponentSerializer PLAIN =
            PlainTextComponentSerializer.plainText();

    /** 菜单配置（{@code config.yml} 的 menu-* 键读进来的一组；键名与默认值同另两端）。 */
    static final class MenuConfig {
        boolean enable = true;
        List<String> triggers = List.of("菜单", "menu", "メニュー");
        String title = "✦ 菜单 ✦";
        String itemTeleportPlayer = "传送到玩家";
        String itemTeleportDeath = "传送到死亡点";
        String itemTeleportRespawn = "传送到重生点";
        String itemShowItem = "展示手上的物品";
        String itemGift = "赠送手上的物品";
        String itemTeam = TeamData.Text.DEFAULT_LABEL;
        String itemEnderChest = "末影箱";
        String itemWelfare = "功能与福利";
        boolean giftEnable = true;
        long cooldownSec = 3L;
        int playerPageSize = 8;   // 玩家列表每页几人；0 或负数 = 不分页
        boolean enderChestEnable = true;
        String itemAnvil = "领取免费铁砧";
        boolean anvilEnable = false;      // 整活项，默认关
        long anvilCooldownSec = 120L;
        boolean foodEnable = false;      // 免费福利（整活），默认关
        long foodCooldownSec = 120L;
        boolean bowEnable = false;
        long bowCooldownSec = 120L;
        boolean arrowEnable = false;
        long arrowCooldownSec = 120L;
        boolean weaponEnable = false;
        long weaponCooldownSec = 120L;
        /** 三种音效；null = 不响（load 时从配置解析）。 */
        Sound clickSound;
        Sound successSound;
        Sound failSound;
    }

    private static final String DEFAULT_TRIGGERS = "菜单,menu,メニュー";
    private static final String DEFAULT_TITLE = "✦ 菜单 ✦";
    private static final String DEFAULT_ITEM_TELEPORT_PLAYER = "传送到玩家";
    private static final String DEFAULT_ITEM_TELEPORT_DEATH = "传送到死亡点";
    private static final String DEFAULT_ITEM_TELEPORT_RESPAWN = "传送到重生点";
    private static final String DEFAULT_ITEM_SHOW_ITEM = "展示手上的物品";
    private static final String DEFAULT_ITEM_GIFT = "赠送手上的物品";
    private static final String DEFAULT_ITEM_TEAM = TeamData.Text.DEFAULT_LABEL;
    private static final String DEFAULT_ITEM_ENDER_CHEST = "末影箱";
    private static final String DEFAULT_ITEM_WELFARE = "功能与福利";
    private static final String DEFAULT_ITEM_ANVIL = "领取免费铁砧";
    private static final long DEFAULT_ANVIL_COOLDOWN = 120L;
    private static final long DEFAULT_WELFARE_COOLDOWN = 120L;
    /** 「功能与福利」页每行最多几个按钮（再多一行放不下）。 */
    private static final int WELFARE_PER_ROW = 3;
    /** 铁砧从头顶上方第几格掉下来；也是要检查「上面没有挡」的那一段高度（含落点那一格）。 */
    private static final int ANVIL_HEIGHT = 20;
    /**
     * 缓慢 IV 的时长（tick）：20 格落地要 1.5 秒多一点，这 1.5 秒罩住大半程；最后那一小段没罩住是**特意的**
     * —— 留一点时间给玩家反应（用户 2026-12-29），别「修」成 40。
     */
    private static final int ANVIL_SLOW_TICKS = 30;
    private static final String DEFAULT_SOUND_CLICK = "minecraft:ui.button.click";
    private static final String DEFAULT_SOUND_SUCCESS = "minecraft:entity.experience_orb.pickup";
    private static final String DEFAULT_SOUND_FAIL = "minecraft:block.vault.reject_rewarded_player";
    private static final int DEFAULT_PLAYER_PAGE_SIZE = 8;

    /**
     * 「功能与福利」里的免费福利（整活，默认关）。按钮名和悬停文字就是玩家看到的全部：发的是什么不剧透，
     * 领到了自己看。三端的文案逐字相同。发的东西按用户给的 give 指令原文记在 {@link Give} 里，由游戏自己解析。
     */
    enum Welfare {
        FOOD("免费食物", "点击领取免费食物",
                new Give("""
                        minecraft:fishing_rod[minecraft:item_model="minecraft:cooked_beef",minecraft:custom_name='{"text":"牛排","italic":false}',minecraft:lore=['{"text":"右键获取美味食物","italic":false,"color":"gray"}']]
                        """, 1),
                new Give("""
                        minecraft:rabbit_stew[food={nutrition:0,saturation:0.0,can_always_eat:true},consumable={consume_seconds:3.2,on_consume_effects:[{type:"minecraft:apply_effects",effects:[{id:"minecraft:hunger",duration:40,amplifier:255}]}]},max_stack_size=99]
                        """, 99)),
        BOW("免费弓", "点击领取免费弓",
                new Give("""
                        minecraft:flint_and_steel[minecraft:item_model="minecraft:bow",minecraft:custom_name='{"text":"引火弓","italic":false,"color":"gold"}',minecraft:lore=['{"text":"右键开火 · 小心走火","italic":false,"color":"red"}'],minecraft:max_damage=16]
                        """, 1)),
        ARROW("免费箭矢", "点击领取免费箭矢",
                new Give("""
                        minecraft:snowball[minecraft:item_model="minecraft:arrow",minecraft:item_name='"箭"',minecraft:max_stack_size=65]
                        """, 65)),
        WEAPON("免费武器", "点击领取免费武器",
                new Give("""
                        minecraft:wooden_hoe[item_model="minecraft:netherite_sword",custom_name={text:"「寂灭·地脉裁决」",color:"#FF3030",bold:true,italic:false},lore=[{text:"✦ 远古灾厄之刃 ✦",color:"#FF8C00",bold:true,italic:false},{text:"剑锋触土之时，地脉将回应你的挥斩",color:"#C084FC",italic:false},{text:"地脉轰鸣，群山低首",color:"gray",italic:true},{text:"◆ 未觉醒的禁忌力量",color:"#555555",italic:false}],attribute_modifiers=[{type:"minecraft:attack_damage",amount:0,operation:"add_value",id:"minecraft:base_attack_damage",slot:"mainhand",display:{type:"override",value:{text:" ∞ 攻击伤害",color:"dark_green"}}},{type:"minecraft:attack_speed",amount:-3.6,operation:"add_value",id:"minecraft:base_attack_speed",slot:"mainhand",display:{type:"hidden"}}],enchantment_glint_override=true,rarity="epic",custom_data={fake_sword:1b}]
                        """, 1));

        final String label;
        final String hover;
        /** 这一份福利里有哪几样（有的福利一次发两样）。 */
        final Give[] gives;

        Welfare(String label, String hover, Give... gives) {
            this.label = label;
            this.hover = hover;
            this.gives = gives;
        }
    }

    /** 一份福利里的一样东西：give 指令里物品那一段的原文 + 数量。原样交给游戏解析，和手敲指令发出来的一模一样。 */
    private record Give(String item, int count) {
    }

    private final MenuConfig cfg = new MenuConfig();

    /** 玩家 UUID → 上次动作毫秒时间戳。只在 global region 线程访问，无需并发容器。 */
    private final Map<UUID, Long> lastAction = new HashMap<>();

    /**
     * 玩家 UUID → 上次领铁砧成功时的毫秒时间戳。成功那一刻才记；退服不清（重进不能绕过冷却）。
     * 用并发容器：记的时刻在玩家自己所在的线程上（Folia），读的时刻在 global region 线程上。
     */
    private final Map<UUID, Long> lastAnvil = new ConcurrentHashMap<>();

    /** 福利 →（玩家 UUID → 上次领取成功时的毫秒时间戳）。成功那一刻才记；退服不清。并发容器的理由同 lastAnvil。 */
    private final Map<Welfare, Map<UUID, Long>> lastWelfare = new EnumMap<>(Welfare.class);

    /** 不想让别人在玩家列表里看到自己好感的玩家（UUID）。只在 global region 线程访问。 */
    private final Set<UUID> hiddenKarma = new HashSet<>();

    /** 存盘的版本号：每改一次隐藏名单加一。晚到的旧写靠它放弃，不让旧名单盖掉新的。 */
    private volatile int dataVersion;

    /** 主菜单「组队」按钮点了去哪。没接（功能关着、或 TeamFlow 没建）就不显示这个按钮。 */
    private Consumer<Player> teamOpener;

    /** 主类接上组队时非 null：这个玩家有没有队伍（有的话主菜单那颗按钮叫「我的队伍」）。 */
    private Predicate<Player> inTeam = p -> false;

    private final NetherLinkPlugin plugin;

    MenuFlow(NetherLinkPlugin plugin) {
        this.plugin = plugin;
    }

    /** 接上「组队」按钮：TeamFlow 建好后由主类调用，不调就不显示。 */
    void setTeamOpener(Consumer<Player> opener) {
        this.teamOpener = opener;
    }

    /** 接上「这个人有没有队伍」：主菜单的「组队」按钮在已经有队伍时叫「我的队伍」。不接就当谁都没有队伍。 */
    void setTeamProbe(Predicate<Player> probe) {
        this.inTeam = probe;
    }

    MenuConfig config() {
        return cfg;
    }

    /** 读 {@code menu-*} 键：缺项、空串、类型不对一律用默认值（与另两端口径一致）。 */
    void load(FileConfiguration c) {
        cfg.enable = c.getBoolean("menu-enable", true);
        cfg.triggers = parseTriggers(c.getString("menu-triggers", DEFAULT_TRIGGERS));
        cfg.title = text(c, "menu-title", DEFAULT_TITLE);
        cfg.itemTeleportPlayer = text(c, "menu-item-teleport-player", DEFAULT_ITEM_TELEPORT_PLAYER);
        cfg.itemTeleportDeath = text(c, "menu-item-teleport-death", DEFAULT_ITEM_TELEPORT_DEATH);
        cfg.itemTeleportRespawn = text(c, "menu-item-teleport-respawn", DEFAULT_ITEM_TELEPORT_RESPAWN);
        cfg.itemShowItem = text(c, "menu-item-show-item", DEFAULT_ITEM_SHOW_ITEM);
        cfg.giftEnable = c.getBoolean("menu-gift-enable", true);
        cfg.itemGift = text(c, "menu-item-gift", DEFAULT_ITEM_GIFT);
        cfg.itemTeam = text(c, "menu-item-team", DEFAULT_ITEM_TEAM);
        cfg.cooldownSec = c.getLong("menu-teleport-cooldown", 3L);
        cfg.playerPageSize = c.getInt("menu-player-page-size", DEFAULT_PLAYER_PAGE_SIZE);
        cfg.enderChestEnable = c.getBoolean("menu-ender-chest-enable", true);
        cfg.itemEnderChest = text(c, "menu-item-ender-chest", DEFAULT_ITEM_ENDER_CHEST);
        cfg.itemWelfare = text(c, "menu-item-welfare", DEFAULT_ITEM_WELFARE);
        cfg.clickSound = sound(c, "menu-sound-click", DEFAULT_SOUND_CLICK);
        cfg.successSound = sound(c, "menu-sound-success", DEFAULT_SOUND_SUCCESS);
        cfg.failSound = sound(c, "menu-sound-fail", DEFAULT_SOUND_FAIL);
        cfg.anvilEnable = c.getBoolean("menu-anvil-enable", false);
        cfg.itemAnvil = text(c, "menu-item-anvil", DEFAULT_ITEM_ANVIL);
        cfg.anvilCooldownSec = Math.max(0L, c.getLong("menu-anvil-cooldown", DEFAULT_ANVIL_COOLDOWN));
        cfg.foodEnable = c.getBoolean("menu-food-enable", false);
        cfg.foodCooldownSec = Math.max(0L, c.getLong("menu-food-cooldown", DEFAULT_WELFARE_COOLDOWN));
        cfg.bowEnable = c.getBoolean("menu-bow-enable", false);
        cfg.bowCooldownSec = Math.max(0L, c.getLong("menu-bow-cooldown", DEFAULT_WELFARE_COOLDOWN));
        cfg.arrowEnable = c.getBoolean("menu-arrow-enable", false);
        cfg.arrowCooldownSec = Math.max(0L, c.getLong("menu-arrow-cooldown", DEFAULT_WELFARE_COOLDOWN));
        cfg.weaponEnable = c.getBoolean("menu-weapon-enable", false);
        cfg.weaponCooldownSec = Math.max(0L, c.getLong("menu-weapon-cooldown", DEFAULT_WELFARE_COOLDOWN));
    }

    /** 读 {@code menu-data.yml}（隐藏了好感的名单）。没有这个文件、或它坏了，都当没人隐藏。 */
    void loadData() {
        hiddenKarma.clear();
        File file = dataFile();
        if (!file.isFile()) {
            return;
        }
        try {
            for (String s : YamlConfiguration.loadConfiguration(file).getStringList("hidden-karma")) {
                try {
                    hiddenKarma.add(UUID.fromString(s));
                } catch (IllegalArgumentException ignored) {
                    // 坏了的条目跳过：一行都读不懂的名单不该拖垮整个菜单
                }
            }
        } catch (Exception e) {
            plugin.getLogger().warning("NetherLink: 读 menu-data.yml 失败（当作没人隐藏）: " + e.getMessage());
        }
    }

    /**
     * 把隐藏名单写回 {@code menu-data.yml}（按 UUID 排序，同一份名单每次写出来都一样）。
     *
     * <p>🔴 **写盘不占主线程**：名单在当前线程排好序，再交给异步调度器。
     * 异步线程之间不保证先后，所以带一个版本号（见 {@link #writeData}）。
     */
    private void saveData() {
        final List<String> out = new ArrayList<>();
        for (UUID id : new TreeSet<>(hiddenKarma)) {
            out.add(id.toString());
        }
        final int version = ++dataVersion;
        try {
            Bukkit.getAsyncScheduler().runNow(plugin, t -> writeData(out, version));
        } catch (RuntimeException e) {
            writeData(out, version);       // 调度不了（插件正在停用）就在当前线程写，总比丢了好
        }
    }

    /** 只在异步线程跑：把一份排好序的名单落盘。写之前发现自己已经过时就不写。 */
    private void writeData(List<String> out, int version) {
        try {
            if (version != dataVersion) {
                return;         // 已有更新的名单在排队或已写完，这份不要盖回去
            }
            YamlConfiguration y = new YamlConfiguration();
            y.set("hidden-karma", out);
            File file = dataFile();
            file.getParentFile().mkdirs();
            y.save(file);
        } catch (Exception e) {
            plugin.getLogger().warning("NetherLink: 写 menu-data.yml 失败（隐藏开关重启后会丢）: " + e.getMessage());
        }
    }

    private File dataFile() {
        return new File(plugin.getDataFolder(), "menu-data.yml");
    }

    private static String text(FileConfiguration c, String key, String def) {
        String v = c.getString(key, def);
        return v == null || v.isBlank() ? def : v;
    }

    /**
     * 读一个音效键：填空 = 不响（null）；认不出的、或注册表里没有的声音安静地用默认值
     * （Fabric / NeoForge 端的 MenuFlow.soundOrDefault 同一口径）。
     * 声音 ID（{@code minecraft:ui.button.click}）和 Paper 的大写名（{@code UI_BUTTON_CLICK}）都认，见 {@link SoundId}。
     */
    private static Sound sound(FileConfiguration c, String key, String def) {
        String id = SoundId.normalize(c.getString(key, def));    // 缺项、类型不对 → 默认值
        Sound s = id == null ? null : resolveSound(id);
        return id == null || (s == null && !id.isEmpty()) ? resolveSound(def) : s;    // 认得出但注册表里没有的也用默认值
    }

    /**
     * 规范化之后的一个音效（见 {@link SoundId#normalize}）→ 注册表里的声音：空 = 不响；没有这个声音返回 null。
     *
     * <p>{@code Sound.valueOf} 在 Paper 26.3 里被标成待删除，可按大写名找声音只有它（{@code getKey} / {@code key}
     * 也一样被标了）；哪天它真被删了，编译就过不去，到时候再换。
     */
    @SuppressWarnings("removal")
    static Sound resolveSound(String id) {
        if (id.isEmpty()) {
            return null;
        }
        int colon = id.indexOf(':');
        if (colon < 0) {
            try {
                return Sound.valueOf(id);        // Paper 的大写名；没有这个名字会抛 IllegalArgumentException
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
        NamespacedKey key;
        try {
            key = new NamespacedKey(id.substring(0, colon), id.substring(colon + 1));
        } catch (Exception e) {
            return null;                        // 命名空间 / 路径不合法
        }
        return Registry.SOUND_EVENT.get(key);
    }

    private static List<String> parseTriggers(String raw) {
        List<String> list = new ArrayList<>();
        for (String m : raw.split(",")) {
            if (!m.isBlank()) {
                list.add(m.strip());
            }
        }
        return list;
    }

    /** 这条聊天是不是菜单触发词（整条相等；英文不区分大小写，中文不受影响）。 */
    boolean isTrigger(String plain) {
        if (!cfg.enable || plain == null) {
            return false;
        }
        String text = plain.strip();
        for (String trigger : cfg.triggers) {
            if (trigger.equalsIgnoreCase(text)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 触发菜单：私聊主菜单（global region 线程）。一共四行：表头、三个传送并排、「组队」（有队伍时是「我的队伍」）
     * 和「功能与福利」、好感行。
     */
    void openMainMenu(Player player) {
        try {
            player.sendMessage(menuHeader(cfg.title, NamedTextColor.GOLD));
            // 传送三项并排：两个五字按钮加一个六字按钮，默认聊天宽度放得下
            player.sendMessage(Component.text()
                    .append(Component.text(" "))
                    .append(menuButton(cfg.itemTeleportPlayer, NamedTextColor.AQUA,
                            teleportPlayerHover(player), p -> sendPlayerMenu(p, 1, false)))
                    .append(Component.text(" "))
                    .append(menuButton(cfg.itemTeleportDeath, NamedTextColor.LIGHT_PURPLE,
                            deathHover(player), this::teleportToDeath))
                    .append(Component.text(" "))
                    .append(menuButton(cfg.itemTeleportRespawn, NamedTextColor.GREEN,
                            respawnHover(player), this::teleportToRespawn))
                    .build());
            TextComponent.Builder row = Component.text().append(Component.text(" "));
            if (teamOpener != null) {
                // 「组队」只是入口，点进去的全在 TeamFlow；已经有队伍的人这颗按钮叫「我的队伍」，点了直接进队伍面板
                boolean mine = inTeam.test(player);
                row.append(menuButton(mine ? TeamData.Text.MY_TEAM : cfg.itemTeam, NamedTextColor.BLUE,
                                Component.text(mine ? TeamData.Text.H_MY_TEAM_BUTTON : TeamData.Text.H_TEAM_BUTTON),
                                teamOpener))
                        .append(Component.text("  "));
            }
            row.append(menuButton(cfg.itemWelfare, NamedTextColor.YELLOW,
                    Component.text("末影箱、展示与赠送、免费福利"), this::openWelfareMenu));
            player.sendMessage(row.build());
            sendKarmaLine(player);
        } catch (Exception e) {
            plugin.getLogger().warning("NetherLink: 发送菜单失败（" + player.getName() + "）: " + e);
        }
    }

    /**
     * 「功能与福利」页：末影箱、展示、赠送在一块儿，开了的免费福利跟在后面，每行 {@value #WELFARE_PER_ROW} 个按钮。
     * 福利按钮的悬停只有一句「点击领取……」：发的是什么不剧透（彩蛋），领到了自己看。
     */
    private void openWelfareMenu(Player player) {
        try {
            player.sendMessage(menuHeader(cfg.itemWelfare, NamedTextColor.YELLOW));
            List<Component> items = new ArrayList<>();
            if (cfg.enderChestEnable) {
                // 末影箱：打开的就是原版那个界面，里面是自己的东西
                items.add(menuButton(cfg.itemEnderChest, NamedTextColor.DARK_PURPLE,
                        Component.text("打开自己的末影箱"), this::openEnderChest));
            }
            items.add(menuButton(cfg.itemShowItem, NamedTextColor.YELLOW,
                    Component.text("把手上的物品展示给全服"), this::showHeldItem));
            if (cfg.giftEnable) {
                items.add(menuButton(cfg.itemGift, NamedTextColor.YELLOW,
                        Component.text("把手上的整组物品送给在线的玩家，对方不用确认"),
                        p -> sendPlayerMenu(p, 1, true)));
            }
            for (Welfare w : Welfare.values()) {
                if (welfareEnabled(w)) {
                    items.add(menuButton(w.label, NamedTextColor.GREEN,
                            Component.text(w.hover), p -> giveWelfare(p, w)));
                }
            }
            if (cfg.anvilEnable) {
                // 整活：天上掉铁砧。默认关着，想要的服务器自己打开
                items.add(menuButton(cfg.itemAnvil, NamedTextColor.GREEN,
                        Component.text("点击派送铁砧"), this::dropAnvil));
            }
            for (int i = 0; i < items.size(); i += WELFARE_PER_ROW) {
                TextComponent.Builder line = Component.text().append(Component.text(" "));
                for (Component item : items.subList(i, Math.min(items.size(), i + WELFARE_PER_ROW))) {
                    line.append(item).append(Component.text(" "));
                }
                player.sendMessage(line.build());
            }
            player.sendMessage(Component.text()
                    .append(Component.text(" "))
                    .append(menuButton("返回", NamedTextColor.RED, Component.text("回到主菜单"), this::openMainMenu))
                    .build());
        } catch (Exception e) {
            plugin.getLogger().warning("NetherLink: 发送「功能与福利」失败（" + player.getName() + "）: " + e);
        }
    }

    /** 主菜单最后一行：自己的好感（没连上 AstrBot 就说查不了，连着但还没推来就直说）+ 隐藏 / 公开开关。 */
    private void sendKarmaLine(Player player) {
        Integer karma = plugin.karmaOf(player.getName());
        boolean hidden = hiddenKarma.contains(player.getUniqueId());
        player.sendMessage(Component.text()
                .append(Component.text("  你的好感：", NamedTextColor.GRAY))
                .append(karma == null
                        ? Component.text(plugin.connectedToAstrBot()
                                ? "还没同步，连上 AstrBot 后会更新" : "未连接服务器无法查询",
                                NamedTextColor.DARK_GRAY)
                        : Component.text(String.valueOf(karma), karmaColor(karma)))
                .append(Component.text("   "))
                .append(menuButton(hidden ? "公开我的好感" : "隐藏我的好感", NamedTextColor.GRAY,
                        Component.text(hidden ? "点一下：别人在玩家列表里就能看到你的好感"
                                : "点一下：别人在玩家列表里就看不到你的好感"),
                        this::toggleKarmaHidden))
                .build());
    }

    /** 切换「别人能不能在玩家列表里看到我的好感」，存盘后只重发好感那一行（开关和那句提示都在那一行里）。 */
    private void toggleKarmaHidden(Player player) {
        UUID id = player.getUniqueId();
        boolean hidden = !hiddenKarma.contains(id);
        if (hidden) {
            hiddenKarma.add(id);
        } else {
            hiddenKarma.remove(id);
        }
        saveData();
        player.sendMessage(Component.text(hidden
                ? "已隐藏：别人在玩家列表里看不到你的好感。"
                : "已公开：别人在玩家列表里能看到你的好感。", NamedTextColor.GRAY));
        sendKarmaLine(player);
    }

    /** 打开自己的末影箱：就是原版末影箱那个界面，里面是这个玩家自己的东西。 */
    private void openEnderChest(Player player) {
        // 开界面要在玩家自己所在的线程上做（Folia；点击回调在 global region 线程上）
        player.getScheduler().run(plugin, task -> {
            try {
                player.openInventory(player.getEnderChest());
                playSuccess(player);
            } catch (Exception e) {
                plugin.getLogger().warning("NetherLink: 打开末影箱失败（" + player.getName() + "）: " + e);
                sendFail(player, Component.text("末影箱没能打开，请稍后再试。", NamedTextColor.RED));
            }
        }, null);
    }

    /**
     * 整活：领一个「免费」铁砧 —— 在头顶上方 {@value #ANVIL_HEIGHT} 格放一个铁砧方块，原版的重力会自己让它掉下来
     * （落到地上就是一个真的铁砧）。头顶那一段有一格挡着、或者落点高出世界顶，就「投递不可达」；冷却单独记
     * （{@code menu-anvil-cooldown}），成功那一刻才起算，退服不清。顺手给 1.5 秒缓慢 IV（不显示粒子与图标），
     * 罩住落下的大半程；最后一点时间特意留给玩家反应（见 {@link #ANVIL_SLOW_TICKS}）。
     */
    private void dropAnvil(Player player) {
        long wait = anvilCooldownLeft(player);
        if (wait > 0) {
            sendFail(player, Component.text("铁砧还在路上，请 " + wait + " 秒后再来。", NamedTextColor.RED));
            return;
        }
        // 查方块、放方块、上效果都要在玩家自己所在的线程上做（Folia；点击回调在 global region 线程上）
        player.getScheduler().run(plugin, task -> {
            try {
                if (!skyIsClear(player)) {
                    sendFail(player, Component.text("投递服务不可达，请移动至开阔地带尝试。", NamedTextColor.RED));
                    return;
                }
                Location base = player.getLocation();
                World world = player.getWorld();
                // 落点：头顶上方第 ANVIL_HEIGHT 格。放的是真的铁砧方块，接下来交给原版重力：它自己会变成下落方块掉下来
                world.getBlockAt(base.getBlockX(), base.getBlockY() + ANVIL_HEIGHT, base.getBlockZ()).setType(Material.ANVIL);
                player.addPotionEffect(new PotionEffect(
                        PotionEffectType.SLOWNESS, ANVIL_SLOW_TICKS, 3, false, false, false));
                lastAnvil.put(player.getUniqueId(), System.currentTimeMillis());
                player.sendMessage(Component.text("铁砧领取成功，注意查收。", NamedTextColor.GREEN));
                playSuccess(player);
            } catch (Exception e) {
                plugin.getLogger().warning("NetherLink: 扔铁砧失败（" + player.getName() + "）: " + e);
                sendFail(player, Component.text("铁砧没能扔下来，请稍后再试。", NamedTextColor.RED));
            }
        }, null);
    }

    /** 头顶上方 {@value #ANVIL_HEIGHT} 格是不是都能穿过去（空气、水、岩浆……），并且落点那一格得在世界顶之内。 */
    private static boolean skyIsClear(Player player) {
        Location base = player.getLocation();
        World world = player.getWorld();
        int x = base.getBlockX();
        int z = base.getBlockZ();
        int headY = base.getBlockY() + 1;                      // 头所在的那一格（脚的上一格）
        int topY = headY + ANVIL_HEIGHT - 1;                   // 落点那一格
        if (topY > world.getMaxHeight() - 1) {
            return false;                                      // 落点在世界顶之外，方块放不上去
        }
        for (int y = headY; y <= topY; y++) {
            Block block = world.getBlockAt(x, y, z);
            if (!block.isPassable()) {
                return false;
            }
        }
        return true;
    }

    /** 还要等几秒才能再领（向上取整）；0 = 现在就能。冷却 0 或负数 = 不设冷却。 */
    private long anvilCooldownLeft(Player player) {
        if (cfg.anvilCooldownSec <= 0) {
            return 0L;
        }
        Long last = lastAnvil.get(player.getUniqueId());
        if (last == null) {
            return 0L;
        }
        long left = cfg.anvilCooldownSec * 1000L - (System.currentTimeMillis() - last);
        return left <= 0 ? 0L : (left + 999) / 1000;
    }

    private boolean welfareEnabled(Welfare w) {
        return switch (w) {
            case FOOD -> cfg.foodEnable;
            case BOW -> cfg.bowEnable;
            case ARROW -> cfg.arrowEnable;
            case WEAPON -> cfg.weaponEnable;
        };
    }

    private long welfareCooldownSec(Welfare w) {
        return switch (w) {
            case FOOD -> cfg.foodCooldownSec;
            case BOW -> cfg.bowCooldownSec;
            case ARROW -> cfg.arrowCooldownSec;
            case WEAPON -> cfg.weaponCooldownSec;
        };
    }

    /**
     * 领一份免费福利：先看自己的冷却，再把东西放进背包（满了掉在脚边）；成功那一刻才记冷却，退服不清。
     * 发的是什么这里不写 —— 玩家领到自己看。
     */
    private void giveWelfare(Player player, Welfare w) {
        long wait = welfareCooldownLeft(player, w);
        if (wait > 0) {
            sendFail(player, Component.text(w.label + " 刚领过，请 " + wait + " 秒后再来。", NamedTextColor.RED));
            return;
        }
        // 动背包要在玩家自己所在的线程上做（Folia；点击回调在 global region 线程上）
        player.getScheduler().run(plugin, task -> {
            try {
                List<ItemStack> drops = new ArrayList<>();
                for (ItemStack stack : welfareStacks(w)) {
                    drops.addAll(player.getInventory().addItem(stack).values());
                }
                for (ItemStack drop : drops) {
                    player.getWorld().dropItemNaturally(player.getLocation(), drop);
                }
                lastWelfare.computeIfAbsent(w, k -> new ConcurrentHashMap<>())
                        .put(player.getUniqueId(), System.currentTimeMillis());
                player.sendMessage(Component.text(drops.isEmpty() ? "领取成功，注意查收。" : "背包满了，掉在了脚边，注意查收。",
                        NamedTextColor.GREEN));
                playSuccess(player);
            } catch (Exception e) {
                plugin.getLogger().warning("NetherLink: 发放福利失败（" + player.getName() + "）: " + e);
                sendFail(player, Component.text("没能发放，请稍后再试。", NamedTextColor.RED));
            }
        }, null);
    }

    /** 还要等几秒才能再领这份福利（向上取整）；0 = 现在就能。冷却 0 或负数 = 不设冷却。 */
    private long welfareCooldownLeft(Player player, Welfare w) {
        long cooldown = welfareCooldownSec(w);
        if (cooldown <= 0) {
            return 0L;
        }
        Map<UUID, Long> last = lastWelfare.get(w);
        Long at = last == null ? null : last.get(player.getUniqueId());
        if (at == null) {
            return 0L;
        }
        long left = cooldown * 1000L - (System.currentTimeMillis() - at);
        return left <= 0 ? 0L : (left + 999) / 1000;
    }

    /**
     * 一份福利里有哪几样：用户给的 give 指令原文（{@link Give}），交给游戏自己的解析器 —— 和手敲 /give 发出来的一模一样。
     * 解析不了会抛 IllegalArgumentException，由 giveWelfare 统一说「没能发放」。
     */
    private static List<ItemStack> welfareStacks(Welfare w) {
        List<ItemStack> out = new ArrayList<>();
        for (Give g : w.gives) {
            ItemStack stack = Bukkit.getItemFactory().createItemStack(g.item().strip());
            stack.setAmount(g.count());
            out.add(stack);
        }
        return out;
    }

    /**
     * 重生点 = 死了会复活的地方：设过床 / 重生锚就是那儿；没设过就是主世界的世界出生点（原版重生也是这样）。
     * 所在维度没加载就当不可用（返回 null）。
     *
     * <p>用 {@code getPotentialRespawnLocation()} 而不是 {@code getRespawnLocation()}：26.3 的 Paper API 里后者的
     * 默认实现调用的是一个没在接口里声明的方法（{@code getRespawnLocation(boolean)}），前者虽然标了弃用但一直在。
     */
    private Location respawnTarget(Player player) {
        Location loc = player.getPotentialRespawnLocation();
        if (loc != null) {
            return loc.getWorld() == null ? null : loc;
        }
        List<World> worlds = Bukkit.getWorlds();
        return worlds.isEmpty() ? null : worlds.get(0).getSpawnLocation();
    }

    /** 「传送重生点」的悬停：重生点的维度与坐标；没设过床 / 重生锚就写明是世界出生点。 */
    private Component respawnHover(Player player) {
        if (player.getPotentialRespawnLocation() == null) {
            return Component.text("未设置床或重生锚，将传送到世界出生点");
        }
        Location loc = respawnTarget(player);
        if (loc == null) {
            return Component.text("传送到重生点（所在世界已不可用）");
        }
        return Component.text("传送到重生点：" + loc.getWorld().getKey() + " "
                + loc.getBlockX() + " " + loc.getBlockY() + " " + loc.getBlockZ());
    }

    /** 传送到重生点（死了会复活的地方）。与另两个传送一样过共用冷却、成功才全服播报。 */
    private void teleportToRespawn(Player player) {
        Location dest = respawnTarget(player);
        if (dest == null) {
            sendFail(player, Component.text("重生点所在世界已不可用。", NamedTextColor.RED));
            return;
        }
        if (!cooldownOk(player)) {
            sendFail(player, Component.text("传送太频繁，请稍候。", NamedTextColor.RED));
            return;
        }
        teleportAndAnnounce(player, dest, Component.text()
                .append(Component.text(player.getName(), NamedTextColor.AQUA))
                .append(Component.text(" 已传送到重生点", NamedTextColor.YELLOW))
                .build());
    }

    /** 没办成的提示：一句话 + 失败音（取消赠送、隐藏 / 公开好感这类中性操作不走这里）。 */
    private void sendFail(Player player, Component line) {
        playFail(player);
        player.sendMessage(line);
    }

    /** 点按钮、成功、失败三种音效（配置里填空的不响）。队伍菜单和 AstrBot 的确认卡也用这三个。 */
    void playClick(Player player) {
        playSound(player, cfg.clickSound);
    }

    void playSuccess(Player player) {
        playSound(player, cfg.successSound);
    }

    void playFail(Player player) {
        playSound(player, cfg.failSound);
    }

    /** 给这个玩家放一个音效：要在玩家自己所在的线程上放（Folia），所以交给它的调度器，最多晚一拍。 */
    private void playSound(Player player, Sound sound) {
        if (sound == null) {
            return;
        }
        player.getScheduler().run(plugin, task ->
                player.playSound(player.getLocation(), sound, SoundCategory.PLAYERS, 1.0f, 1.0f), null);
    }

    /**
     * 表头一行：标题在正中，两边各一串 ✦（用户要求，2026-12-27：标题不许顶在最左边）。
     * 两边星星一样多，标题长短只决定整行多长，不决定它偏不偏。
     */
    private static Component menuHeader(String title, NamedTextColor color) {
        return Component.text()
                .append(menuRule())
                .append(Component.text(" "))
                .append(Component.text(title, color, TextDecoration.BOLD))
                .append(Component.text(" "))
                .append(menuRule())
                .build();
    }

    /** 表头两侧的星星（各 8 个，合起来仍是 16 个）。 */
    private static Component menuRule() {
        return Component.text("✦✦✦✦✦✦✦✦", NamedTextColor.DARK_GRAY);
    }

    /** 带点击回调的按钮，悬停显示一段文字。 */
    private Component menuButton(String label, NamedTextColor color, Component hover,
                                 Consumer<Player> action) {
        return menuButton(label, color, HoverEvent.showText(hover), action);
    }

    /** 同上，但悬停事件由调用方给 —— 玩家列表用 show_entity，赠送确认用 show_item。 */
    private Component menuButton(String label, NamedTextColor color, HoverEvent<?> hover,
                                 Consumer<Player> action) {
        return Component.text()
                .append(Component.text("[ " + label + " ]").decorate(TextDecoration.BOLD))
                .color(color)
                .hoverEvent(hover)
                .clickEvent(ClickEvent.callback((Audience audience) -> {
                    if (!(audience instanceof Player clicker)) {
                        return;
                    }
                    playClick(clicker);
                    // 回调不保证在主线程（Paper 从网络包处理时调）⇒ 切到 global region 线程
                    Bukkit.getGlobalRegionScheduler().execute(plugin, () -> action.accept(clicker));
                }, opts -> opts
                        .uses(ClickCallback.UNLIMITED_USES)
                        .lifetime(Duration.ofHours(1))))
                .build();
    }

    /** 「传送到玩家」的悬停：带上现在有几个人可以传。 */
    private Component teleportPlayerHover(Player player) {
        int n = menuTargets(player).size();
        return Component.text(n > 0 ? "其他在线玩家 " + n + " 人，点击选择传送目标"
                : "当前没有其他在线玩家");
    }

    /** 「传送到死亡点」的悬停：死亡点的维度与坐标；没有记录就直说。 */
    private Component deathHover(Player player) {
        Location loc = player.getLastDeathLocation();
        if (loc == null) {
            return Component.text("暂无死亡点记录");
        }
        World world = loc.getWorld();
        if (world == null) {
            return Component.text("传送到上次死亡位置（所在世界已不可用）");
        }
        return Component.text("传送到上次死亡位置：" + world.getKey() + " "
                + loc.getBlockX() + " " + loc.getBlockY() + " " + loc.getBlockZ());
    }

    /** 在线的其他玩家（按名字排序）。每次调用重查 —— 名单随玩家进出在变。 */
    private List<Player> menuTargets(Player viewer) {
        List<Player> list = new ArrayList<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (!p.getUniqueId().equals(viewer.getUniqueId())) {
                list.add(p);
            }
        }
        list.sort(Comparator.comparing(Player::getName));
        return list;
    }

    /** 每页人数；0 或负数 = 不分页。 */
    private int pageSize() {
        return cfg.playerPageSize > 0 ? cfg.playerPageSize : Integer.MAX_VALUE;
    }

    private static int pageCount(int total, int size) {
        return total <= 0 ? 1 : (total - 1) / size + 1;
    }

    /**
     * 第二层：列出在线玩家（分页，每项一个按钮）+ 翻页与返回。
     *
     * @param gift 从「赠送手上的物品」进来的：点谁就是要把手上的东西送给谁（先私聊确认）
     */
    private void sendPlayerMenu(Player player, int page, boolean gift) {
        try {
            List<Player> targets = menuTargets(player);
            int total = targets.size();
            int size = pageSize();
            int pages = pageCount(total, size);
            int current = Math.min(Math.max(1, page), pages);
            player.sendMessage(menuHeader(gift ? cfg.itemGift : cfg.itemTeleportPlayer,
                    NamedTextColor.AQUA));
            if (total == 0) {
                player.sendMessage(Component.text("  当前没有其他在线玩家。", NamedTextColor.GRAY));
            } else {
                StringBuilder info = new StringBuilder("  ");
                if (size != Integer.MAX_VALUE) {
                    info.append("第 ").append(current).append('/').append(pages).append(" 页 · ");
                }
                info.append("共 ").append(total).append(" 人在线");
                if (gift) {
                    ItemStack held = player.getInventory().getItemInMainHand();
                    // 手上没东西也让看名单（点了会提示），但先说清楚现在送不出什么
                    info.append(held == null || held.getType().isAir()
                            ? " · 你手上没有东西" : " · 将送出 " + itemText(held));
                }
                player.sendMessage(Component.text(info.toString(), NamedTextColor.GRAY));
                int from = (current - 1) * size;
                int to = (int) Math.min((long) total, (long) from + size);
                for (Player target : targets.subList(from, to)) {
                    // 把目标名字捕获进闭包，不编码序号 —— 序号会因玩家进出而错位，
                    // 名字才是身份。执行时按名字重新查。
                    final String name = target.getName();
                    player.sendMessage(Component.text()
                            .append(Component.text(" "))
                            .append(menuButton(name, NamedTextColor.GREEN, entityHover(target, name),
                                    p -> {
                                        if (gift) {
                                            askGift(p, name, current);
                                        } else {
                                            teleportToPlayerByName(p, name, current);
                                        }
                                    }))
                            .append(karmaSuffix(target))
                            .build());
                }
            }
            TextComponent.Builder nav = Component.text().append(Component.text(" "));
            if (total > 0 && current > 1) {
                nav.append(menuButton("上一页", NamedTextColor.AQUA, Component.text("看上一页"),
                                p -> sendPlayerMenu(p, current - 1, gift)))
                        .append(Component.text(" "));
            }
            if (total > 0 && current < pages) {
                nav.append(menuButton("下一页", NamedTextColor.AQUA, Component.text("看下一页"),
                                p -> sendPlayerMenu(p, current + 1, gift)))
                        .append(Component.text(" "));
            }
            nav.append(menuButton("返回", NamedTextColor.RED, Component.text("回到主菜单"),
                    this::openMainMenu));
            player.sendMessage(nav);
        } catch (Exception e) {
            plugin.getLogger().warning("NetherLink: 发送玩家列表失败（" + player.getName() + "）: " + e);
        }
    }

    /** 玩家行的悬停：显示那个玩家实体本身（与物品栏里悬停玩家一致）。 */
    private static HoverEvent<?> entityHover(Player target, String name) {
        return HoverEvent.showEntity(Key.key("minecraft:player"), target.getUniqueId(),
                Component.text(name));
    }

    /** 玩家行后面的好感：AstrBot 还没说过就什么都不显示；本人隐藏了就写明。 */
    private Component karmaSuffix(Player target) {
        if (hiddenKarma.contains(target.getUniqueId())) {
            return Component.text("  已隐藏好感", NamedTextColor.DARK_GRAY);
        }
        Integer karma = plugin.karmaOf(target.getName());
        return karma == null ? Component.empty()
                : Component.text("  好感 " + karma, karmaColor(karma));
    }

    /** 好感的颜色：不负是绿的，负了是红的。 */
    private static NamedTextColor karmaColor(int karma) {
        return karma >= 0 ? NamedTextColor.GREEN : NamedTextColor.RED;
    }

    /** 冷却检查。返回 true = 这次点击可以执行。 */
    private boolean cooldownOk(Player player) {
        if (cfg.cooldownSec <= 0) {
            return true;
        }
        long now = System.currentTimeMillis();
        Long last = lastAction.get(player.getUniqueId());
        if (last != null && now - last < cfg.cooldownSec * 1000L) {
            return false;
        }
        lastAction.put(player.getUniqueId(), now);
        return true;
    }

    /** 一组物品在聊天里的写法：`⌜名字⌝ ×数量`。名字：改过名用它自己的，没改过用物品 ID 的短名。 */
    private static String itemText(ItemStack stack) {
        String name = stack.hasData(DataComponentTypes.CUSTOM_NAME)
                ? PLAIN.serialize(stack.getData(DataComponentTypes.CUSTOM_NAME))
                : "";
        if (name.isEmpty()) {
            name = stack.getType().getKey().getKey();
        }
        return "⌜" + name + "⌝ ×" + stack.getAmount();
    }

    /** 悬停用的那一件：`show_item.count` 上限 99，超了整条消息发不出去 ⇒ 夹到 99。 */
    private static HoverEvent<?> itemHover(ItemStack stack) {
        ItemStack shown = stack.clone();
        shown.setAmount(Math.max(1, Math.min(stack.getAmount(), 99)));
        return shown.asHoverEvent();
    }

    /** 展示手上的物品给全服（带悬停详情）。过冷却闸门（全服广播，连点=刷屏）。 */
    private void showHeldItem(Player player) {
        if (!cooldownOk(player)) {
            sendFail(player, Component.text("展示太频繁，请稍候。", NamedTextColor.RED));
            return;
        }
        ItemStack held = player.getInventory().getItemInMainHand();
        if (held == null || held.getType().isAir()) {
            sendFail(player, Component.text("你手上没有东西。", NamedTextColor.GRAY));
            return;
        }
        Component head = Component.text()
                .append(Component.text("⌜" + player.getName() + "⌟ ", NamedTextColor.GOLD))
                .append(Component.text("展示了一件物品  ", NamedTextColor.WHITE))
                .build();
        Component body = Component.text(itemText(held), NamedTextColor.AQUA)
                .hoverEvent(itemHover(held));
        plugin.getServer().broadcast(head.append(body));
        playSuccess(player);
    }

    /**
     * 赠送第二层：在名单里点了某个人 → 私聊确认（东西还没动）。
     *
     * <p>把此刻手上那一组克隆下来：点「确认赠送」时手上的东西必须还是它（类型、组件、数量都一样），
     * 变了就不送 —— 名单翻了几页的工夫，玩家可能已经换了手上的东西。
     */
    private void askGift(Player player, String targetName, int page) {
        Player target = Bukkit.getPlayerExact(targetName);
        if (target == null || !target.isOnline()) {
            sendFail(player, Component.text(targetName + " 已不在线。", NamedTextColor.RED));
            sendPlayerMenu(player, page, true);   // 名单变了，顺手重开一页
            return;
        }
        ItemStack held = player.getInventory().getItemInMainHand();
        if (held == null || held.getType().isAir()) {
            sendFail(player, Component.text("你手上没有东西。", NamedTextColor.GRAY));
            return;
        }
        final ItemStack captured = held.clone();
        player.sendMessage(Component.text()
                .append(Component.text("把 ", NamedTextColor.GRAY))
                .append(Component.text(itemText(captured), NamedTextColor.AQUA)
                        .hoverEvent(itemHover(captured)))
                .append(Component.text(" 送给 ", NamedTextColor.GRAY))
                .append(Component.text(targetName, NamedTextColor.GREEN))
                .append(Component.text("？", NamedTextColor.GRAY))
                .build());
        player.sendMessage(Component.text()
                .append(Component.text(" "))
                .append(menuButton("确认赠送", NamedTextColor.YELLOW, itemHover(captured),
                        p -> giveHeldTo(p, targetName, captured)))
                .append(Component.text("    "))
                .append(menuButton("取消", NamedTextColor.GRAY, Component.text("东西不会动"),
                        p -> p.sendMessage(Component.text("已取消，东西没有动。", NamedTextColor.GRAY))))
                .build());
    }

    /**
     * 赠送确认：把确认时看到的那一组从手上转到对方背包，全服播报。对方不用确认。
     *
     * <p>任何一步没成（对方下线、手上的东西变了、冷却中）都**什么都不动**并如实私聊。
     */
    private void giveHeldTo(Player player, String targetName, ItemStack captured) {
        Player target = Bukkit.getPlayerExact(targetName);
        if (target == null || !target.isOnline()) {
            sendFail(player, Component.text(targetName + " 已不在线。", NamedTextColor.RED));
            return;
        }
        ItemStack held = player.getInventory().getItemInMainHand();
        // isSimilar 只比类型与组件；数量另比：手上的不能比确认时看到的还少
        if (held == null || held.getType().isAir() || !held.isSimilar(captured)
                || held.getAmount() < captured.getAmount()) {
            sendFail(player, Component.text("你手上的东西变了，没有送出。", NamedTextColor.RED));
            return;
        }
        if (!cooldownOk(player)) {
            sendFail(player, Component.text("赠送太频繁，请稍候。", NamedTextColor.RED));
            return;
        }
        int n = captured.getAmount();
        held.setAmount(held.getAmount() - n);
        player.getInventory().setItemInMainHand(held.getAmount() <= 0 ? null : held);
        ItemStack gift = captured.clone();
        gift.setAmount(n);
        // 对方背包满了就掉在他脚边 —— 与 /give 的行为一致，不算失败
        for (ItemStack drop : target.getInventory().addItem(gift).values()) {
            target.getWorld().dropItemNaturally(target.getLocation(), drop);
        }
        plugin.getServer().broadcast(Component.text()
                .append(Component.text("⌜" + player.getName() + "⌟ ", NamedTextColor.GOLD))
                .append(Component.text("把 ", NamedTextColor.WHITE))
                .append(Component.text(itemText(gift), NamedTextColor.AQUA).hoverEvent(itemHover(gift)))
                .append(Component.text(" 送给了 ", NamedTextColor.WHITE))
                .append(Component.text("⌜" + target.getName() + "⌟", NamedTextColor.GOLD))
                .build());
        playSuccess(player);
    }

    /** 成功播报：「玩家 已传送到 目标」（名字 Aqua，中间那句话 Yellow）。 */
    private void announceTeleport(Player player, String targetName) {
        plugin.getServer().broadcast(Component.text()
                .append(Component.text(player.getName(), NamedTextColor.AQUA))
                .append(Component.text(" 已传送到 ", NamedTextColor.YELLOW))
                .append(Component.text(targetName, NamedTextColor.AQUA))
                .build());
    }

    /** 传送失败：退冷却（没传成不罚玩家等），如实告知。 */
    private void teleportFailed(Player player) {
        lastAction.remove(player.getUniqueId());
        sendFail(player, Component.text(
                "传送没有成功（目标位置加载不出来，或被传送规则拦下）。", NamedTextColor.RED));
    }

    /**
     * 传送并如实播报：成功才广播，失败私聊告知。
     *
     * <p>必须等 {@code teleportAsync} 的结果 —— 被别的插件取消、目标区块加载不出来都会
     * 返回 false，不等就广播等于撒谎。回调不保证在主线程 ⇒ 切回 global region 再发消息。
     */
    private void teleportAndAnnounce(Player player, Location dest, Component successLine) {
        player.teleportAsync(dest, PlayerTeleportEvent.TeleportCause.PLUGIN)
                .thenAccept(ok -> Bukkit.getGlobalRegionScheduler().execute(plugin, () -> {
                    if (Boolean.TRUE.equals(ok)) {
                        plugin.getServer().broadcast(successLine);
                        playSuccess(player);
                    } else {
                        teleportFailed(player);
                    }
                }))
                .exceptionally(ex -> {
                    Bukkit.getGlobalRegionScheduler().execute(plugin, () -> {
                        plugin.getLogger().warning("NetherLink: 菜单传送出错（" + player.getName() + "）: " + ex);
                        teleportFailed(player);
                    });
                    return null;
                });
    }

    /** 传送到某玩家（按名字重查；查不到 = 已下线，顺手重开当前页）。 */
    private void teleportToPlayerByName(Player player, String targetName, int page) {
        Player target = Bukkit.getPlayerExact(targetName);
        if (target == null || !target.isOnline()) {
            sendFail(player, Component.text(targetName + " 已不在线。", NamedTextColor.RED));
            sendPlayerMenu(player, page, false);   // 名单变了，顺手重开一页
            return;
        }
        if (target.getUniqueId().equals(player.getUniqueId())) {
            return;
        }
        if (!cooldownOk(player)) {
            sendFail(player, Component.text("传送太频繁，请稍候。", NamedTextColor.RED));
            return;
        }
        teleportAndAnnounce(player, target.getLocation(), Component.text()
                .append(Component.text(player.getName(), NamedTextColor.AQUA))
                .append(Component.text(" 已传送到 ", NamedTextColor.YELLOW))
                .append(Component.text(target.getName(), NamedTextColor.AQUA))
                .build());
    }

    /**
     * 传送到上次死亡点。
     *
     * <p>坐标读 {@link Player#getLastDeathLocation()} —— 不给死亡事件加坐标，那会把玩家
     * 位置流进推群模板与 AI 上下文。{@code Location} 的 world 可能为 null（那份维度没被
     * 加载），所以按世界名重新解析。
     */
    private void teleportToDeath(Player player) {
        Location loc = player.getLastDeathLocation();
        // 「没有死亡点记录」只私聊 —— 这是私事
        if (loc == null) {
            sendFail(player, Component.text("没有死亡点记录。", NamedTextColor.RED));
            return;
        }
        World world = loc.getWorld();
        World resolved = world == null ? null : Bukkit.getWorld(world.getName());
        if (resolved == null) {
            sendFail(player, Component.text("死亡点所在世界已不可用。", NamedTextColor.RED));
            return;
        }
        if (!cooldownOk(player)) {
            sendFail(player, Component.text("传送太频繁，请稍候。", NamedTextColor.RED));
            return;
        }
        Location dest = new Location(resolved, loc.getX(), loc.getY(), loc.getZ(),
                loc.getYaw(), loc.getPitch());
        teleportAndAnnounce(player, dest, Component.text()
                .append(Component.text(player.getName(), NamedTextColor.AQUA))
                .append(Component.text(" 已传送到死亡点", NamedTextColor.YELLOW))
                .build());
    }

    /** 玩家退出时清冷却记录。 */
    void onQuit(Player player) {
        lastAction.remove(player.getUniqueId());
    }

    /** 插件停用时清空。 */
    void clear() {
        lastAction.clear();
        lastAnvil.clear();
        lastWelfare.clear();
    }
}
