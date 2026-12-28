package dev.eyf.netherlink;

import java.util.Locale;

/**
 * 菜单音效的配置值怎么认：Minecraft 的声音 ID（{@code minecraft:block.vault.reject_rewarded_player}）和 Paper 那种
 * 大写名（{@code BLOCK_VAULT_REJECT_REWARDED_PLAYER}）都行。
 *
 * <p>⚠️ 这个类三端（Paper / Fabric / NeoForge）**逐字相同**（只有 package 一行不同），不依赖任何 MC 端的类：
 * AstrBot 侧仓库的 {@code tests/test_mc_menu.py} 会用 javac 把它编出来真跑用例。改一处就要改三处。
 *
 * <p>Paper 的名字<b>不能</b>靠替换字符变成 ID：{@code block.note_block.bass} 和 {@code block.note_block_bass} 的大写名
 * 都是 {@code BLOCK_NOTE_BLOCK_BASS}。所以大写名只能拿注册表里的声音逐个对 —— {@link #paperName}。
 */
public final class SoundId {

    private SoundId() {
    }

    /**
     * 配置里写的一个音效，规范成三种结果：
     * <ul>
     *   <li>{@code ""}：空串 / 全是空格 = 不响；</li>
     *   <li>带冒号的小写声音 ID：直接拿去注册表取；</li>
     *   <li>大写名（Paper 那种）：原样返回，调用方拿 {@link #paperName} 逐个对；</li>
     *   <li>{@code null}：认不出（别的字符、小写又没冒号……），调用方用默认值。</li>
     * </ul>
     */
    public static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.strip();
        if (s.isEmpty()) {
            return "";
        }
        int colon = s.indexOf(':');
        if (colon >= 0) {
            String id = s.toLowerCase(Locale.ROOT);
            return isId(id) ? id : null;
        }
        return isPaperName(s) ? s : null;
    }

    /**
     * 声音 ID → Paper 那种大写名：{@code minecraft:block.note_block.bass} → {@code BLOCK_NOTE_BLOCK_BASS}
     * （{@code minecraft} 这个命名空间不进名字；别的命名空间大写后放在最前面）。
     */
    public static String paperName(String id) {
        int colon = id.indexOf(':');
        String ns = colon >= 0 ? id.substring(0, colon) : "minecraft";
        String path = colon >= 0 ? id.substring(colon + 1) : id;
        String head = "minecraft".equals(ns) ? "" : ns.toUpperCase(Locale.ROOT) + "_";
        return head + path.toUpperCase(Locale.ROOT).replace('.', '_').replace('-', '_');
    }

    /** {@code namespace:path}，两边都只许小写字母、数字和 {@code _ . -}，path 里还可以有 {@code /}。 */
    private static boolean isId(String id) {
        int colon = id.indexOf(':');
        if (colon <= 0 || colon == id.length() - 1 || id.indexOf(':', colon + 1) >= 0) {
            return false;
        }
        return isName(id.substring(0, colon), false) && isName(id.substring(colon + 1), true);
    }

    private static boolean isName(String s, boolean slash) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '-'
                    || (slash && c == '/');
            if (!ok) {
                return false;
            }
        }
        return !s.isEmpty();
    }

    /** Paper 那种大写名：字母开头，后面只有大写字母、数字和下划线。 */
    private static boolean isPaperName(String s) {
        if (!isUpperLetter(s.charAt(0))) {
            return false;
        }
        for (int i = 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!isUpperLetter(c) && !(c >= '0' && c <= '9') && c != '_') {
                return false;
            }
        }
        return true;
    }

    private static boolean isUpperLetter(char c) {
        return c >= 'A' && c <= 'Z';
    }
}
