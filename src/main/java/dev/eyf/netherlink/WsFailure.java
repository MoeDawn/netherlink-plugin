package dev.eyf.netherlink;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 连不上 AstrBot 时，把 JDK 的原始报错翻译成「是什么问题、该怎么办」；连上后被断开时解释关闭码；
 * 启动时找出还没改过的默认配置。
 *
 * <p>⚠️ 这个类三端（Paper / Fabric / NeoForge）**逐字相同**（只有 package 一行不同），
 * 不依赖任何 MC 端的类：AstrBot 侧仓库的 {@code tests/test_mc_ws_logs.py} 会用 javac 把它编出来真跑用例。
 * 改一处就要改三处。
 *
 * <p>判据只看异常链上的类名与报错原文（{@link #explain(String, String, URI)}），
 * 这样用不着真的构造那些异常就能测；{@link #explain(Throwable, URI)} 只是把真实异常拆成这两样。
 */
public final class WsFailure {

    private WsFailure() {
    }

    /** 三端一致的配置默认值（与各端配置类、Paper 的 config.yml 模板里写死的值相同，守卫会核对）。 */
    public static final String DEFAULT_HOST = "127.0.0.1";
    public static final String DEFAULT_TOKEN = "change-me";
    public static final String DEFAULT_SERVER_NAME = "mc";

    // 原因编号
    public static final int UNKNOWN = 0;
    public static final int DNS = 1;
    public static final int PORT_UNREACHABLE = 2;
    public static final int REFUSED = 3;
    public static final int CERTIFICATE = 4;
    public static final int PLAIN_TO_TLS = 5;
    public static final int HANDSHAKE_REJECTED = 6;
    public static final int RESET = 7;

    private static final String[] LABELS = {
        "未知原因", "域名解析不了", "这个端口连不上", "端口上没人听",
        "证书不被信任", "明文连了加密端口", "握手被网页服务拒绝", "对方断开了连接",
    };
    private static final Pattern HTTP_STATUS = Pattern.compile("HTTP(?:/\\d(?:\\.\\d)?)?\\s++(\\d{3})");

    /** 真实异常 → 原因 + 怎么办；认不出来返回 null（调用方照原样打日志）。 */
    public static String explain(Throwable error, URI uri) {
        String[] parts = parts(error);
        return explain(parts[0], parts[1], uri);
    }

    /** 短标签：真实异常 →「这个端口连不上」这类几个字的原因。 */
    public static String label(Throwable error) {
        String[] parts = parts(error);
        return label(kind(parts[0], parts[1]));
    }

    public static String explain(String kinds, String message, URI uri) {
        String where = hostPort(uri);
        switch (kind(kinds, message)) {
            case DNS:
                return "域名解析不了：检查地址里的域名有没有拼错（" + text(uri) + "）";
            case PORT_UNREACHABLE:
                return where + " 连不上（10 秒内没有回应）。常见原因：① 这台 MC 服出不了这个端口 —— 面板服"
                        + "（如简幻欢）通常只放行 443，这时请在配置里填 url，走 wss://；② AstrBot 那边没开这个端口"
                        + "（查 ws_ports、防火墙、容器端口映射）；③ 地址或端口写错了";
            case REFUSED:
                if (isLoopback(uri)) {
                    return "连的是本机 " + where + "，但本机这个端口上没有 AstrBot：配置文件里的 host / port"
                            + " 看起来还没改。请改成 AstrBot 的地址和端口，或填 url";
                }
                return where + " 拒绝连接：能连到那台机器，但这个端口上没有程序在听。多半是 AstrBot 插件"
                        + "没监听这个端口（查 ws_ports、容器端口映射），或端口写错了";
            case CERTIFICATE:
                return "加密握手失败：" + text(uri) + " 的证书不被信任。① 地址写了 IP —— 证书是签给域名的，"
                        + "请写域名；② 用的是自签名证书 —— 换成正规证书（浏览器打开不报警的那种）";
            case PLAIN_TO_TLS:
                return "连上了 " + where + "，但对方不回明文：这个端口是加密端口（多半是 443），"
                        + "而地址用的是 ws://。请把地址改成 wss://";
            case HANDSHAKE_REJECTED: {
                String code = status(message);
                return "连上了 " + where + " 上的网页服务，但 WebSocket 握手被拒绝"
                        + (code.isEmpty() ? "" : "（HTTP " + code + "）")
                        + "：路径不对，或反向代理没把 WebSocket 头转过去。检查 url 里的路径与反向代理规则"
                        + "（proxy_pass 末尾要有 /，要转 Upgrade 头）";
            }
            case RESET:
                return "对方在握手时断开了连接：AstrBot 可能正在重启，或中间的反向代理拒绝了这次连接。会自动重试";
            default:
                return null;
        }
    }

    public static int kind(String kinds, String message) {
        String k = kinds == null ? "" : kinds;
        String m = message == null ? "" : message;
        if (k.contains("UnknownHost") || k.contains("UnresolvedAddress")) {
            return DNS;
        }
        if (k.contains("HttpConnectTimeout")) {
            return PORT_UNREACHABLE;
        }
        if (m.contains("header parser received no bytes")) {
            return PLAIN_TO_TLS;
        }
        if (k.contains("SSLHandshakeException") || k.contains("SSLException")) {
            return CERTIFICATE;
        }
        if (k.contains("ConnectException")) {
            return REFUSED;
        }
        if (k.contains("WebSocketHandshakeException")) {
            return HANDSHAKE_REJECTED;
        }
        if (m.contains("Connection reset") || m.contains("Connection closed")) {
            return RESET;
        }
        return UNKNOWN;
    }

    /** 原因编号 → 短标签。 */
    public static String label(int kind) {
        return kind >= 0 && kind < LABELS.length ? LABELS[kind] : LABELS[UNKNOWN];
    }

    /** 连上之后被 AstrBot 断开：按关闭码说明原因；不认识的码返回 null。 */
    public static String explainClose(int statusCode) {
        switch (statusCode) {
            case 4001:
                return "AstrBot 拒绝了握手：token 与 AstrBot 侧的 auth_token 不一致（或握手消息格式不对）。"
                        + "把配置里的 token 改成和 AstrBot 的一样";
            case 4002:
                return "被同一个 server-name 的新连接顶替（重连时正常）";
            case 4003:
                return "AstrBot 那边这个端口已经分给了另一台服：两台服连了同一个端口，"
                        + "请在 AstrBot 的 ws_ports 里给另一台单独指定端口";
            case 4004:
                return "另一台 MC 服用同一个 server-name 连着 AstrBot：每台服的 server-name 要不一样，否则会互相顶掉";
            case 4008:
                return "连上了但没在时限内完成握手：多半是网络很慢，或中间的代理在缓冲。会自动重连";
            case 4009:
                return "AstrBot 连续 90 秒没收到任何消息，判定连接已断：通常是网络中断，"
                        + "或中间的代理掐了空闲连接。会自动重连";
            case 1000:
                return "AstrBot 正常关闭了连接（它重启或卸载插件时会这样）。会自动重连";
            case 1001:
                return "AstrBot 那边离开了（正在重启时会这样）。会自动重连";
            default:
                return null;
        }
    }

    /** 还没改过的默认配置 → 每条一句提醒；都改过了返回空列表。 */
    public static List<String> untouched(String url, String host, String token, String serverName) {
        List<String> out = new ArrayList<>();
        boolean urlSet = url != null && !url.isBlank();
        if (!urlSet && DEFAULT_HOST.equals(host == null ? "" : host.trim())) {
            out.add("host 还是默认值 " + DEFAULT_HOST + "（指本机）：AstrBot 不在这台机器上时连不上。"
                    + "请改成 AstrBot 的地址和端口，或填 url");
        }
        if (DEFAULT_TOKEN.equals(token == null ? "" : token.trim())) {
            out.add("token 还是默认值 " + DEFAULT_TOKEN + "：AstrBot 侧改过 auth_token 的话会被拒绝。"
                    + "请改成和 AstrBot 的 auth_token 完全一致");
        }
        if (DEFAULT_SERVER_NAME.equals(serverName == null ? "" : serverName.trim())) {
            out.add("server-name 还是默认值 " + DEFAULT_SERVER_NAME + "：只有一台服时没问题；"
                    + "多台服时每台要不一样，否则会互相顶掉");
        }
        return out;
    }

    /** 异常链上的类名（空格隔开）与最里层那条报错原文。 */
    private static String[] parts(Throwable error) {
        StringBuilder kinds = new StringBuilder();
        String message = "";
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (kinds.length() > 0) {
                kinds.append(' ');
            }
            kinds.append(t.getClass().getSimpleName());
            if (t.getMessage() != null && !t.getMessage().isEmpty()) {
                message = t.getMessage(); // 最里层那条最具体
            }
        }
        return new String[] {kinds.toString(), message};
    }

    private static String status(String message) {
        Matcher m = HTTP_STATUS.matcher(message == null ? "" : message);
        return m.find() ? m.group(1) : "";
    }

    private static String hostPort(URI uri) {
        if (uri == null || uri.getHost() == null) {
            return "AstrBot";
        }
        int port = uri.getPort() >= 0 ? uri.getPort() : "wss".equals(uri.getScheme()) ? 443 : 80;
        return uri.getHost() + ":" + port;
    }

    private static boolean isLoopback(URI uri) {
        if (uri == null || uri.getHost() == null) {
            return false;
        }
        String host = uri.getHost();
        return host.startsWith("127.") || host.equals("localhost") || host.equals("::1") || host.equals("[::1]");
    }

    private static String text(URI uri) {
        return uri == null ? "（地址未知）" : uri.toString();
    }
}
