package dev.eyf.netherlink;

import java.util.List;

import io.papermc.paper.connection.PlayerGameConnection;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.event.player.PlayerCustomClickEvent;
import io.papermc.paper.plugin.bootstrap.BootstrapContext;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import io.papermc.paper.registry.RegistryKey;
import io.papermc.paper.registry.TypedKey;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.DialogRegistryEntry;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import io.papermc.paper.registry.event.RegistryEvents;
import io.papermc.paper.registry.keys.DialogKeys;
import io.papermc.paper.registry.keys.tags.DialogTagKeys;
import io.papermc.paper.tag.TagEntry;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;

/**
 * G 键菜单的入口（Paper 端）。
 *
 * <p>原版 26.x 有一个「快捷操作」键（默认 G）：按下去客户端只看 {@code #minecraft:quick_actions} 标签里
 * 有几个对话框 —— 一个都没有没反应，恰好一个直接打开，多个打开原版的列表。所以不用客户端 mod：
 * 把一个<b>静态</b>的根对话框注册进注册表、加进标签，按 G 就直接弹它。
 *
 * <p>根对话框是全局一份（注册表里的东西不能按玩家变）：五个入口按钮，文字固定、不读配置 ——
 * 「传送」「组队」「功能」「福利」「我的好感」。每个按钮是一个自定义点击动作
 * （{@code netherlink:menu_<页名>}，没有 payload），客户端点了经 {@link PlayerCustomClickEvent}
 * 回到服务端，由 {@link MenuFlow#openDialogPage} 按玩家现开对应的那一页。另两端把同一份内容写成
 * 数据文件 {@code data/netherlink/dialog/menu.json}，三端文字逐字相同（守卫比对）。
 *
 * <p>注册要 Paper 的 bootstrapper（{@link NetherLinkBootstrap}）：对话框注册表和标签都只能在启动前动。
 * 写法与 FancyDialogs 的 Quick Actions 入口相同，API 已按 paper-api 26.3 逐个核过；没法离线跑服务器，
 * 列入真机待验。
 */
final class DialogMenu implements Listener {

    /** 根对话框的注册名（另两端是 data/netherlink/dialog/menu.json）。 */
    static final NamespacedKey ROOT_ID = NamespacedKey.fromString("netherlink:menu");

    /** 根对话框的标题（与聊天菜单的默认表头同一句）。 */
    static final String ROOT_TITLE = "✦ 菜单 ✦";

    /** 根菜单的五个入口：页名（也是点击动作 id 的后半截）、按钮文字、颜色、悬停。三端同一张表。 */
    static final String[][] ROOT_BUTTONS = {
            {"teleport", "传送", "AQUA", "传送到玩家、死亡点、重生点，或把别人拉过来"},
            {"team", "组队", "BLUE", "创建或加入队伍；已有队伍的直接进队伍面板"},
            {"tools", "功能", "YELLOW", "末影箱、展示与赠送"},
            {"welfare", "福利", "GREEN", "免费福利，点开看看"},
            {"karma", "我的好感", "GRAY", "看看自己的好感，可以隐藏或公开"},
    };

    /** 底部那个按钮：只关窗。 */
    static final String ROOT_EXIT = "关闭";

    private final NetherLinkPlugin plugin;
    private final MenuFlow menu;

    DialogMenu(NetherLinkPlugin plugin, MenuFlow menu) {
        this.plugin = plugin;
        this.menu = menu;
    }

    // ------------------------------------------------------------------
    // 启动前：注册根对话框 + 加进 quick_actions 标签
    // ------------------------------------------------------------------

    static void registerRoot(BootstrapContext context) {
        context.getLifecycleManager().registerEventHandler(RegistryEvents.DIALOG.compose().newHandler(event ->
                event.registry().register(rootKey(), DialogMenu::buildRoot)));
        context.getLifecycleManager().registerEventHandler(LifecycleEvents.TAGS.preFlatten(RegistryKey.DIALOG).newHandler(event ->
                event.registrar().addToTag(DialogTagKeys.QUICK_ACTIONS, List.of(TagEntry.valueEntry(rootKey())))));
    }

    static TypedKey<Dialog> rootKey() {
        return DialogKeys.create(Key.key(ROOT_ID.namespace(), ROOT_ID.value()));
    }

    private static void buildRoot(DialogRegistryEntry.Builder builder) {
        ActionButton[] buttons = new ActionButton[ROOT_BUTTONS.length];
        for (int i = 0; i < ROOT_BUTTONS.length; i++) {
            buttons[i] = ActionButton.builder(Component.text(ROOT_BUTTONS[i][1], NamedTextColor.NAMES.value(ROOT_BUTTONS[i][2])))
                    .tooltip(Component.text(ROOT_BUTTONS[i][3]))
                    .action(DialogAction.customClick(clickId(ROOT_BUTTONS[i][0]), null))
                    .build();
        }
        builder.base(DialogBase.builder(Component.text(ROOT_TITLE, NamedTextColor.GOLD))
                        .canCloseWithEscape(true)
                        .pause(false)
                        .build())
                .type(DialogType.multiAction(List.of(buttons),
                        ActionButton.builder(Component.text(ROOT_EXIT, NamedTextColor.GRAY)).build(), MenuFlow.DIALOG_COLUMNS));
    }

    /** 根菜单某个入口的点击动作 id：{@code netherlink:menu_<页名>}。 */
    static Key clickId(String page) {
        return Key.key(ROOT_ID.namespace(), "menu_" + page);
    }

    // ------------------------------------------------------------------
    // 运行时：根菜单的点击 → 按玩家现开那一页
    // ------------------------------------------------------------------

    /**
     * 根菜单（静态）上的按钮没有 payload，靠 id 分辨点了哪个入口。事件在玩家所在的线程上触发，
     * 菜单动作一律在 global region 线程做（与聊天按钮的回调同一套）。
     */
    @EventHandler
    public void onCustomClick(PlayerCustomClickEvent event) {
        Key id = event.getIdentifier();
        if (!ROOT_ID.namespace().equals(id.namespace()) || !id.value().startsWith("menu_")) {
            return;
        }
        String page = id.value().substring("menu_".length());
        // 游戏里的点击来自 PlayerGameConnection（配置阶段的连接没有 Player，忽略）
        if (!(event.getCommonConnection() instanceof PlayerGameConnection game)) {
            return;
        }
        Player player = game.getPlayer();
        Bukkit.getGlobalRegionScheduler().execute(plugin, () -> menu.openDialogPage(player, page));
    }
}
