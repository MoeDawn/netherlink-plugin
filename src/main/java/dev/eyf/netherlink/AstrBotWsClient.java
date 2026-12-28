package dev.eyf.netherlink;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.bukkit.Bukkit;

/**
 * WebSocket 客户端：作为客户端主动连入 AstrBot 插件的 WS 服务端。
 *
 * <p>连接生命周期（握手鉴权、指数退避重连、心跳）。收到的消息通过主线程
 * 调度器回调 NetherLinkPlugin 处理。
 *
 * <p><b>2026-12-25 重连修复</b>：
 * <ul>
 *   <li>{@link #onError} 以前只打日志、不排重连 —— AstrBot 重启导致 TCP 被 RST
 *       时，JDK 可能只回调 onError 而不回调 onClose，客户端就此永久卡死。
 *       现在 onError 与 onClose 走同一条重连路径。</li>
 *   <li>握手 {@code sendText} 以前完全忽略返回的 Future —— 服务端刚重启、握手
 *       即被关闭时，一个已死的 socket 会被存进字段，既不心跳也不重连。
 *       现在发送失败立即关闭并重连。</li>
 *   <li>重连退避以前把秒数当 tick 用（{@code delay * 50L} 毫秒），实际是
 *       150ms~3s；现在按秒调度（3→6→12→24→48→60s）。</li>
 *   <li>心跳任务以前每次重连都新起一个、旧任务永不取消；现在只起一次。</li>
 *   <li>单飞保护：同一时刻最多一个连接尝试、一个待执行的重连任务。</li>
 *   <li>只有**当前连接**的死讯才排重连。陈旧连接的迟到回调若也排重连，会在新连接
 *       好好的时候再开一条，服务端踢掉旧的，旧的 onClose 又排重连 —— 重连风暴。</li>
 * </ul>
 */
public final class AstrBotWsClient implements WebSocket.Listener {

    private final NetherLinkPlugin plugin;
    private final URI uri;
    private final String token;
    private final HttpClient http;

    private volatile WebSocket socket;
    private volatile boolean shuttingDown = false;
    private volatile int retryDelay = 3; // 秒，指数退避：3 -> 6 -> 10（上限 10）

    /** 单飞：同一时刻最多一个连接尝试。 */
    private final AtomicBoolean connecting = new AtomicBoolean(false);
    /** 单飞：同一时刻最多一个待执行的重连任务。 */
    private final AtomicBoolean reconnectScheduled = new AtomicBoolean(false);
    /** 心跳任务只起一次；重连后它继续对当前 socket 工作。 */
    private final AtomicBoolean heartbeatStarted = new AtomicBoolean(false);
    /** 连续失败几次了；连上后清零。 */
    private int failures;
    /** 上一次打过的完整说明：一样的原因不再重复打。 */
    private String lastExplain;
    /** 还没改过的默认配置（启动时算好，第一次连接失败时一并打出来）。 */
    private final java.util.List<String> configHints;

    /** 指令 id -> 发出时间，用于超时兜底与防重复回执。 */
    private final Map<String, Long> pendingCommands = new ConcurrentHashMap<>();

