package dev.eyf.netherlink;

import java.net.URI;

/**
 * AstrBot 地址怎么定：配置里的 {@code url} 优先，没填才按老办法拼 {@code ws://host:port/ws}。
 *
 * <p>为什么要 {@code url}：面板服（如简幻欢）常常只放行 443 出站，{@code ws://主机:端口} 根本出不去；
 * 这时只能走 {@code wss://}，经反向代理转到 AstrBot 插件的端口 —— 整条地址由管理员写。
 *
 * <p>⚠️ 这个类三端（Paper / Fabric / NeoForge）**逐字相同**（只有 package 一行不同）：
 * 它不依赖任何 MC 端的类，所以能单独编译、单独测（AstrBot 侧仓库的
 * {@code tests/test_mc_ws_address.py} 会真的用 javac 编它再跑用例）。改一处就要改三处。
 */
public final class WsAddress {

    private WsAddress() {
    }

    /** 解析结果：{@code uri} 与 {@code error} 必有一个为 null。 */
    public static final class Result {
        public final URI uri;
        public final String error;

        private Result(URI uri, String error) {
            this.uri = uri;
            this.error = error;
        }

        public boolean valid() {
            return uri != null;
        }
    }

    /**
     * @param url  配置里的整条地址，空串或 null 表示没填
     * @param host 配置里的主机（url 没填时才用）
     * @param port 配置里的端口（url 没填时才用）
     */
    public static Result resolve(String url, String host, int port) {
        String u = url == null ? "" : url.trim();
        if (u.isEmpty()) {
            String h = host == null ? "" : host.trim();
            if (h.isEmpty()) {
                return new Result(null, "host 是空的：要么填 host / port，要么填 url");
            }
            return parse("ws://" + h + ":" + port + "/ws");
        }
        if (!u.startsWith("ws://") && !u.startsWith("wss://")) {
            return new Result(null, "url 必须以 ws:// 或 wss:// 开头，现在填的是 \"" + u + "\"");
        }
        return parse(u);
    }

    private static Result parse(String text) {
        try {
            URI uri = URI.create(text);
            if (uri.getHost() == null || uri.getHost().isEmpty()) {
                return new Result(null, "看不懂地址里的主机名 \"" + text + "\"");
            }
            return new Result(uri, null);
        } catch (IllegalArgumentException e) {
            return new Result(null, "地址不是合法的 URL \"" + text + "\"（" + e.getMessage() + "）");
        }
    }
}
