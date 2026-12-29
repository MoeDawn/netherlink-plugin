package dev.eyf.netherlink;

import java.io.File;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.event.ClickCallback;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.AreaEffectCloud;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;

/**
 * 组队的界面与接线（Paper 端）。规则与文案在 {@link TeamData}（三端逐字相同），这里只管怎么画、怎么接：
 *
 * <ul>
 *   <li>聊天按钮：Paper 的点击回调（与 {@link MenuFlow} 同一套写法），回调里切 global region 线程；</li>
 *   <li>创建 / 改名字：原版 26.x 的对话框（{@link Dialog}；1.21.6 以下的客户端不认），输入框的值从回调里取；</li>
 *   <li>名字上色：把队伍镜像到主记分板的原版队伍（{@code nl_<队伍id>}）。数据在 {@code team-data.yml}，
 *       记分板只是镜像 —— 启动时重建、开关关掉或插件停用时撤掉；</li>
 *   <li>队内 PVP：伤害事件里问 {@link #blocksPvp}，该拦就由调用方取消这次伤害；</li>
 *   <li>存盘：当前线程把数据整理好交给异步调度器，带版本号（见 {@link #writeData}），主线程不碰磁盘。</li>
 * </ul>
 *
 * <p>Folia 上菜单动作都在 global region 线程，伤害事件在实体所在的 region 线程 ——
 * 后者只读 {@link #view}（不可变）和并发容器，不碰 {@link #data}。
 */
final class TeamFlow {

    /** 组队配置（{@code config.yml} 的 team-* 键读进来的一组；键名与默认值同另两端）。 */
    static final class TeamConfig {
        boolean enable = true;
        int maxSize = TeamData.DEFAULT_MAX_SIZE;
        int maxTeams = TeamData.DEFAULT_MAX_TEAMS;
        boolean pvpDefault = TeamData.DEFAULT_PVP_DEFAULT;
        boolean nameColor = true;
        String defaultName = TeamData.DEFAULT_NAME;
        int pageSize = 8;       // 队伍列表、邀请名单每页几条；0 或负数 = 不分页
    }

    /** 镜像到主记分板时，原版队伍的名字前缀（只认领这个前缀的，别的插件建的不碰）。 */
    private static final String VANILLA_PREFIX = "nl_";
    /** 打了队友的人多久内不重复收到提醒。 */
    private static final long NOTICE_INTERVAL_MS = 3000L;

    private final TeamConfig cfg = new TeamConfig();
    private final TeamData data = new TeamData();

    /** 伤害事件只读这一份（见 {@link TeamData#snapshot}）；每次改动后整份换掉。 */
    private volatile Map<UUID, TeamData.View> view = Map.of();

    /** 攻击者上一次收到「打不到队友」提醒的时刻。伤害事件在 region 线程上，要用并发容器。 */
    private final Map<UUID, Long> lastNotice = new ConcurrentHashMap<>();

    /** 存盘的版本号：每改一次数据加一。晚到的旧写靠它放弃，不让旧数据盖掉新的。 */
    private volatile int dataVersion;

    private final NetherLinkPlugin plugin;
    private Consumer<Player> mainMenu = p -> {
    };
    /** 「组队」两个字：就是主菜单那个按钮的配置值，由主类交进来（默认值见 TeamData.Text）。 */
    private String label = TeamData.Text.DEFAULT_LABEL;
    /** 三种音效（都是 MenuFlow 的）：点按钮、办成了、没办成。主类接上；没接就不响。 */
    private Consumer<Player> clickSound = p -> {
    };
    private Consumer<Player> successSound = p -> {
    };
    private Consumer<Player> failSound = p -> {
    };

    TeamFlow(NetherLinkPlugin plugin) {
        this.plugin = plugin;
    }

    TeamConfig config() {
        return cfg;
    }

    boolean enabled() {
        return cfg.enable;
    }

    /** 这个人现在有没有队伍（主菜单据此决定那颗按钮叫「组队」还是「我的队伍」）。 */
    boolean hasTeam(Player player) {
        return data.teamOf(player.getUniqueId()) != null;
    }

    /** 「返回」去哪（主菜单）。 */
    void setMainMenu(Consumer<Player> opener) {
        this.mainMenu = opener;
    }

    /** 主菜单上那个按钮叫什么，这一页的抬头也叫什么。 */
    void setLabel(String label) {
        if (label != null && !label.isBlank()) {
            this.label = label;
        }
    }

    /** 接上菜单的三种音效。 */
    void setSounds(Consumer<Player> click, Consumer<Player> success, Consumer<Player> fail) {
        this.clickSound = click;
        this.successSound = success;
        this.failSound = fail;
    }

    /** 读 {@code team-*} 键：缺项、类型不对一律用默认值（与另两端口径一致）。 */
    void load(FileConfiguration c) {
        cfg.enable = c.getBoolean("team-enable", true);
        cfg.maxSize = c.getInt("team-max-size", TeamData.DEFAULT_MAX_SIZE);
        cfg.maxTeams = c.getInt("team-max-teams", TeamData.DEFAULT_MAX_TEAMS);
        cfg.pvpDefault = c.getBoolean("team-pvp-default", TeamData.DEFAULT_PVP_DEFAULT);
        cfg.nameColor = c.getBoolean("team-name-color", true);
        String dn = c.getString("team-default-name", TeamData.DEFAULT_NAME);
        cfg.defaultName = dn == null || dn.isBlank() ? TeamData.DEFAULT_NAME : dn;
        cfg.pageSize = c.getInt("menu-player-page-size", 8);
        applyLimits();
    }

