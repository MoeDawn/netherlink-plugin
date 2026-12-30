package dev.eyf.netherlink;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

/**
 * 组队的数据、规则与界面文案。三端（Paper / Fabric / NeoForge）各一份，<b>逐字相同，只差 package 一行</b>，
 * 只依赖 JDK。
 *
 * <p>这里不碰 Minecraft 的任何类：谁能不能做什么、做完各人看到哪句话，全在这里定，
 * 三端不会出现「同一支队伍在 Paper 上能踢人、在 Fabric 上不能」。界面（按钮、对话框、
 * 名字上色）在 TeamFlow，各端自己的写法；文案在 {@link Text}，所以三端逐字相同。
 *
 * <p>规则：
 * <ul>
 *   <li>每个玩家最多在一支队伍里。队长是建队的人，转让后换人。</li>
 *   <li>队长：改名、改颜色、转让、任免管理员、解散，以及管理员能做的一切。</li>
 *   <li>管理员：开关队内 PVP、开关加入、移出成员（动不了队长；管理员也动不了管理员）。</li>
 *   <li>队员：<b>任何队员都能邀请</b>、退出。队长要先转让才能退出。</li>
 *   <li>队伍「关闭加入」后，直接加入和邀请都不行；满了两种也都进不来。</li>
 *   <li>队内 PVP 关着时队员之间打不到（拦伤害的一方问 {@link #blocksPvp}）。</li>
 *   <li>邀请只记在内存里，{@link #INVITE_TTL_MS} 内有效，重启清空。</li>
 *   <li>只有队长一个人的队伍照常存在、照常能被加入（2026-12-28 用户定：不做特殊处理）。</li>
 * </ul>
 *
 * <p>会改状态的方法都在服务端线程（Paper 是 global region 线程）上调用；拦伤害的一方只读
 * {@link #snapshot()} 给出的那份不可变视图。
 */
public final class TeamData {

    /**
     * 队伍颜色：给玩家看的名、存盘用的键、RGB。就是原版的那 16 种颜色 —— 键名、顺序都与原版的颜色名相同
     * （记分板镜像用的原版 TeamColor 也叫这些名字），RGB 是原版聊天颜色的值。2026-12-28 用户定：从 8 种扩到 16 种，
     * 名字不带「色」字（浅紫 / 深紫靠「浅 / 深」区分）；已有队伍存的键不变，照常读出来。
     */
    public enum TeamColor {
        BLACK("黑", "black", 0x000000),
        DARK_BLUE("深蓝", "dark_blue", 0x0000AA),
        DARK_GREEN("深绿", "dark_green", 0x00AA00),
        DARK_AQUA("深青", "dark_aqua", 0x00AAAA),
        DARK_RED("深红", "dark_red", 0xAA0000),
        DARK_PURPLE("深紫", "dark_purple", 0xAA00AA),
        GOLD("金", "gold", 0xFFAA00),
        GRAY("灰", "gray", 0xAAAAAA),
        DARK_GRAY("深灰", "dark_gray", 0x555555),
        BLUE("蓝", "blue", 0x5555FF),
        GREEN("绿", "green", 0x55FF55),
        AQUA("青", "aqua", 0x55FFFF),
        RED("红", "red", 0xFF5555),
        LIGHT_PURPLE("浅紫", "light_purple", 0xFF55FF),
        YELLOW("黄", "yellow", 0xFFFF55),
        WHITE("白", "white", 0xFFFFFF);

        public final String label;
        public final String key;
        public final int rgb;

        TeamColor(String label, String key, int rgb) {
            this.label = label;
            this.key = key;
            this.rgb = rgb;
        }

        /** 按键名找颜色；没有这个键返回 null。 */
        public static TeamColor byKey(String key) {
            for (TeamColor c : values()) {
                if (c.key.equals(key)) {
                    return c;
                }
            }
            return null;
        }
    }

    /** 玩家在一支队伍里的身份；顺序即大小（队长 &gt; 管理员 &gt; 队员）。 */
    public enum Role { NONE, MEMBER, ADMIN, LEADER }

    /** 成员名单的用途（移出 / 转让 / 任命 / 取消管理员共用一个名单页）。 */
    public enum Picker { KICK, TRANSFER, PROMOTE, DEMOTE }

    /** 上限与默认值（各端从配置读进来套上；键名见各端配置文件）。 */
    public static final class Limits {
        public int maxSize = DEFAULT_MAX_SIZE;
        public int maxTeams = DEFAULT_MAX_TEAMS;
        public boolean pvpDefault = DEFAULT_PVP_DEFAULT;
        public String defaultName = DEFAULT_NAME;
    }

