package dev.eyf.netherlink;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 配置自动升级：装了新版插件，老配置文件里缺的键自动补上、新版不认的键不再带走（2026-12-30）。
 *
 * <p>算法只有一条：**新版模板的每个键都要在**。老文件里有的键用老文件的值，没有的用模板默认值；老文件里多出来、
 * 模板没有的键不带走。文件开头记一个版号（{@value #VERSION_KEY}）：没有版号的老文件算第 1 版；
 * 往后每改一次键名或键的含义，把 {@link #VERSION} 加一，并在 {@link #migrate} 里补一步「上一版的键怎么搬到这一版」。
 * 文件版号比插件新（用户把插件降级了）时一个字不改 —— 多出来的键是留给新版的。
 *
 * <p>每次启动都算一遍；文件已经是这一版、键也齐，就什么都不写（不碰用户自己的排版和注释）。
 * 要回写时各端先把老文件备份一份（{@code config.yml.bak} / {@code netherlink.json.bak}）。
 *
 * <p>这里只算「合并成什么、改了哪些」，不碰文件：Paper 的 config.yml 由 NetherLinkPlugin 画，
 * 另两端的 netherlink.json 由 NetherLinkConfig 画。键值用什么类型装由各端定（Paper 是 Bukkit 读出来的对象，
 * 另两端是 Gson 的 JsonElement），这里只当 {@code Object} 搬来搬去；**值为 null 当作没有**。
 *
 * <p>⚠️ 这个类三端（Paper / Fabric / NeoForge）**逐字相同**（只有 package 一行不同），不依赖任何 MC 端的类：
 * AstrBot 侧仓库的 {@code tests/test_mc_config_upgrade.py} 会用 javac 把它编出来真跑用例。改一处就要改三处。
 */
public final class ConfigUpgrade {

    private ConfigUpgrade() {
    }

    /** 文件里记版号的键。 */
    public static final String VERSION_KEY = "config-version";
    /** 现在的配置格式版本。第 1 版 = 这套机制之前、没有版号的所有文件；第 2 版 = 2026-12-30 这版（去掉 menu-item-welfare）。 */
    public static final int VERSION = 2;

    /** 一次升级的账：合并成什么、改了哪些、要不要回写。 */
    public static final class Result {
        /** 合并结果：第一项是版号，后面按模板顺序每个键一个值（老文件的值，没有就默认值）。 */
        public final Map<String, Object> merged;
        /** 老文件的版号（没有版号 = 1）。 */
        public final int from;
        /** 老文件里没有、这次补上的键（按模板顺序）。 */
        public final List<String> added;
        /** 老文件里有、新版不认、这次不带回的键（按老文件顺序）。 */
        public final List<String> removed;
        /** 要不要回写。 */
        public final boolean write;

        Result(Map<String, Object> merged, int from, List<String> added, List<String> removed, boolean write) {
            this.merged = merged;
            this.from = from;
            this.added = added;
            this.removed = removed;
            this.write = write;
        }

        /** 一句话：这次改了什么（给日志用）；不用回写时说为什么。 */
        public String describe() {
            if (!write) {
                return from > VERSION ? "文件比插件新，没有改" : "已经是这一版";
            }
            List<String> parts = new ArrayList<>();
            if (from != VERSION) {
                parts.add("版号 " + from + " → " + VERSION);
            }
            if (!added.isEmpty()) {
                parts.add("补上 " + added.size() + " 项：" + String.join("、", added));
            }
            if (!removed.isEmpty()) {
                parts.add("移除 " + removed.size() + " 项：" + String.join("、", removed));
            }
            return String.join("；", parts);
        }
    }

    /**
     * 算一遍升级。
     *
     * @param defaults 新版模板：键 → 默认值，按模板顺序（不含版号、不含注释）
     * @param existing 老文件里读出来的键值（不含注释；值为 null 当作没有）
     */
    public static Result plan(Map<String, Object> defaults, Map<String, Object> existing) {
        int from = versionOf(existing);
        Map<String, Object> values = new LinkedHashMap<>(existing);
        if (from < VERSION) {
            migrate(from, values);
        }
        Map<String, Object> merged = new LinkedHashMap<>();
        List<String> added = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        merged.put(VERSION_KEY, VERSION);
        for (Map.Entry<String, Object> e : defaults.entrySet()) {
            Object value = values.get(e.getKey());
            if (value == null) {
                value = e.getValue();
                added.add(e.getKey());
            }
            merged.put(e.getKey(), value);
        }
        for (String key : values.keySet()) {
            if (!defaults.containsKey(key) && !VERSION_KEY.equals(key)) {
                removed.add(key);
            }
        }
        boolean write = from <= VERSION && (from != VERSION || !added.isEmpty() || !removed.isEmpty());
        return new Result(merged, from, added, removed, write);
    }

    /** 老文件的版号：没有（或不是数字）算第 1 版。 */
    static int versionOf(Map<String, Object> existing) {
        Object v = existing.get(VERSION_KEY);
        return v instanceof Number n ? n.intValue() : 1;
    }

    /**
     * 逐版往上搬：把第 v 版（{@code v = from … VERSION - 1}）的键值改成第 v + 1 版的叫法。
     * 第 1 版到第 2 版只是去掉 menu-item-welfare（没有对应的新键），所以这里还没有要搬的。
     * 往后改键名就在这里加一行，例：{@code case 2: values.put("new-key", values.remove("old-key")); break;}
     */
    private static void migrate(int from, Map<String, Object> values) {
        for (int v = from; v < VERSION; v++) {
            switch (v) {
                default -> { }
            }
        }
    }
}
