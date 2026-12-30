package dev.eyf.netherlink;

import io.papermc.paper.plugin.bootstrap.BootstrapContext;
import io.papermc.paper.plugin.bootstrap.PluginBootstrap;

/**
 * Paper 的 bootstrapper：只干一件事 —— 在服务器启动前把 G 键菜单的根对话框注册进对话框注册表，
 * 并加进 {@code #minecraft:quick_actions} 标签（按 G 直接打开，见 {@link DialogMenu}）。
 *
 * <p>插件本体仍由 Paper 默认方式创建（主类是无参构造），这里不碰。
 */
public final class NetherLinkBootstrap implements PluginBootstrap {

    @Override
    public void bootstrap(BootstrapContext context) {
        DialogMenu.registerRoot(context);
    }
}