    /** 队伍名字最多几个字。 */
    public static final int NAME_MAX = 16;
    /** 队伍对话框里按钮排几列（16 个颜色正好 4×4）。 */
    public static final int DIALOG_COLUMNS = 4;
    /** 颜色按钮前面的色块：字用正常颜色，色块才是队伍颜色（黑色、深灰这类直接当字色，在对话框里看不清）。 */
    public static final String COLOR_SWATCH = "■ ";
    /** 邀请多久没人回应就作废。 */
    public static final long INVITE_TTL_MS = 60_000L;
    public static final int DEFAULT_MAX_SIZE = 20;
    public static final int DEFAULT_MAX_TEAMS = 20;
    public static final boolean DEFAULT_PVP_DEFAULT = true;
    public static final String DEFAULT_NAME = "相亲相爱一家人";

    /**
     * 一次操作的结果。{@code message} 给操作者；{@code notice} 给 {@code audience} 里的其他队员
     * （不含操作者；投递时再排除 {@code to} 与 {@code inviter}）；后两项是要单独通知的人与话。
     * {@code audience} 在改动<b>之前</b>就定好 —— 解散、移出之后名单已经变了。
     */
    public static final class Result {
        public final boolean ok;
        public final String message;
        public String notice;
        public List<UUID> audience = List.of();
        public UUID to;
        public String toMessage;
        public UUID inviter;
        public String inviterMessage;

        private Result(boolean ok, String message) {
            this.ok = ok;
            this.message = message;
        }

        static Result fail(String message) {
            return new Result(false, message);
        }

        static Result ok(String message) {
            return new Result(true, message);
        }

        /** 成功 + 通知队伍里除操作者以外的所有人。要在改动名单之前调用。 */
        static Result announced(Team t, UUID actor, String message, String notice) {
            Result r = new Result(true, message);
            r.notice = notice;
            List<UUID> out = new ArrayList<>();
            for (UUID m : t.members) {
                if (!m.equals(actor)) {
                    out.add(m);
                }
            }
            r.audience = List.copyOf(out);
            return r;
        }

        Result to(UUID who, String text) {
            this.to = who;
            this.toMessage = text;
            return this;
        }

        Result inviter(UUID who, String text) {
            this.inviter = who;
            this.inviterMessage = text;
            return this;
        }
    }

    /** 一支队伍。字段由本类改，别的类只读。 */
    public static final class Team {
        public final String id;
        public String name;
        public String colorKey;
        public UUID leader;
        public final Set<UUID> admins = new LinkedHashSet<>();
        /** 全体成员（含队长、管理员），按加入先后。 */
        public final Set<UUID> members = new LinkedHashSet<>();
        /** 成员最后一次在线时的名字（面板上显示离线成员用）。 */
        public final Map<UUID, String> names = new LinkedHashMap<>();
        public boolean pvp;
        public boolean joinOpen = true;

        Team(String id, String name, String colorKey, UUID leader) {
            this.id = id;
            this.name = name;
            this.colorKey = colorKey;
            this.leader = leader;
            this.members.add(leader);
        }

        /** 队伍颜色；存盘里的键不认识时按白色。 */
        public TeamColor color() {
            TeamColor c = TeamColor.byKey(colorKey);
            return c == null ? TeamColor.WHITE : c;
        }
    }

    /** 拦伤害的一方只读这一份：队伍 id、队内 PVP 开关、全体成员。不可变。 */
    public record View(String teamId, boolean pvp, Set<UUID> members) {
    }

    private record Invite(long expiresAt, UUID inviter) {
    }

    public final Limits limits = new Limits();

    /** 队伍 id → 队伍，按创建先后。 */
    private final Map<String, Team> teams = new LinkedHashMap<>();
    /** 玩家 → 所在队伍 id。 */
    private final Map<UUID, String> teamOf = new HashMap<>();
    /** 被邀请的人 →（队伍 id → 邀请）。只在内存里。 */
    private final Map<UUID, Map<String, Invite>> invites = new HashMap<>();
    private final Random random = new Random();

    // ------------------------------------------------------------------
    // 查询
    // ------------------------------------------------------------------

    public Team team(String id) {
        return id == null ? null : teams.get(id);
    }

    public Team teamOf(UUID player) {
        String id = teamOf.get(player);
        return id == null ? null : teams.get(id);
    }

    /** 全部队伍，按创建先后。 */
    public List<Team> list() {
        return new ArrayList<>(teams.values());
    }

    public int count() {
        return teams.size();
    }

    public Role role(UUID player) {
        Team t = teamOf(player);
        return t == null ? Role.NONE : roleIn(t, player);
    }

    public static Role roleIn(Team t, UUID player) {
        if (t.leader.equals(player)) {
            return Role.LEADER;
        }
        if (t.admins.contains(player)) {
            return Role.ADMIN;
        }
        return t.members.contains(player) ? Role.MEMBER : Role.NONE;
    }