    private void applyLimits() {
        data.limits.maxSize = cfg.maxSize;
        data.limits.maxTeams = cfg.maxTeams;
        data.limits.pvpDefault = cfg.pvpDefault;
        data.limits.defaultName = cfg.defaultName;
    }

    // ------------------------------------------------------------------
    // 存盘
    // ------------------------------------------------------------------

    /** 读 {@code team-data.yml}。没有这个文件、或它坏了，都当没有队伍。 */
    void loadData() {
        File file = dataFile();
        if (file.isFile()) {
            try {
                data.load(new LinkedHashMap<>(YamlConfiguration.loadConfiguration(file).getValues(false)));
            } catch (Exception e) {
                warn("读 team-data.yml 失败（当作没有队伍）: " + e.getMessage());
            }
        }
        refresh();
    }

    /**
     * 把队伍写回 {@code team-data.yml}。
     *
     * <p>🔴 **写盘不占主线程**：数据在当前线程整理成普通 Map / List，再交给异步调度器。
     * 异步线程之间不保证先后，所以带一个版本号（见 {@link #writeData}）。
     */
    private void saveData() {
        final Object teams = data.toMap().get("teams");
        final int version = ++dataVersion;
        try {
            Bukkit.getAsyncScheduler().runNow(plugin, t -> writeData(teams, version));
        } catch (RuntimeException e) {
            writeData(teams, version);  // 调度不了（插件正在停用）就在当前线程写，总比丢了好
        }
    }

    /** 只在异步线程跑：把一份整理好的数据落盘。写之前发现自己已经过时就不写。 */
    private void writeData(Object teams, int version) {
        try {
            if (version != dataVersion) {
                return;         // 已有更新的数据在排队或已写完，这份不要盖回去
            }
            YamlConfiguration y = new YamlConfiguration();
            y.set("version", 1);
            y.set("teams", teams);
            File file = dataFile();
            file.getParentFile().mkdirs();
            y.save(file);
        } catch (Exception e) {
            warn("写 team-data.yml 失败（重启后会退回上一次存盘的队伍）: " + e.getMessage());
        }
    }

    private File dataFile() {
        return new File(plugin.getDataFolder(), "team-data.yml");
    }

    // ------------------------------------------------------------------
    // 入口
    // ------------------------------------------------------------------

    /** 主菜单的「组队」按钮：没有队伍 → 队伍列表（点队名看成员，能加的直接加）；有队伍 → 队伍面板。 */
    void openTeamMenu(Player player) {
        if (!cfg.enable) {
            return;
        }
        try {
            if (data.touch(player.getUniqueId(), player.getName())) {
                saveData();
            }
            if (data.teamOf(player.getUniqueId()) == null) {
                sendTeamList(player, 1);
            } else {
                sendPanel(player);
            }
        } catch (Exception e) {
            warn("发送组队菜单失败（" + player.getName() + "）: " + e);
        }
    }

    /**
     * 没有队伍时的那一页：全部队伍一页页列出来，队名可点（点开看成员）；能加的后面标「允许加入」，
     * 满了 / 关闭的标「无法加入」（原因在悬停里）。最下面是「创建队伍」。
     */
    private void sendTeamList(Player player, int page) {
        try {
            List<TeamData.Team> all = data.list();
            int size = pageSize();
            int pages = pageCount(all.size(), size);
            int current = Math.min(Math.max(1, page), pages);
            player.sendMessage(header(label, NamedTextColor.BLUE));
            if (all.isEmpty()) {
                player.sendMessage(gray(TeamData.Text.noTeamsYet()));
            } else {
                player.sendMessage(gray(TeamData.Text.teamListLine(
                        size == Integer.MAX_VALUE ? null : current, pages, all.size())));
                int from = (current - 1) * size;
                int to = (int) Math.min((long) all.size(), (long) from + size);
                for (TeamData.Team t : all.subList(from, to)) {
                    // 把队伍 id 捕获进闭包：点了再按 id 重查，队伍没了会如实说
                    final String id = t.id;
                    boolean canJoin = data.canJoin(t);
                    player.sendMessage(Component.text()
                            .append(button(TeamData.Text.DOT + t.name, teamColor(t),
                                    Component.text(TeamData.Text.hTeamEntry(t.joinOpen, data.isFull(t))),
                                    p -> sendTeamDetail(p, id)))
                            .append(Component.text(canJoin ? TeamData.Text.JOIN_ABLE : TeamData.Text.JOIN_BLOCKED,
                                    canJoin ? NamedTextColor.GREEN : NamedTextColor.DARK_GRAY))
                            .build());
                }
            }
            boolean canCreate = cfg.maxTeams <= 0 || all.size() < cfg.maxTeams;
            if (canCreate) {
                player.sendMessage(Component.text()
                        .append(Component.text(" "))
                        .append(button(TeamData.Text.CREATE, NamedTextColor.GREEN,
                                Component.text(TeamData.Text.H_CREATE), this::showCreateDialog))
                        .build());
            } else {
                player.sendMessage(Component.text(TeamData.Text.teamLimitLine(cfg.maxTeams), NamedTextColor.DARK_GRAY));
            }
            nav(player, all.isEmpty() ? 0 : current, pages, TeamData.Text.H_BACK_MAIN,
                    p -> sendTeamList(p, current - 1), p -> sendTeamList(p, current + 1), mainMenu);
        } catch (Exception e) {
            warn("发送队伍列表失败（" + player.getName() + "）: " + e);
        }
    }