    /** @param uri 由 {@link WsAddress#resolve} 解析好的地址（{@code ws://} 或 {@code wss://}）。 */
    public AstrBotWsClient(NetherLinkPlugin plugin, URI uri, String token,
                           java.util.List<String> configHints) {
        this.plugin = plugin;
        this.token = token;
        this.configHints = configHints;
        this.uri = uri;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    public boolean isConnected() {
        WebSocket s = socket;
        return s != null && !s.isOutputClosed();
    }

    /** 发送一行 JSON 到 AstrBot；未连接或发送失败时返回 false。 */
    public boolean send(String json) {
        WebSocket s = socket;
        if (s == null || s.isOutputClosed()) {
            return false;
        }
        try {
            CompletableFuture<?> future = s.sendText(json, true);
            if (future != null) {
                future.whenComplete((v, err) -> {
                    if (err != null) {
                        failAndReconnect(s, err);
                    }
                });
            }
            return true;
        } catch (Throwable t) {
            failAndReconnect(s, t);
            return false;
        }
    }

    /** 建立连接并开始后台重连循环（异步）。 */
    public void connect() {
        shuttingDown = false;
        connecting.set(false);
        reconnectScheduled.set(false);
        attemptConnect();
    }

    private void attemptConnect() {
        if (shuttingDown) {
            return;
        }
        if (isConnected()) {
            return; // 已有健康连接：迟到的重连定时器不该再开一条
        }
        if (!connecting.compareAndSet(false, true)) {
            return; // 已有一个尝试在飞
        }
        reconnectScheduled.set(false);
        plugin.getLogger().info("正在连接 AstrBot: " + uri);
        http.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .buildAsync(uri, this)
                .whenComplete((ws, err) -> {
                    if (err != null) {
                        connecting.set(false);
                        logConnectFailure(err);
                        scheduleReconnect();
                        return;
                    }
                    if (shuttingDown) {
                        // 卸载期间才完成的连接：绝不能存进字段——shutdown() 早就跑完了，
                        // 那个 socket 会永远没人关。
                        connecting.set(false);
                        closeQuietly(ws);
                        return;
                    }
                    socket = ws;
                    retryDelay = 3; // 连上后重置退避
                    int failedBefore = failures;
                    failures = 0;
                    lastExplain = null;
                    if (ws.isOutputClosed() || ws.isInputClosed()) {
                        // 回调可能早于这里执行：连接在登记之前就被对端关了。
                        // 不检查的话会把一个死 socket 留在字段里。
                        failAndReconnect(ws, new IllegalStateException("连接在握手前已关闭"));
                        return;
                    }
                    // 握手：token 校验由 AstrBot 侧完成，失败会被对方关闭。
                    // 🔴 必须接住 sendText 的同步异常与异步失败：服务端刚重启时
                    //    这一步会失败，忽略它等于把一个死 socket 留在字段里。
                    CompletableFuture<?> hello;
                    try {
                            // features：这版插件会的能力位。AstrBot 见不到 enchant_merge 就不发
                            // 附魔增删（老版本把它当整包组件，改一次冲掉一套）。
                        hello = ws.sendText("{\"type\":\"hello\",\"token\":\"" + token
+ "\",\"server_name\":\"" + plugin.serverName() + "\",\"features\":[\"enchant_merge\"]}", true);
                    } catch (Throwable t) {
                        failAndReconnect(ws, t);
                        return;
                    }
                    if (hello != null) {
                        hello.whenComplete((v, e) -> {
                            if (e != null) {
                                failAndReconnect(ws, e);
                                return;
                            }
                            // 握手发出去了：把在线玩家的好感问一遍（本地菜单显示用）。
                            // hello 排在前面，AstrBot 那边先鉴权后处理，顺序有保证
                            if (socket == ws) {
                                plugin.onAstrBotReady();
                            }
                        });
                    }
                    plugin.getLogger().info("已连接 AstrBot，握手已发送"
                            + (failedBefore > 0 ? "（之前连续失败 " + failedBefore + " 次）" : ""));
                    startHeartbeat();
                    connecting.set(false);
                });
    }

    /**
     * 连接或握手失败：清掉当前 socket 并安排重连。
     *
     * <p>只对**当前连接**生效。陈旧连接的迟到回调说明不了当前连接的健康状况：
     * 据此重连会在新连接好好的时候再开一条，服务端踢掉旧的，旧的 onClose 又排
     * 重连 —— 每个退避周期来一次、永不停。
     */
    private void failAndReconnect(WebSocket ws, Throwable cause) {
        if (socket != ws) {
            closeQuietly(ws);
            return;
        }
        socket = null;
        connecting.set(false);
        plugin.getLogger().warning("与 AstrBot 的连接失败，准备重连: " + described(cause));
        closeQuietly(ws);
        scheduleReconnect();
    }

    /**
     * 连接失败：第一次、以及原因变了的时候打完整说明（是什么问题、怎么办），之后每次只打一行带次数的
     * 短日志，免得每 10 秒刷一屏同一段话。原因与办法的措辞在 WsFailure 里（三端逐字相同）。
     */
    private void logConnectFailure(Throwable err) {
        failures++;
        String why = WsFailure.explain(err, uri);
        String head = "连接 AstrBot 失败（" + uri + "，第 " + failures + " 次，稍后自动重试）";
        if (why == null) {
            plugin.getLogger().warning(head + ": " + err);
        } else if (!why.equals(lastExplain)) {
            lastExplain = why;
            plugin.getLogger().warning(head + ": " + why);
            for (String hint : configHints) {
                plugin.getLogger().warning("    配置提醒：" + hint);
            }
        } else {
            plugin.getLogger().warning(head + "，原因同上一条（" + WsFailure.label(err) + "）");
        }
    }

    /** 把翻译出来的原因接在原始报错后面；认不出来就只有原始报错。 */
    private String described(Throwable error) {
        String raw = error.getMessage();
        String why = WsFailure.explain(error, uri);
        return (raw == null ? error.toString() : raw) + (why == null ? "" : "。" + why);
    }

    /** 关闭码的解释，前面带句号；不认识的码是空串。 */
    private static String closeNote(int statusCode) {
        String why = WsFailure.explainClose(statusCode);
        return why == null ? "" : "。" + why;
    }

    private void scheduleReconnect() {
        if (shuttingDown) {
            return;
        }
        if (!reconnectScheduled.compareAndSet(false, true)) {
            return; // 已经有一个重连任务在等
        }
        long delay = retryDelay;
        // ⚠️ 单位是**秒**：旧实现写成 delay * 50L 毫秒（那是 tick 换算），
        //    实际退避只有 150ms~3s。
        // 上限取 10 秒而不是常见的 60 秒：一次重连只是 TCP 握手，代价极小；
        // 而 AstrBot 重启完之后 MC 端还要多等最多一分钟，是玩家能感知的损失。
        retryDelay = (int) Math.min(retryDelay * 2L, 10L);
        try {
            Bukkit.getAsyncScheduler().runDelayed(plugin, t -> {
                reconnectScheduled.set(false);
                attemptConnect();
            }, delay * 1000L, TimeUnit.MILLISECONDS);
        } catch (Throwable e) {
            reconnectScheduled.set(false);
            plugin.getLogger().warning("安排重连失败（插件可能已卸载）: " + e.getMessage());
        }
    }

    /** 每 15 秒发送心跳。只启动一次；重连后继续对当前 socket 工作。 */
    private void startHeartbeat() {
        if (!heartbeatStarted.compareAndSet(false, true)) {
            return;
        }
        Bukkit.getAsyncScheduler().runAtFixedRate(plugin, t -> {
            if (!shuttingDown && isConnected()) {
                send("{\"type\":\"heartbeat\"}");
                checkCommandTimeouts();
            }
        }, 15_000L, 15_000L, TimeUnit.MILLISECONDS);
    }

    /** 清理超过 15 秒未回执的指令（AstrBot 侧已超时兜底，这里仅释放内存）。 */
    private void checkCommandTimeouts() {
        long now = System.currentTimeMillis();
        pendingCommands.entrySet().removeIf(e -> now - e.getValue() > 15_000);
    }

    public void shutdown() {
        shuttingDown = true;
        connecting.set(false);
        reconnectScheduled.set(false);
        WebSocket s = socket;
        socket = null;
        if (s != null) {
            try {
                s.sendClose(WebSocket.NORMAL_CLOSURE, "shutdown");
            } catch (Throwable ignored) {
                // 关闭失败不影响卸载
            }
        }
    }

    private static void closeQuietly(WebSocket ws) {
        if (ws == null) {
            return;
        }
        try {
            ws.abort();
        } catch (Throwable ignored) {
            // 已关闭
        }
    }

    // ------------------------------------------------------------------
    // WebSocket.Listener 回调（在 HttpClient 的线程上触发）
    // ------------------------------------------------------------------
    @Override
    public void onOpen(WebSocket ws) {
        ws.request(1);
    }

    @Override
    public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
        String msg = data.toString();
        // 切回异步线程解析，避免阻塞 IO 线程。
        try {
            Bukkit.getAsyncScheduler().runNow(plugin, t -> {
                try {
                    plugin.onWsMessage(msg);
                } catch (Throwable e) {
                    plugin.getLogger().warning("处理 WS 消息失败: " + e.getMessage());
                }
            });
        } finally {
            // 必须补回 request(1)：接收是「按需拉取」的，回调里不 request 会永久停派。
            ws.request(1);
        }
        return null;
    }