    /** 满了 = 人数到了上限（上限 0 或负数 = 不限）。 */
    public boolean isFull(Team t) {
        return limits.maxSize > 0 && t.members.size() >= limits.maxSize;
    }

    /** 现在能不能直接加入：队伍在、开放加入、没满。 */
    public boolean canJoin(Team t) {
        return t != null && t.joinOpen && !isFull(t);
    }

    /** 名单里该列出谁。与各操作的规则一致，省得点了才被告知不行。 */
    public List<UUID> pickerTargets(UUID actor, Picker kind) {
        List<UUID> out = new ArrayList<>();
        Team t = teamOf(actor);
        if (t == null) {
            return out;
        }
        Role me = roleIn(t, actor);
        for (UUID m : t.members) {
            Role r = roleIn(t, m);
            boolean ok = switch (kind) {
                case KICK -> !m.equals(actor) && r != Role.LEADER && !(r == Role.ADMIN && me != Role.LEADER);
                case TRANSFER -> !m.equals(actor);
                case PROMOTE -> r == Role.MEMBER;
                case DEMOTE -> r == Role.ADMIN;
            };
            if (ok) {
                out.add(m);
            }
        }
        return out;
    }

    /** 记下玩家现在的名字。返回 true = 名字变了（要存盘）。 */
    public boolean touch(UUID player, String name) {
        Team t = teamOf(player);
        if (t == null || name == null || name.isBlank()) {
            return false;
        }
        return !name.equals(t.names.put(player, name));
    }

    /** 成员的名字；从没在线过的记成「未知」。 */
    public String nameOf(UUID player) {
        Team t = teamOf(player);
        String n = t == null ? null : t.names.get(player);
        return n == null || n.isBlank() ? "未知" : n;
    }

    /** 现在这一刻的全貌（不可变）。拦伤害的一方只读它。 */
    public Map<UUID, View> snapshot() {
        Map<UUID, View> out = new HashMap<>();
        for (Team t : teams.values()) {
            View v = new View(t.id, t.pvp, Set.copyOf(t.members));
            for (UUID m : t.members) {
                out.put(m, v);
            }
        }
        return Map.copyOf(out);
    }

    /** 打不到队友 = 两人同一支队伍（不是自己打自己）、且那支队伍的队内 PVP 关着。 */
    public static boolean blocksPvp(Map<UUID, View> view, UUID victim, UUID attacker) {
        if (view == null || victim == null || attacker == null || victim.equals(attacker)) {
            return false;
        }
        View v = view.get(victim);
        return v != null && !v.pvp && v.members.contains(attacker);
    }

    /** 给打了队友的那个人的提醒（队内 PVP 关着时）。 */
    public static String pvpBlockedNotice(String victimName) {
        return victimName + " 和你在同一队伍，队内 PVP 已关闭";
    }

    // ------------------------------------------------------------------
    // 队伍名字
    // ------------------------------------------------------------------