    /**
     * 点了列表里的一个队名：看这支队伍的成员和职位；能加就给「加入队伍」。队伍没了、或者自己已经有队伍了
     * （点了旧按钮），回到队伍列表。
     */
    private void sendTeamDetail(Player player, String teamId) {
        TeamData.Team t = data.team(teamId);
        if (t == null || data.teamOf(player.getUniqueId()) != null) {
            sendTeamList(player, 1);
            return;
        }
        TextColor color = teamColor(t);
        player.sendMessage(header(TeamData.Text.DOT + t.name, color));
        player.sendMessage(gray(TeamData.Text.panelStatus(t, cfg.maxSize)));
        for (UUID m : t.members) {
            player.sendMessage(memberRow(t, m, color));
        }
        boolean canJoin = data.canJoin(t);
        player.sendMessage(Component.text()
                .append(Component.text(" "))
                .append(canJoin
                        ? button(TeamData.Text.JOIN, NamedTextColor.GREEN, Component.text(TeamData.Text.H_JOIN),
                                p -> doJoin(p, teamId))
                        : Component.text(TeamData.Text.cannotJoin(t.joinOpen), NamedTextColor.DARK_GRAY))
                .build());
        player.sendMessage(Component.text()
                .append(Component.text(" "))
                .append(button(TeamData.Text.BACK, NamedTextColor.GRAY,
                        Component.text(TeamData.Text.H_BACK_LIST), p -> sendTeamList(p, 1)))
                .build());
    }

    /** 成员一行：职位标记 + 名字（队伍颜色）+「（队长）」「（管理员）」「（离线）」。队伍面板和队伍详情共用。 */
    private Component memberRow(TeamData.Team t, UUID m, TextColor color) {
        TeamData.Role r = TeamData.roleIn(t, m);
        Player online = Bukkit.getPlayer(m);
        return Component.text()
                .append(Component.text(TeamData.Text.memberMark(r),
                        r == TeamData.Role.MEMBER ? NamedTextColor.GRAY : NamedTextColor.GOLD))
                .append(Component.text(data.nameOf(m), color))
                .append(gray(TeamData.Text.memberSuffix(r, online != null && online.isOnline())))
                .build();
    }


    private void doJoin(Player player, String teamId) {
        TeamData.Result r = data.join(player.getUniqueId(), player.getName(), teamId);
        after(player, r);
    }

    /** 队伍面板：抬头是队伍名（队伍颜色），状态一行、成员每人一行，下面按身份给按钮。 */
    private void sendPanel(Player player) {
        TeamData.Team t = data.teamOf(player.getUniqueId());
        if (t == null) {
            sendTeamList(player, 1);
            return;
        }
        TeamData.Role me = TeamData.roleIn(t, player.getUniqueId());
        TextColor color = teamColor(t);
        player.sendMessage(header(t.name, color));
        player.sendMessage(gray(TeamData.Text.panelStatus(t, cfg.maxSize)));
        for (UUID m : t.members) {
            player.sendMessage(memberRow(t, m, color));
        }
        if (me == TeamData.Role.LEADER || me == TeamData.Role.ADMIN) {
            player.sendMessage(Component.text()
                    .append(Component.text(" "))
                    .append(button(TeamData.Text.pvpButton(t.pvp), NamedTextColor.YELLOW,
                            Component.text(TeamData.Text.hPvp(t.pvp)), p -> toggle(p, false)))
                    .append(Component.text("  "))
                    .append(button(TeamData.Text.joinButton(t.joinOpen), NamedTextColor.YELLOW,
                            Component.text(TeamData.Text.hJoinOpen(t.joinOpen)), p -> toggle(p, true)))
                    .append(Component.text("  "))
                    .append(button(TeamData.Text.KICK, NamedTextColor.YELLOW,
                            Component.text(TeamData.Text.H_KICK), p -> sendPicker(p, TeamData.Picker.KICK)))
                    .build());
        }
        player.sendMessage(Component.text()
                .append(Component.text(" "))
                .append(button(TeamData.Text.INVITE, NamedTextColor.AQUA,
                        Component.text(TeamData.Text.H_INVITE), p -> sendInvitePicker(p, 1)))
                .build());
        if (me == TeamData.Role.LEADER) {
            player.sendMessage(Component.text()
                    .append(Component.text(" "))
                    .append(button(TeamData.Text.TRANSFER, NamedTextColor.AQUA,
                            Component.text(TeamData.Text.H_TRANSFER), p -> sendPicker(p, TeamData.Picker.TRANSFER)))
                    .append(Component.text("  "))
                    .append(button(TeamData.Text.RENAME, NamedTextColor.AQUA,
                            Component.text(TeamData.Text.H_RENAME), this::showRenameDialog))
                    .append(Component.text("  "))
                    .append(button(TeamData.Text.RECOLOR, NamedTextColor.AQUA,
                            Component.text(TeamData.Text.H_RECOLOR), this::showRecolorDialog))
                    .build());
            player.sendMessage(Component.text()
                    .append(Component.text(" "))
                    .append(button(TeamData.Text.PROMOTE, NamedTextColor.AQUA,
                            Component.text(TeamData.Text.H_PROMOTE), p -> sendPicker(p, TeamData.Picker.PROMOTE)))
                    .append(Component.text("  "))
                    .append(button(TeamData.Text.DEMOTE, NamedTextColor.GRAY,
                            Component.text(TeamData.Text.H_DEMOTE), p -> sendPicker(p, TeamData.Picker.DEMOTE)))
                    .build());
            player.sendMessage(Component.text(TeamData.Text.leaderLeave(), NamedTextColor.DARK_GRAY));
            player.sendMessage(Component.text()
                    .append(Component.text(" "))
                    .append(button(TeamData.Text.DISBAND, NamedTextColor.RED,
                            Component.text(TeamData.Text.H_DISBAND), this::askDisband))
                    .build());
        } else {
            player.sendMessage(Component.text()
                    .append(Component.text(" "))
                    .append(button(TeamData.Text.LEAVE, NamedTextColor.GRAY,
                            Component.text(TeamData.Text.H_LEAVE), this::doLeave))
                    .build());
        }
        player.sendMessage(Component.text()
                .append(Component.text(" "))
                .append(button(TeamData.Text.BACK, NamedTextColor.GRAY,
                        Component.text(TeamData.Text.H_BACK_MAIN), mainMenu))
                .build());
    }