    @Override
    public CompletionStage<?> onPing(WebSocket ws, ByteBuffer message) {
        // 显式回 Pong：服务端 aiohttp 的 heartbeat 依赖它判断连接是否还活着。
        try {
            ws.sendPong(message);
        } catch (Throwable ignored) {
            // 输出侧已关时会抛；onClose/onError 会接手
        }
        ws.request(1);
        return null;
    }

    @Override
    public CompletionStage<?> onPong(WebSocket ws, ByteBuffer message) {
        ws.request(1);
        return null;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
        plugin.getLogger().warning("与 AstrBot 的连接关闭: " + statusCode + " " + reason + closeNote(statusCode));
        if (socket != ws) {
            return null; // 陈旧连接的关闭，与当前连接无关
        }
        socket = null;
        scheduleReconnect();
        return null;
    }

    @Override
    public void onError(WebSocket ws, Throwable error) {
        // 🔴 以前这里只打日志。AstrBot 重启时 TCP 被 RST，JDK 只回调 onError、
        //    不回调 onClose —— 不在这里排重连，客户端就永久断连。
        plugin.getLogger().warning("WS 错误: " + described(error));
        if (socket != ws) {
            closeQuietly(ws);
            return; // 陈旧连接的错误，与当前连接无关
        }
        socket = null;
        closeQuietly(ws);
        scheduleReconnect();
    }
}