    /** 队伍名字的毛病；能用就返回 null。 */
    public static String nameProblem(String raw) {
        String s = raw == null ? "" : raw.strip();
        if (s.isEmpty()) {
            return "队伍名字不能用：不能是空的，也不能带颜色代码。";
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '§' || Character.isISOControl(c)) {
                return "队伍名字不能用：不能是空的，也不能带颜色代码。";
            }
        }
        return s.length() > NAME_MAX ? "队伍名字太长了，最多 " + NAME_MAX + " 个字。" : null;
    }

    // ------------------------------------------------------------------
    // 建队 / 改名 / 改颜色 / 解散
    // ------------------------------------------------------------------

    public Result create(UUID leader, String leaderName, String rawName, String colorKey) {
        if (teamOf.containsKey(leader)) {
            return Result.fail("你已经在一支队伍里了，退出后才能新建。");
        }
        if (limits.maxTeams > 0 && teams.size() >= limits.maxTeams) {
            return Result.fail("队伍数量已到上限（" + limits.maxTeams + "），不能新建。");
        }
        String problem = nameProblem(rawName);
        if (problem != null) {
            return Result.fail(problem);
        }
        TeamColor color = TeamColor.byKey(colorKey);
        if (color == null) {
            return Result.fail("这个颜色不存在。");
        }
        Team t = new Team(newId(), rawName.strip(), color.key, leader);
        t.pvp = limits.pvpDefault;
        t.names.put(leader, leaderName);
        teams.put(t.id, t);
        teamOf.put(leader, t.id);
        return Result.ok("已创建队伍「" + t.name + "」，你是队长。");
    }

    public Result rename(UUID actor, String rawName) {
        Team t = teamOf(actor);
        if (t == null) {
            return Result.fail("你还没有队伍。");
        }
        if (!t.leader.equals(actor)) {
            return Result.fail("只有队长能改队伍名字。");
        }
        String problem = nameProblem(rawName);
        if (problem != null) {
            return Result.fail(problem);
        }
        t.name = rawName.strip();
        return Result.announced(t, actor, "队伍名字已改成「" + t.name + "」。",
                nameOf(actor) + " 把队伍名字改成了「" + t.name + "」。");
    }

    public Result recolor(UUID actor, String colorKey) {
        Team t = teamOf(actor);
        if (t == null) {
            return Result.fail("你还没有队伍。");
        }
        if (!t.leader.equals(actor)) {
            return Result.fail("只有队长能改队伍颜色。");
        }
        TeamColor color = TeamColor.byKey(colorKey);
        if (color == null) {
            return Result.fail("这个颜色不存在。");
        }
        t.colorKey = color.key;
        return Result.announced(t, actor, "队伍颜色已改成 " + color.label + "。",
                nameOf(actor) + " 把队伍颜色改成了 " + color.label + "。");
    }

    public Result disband(UUID actor) {
        Team t = teamOf(actor);
        if (t == null) {
            return Result.fail("你还没有队伍。");
        }
        if (!t.leader.equals(actor)) {
            return Result.fail("只有队长能解散队伍。");
        }
        Result r = Result.announced(t, actor, "队伍已解散。", "「" + t.name + "」已解散。");
        for (UUID m : new ArrayList<>(t.members)) {
            forget(t, m);
        }
        teams.remove(t.id);
        return r;
    }

    // ------------------------------------------------------------------
    // 加入 / 退出 / 移出
    // ------------------------------------------------------------------

    /** 直接加入（从「加入队伍」列表点进去）。 */
    public Result join(UUID player, String playerName, String teamId) {
        if (teamOf.containsKey(player)) {
            return Result.fail("你已经在一支队伍里了。");
        }
        Team t = teams.get(teamId);
        if (t == null) {
            return Result.fail("这支队伍已经不存在了。");
        }
        return addMember(t, player, playerName, null);
    }

    /** 加进队伍。直接加入与接受邀请共用这一条：关闭加入、满员都在这里拦。 */
    private Result addMember(Team t, UUID player, String playerName, UUID inviter) {
        if (!t.joinOpen) {
            return Result.fail("这支队伍已关闭加入。");
        }
        if (isFull(t)) {
            return Result.fail(fullMessage(t));
        }
        Result r = Result.announced(t, player, "已加入「" + t.name + "」。", playerName + " 加入了队伍。");
        t.members.add(player);
        t.names.put(player, playerName);
        teamOf.put(player, t.id);
        invites.remove(player);
        if (inviter != null && !inviter.equals(player)) {
            r.inviter(inviter, playerName + " 接受了你的邀请，已加入队伍。");
        }
        return r;
    }

    private String fullMessage(Team t) {
        return "这支队伍已经满了（" + t.members.size() + "/" + limits.maxSize + "）。";
    }

    public Result leave(UUID player) {
        Team t = teamOf(player);
        if (t == null) {
            return Result.fail("你还没有队伍。");
        }
        if (t.leader.equals(player)) {
            return Result.fail("队长要先转让队长才能退出。");
        }
        Result r = Result.announced(t, player, "你已退出「" + t.name + "」。", nameOf(player) + " 退出了队伍。");
        forget(t, player);
        return r;
    }

    public Result kick(UUID actor, UUID target) {
        Team t = teamOf(actor);
        if (t == null || t != teamOf(target)) {
            return Result.fail("你们不在同一支队伍里。");
        }
        Role a = roleIn(t, actor);
        Role v = roleIn(t, target);
        if (a != Role.LEADER && a != Role.ADMIN) {
            return Result.fail("只有队长和管理员能移出成员。");
        }
        if (actor.equals(target)) {
            return Result.fail("不能移出自己。");
        }
        if (v == Role.LEADER) {
            return Result.fail("不能移出队长。");
        }
        if (v == Role.ADMIN && a != Role.LEADER) {
            return Result.fail("管理员不能移出管理员。");
        }
        String vn = nameOf(target);
        Result r = Result.announced(t, actor, "已把 " + vn + " 移出队伍。", vn + " 被移出了队伍。")
                .to(target, "你已被移出「" + t.name + "」。");
        forget(t, target);
        return r;
    }

    /** 把一个人从队伍里摘掉（退出、移出、解散共用）；他收到 / 发出的邀请一并作废。 */
    private void forget(Team t, UUID player) {
        t.members.remove(player);
        t.admins.remove(player);
        t.names.remove(player);
        teamOf.remove(player);
        invites.remove(player);
    }

    // ------------------------------------------------------------------
    // 转让 / 任免管理员
    // ------------------------------------------------------------------

    public Result transfer(UUID actor, UUID target) {
        Team t = teamOf(actor);
        if (t == null) {
            return Result.fail("你还没有队伍。");
        }
        if (!t.leader.equals(actor)) {
            return Result.fail("只有队长能转让队长。");
        }
        if (!t.members.contains(target)) {
            return Result.fail("TA 不在这支队伍里。");
        }
        if (actor.equals(target)) {
            return Result.fail("队长不能转给自己。");
        }
        String vn = nameOf(target);
        Result r = Result.announced(t, actor, "已把队长转给 " + vn + "。",
                nameOf(actor) + " 把队长转给了 " + vn + "。")
                .to(target, "你成为了「" + t.name + "」的队长。");
        t.leader = target;
        // 新队长不再是管理员；转出去的队长变成普通队员（确认卡上是这么写的）
        t.admins.remove(target);
        t.admins.remove(actor);
        return r;
    }

    public Result promote(UUID actor, UUID target) {
        Team t = teamOf(actor);
        if (t == null) {
            return Result.fail("你还没有队伍。");
        }
        if (!t.leader.equals(actor)) {
            return Result.fail("只有队长能任命管理员。");
        }
        if (actor.equals(target)) {
            return Result.fail("不能任命自己。");
        }
        if (!t.members.contains(target)) {
            return Result.fail("TA 不在这支队伍里。");
        }
        if (t.admins.contains(target)) {
            return Result.fail("TA 已经是管理员了。");
        }
        t.admins.add(target);
        return Result.ok("已任命 " + nameOf(target) + " 为管理员。")
                .to(target, "你被任命为「" + t.name + "」的管理员。");
    }

    public Result demote(UUID actor, UUID target) {
        Team t = teamOf(actor);
        if (t == null) {
            return Result.fail("你还没有队伍。");
        }
        if (!t.leader.equals(actor)) {
            return Result.fail("只有队长能取消管理员。");
        }
        if (!t.admins.contains(target)) {
            return Result.fail("TA 不是管理员。");
        }
        t.admins.remove(target);
        return Result.ok("已取消了 " + nameOf(target) + " 的管理员。")
                .to(target, "你不再是「" + t.name + "」的管理员。");
    }

    // ------------------------------------------------------------------
    // 队内 PVP / 加入开关
    // ------------------------------------------------------------------

    public Result setPvp(UUID actor, boolean on) {
        Team t = teamOf(actor);
        if (t == null) {
            return Result.fail("你还没有队伍。");
        }
        if (roleIn(t, actor) != Role.LEADER && roleIn(t, actor) != Role.ADMIN) {
            return Result.fail("只有队长和管理员能开关队内 PVP。");
        }
        if (t.pvp == on) {
            return Result.fail("队内 PVP 已经是「" + (on ? "开" : "关") + "」了。");
        }
        t.pvp = on;
        return Result.announced(t, actor,
                on ? "队内 PVP 已开启：现在可以攻击队员了。" : "队内 PVP 已关闭：队员之间打不到了。",
                nameOf(actor) + " 把队内 PVP 改成了「" + (on ? "开" : "关") + "」。");
    }

    public Result setJoinOpen(UUID actor, boolean open) {
        Team t = teamOf(actor);
        if (t == null) {
            return Result.fail("你还没有队伍。");
        }
        if (roleIn(t, actor) != Role.LEADER && roleIn(t, actor) != Role.ADMIN) {
            return Result.fail("只有队长和管理员能开关加入。");
        }
        if (t.joinOpen == open) {
            return Result.fail("加入已经是「" + (open ? "开放" : "关闭") + "」的了。");
        }
        t.joinOpen = open;
        return Result.announced(t, actor,
                open ? "已开放加入：其他人可以自己加入，也能邀请人。"
                        : "已关闭加入：别人不能加入，队员也邀请不了人。",
                nameOf(actor) + (open ? " 开放了加入。" : " 关闭了加入。"));
    }

    // ------------------------------------------------------------------
    // 邀请（任何队员都能邀请；只记在内存里）
    // ------------------------------------------------------------------

    public Result invite(UUID actor, UUID target, String targetName, long now) {
        Team t = teamOf(actor);
        if (t == null) {
            return Result.fail("你还没有队伍，先创建或加入一支。");
        }
        if (!t.joinOpen) {
            return Result.fail("队伍已关闭加入，队长或管理员开放后才能邀请。");
        }
        if (isFull(t)) {
            return Result.fail(fullMessage(t));
        }
        Team theirs = teamOf(target);
        if (theirs == t) {
            return Result.fail("TA 已经在队伍里了。");
        }
        if (theirs != null) {
            return Result.fail("TA 已经在别的队伍里了。");
        }
        prune(now);
        Map<String, Invite> pending = invites.computeIfAbsent(target, k -> new HashMap<>());
        if (pending.containsKey(t.id)) {
            return Result.fail("已经邀请过 TA 了，等 TA 回应。");
        }
        pending.put(t.id, new Invite(now + INVITE_TTL_MS, actor));
        return Result.ok("已邀请 " + targetName + "，60 秒内有效。");
    }

    /** 这个人现在有没有这支队伍的有效邀请（邀请名单里不重复列他）。 */
    public boolean hasInvite(UUID target, String teamId, long now) {
        prune(now);
        Map<String, Invite> pending = invites.get(target);
        return pending != null && pending.containsKey(teamId);
    }

    public Result accept(UUID player, String playerName, String teamId, long now) {
        prune(now);
        Map<String, Invite> pending = invites.get(player);
        Invite inv = pending == null ? null : pending.get(teamId);
        if (inv == null) {
            return Result.fail("这个邀请已经过期。");
        }
        if (teamOf.containsKey(player)) {
            invites.remove(player);
            return Result.fail("你已经在一支队伍里了。");
        }
        Team t = teams.get(teamId);
        if (t == null) {
            return Result.fail("这支队伍已经不存在了。");
        }
        return addMember(t, player, playerName, inv.inviter());
    }

    public Result decline(UUID player, String playerName, String teamId, long now) {
        prune(now);
        Map<String, Invite> pending = invites.get(player);
        Invite inv = pending == null ? null : pending.remove(teamId);
        if (inv == null) {
            return Result.fail("这个邀请已经过期。");
        }
        return Result.ok("已拒绝。").inviter(inv.inviter(), playerName + " 拒绝了邀请。");
    }

    private void prune(long now) {
        invites.values().removeIf(m -> {
            m.values().removeIf(i -> i.expiresAt() < now);
            return m.isEmpty();
        });
    }

    // ------------------------------------------------------------------
    // 存盘
    // ------------------------------------------------------------------

    /**
     * 存成普通 Map / List（Paper 的 YAML、另两端的 JSON 都从这份写出去）。
     * 同一份数据每次写出来都一样（队伍按创建先后、成员按加入先后）。
     */
    public Map<String, Object> toMap() {
        List<Object> out = new ArrayList<>();
        for (Team t : teams.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", t.id);
            m.put("name", t.name);
            m.put("color", t.colorKey);
            m.put("leader", t.leader.toString());
            m.put("admins", uuids(t.admins));
            m.put("members", uuids(t.members));
            Map<String, Object> names = new LinkedHashMap<>();
            for (Map.Entry<UUID, String> e : t.names.entrySet()) {
                names.put(e.getKey().toString(), e.getValue());
            }
            m.put("names", names);
            m.put("pvp", t.pvp);
            m.put("join-open", t.joinOpen);
            out.add(m);
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", 1);
        root.put("teams", out);
        return root;
    }

    /**
     * 从存盘的读回来。返回读进来的队伍数；坏掉的队伍跳过（一支坏了不该拖垮其余的）。
     * 数字可能是 Integer 也可能是 Double（JSON 读回来是 Double），都认。
     */
    public int load(Map<String, Object> root) {
        teams.clear();
        teamOf.clear();
        invites.clear();
        if (root == null || !(root.get("teams") instanceof List<?> list)) {
            return 0;
        }
        int n = 0;
        for (Object o : list) {
            Team t = parseTeam(o);
            if (t == null || teams.containsKey(t.id)) {
                continue;
            }
            teams.put(t.id, t);
            for (UUID m : t.members) {
                teamOf.put(m, t.id);
            }
            n++;
        }
        return n;
    }

    private Team parseTeam(Object o) {
        if (!(o instanceof Map<?, ?> m)) {
            return null;
        }
        String id = str(m.get("id"));
        UUID leader = uuid(str(m.get("leader")));
        if (id == null || leader == null) {
            return null;
        }
        Team t = new Team(id, limits.defaultName, TeamColor.WHITE.key, leader);
        t.members.clear();
        for (Object e : list(m.get("members"))) {
            UUID u = uuid(str(e));
            if (u != null) {
                t.members.add(u);
            }
        }
        if (!t.members.contains(leader)) {
            return null;            // 队长不在成员里 = 这条坏了
        }
        String name = str(m.get("name"));
        t.name = name != null && nameProblem(name) == null ? name.strip() : limits.defaultName;
        TeamColor color = TeamColor.byKey(str(m.get("color")));
        t.colorKey = (color == null ? TeamColor.WHITE : color).key;
        for (Object e : list(m.get("admins"))) {
            UUID u = uuid(str(e));
            if (u != null && t.members.contains(u)) {
                t.admins.add(u);
            }
        }
        t.admins.remove(leader);
        if (m.get("names") instanceof Map<?, ?> names) {
            for (Map.Entry<?, ?> e : names.entrySet()) {
                UUID u = uuid(str(e.getKey()));
                String n = str(e.getValue());
                if (u != null && n != null && t.members.contains(u)) {
                    t.names.put(u, n);
                }
            }
        }
        t.pvp = bool(m.get("pvp"), limits.pvpDefault);
        t.joinOpen = bool(m.get("join-open"), true);
        return t;
    }

    private String newId() {
        while (true) {
            String hex = Integer.toHexString(random.nextInt());
            String id = ("00000000" + hex).substring(hex.length());
            if (!teams.containsKey(id)) {
                return id;
            }
        }
    }

    private static List<Object> uuids(Set<UUID> set) {
        List<Object> out = new ArrayList<>();
        for (UUID u : set) {
            out.add(u.toString());
        }
        return out;
    }

    private static String str(Object o) {
        return o instanceof String s ? s : null;
    }

    private static UUID uuid(String s) {
        if (s == null) {
            return null;
        }
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean bool(Object o, boolean def) {
        if (o instanceof Boolean b) {
            return b;
        }
        if (o instanceof String s) {
            return s.equalsIgnoreCase("true") ? true : s.equalsIgnoreCase("false") ? false : def;
        }
        return def;
    }

    private static List<?> list(Object o) {
        return o instanceof List<?> l ? l : List.of();
    }

    // ------------------------------------------------------------------
    // 界面文案（放在这里而不是各端的 TeamFlow，是为了三端逐字相同）
    // ------------------------------------------------------------------

    public static final class Text {
        /** 主菜单「组队」按钮的默认文字（Paper 模板、另两端配置类里各有一份，守卫钉成一样）。 */
        public static final String DEFAULT_LABEL = "组队";
        public static final String CREATE = "创建队伍";
        public static final String JOIN = "加入队伍";
        public static final String CANCEL = "取消";
        public static final String CONFIRM = "确定";
        public static final String INVITE = "邀请玩家";
        public static final String KICK = "踢出成员";
        public static final String TRANSFER = "转让队长";
        public static final String PROMOTE = "任命管理员";
        public static final String DEMOTE = "取消管理员";
        public static final String RENAME = "改队伍名字";
        public static final String RECOLOR = "改队伍颜色";
        public static final String DISBAND = "解散队伍";
        public static final String LEAVE = "退出队伍";
        public static final String ACCEPT = "同意";
        public static final String DECLINE = "拒绝";
        public static final String PREV = "上一页";
        public static final String NEXT = "下一页";
        public static final String CANCELLED = "已取消。";
        public static final String DIALOG_NAME_LABEL = "队伍名字";
        public static final String DIALOG_NAME_KEY = "name";

        public static final String H_CREATE = "起一个队伍名字，选一个颜色";
        public static final String H_TEAM_BUTTON = "创建或加入队伍；同队的人名字会变成队伍颜色";
        /** 主菜单上「组队」那颗按钮在已经有队伍时的名字和悬停。 */
        public static final String MY_TEAM = "我的队伍";
        public static final String H_MY_TEAM_BUTTON = "看看自己队伍的成员、邀请队友、改设置";
        public static final String H_JOIN = "选一支队伍加入";
        public static final String H_BACK_LIST = "回到队伍列表";
        public static final String H_BACK_PANEL = "回到队伍面板";
        public static final String H_BACK_MEMBERS = "回到成员管理";
        public static final String SETTINGS = "队伍设置";
        public static final String H_SETTINGS = "队内 PVP、能不能加入、队伍名字和颜色";
        public static final String MEMBERS = "成员管理";
        public static final String H_MEMBERS = "任命管理员、转让队长、移出成员";
        public static final String H_CANCEL = "什么都不会变";
        public static final String H_YES = "点一下确认";
        public static final String H_PREV = "看上一页";
        public static final String H_NEXT = "看下一页";
        public static final String H_KICK = "把一名成员移出队伍";
        public static final String H_TRANSFER = "转过去后你就是普通队员";
        public static final String H_PROMOTE = "管理员能开关队内 PVP、开关加入、移出成员";
        public static final String H_DEMOTE = "收回管理员身份";
        public static final String H_RENAME = "弹出一个对话框，在里面输入新名字";
        public static final String H_RECOLOR = "同队的人名字会跟着变";
        public static final String H_DISBAND = "所有成员都会退出，无法恢复";
        public static final String H_INVITE = "邀请在线、还没有队伍的玩家，60 秒内有效";
        public static final String H_INVITE_ONE = "把 TA 邀请进队伍";
        public static final String H_ACCEPT = "加入这支队伍";
        public static final String H_DECLINE = "不加入";
        public static final String H_LEAVE = "退出后可以再加入别的队伍";
        public static final String H_PICK = "点一下选 TA";

        public static final String D_CREATE_BODY = "队伍名字以后可以再改。选一个颜色，同队的人名字会变成这个颜色。";
        public static final String D_RENAME_BODY = "输入新的队伍名字。";
        public static final String D_RECOLOR_BODY = "选一个新颜色，同队的人名字会跟着变。";

        public static final String YES_KICK = "确认移出";
        public static final String YES_TRANSFER = "确认转让";
        public static final String YES_DISBAND = "确认解散";

        private Text() {
        }

        /** PVP 开关按钮上的字：写的是「点一下会变成什么」。 */
        public static String pvpButton(boolean on) {
            return on ? "队内PVP：开 → 关" : "队内PVP：关 → 开";
        }

        public static String hPvp(boolean on) {
            return on ? "点一下改为「关」：关了之后队员之间打不到" : "点一下改为「开」：开开后队员可以互相攻击";
        }

        public static String joinButton(boolean open) {
            return open ? "关闭加入" : "开放加入";
        }

        public static String hJoinOpen(boolean open) {
            return open ? "关闭后别人不能加入，队员也邀请不了人" : "开放后别人可以自己加入，也能邀请人";
        }

        public static String gone(String name) {
            return name + " 已不在线。";
        }

        public static String teamLimitLine(int max) {
            return "  队伍数量已到上限（" + max + "），不能新建";
        }

        /** 没有队伍那一页、一支队伍都没有时的那一行。 */
        public static String noTeamsYet() {
            return "  还没有队伍，来建第一支。";
        }

        /** 列表抬头：「  第 1/2 页 · 共 12 支队伍」；不分页就是「  共 12 支队伍」。 */
        public static String listLine(Integer current, Integer pages, int total, String unit) {
            StringBuilder sb = new StringBuilder("  ");
            if (current != null) {
                sb.append("第 ").append(current).append('/').append(pages).append(" 页 · ");
            }
            return sb.append("共 ").append(total).append(" ").append(unit).toString();
        }

        /** 队伍列表的抬头下一行：人数那句后面再带一句怎么点（「  共 12 支队伍 · 点队名查看成员」）。 */
        public static String teamListLine(Integer current, Integer pages, int total) {
            return listLine(current, pages, total, "支队伍") + " · 点队名查看成员";
        }

        public static final String UNIT_INVITEES = "人可以邀请";

        /** 「3/8」；不限人数时只写人数。 */
        public static String sizeText(int size, int maxSize) {
            return maxSize > 0 ? size + "/" + maxSize : String.valueOf(size);
        }

        public static String panelStatus(Team t, int maxSize) {
            return "  队内 PVP：" + (t.pvp ? "开" : "关") + " · 成员 " + sizeText(t.members.size(), maxSize)
                    + " · 加入：" + (t.joinOpen ? "开放" : "关闭");
        }

        public static final String DOT = "● ";
        public static final String JOIN_ABLE = "  允许加入";
        public static final String JOIN_BLOCKED = "  无法加入";

        /** 队伍列表里队名的悬停：能加就说点开可以加，不能加就说原因。 */
        public static String hTeamEntry(boolean joinOpen, boolean full) {
            if (joinOpen && !full) {
                return "点一下查看成员，也可以直接加入";
            }
            return "点一下查看成员 · " + (joinOpen ? "已满员，加不了" : "这支队伍关闭了加入");
        }

        /** 队伍详情页加不了时的那一行：「  无法加入：已满员」/「  无法加入：已关闭加入」。 */
        public static String cannotJoin(boolean joinOpen) {
            return joinOpen ? "  无法加入：已满员" : "  无法加入：已关闭加入";
        }

        public static String memberMark(Role role) {
            return role == Role.LEADER ? " ★ " : role == Role.ADMIN ? " ◆ " : " ● ";
        }

        /** 名字后面：「（队长）」「（管理员）」，离线的再加「（离线）」。 */
        public static String memberSuffix(Role role, boolean online) {
            return (role == Role.LEADER ? "（队长）" : role == Role.ADMIN ? "（管理员）" : "")
                    + (online ? "" : "（离线）");
        }

        public static String pickerTitle(Picker kind) {
            return switch (kind) {
                case KICK -> KICK;
                case TRANSFER -> TRANSFER;
                case PROMOTE -> PROMOTE;
                default -> DEMOTE;
            };
        }

        public static String noMembers() {
            return "  没有可以点的成员。";
        }

        public static String pickMember() {
            return "  点一个成员";
        }

        public static String noInvitees() {
            return "  现在没有可以邀请的玩家。";
        }

        public static String leaderLeave() {
            return "  队长要先转让队长才能退出";
        }

        public static String confirmKick(String name) {
            return "把 " + name + " 移出队伍？";
        }

        public static String confirmTransfer(String name) {
            return "把队长转给 " + name + "？转过去后你就是普通队员。";
        }

        public static String confirmDisband(String team) {
            return "解散「" + team + "」？所有成员都会退出，无法恢复。";
        }

        public static final String INVITE_HEAD = " 邀请你加入「";
        public static final String INVITE_TAIL = "」";
    }
}