    /** 开关队内 PVP（join = false）或开放 / 关闭加入（join = true）：按现在状态取反。 */
    private void toggle(Player player, boolean join) {
        TeamData.Team t = data.teamOf(player.getUniqueId());
        if (t == null) {
            sendTeamList(player, 1);
            return;
        }
        TeamData.Result r = join
                ? data.setJoinOpen(player.getUniqueId(), !t.joinOpen)
                : data.setPvp(player.getUniqueId(), !t.pvp);
        after(player, r);
    }

    private void doLeave(Player player) {
        after(player, data.leave(player.getUniqueId()));
    }

    private void askDisband(Player player) {
        TeamData.Team t = data.teamOf(player.getUniqueId());
        if (t == null) {
            sendTeamList(player, 1);
            return;
        }
        sendConfirm(player, TeamData.Text.confirmDisband(t.name), TeamData.Text.YES_DISBAND, NamedTextColor.RED,
                p -> after(p, data.disband(p.getUniqueId())));
    }

    /** 成员名单：移出 / 转让 / 任命 / 取消管理员共用，列谁由 TeamData 按各操作的规则定。 */
    private void sendPicker(Player player, TeamData.Picker kind) {
        TeamData.Team t = data.teamOf(player.getUniqueId());
        if (t == null) {
            sendTeamList(player, 1);
            return;
        }
        List<UUID> targets = data.pickerTargets(player.getUniqueId(), kind);
        player.sendMessage(header(TeamData.Text.pickerTitle(kind), NamedTextColor.AQUA));
        if (targets.isEmpty()) {
            player.sendMessage(gray(TeamData.Text.noMembers()));
        } else {
            player.sendMessage(gray(TeamData.Text.pickMember()));
            TextColor color = teamColor(t);
            for (UUID target : targets) {
                player.sendMessage(Component.text()
                        .append(Component.text(" "))
                        .append(button(data.nameOf(target), color,
                                Component.text(TeamData.Text.H_PICK), p -> onPick(p, kind, target)))
                        .append(gray(TeamData.Text.memberSuffix(TeamData.roleIn(t, target), isOnline(target))))
                        .build());
            }
        }
        player.sendMessage(Component.text()
                .append(Component.text(" "))
                .append(button(TeamData.Text.BACK, NamedTextColor.GRAY,
                        Component.text(TeamData.Text.H_BACK_PANEL), this::sendPanel))
                .build());
    }

    /** 点了名单里的一个人：移出、转让先确认（会改变别人的身份），任免管理员直接生效。 */
    private void onPick(Player player, TeamData.Picker kind, UUID target) {
        switch (kind) {
            case KICK -> sendConfirm(player, TeamData.Text.confirmKick(data.nameOf(target)),
                    TeamData.Text.YES_KICK, NamedTextColor.RED,
                    p -> after(p, data.kick(p.getUniqueId(), target)));
            case TRANSFER -> sendConfirm(player, TeamData.Text.confirmTransfer(data.nameOf(target)),
                    TeamData.Text.YES_TRANSFER, NamedTextColor.YELLOW,
                    p -> after(p, data.transfer(p.getUniqueId(), target)));
            case PROMOTE -> after(player, data.promote(player.getUniqueId(), target));
            default -> after(player, data.demote(player.getUniqueId(), target));
        }
    }

    /** 确认卡：一句话 + [ 确认 ] [ 取消 ]。取消什么都不动，回到队伍面板。 */
    private void sendConfirm(Player player, String text, String yesLabel, TextColor yesColor,
                             Consumer<Player> yes) {
        player.sendMessage(gray("  " + text));
        player.sendMessage(Component.text()
                .append(Component.text(" "))
                .append(button(yesLabel, yesColor, Component.text(TeamData.Text.H_YES), yes))
                .append(Component.text("    "))
                .append(button(TeamData.Text.CANCEL, NamedTextColor.GRAY, Component.text(TeamData.Text.H_CANCEL),
                        p -> {
                            p.sendMessage(gray(TeamData.Text.CANCELLED));
                            sendPanel(p);
                        }))
                .build());
    }

    // ------------------------------------------------------------------
    // 邀请
    // ------------------------------------------------------------------

    /** 邀请名单：在线、没有队伍、且还没被本队邀请的玩家。 */
    private void sendInvitePicker(Player player, int page) {
        TeamData.Team t = data.teamOf(player.getUniqueId());
        if (t == null) {
            sendTeamList(player, 1);
            return;
        }
        try {
            long now = System.currentTimeMillis();
            List<Player> targets = new ArrayList<>();
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (p.getUniqueId().equals(player.getUniqueId())
                        || data.teamOf(p.getUniqueId()) != null
                        || data.hasInvite(p.getUniqueId(), t.id, now)) {
                    continue;
                }
                targets.add(p);
            }
            targets.sort(Comparator.comparing(Player::getName));
            int size = pageSize();
            int pages = pageCount(targets.size(), size);
            int current = Math.min(Math.max(1, page), pages);
            player.sendMessage(header(TeamData.Text.INVITE, NamedTextColor.AQUA));
            if (targets.isEmpty()) {
                player.sendMessage(gray(TeamData.Text.noInvitees()));
            } else {
                player.sendMessage(gray(TeamData.Text.listLine(
                        size == Integer.MAX_VALUE ? null : current, pages, targets.size(),
                        TeamData.Text.UNIT_INVITEES)));
                int from = (current - 1) * size;
                int to = (int) Math.min((long) targets.size(), (long) from + size);
                for (Player target : targets.subList(from, to)) {
                    final String name = target.getName();     // 目标按名字捕获，执行时重查
                    player.sendMessage(Component.text()
                            .append(Component.text(" "))
                            .append(button(TeamData.Text.INVITE_BUTTON, NamedTextColor.GREEN,
                                    Component.text(TeamData.Text.H_INVITE_ONE), p -> doInvite(p, name)))
                            .append(Component.text(" "))
                            .append(Component.text(name, NamedTextColor.GREEN))
                            .build());
                }
            }
            final int cur = current;
            nav(player, targets.isEmpty() ? 0 : cur, pages, TeamData.Text.H_BACK_PANEL,
                    p -> sendInvitePicker(p, cur - 1), p -> sendInvitePicker(p, cur + 1), this::sendPanel);
        } catch (Exception e) {
            warn("发送邀请名单失败（" + player.getName() + "）: " + e);
        }
    }

    private void doInvite(Player player, String targetName) {
        Player target = Bukkit.getPlayerExact(targetName);
        if (target == null || !target.isOnline()) {
            sendFail(player, red(TeamData.Text.gone(targetName)));
            return;
        }
        TeamData.Result r = data.invite(player.getUniqueId(), target.getUniqueId(), target.getName(),
                System.currentTimeMillis());
        deliver(player, r);
        TeamData.Team t = data.teamOf(player.getUniqueId());
        if (r.ok && t != null) {
            sendInvitation(target, player.getName(), t);
        }
    }

    /** 给被邀请的人两张按钮：同意 / 拒绝。队伍 id 封进闭包，过期或队伍没了点了会如实说。 */
    private void sendInvitation(Player target, String inviterName, TeamData.Team t) {
        target.sendMessage(Component.text()
                .append(Component.text(inviterName, NamedTextColor.GREEN))
                .append(gray(TeamData.Text.INVITE_HEAD))
                .append(Component.text(t.name, teamColor(t)))
                .append(gray(TeamData.Text.INVITE_TAIL))
                .build());
        final String id = t.id;
        target.sendMessage(Component.text()
                .append(Component.text(" "))
                .append(button(TeamData.Text.ACCEPT, NamedTextColor.GREEN,
                        Component.text(TeamData.Text.H_ACCEPT), p -> doAccept(p, id)))
                .append(Component.text("  "))
                .append(button(TeamData.Text.DECLINE, NamedTextColor.GRAY,
                        Component.text(TeamData.Text.H_DECLINE), p -> doDecline(p, id)))
                .build());
    }

    private void doAccept(Player player, String teamId) {
        after(player, data.accept(player.getUniqueId(), player.getName(), teamId,
                System.currentTimeMillis()));
    }

    private void doDecline(Player player, String teamId) {
        deliver(player, data.decline(player.getUniqueId(), player.getName(), teamId,
                System.currentTimeMillis()));
    }

    // ------------------------------------------------------------------
    // 对话框（创建 / 改名字 / 改颜色）
    // ------------------------------------------------------------------

    /**
     * 「创建队伍」对话框：一个输入框（预填默认名字）+ 十六个颜色按钮（4×4）+ 取消。点哪个颜色就用输入框里的名字建队。
     * 回调不保证在主线程 ⇒ 切 global region；玩家按 UUID 重查。
     */
    private void showCreateDialog(Player player) {
        final UUID id = player.getUniqueId();
        List<ActionButton> actions = new ArrayList<>();
        for (TeamData.TeamColor color : TeamData.TeamColor.values()) {
            actions.add(colorButton(color, (raw) -> onCreate(id, color.key, raw)));
        }
        player.showDialog(dialog(TeamData.Text.CREATE, TeamData.Text.D_CREATE_BODY, cfg.defaultName, actions));
    }

    /** 「改队伍名字」对话框：输入框预填现在的名字，[ 确定 ] 生效。 */
    private void showRenameDialog(Player player) {
        TeamData.Team t = data.teamOf(player.getUniqueId());
        if (t == null) {
            sendTeamList(player, 1);
            return;
        }
        final UUID id = player.getUniqueId();
        List<ActionButton> actions = new ArrayList<>();
        actions.add(ActionButton.builder(Component.text(TeamData.Text.CONFIRM, NamedTextColor.GREEN))
                .action(DialogAction.customClick((response, audience) -> {
                    String raw = response.getText(TeamData.Text.DIALOG_NAME_KEY);
                    Bukkit.getGlobalRegionScheduler().execute(plugin, () -> onRename(id, raw));
                }, ClickCallback.Options.builder().uses(1).lifetime(Duration.ofMinutes(2)).build()))
                .build());
        player.showDialog(dialog(TeamData.Text.RENAME, TeamData.Text.D_RENAME_BODY, t.name, actions));
    }

    /** 「改队伍颜色」对话框：十六个颜色按钮（4×4）+ 取消，没有输入框。 */
    private void showRecolorDialog(Player player) {
        TeamData.Team t = data.teamOf(player.getUniqueId());
        if (t == null) {
            sendTeamList(player, 1);
            return;
        }
        final UUID id = player.getUniqueId();
        List<ActionButton> actions = new ArrayList<>();
        for (TeamData.TeamColor color : TeamData.TeamColor.values()) {
            actions.add(colorButton(color, raw -> onRecolor(id, color.key)));
        }
        Dialog d = Dialog.create(b -> b.empty()
                .base(DialogBase.builder(Component.text(TeamData.Text.RECOLOR, NamedTextColor.GOLD))
                        .canCloseWithEscape(true)
                        .body(List.of(DialogBody.plainMessage(
                                Component.text(TeamData.Text.D_RECOLOR_BODY, NamedTextColor.GRAY))))
                        .build())
                .type(DialogType.multiAction(actions, cancelButton(), TeamData.DIALOG_COLUMNS)));
        player.showDialog(d);
    }

    /** 一个颜色按钮：前面的色块是那个颜色、字是正常颜色（深色当字色看不清），点了带着输入框里的值回到服务端。 */
    private ActionButton colorButton(TeamData.TeamColor color, Consumer<String> onPicked) {
        return ActionButton.builder(Component.text(TeamData.COLOR_SWATCH, TextColor.color(color.rgb))
                .append(Component.text(color.label)))
                .action(DialogAction.customClick((response, audience) -> {
                    String raw = response.getText(TeamData.Text.DIALOG_NAME_KEY);
                    Bukkit.getGlobalRegionScheduler().execute(plugin, () -> onPicked.accept(raw));
                }, ClickCallback.Options.builder().uses(1).lifetime(Duration.ofMinutes(2)).build()))
                .build();
    }

    /** 带输入框的对话框（创建 / 改名字共用）：标题 + 一句说明 + 输入框 + 按钮四列 + 取消。 */
    private Dialog dialog(String title, String body, String initial, List<ActionButton> actions) {
        return Dialog.create(b -> b.empty()
                .base(DialogBase.builder(Component.text(title, NamedTextColor.GOLD))
                        .canCloseWithEscape(true)
                        .body(List.of(DialogBody.plainMessage(Component.text(body, NamedTextColor.GRAY))))
                        .inputs(List.of(DialogInput.text(TeamData.Text.DIALOG_NAME_KEY,
                                        Component.text(TeamData.Text.DIALOG_NAME_LABEL))
                                .maxLength(TeamData.NAME_MAX)
                                .initial(initial)
                                .build()))
                        .build())
                .type(DialogType.multiAction(actions, cancelButton(), TeamData.DIALOG_COLUMNS)));
    }

    /** 底部那个「取消」：不带动作，点了只关对话框。 */
    private static ActionButton cancelButton() {
        return ActionButton.builder(Component.text(TeamData.Text.CANCEL)).build();
    }

    private void onCreate(UUID id, String colorKey, String raw) {
        Player p = Bukkit.getPlayer(id);
        if (p == null || !p.isOnline() || !cfg.enable) {
            return;
        }
        String problem = TeamData.nameProblem(raw);
        if (problem != null) {
            sendFail(p, red(problem));
            showCreateDialog(p);        // 名字不行就让他再输一次，别的什么都不用重填
            return;
        }
        after(p, data.create(id, p.getName(), raw, colorKey));
    }

    private void onRename(UUID id, String raw) {
        Player p = Bukkit.getPlayer(id);
        if (p == null || !p.isOnline() || !cfg.enable) {
            return;
        }
        after(p, data.rename(id, raw));
    }

    private void onRecolor(UUID id, String colorKey) {
        Player p = Bukkit.getPlayer(id);
        if (p == null || !p.isOnline() || !cfg.enable) {
            return;
        }
        after(p, data.recolor(id, colorKey));
    }

    // ------------------------------------------------------------------
    // 结果投递
    // ------------------------------------------------------------------

    /** 一次操作做完：成了就刷新镜像与存盘、把该给的话发出去，再重开该开的那一页。 */
    private void after(Player actor, TeamData.Result r) {
        if (r.ok) {
            changed();
        }
        deliver(actor, r);
        if (!r.ok) {
            return;
        }
        if (data.teamOf(actor.getUniqueId()) == null) {
            sendTeamList(actor, 1);  // 退出、解散之后没有队伍了，回到队伍列表
        } else {
            sendPanel(actor);
        }
    }

    /** 操作者一句话；要单独通知的人一句话；其余在线队员一句通知（不重复发给前者）。 */
    private void deliver(Player actor, TeamData.Result r) {
        (r.ok ? successSound : failSound).accept(actor);
        actor.sendMessage(Component.text(r.message, r.ok ? NamedTextColor.GREEN : NamedTextColor.RED));
        if (r.to != null) {
            Player x = Bukkit.getPlayer(r.to);
            if (x != null && x.isOnline()) {
                x.sendMessage(Component.text(r.toMessage, NamedTextColor.YELLOW));
            }
        }
        if (r.inviter != null) {
            Player x = Bukkit.getPlayer(r.inviter);
            if (x != null && x.isOnline()) {
                x.sendMessage(Component.text(r.inviterMessage, NamedTextColor.YELLOW));
            }
        }
        if (r.notice != null) {
            for (UUID m : r.audience) {
                if (m.equals(r.to) || m.equals(r.inviter)) {
                    continue;
                }
                Player x = Bukkit.getPlayer(m);
                if (x != null && x.isOnline()) {
                    x.sendMessage(Component.text(r.notice, NamedTextColor.YELLOW));
                }
            }
        }
    }

    /** 数据变了：换掉给伤害事件看的那份视图、同步记分板镜像、安排存盘。 */
    private void changed() {
        view = data.snapshot();
        syncColors();
        saveData();
    }

    private void refresh() {
        view = data.snapshot();
        syncColors();
    }

    // ------------------------------------------------------------------
    // 队内 PVP
    // ------------------------------------------------------------------

    /** 伤害事件里问一句：是队员打队员、且队内 PVP 关着吗？是就由调用方取消这次伤害。 */
    boolean blocksPvp(EntityDamageByEntityEvent event) {
        if (!cfg.enable || !(event.getEntity() instanceof Player victim)) {
            return false;
        }
        Player attacker = attackerOf(event.getDamager());
        if (attacker == null || !TeamData.blocksPvp(view, victim.getUniqueId(), attacker.getUniqueId())) {
            return false;
        }
        noticeBlocked(attacker, victim.getName());
        return true;
    }

    /** 谁打的：本人、他射出的箭 / 三叉戟 / 药水、他扔的滞留药水留下的雾。都不是就返回 null。 */
    private static Player attackerOf(Entity damager) {
        if (damager instanceof Player p) {
            return p;
        }
        if (damager instanceof Projectile proj && proj.getShooter() instanceof Player p) {
            return p;
        }
        if (damager instanceof AreaEffectCloud cloud && cloud.getSource() instanceof Player p) {
            return p;
        }
        return null;
    }

    /** 提醒攻击者（隔一会儿才提醒第二次）；在攻击者自己的线程上发。 */
    private void noticeBlocked(Player attacker, String victimName) {
        long now = System.currentTimeMillis();
        Long last = lastNotice.get(attacker.getUniqueId());
        if (last != null && now - last < NOTICE_INTERVAL_MS) {
            return;
        }
        lastNotice.put(attacker.getUniqueId(), now);
        Component line = gray(TeamData.pvpBlockedNotice(victimName));
        try {
            attacker.getScheduler().run(plugin, task -> attacker.sendMessage(line), null);
        } catch (RuntimeException e) {
            attacker.sendMessage(line);
        }
    }

    // ------------------------------------------------------------------
    // 名字上色（原版队伍镜像）
    // ------------------------------------------------------------------

    /**
     * 把队伍同步到主记分板的原版队伍：数据是真相，记分板只是镜像。
     * 开关关着（或功能停用）就把我们建的 {@code nl_*} 全部撤掉。只认领这个前缀，别人的队伍不碰。
     *
     * <p>原版队伍的条目是<b>玩家名</b>：26.3 的 {@code Player.getScoreboardName()} 返回的就是游戏档案里的名字，
     * {@code Team.addEntry} 原样存（另两端同口径）。所以只镜像记着名字的成员；进服时原版自己会把人放回队伍。
     */
    private void syncColors() {
        Scoreboard sb = board();
        if (sb == null) {
            return;
        }
        if (!cfg.enable || !cfg.nameColor) {
            release(sb);
            return;
        }
        Set<String> wanted = new HashSet<>();
        for (TeamData.Team t : data.list()) {
            String name = VANILLA_PREFIX + t.id;
            wanted.add(name);
            Team v = sb.getTeam(name);
            if (v == null) {
                v = sb.registerNewTeam(name);
            }
            v.color(namedColor(t));
            v.setAllowFriendlyFire(t.pvp);
            Set<String> members = new HashSet<>();
            for (UUID m : t.members) {
                String n = t.names.get(m);        // 原版队伍的条目是玩家名，不是 UUID（见方法注释）
                if (n != null && !n.isBlank()) {
                    members.add(n);
                }
            }
            for (String e : new ArrayList<>(v.getEntries())) {
                if (!members.contains(e)) {
                    v.removeEntry(e);
                }
            }
            for (String e : members) {
                if (!v.hasEntry(e)) {
                    v.addEntry(e);
                }
            }
        }
        for (Team v : new ArrayList<>(sb.getTeams())) {
            if (v.getName().startsWith(VANILLA_PREFIX) && !wanted.contains(v.getName())) {
                v.unregister();            // 队伍没了（解散 / 读盘时被丢弃），镜像也撤掉
            }
        }
    }

    /** 队伍颜色 → 记分板认的那种（原版队伍只收这 16 种具名颜色，八种队伍颜色都在里面）。 */
    private static NamedTextColor namedColor(TeamData.Team t) {
        return switch (t.color()) {
            case RED -> NamedTextColor.RED;
            case GOLD -> NamedTextColor.GOLD;
            case YELLOW -> NamedTextColor.YELLOW;
            case GREEN -> NamedTextColor.GREEN;
            case AQUA -> NamedTextColor.AQUA;
            case BLUE -> NamedTextColor.BLUE;
            case LIGHT_PURPLE -> NamedTextColor.LIGHT_PURPLE;
            default -> NamedTextColor.WHITE;
        };
    }

    /** 撤掉我们建的全部原版队伍（成员的名字恢复原色）。 */
    private static void release(Scoreboard sb) {
        for (Team v : new ArrayList<>(sb.getTeams())) {
            if (v.getName().startsWith(VANILLA_PREFIX)) {
                v.unregister();
            }
        }
    }

    private Scoreboard board() {
        try {
            return Bukkit.getScoreboardManager().getMainScoreboard();
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 进出服 / 停用
    // ------------------------------------------------------------------

    /** 进服：记下现在的名字（面板上离线成员显示用；改过名也跟着变）。在 global region 线程上调用。 */
    void onJoin(Player player) {
        if (cfg.enable && data.touch(player.getUniqueId(), player.getName())) {
            changed();
        }
    }

    /** 退服：清掉他的提醒节流记录。 */
    void onQuit(Player player) {
        lastNotice.remove(player.getUniqueId());
    }

    /** 插件停用：撤掉记分板镜像（不留一服带颜色的名字），清内存。 */
    void clear() {
        Scoreboard sb = board();
        if (sb != null) {
            release(sb);
        }
        lastNotice.clear();
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    private boolean isOnline(UUID id) {
        Player p = Bukkit.getPlayer(id);
        return p != null && p.isOnline();
    }

    private int pageSize() {
        return cfg.pageSize > 0 ? cfg.pageSize : Integer.MAX_VALUE;
    }

    private static int pageCount(int total, int size) {
        return total <= 0 ? 1 : (total - 1) / size + 1;
    }

    private static TextColor teamColor(TeamData.Team t) {
        return TextColor.color(t.color().rgb);
    }

    /** 翻页与返回：翻不了的那一头不显示按钮。 */
    private void nav(Player player, int current, int pages, String backHover,
                     Consumer<Player> prev, Consumer<Player> next, Consumer<Player> back) {
        TextComponent.Builder nav = Component.text().append(Component.text(" "));
        if (current > 1) {
            nav.append(button(TeamData.Text.PREV, NamedTextColor.AQUA, Component.text(TeamData.Text.H_PREV), prev))
                    .append(Component.text(" "));
        }
        if (current > 0 && current < pages) {
            nav.append(button(TeamData.Text.NEXT, NamedTextColor.AQUA, Component.text(TeamData.Text.H_NEXT), next))
                    .append(Component.text(" "));
        }
        nav.append(button(TeamData.Text.BACK, NamedTextColor.GRAY, Component.text(backHover), back));
        player.sendMessage(nav.build());
    }

    private static Component header(String title, TextColor color) {
        return Component.text()
                .append(rule())
                .append(Component.text(" "))
                .append(Component.text(title, color, TextDecoration.BOLD))
                .append(Component.text(" "))
                .append(rule())
                .build();
    }

    private static Component rule() {
        return Component.text("✦✦✦✦✦✦✦✦", NamedTextColor.DARK_GRAY);
    }

    private static Component gray(String text) {
        return Component.text(text, NamedTextColor.GRAY);
    }

    private static Component red(String text) {
        return Component.text(text, NamedTextColor.RED);
    }

    /** 没办成的提示：一句话 + 失败音。 */
    private void sendFail(Player player, Component line) {
        failSound.accept(player);
        player.sendMessage(line);
    }

    /** 带点击回调的按钮，悬停显示一段文字（与 MenuFlow 的按钮同一套写法）。 */
    private Component button(String label, TextColor color, Component hover, Consumer<Player> action) {
        return Component.text()
                .append(Component.text("[ " + label + " ]").decorate(TextDecoration.BOLD))
                .color(color)
                .hoverEvent(HoverEvent.showText(hover))
                .clickEvent(ClickEvent.callback((Audience audience) -> {
                    if (!(audience instanceof Player clicker)) {
                        return;
                    }
                    clickSound.accept(clicker);
                    // 回调不保证在主线程（Paper 从网络包处理时调）⇒ 切到 global region 线程
                    Bukkit.getGlobalRegionScheduler().execute(plugin, () -> action.accept(clicker));
                }, opts -> opts
                        .uses(ClickCallback.UNLIMITED_USES)
                        .lifetime(Duration.ofHours(1))))
                .build();
    }

    private void warn(String message) {
        plugin.getLogger().warning("NetherLink: " + message);
    }
}
