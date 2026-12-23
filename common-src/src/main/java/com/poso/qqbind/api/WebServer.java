package com.poso.qqbind.api;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.poso.qqbind.QQBindConfig;
import com.poso.qqbind.api.exception.BusinessException;
import com.poso.qqbind.api.exception.InvalidParameterException;
import com.poso.qqbind.api.exception.ResourceNotFoundException;
import com.poso.qqbind.api.handler.BaseHandler;
import com.poso.qqbind.api.handler.ConsoleCommandHandler;
import com.poso.qqbind.api.holder.PlatformInfoHolder;
import com.poso.qqbind.api.response.ErrorCode;
import com.poso.qqbind.core.*;
import com.poso.qqbind.official.OfficialHttpHandler;
import com.poso.qqbind.server.ServerProviderHolder;
import com.poso.qqbind.storage.DataStorage;
import com.poso.qqbind.storage.RemoteStorage;
import com.poso.qqbind.utils.StatUtils;
import com.poso.qqbind.utils.StatsBulkReader;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitlesAnimationPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.concurrent.Executors;

/**
 * HTTP API 服务类，基于 Java 内置 {@link com.sun.net.httpserver.HttpServer} 实现.
 * @author : Ban
 * @version : 1.0
 * @createTime: 2026-09-05  00:30
 * @since : 1.0
 */
public class WebServer {
    private static final Logger LOGGER = LoggerFactory.getLogger(WebServer.class);
    private final BindingManager bindingManager;
    private HttpServer server;

    public WebServer(BindingManager bindingManager) {
        this.bindingManager = bindingManager;
    }

    public void start() {
        if (QQBindConfig.getLoadError() != null) {
            LOGGER.error("配置文件未被成功解析，模组按内置默认值运行，HTTP API 不启动（绑定/解绑/查询/在线/TPS 等接口全部不可用）。"
                    + "根因见上一条 QQBindConfig 的解析失败日志。");
            return;
        }
        if (QQBindConfig.isApiTokenUnsafe()) {
            LOGGER.error("配置文件里的 apiToken 缺失、为空或仍是默认占位值，已拒绝启动 HTTP API（否则任何人可调用绑定/解绑/白名单接口）。"
                    + "请在 config/qqbind/qqbind-config.jsonc（旧版 .json 也兼容）中将 apiToken 设置为随机长字符串，并与 QQ 机器人插件保持一致后重启服务器。");
            return;
        }
        if (QQBindConfig.isConsoleTokenWeak()) {
            LOGGER.error("检测到 consoleToken 已设置但强度不足（短于 16 位或仍是占位值），已拒绝启动 HTTP API。"
                    + "控制台命令接口等同于服务器控制台权限，请改用随机长字符串后重启服务器；"
                    + "若不需要该接口，将 consoleToken 置空即可——注意引号里哪怕只留一个空格也会被当成已设置。");
            return;
        }
        try {
            int port = QQBindConfig.HTTP_PORT;
            String bindHost = QQBindConfig.HTTP_BIND_HOST;
            server = HttpServer.create(new InetSocketAddress(bindHost, port), 0);
            if (!"127.0.0.1".equals(bindHost) && !"localhost".equals(bindHost)) {
                LOGGER.warn("HTTP API 正在监听 {}:{}，可被其他网段访问。若机器人部署在本机，建议将 httpBindHost 设为 127.0.0.1；跨服部署时请使用内网地址并配合防火墙限制来源。", bindHost, port);
            }

            // 注册路由
            server.createContext(OfficialHttpHandler.PREFIX, new OfficialHttpHandler(
                    BindingBootstrap::authorizeOfficialHttp, BindingBootstrap::dispatchOfficialHttp));
            server.createContext("/api/bind", new BindHandler());
            server.createContext("/api/unbind", new UnbindHandler());
            server.createContext("/api/check", new CheckHandler());
            server.createContext("/api/status", new StatusHandler());
            server.createContext("/api/stats", new StatsHandler());
            server.createContext("/api/stats/all", new StatsAllHandler());
            server.createContext("/api/tps", new TpsHandler());
            server.createContext("/api/broadcast", new BroadcastHandler());
            server.createContext("/api/validate_token", new ValidateTokenHandler());
            server.createContext("/api/cache/invalidate", new CacheInvalidateHandler());
            server.createContext("/api/sync_binding", new SyncBindingHandler());
            server.createContext("/api/whitelist_check", new WhitelistCheckHandler());
            if (QQBindConfig.isConsoleEnabled()) {
                server.createContext("/api/console", new ConsoleCommandHandler());
                LOGGER.warn("已启用控制台命令接口 /api/console（等同于服务器控制台权限）。"
                        + "请确认 httpBindHost 为 127.0.0.1 或内网地址并在防火墙限制来源；consoleToken 泄露即控制台泄露。");
            }

            server.setExecutor(Executors.newCachedThreadPool());
            server.start();
            LOGGER.info("HTTP Server started on {}:{}", bindHost, port);

            // 开服 60 秒后预热批量统计缓存：避开启动峰值，玩家第一次查榜单不用等全量扫描
            Thread warmup = new Thread(() -> {
                try {
                    Thread.sleep(60_000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                MinecraftServer srv = ServerProviderHolder.get().getCurrentServer();
                if (srv != null) {
                    StatsBulkReader.warmUp(srv);
                }
            }, "QQBind-StatsWarmup");
            warmup.setDaemon(true);
            warmup.start();
        } catch (IOException e) {
            LOGGER.error("Failed to start HTTP server (check httpBindHost/httpPort config)", e);
        }
    }

    public void stop() {
        if (server != null) {
            server.stop(0);
            LOGGER.info("HTTP Server stopped");
        }
    }

    // ========== 处理器实现（继承 BaseHandler） ==========

    /**
     * 绑定处理器 - POST /api/bind
     * 支持两种模式：
     * 1) 传统模式：{"qq": "123456789", "gameId": "player"}
     * 2) 令牌模式：{"token": "778899", "qq": "123456789"}
     */
    private class BindHandler extends BaseHandler {
        @Override
        protected void doHandle(HttpExchange exchange) throws Exception {
            if (!validateMethod(exchange, "POST")) return;
            if (!validateAuth(exchange)) return;

            String body = readRequestBody(exchange);
            JsonObject json = gson.fromJson(body, JsonObject.class);
            String qq = json.has("qq") ? json.get("qq").getAsString() : null;
            String gameId = json.has("gameId") ? json.get("gameId").getAsString() : null;
            String token = json.has("token") ? json.get("token").getAsString() : null;

            if (qq == null || qq.isEmpty()) {
                throw new InvalidParameterException(ErrorCode.MISSING_QQ);
            }

            // 模式1：传统模式（提供 gameId）
            if (gameId != null && !gameId.isEmpty()) {
                BindingManager.BindResult result = bindingManager.bind(qq, gameId);
                if (result.success) {
                    JsonObject data = new JsonObject();
                    data.addProperty("gameId", gameId);
                    data.addProperty("qq", qq);
                    sendSuccess(exchange, data);
                } else {
                    // 业务失败，使用适当的错误码
                    ErrorCode errorCode = result.message.contains("已被绑定") ? ErrorCode.GAME_ID_ALREADY_BOUND : ErrorCode.BIND_FAILED;
                    sendError(exchange, errorCode);
                }
                return;
            }

            // 模式2：令牌模式（提供 token）
            if (token != null && !token.isEmpty()) {
                String ip = clientIp(exchange);
                if (TokenRateLimiter.isBlocked(ip) || TokenRateLimiter.isTokenBlocked(token)) {
                    throw new BusinessException(ErrorCode.RATE_LIMITED);
                }
                String gameIdFromToken = TokenManager.validateAndUseToken(token, qq);
                if (gameIdFromToken == null) {
                    TokenRateLimiter.recordFailure(ip, token);
                    throw new InvalidParameterException(ErrorCode.INVALID_TOKEN);
                }
                TokenRateLimiter.recordSuccess(ip);
                BindingManager.BindResult result = bindingManager.bind(qq, gameIdFromToken);
                if (result.success) {
                    JsonObject data = new JsonObject();
                    data.addProperty("gameId", gameIdFromToken);
                    data.addProperty("qq", qq);
                    sendSuccess(exchange, data);
                } else {
                    sendError(exchange, ErrorCode.BIND_FAILED);
                }
                return;
            }

            // 既无 gameId 也无 token
            throw new InvalidParameterException(ErrorCode.MISSING_GAME_ID_OR_TOKEN);
        }
    }

    /**
     * 解绑处理器 - POST /api/unbind
     * 请求体: {"gameId": "player"} 或 {"qq": "123456789"}
     */
    private class UnbindHandler extends BaseHandler {
        @Override
        protected void doHandle(HttpExchange exchange) throws Exception {
            if (!validateMethod(exchange, "POST")) return;
            if (!validateAuth(exchange)) return;

            String body = readRequestBody(exchange);
            JsonObject json = gson.fromJson(body, JsonObject.class);
            String gameId = json.has("gameId") ? json.get("gameId").getAsString() : null;
            String qq = json.has("qq") ? json.get("qq").getAsString() : null;

            boolean result;
            String message;

            if (gameId != null && !gameId.isEmpty()) {
                result = bindingManager.unbindByGameId(gameId);
                message = result ? "Unbound successfully" : "Game ID not found";
                if (!result) throw new ResourceNotFoundException(ErrorCode.GAME_ID_NOT_FOUND);
            } else if (qq != null && !qq.isEmpty()) {
                result = bindingManager.unbindByQQ(qq);
                message = result ? "Unbound successfully" : "QQ not found";
                if (!result) throw new ResourceNotFoundException(ErrorCode.QQ_NOT_FOUND);
            } else {
                throw new InvalidParameterException(ErrorCode.MISSING_PARAMETER);
            }

            JsonObject data = new JsonObject();
            data.addProperty("message", message);
            sendSuccess(exchange, data);
        }
    }

    /**
     * 检查处理器 - GET /api/check
     * 支持参数: ?gameId=player 或 ?qq=123456789
     */
    private class CheckHandler extends BaseHandler {
        @Override
        protected void doHandle(HttpExchange exchange) throws Exception {
            if (!validateMethod(exchange, "GET")) return;
            if (!validateAuth(exchange)) return;

            String query = exchange.getRequestURI().getQuery();
            String gameId = getQueryParam(query, "gameId");
            String qq = getQueryParam(query, "qq");

            if ((gameId == null || gameId.isEmpty()) && (qq == null || qq.isEmpty())) {
                throw new InvalidParameterException(ErrorCode.MISSING_PARAMETER);
            }

            JsonObject responseData = new JsonObject();
            if (gameId != null && !gameId.isEmpty()) {
                boolean exists = bindingManager.isBound(gameId);
                responseData.addProperty("gameId", gameId);
                responseData.addProperty("bound", exists);
                if (exists) {
                    responseData.addProperty("qq", bindingManager.getQQ(gameId));
                }
            } else {
                String boundGameId = bindingManager.getGameIdByQQ(qq);
                boolean exists = (boundGameId != null);
                responseData.addProperty("qq", qq);
                responseData.addProperty("bound", exists);
                if (exists) {
                    responseData.addProperty("gameId", boundGameId);
                }
            }
            sendSuccess(exchange, responseData);
        }
    }

    /**
     * 状态处理器 - GET /api/status
     * 返回本服在线玩家列表、人数、TPS、版本、延迟等
     */
    private class StatusHandler extends BaseHandler {
        @Override
        protected void doHandle(HttpExchange exchange) throws Exception {
            if (!validateMethod(exchange, "GET")) return;
            if (!validateAuth(exchange)) return;

            MinecraftServer server = ServerProviderHolder.get().getCurrentServer();
            if (server == null) {
                throw new BusinessException(ErrorCode.SERVER_NOT_AVAILABLE);
            }

            // 游戏状态（玩家列表、延迟、TPS、MOTD 等）必须在主线程做快照：
            // 玩家列表是普通 ArrayList，统计计数器非线程安全，HTTP 线程直接读会撕裂数据或 CME
            JsonObject gameInfo = MainThread.call(3000, WebServer.this::collectStatusSnapshot);

            JsonObject serverInfo = new JsonObject();
            serverInfo.addProperty("name", "本服");
            serverInfo.addProperty("online_players", gameInfo.get("online_players").getAsInt());
            serverInfo.addProperty("max_players", gameInfo.get("max_players").getAsInt());
            serverInfo.addProperty("version", gameInfo.get("version").getAsString());
            serverInfo.addProperty("motd", gameInfo.get("motd").getAsString());
            for (String metric : new String[]{"tps", "mspt", "tps_real", "latency"}) {
                if (gameInfo.has(metric)) {
                    serverInfo.addProperty(metric, gameInfo.get(metric).getAsDouble());
                }
            }
            serverInfo.add("players", gameInfo.getAsJsonArray("players"));

            // 存储与数据库连接状态（供机器人端展示降级提示）
            serverInfo.addProperty("storage_mode", QQBindConfig.STORAGE_MODE);
            // 白名单校验开关当前值：机器人配置页要显示，读的是静态字段，不必进主线程快照
            serverInfo.addProperty("whitelist_check_enabled", QQBindConfig.ENABLE_WHITELIST_CHECK);
            // 新版本才提供官方 V2 在线写入口；旧模组没有该字段，插件据此退回只读。
            serverInfo.addProperty("whitelist_check_writable", true);
            DataStorage storage = bindingManager == null ? null : bindingManager.getStorage();
            if (QQBindConfig.isOfficialBindingSelected()) {
                serverInfo.addProperty("storage_type", "qq_official");
                serverInfo.addProperty("binding_ready", BindingBootstrap.officialBindingReadyFast());
                serverInfo.addProperty("binding_runtime", BindingBootstrap.status());
                serverInfo.addProperty("db_state", "unknown");
            } else if (storage instanceof RemoteStorage) {
                serverInfo.addProperty("db_available", ((RemoteStorage) storage).isDbAvailable());
            } else {
                serverInfo.addProperty("db_available", false);
            }

            PlayerActivityManager.LastActivityInfo lastActivity = PlayerActivityManager.getLastActivity();
            if (lastActivity != null) {
                serverInfo.addProperty("last_activity_time", lastActivity.timestamp);
                serverInfo.addProperty("last_activity_player", lastActivity.playerName);
            } else {
                serverInfo.addProperty("last_activity_time", 0);
                serverInfo.addProperty("last_activity_player", "");
            }

            sendSuccess(exchange, serverInfo);
        }
    }

    /**
     * 在主线程收集 /api/status 需要的游戏状态快照（只做读取，返回纯 JSON 数据）。
     */
    private JsonObject collectStatusSnapshot(MinecraftServer server) {
        JsonObject info = new JsonObject();
        info.addProperty("online_players", server.getPlayerCount());
        info.addProperty("max_players", server.getMaxPlayers());
        info.addProperty("version", PlatformInfoHolder.getDisplay());
        info.addProperty("motd", server.getMotd());
        addTickMetrics(info);

        Collection<ServerPlayer> players = server.getPlayerList().getPlayers();
        // 延迟取在线玩家 ping 的均值；读取口没注入或没人在线时省略字段，别拿 0 冒充低延迟
        OptionalDouble avgLatency = players.stream()
                .mapToInt(PlayerPing::get)
                .filter(ms -> ms >= 0)
                .average();
        if (avgLatency.isPresent()) {
            info.addProperty("latency", avgLatency.getAsDouble());
        }

        JsonArray playersArray = new JsonArray();
        for (ServerPlayer player : players) {
            JsonObject p = new JsonObject();
            p.addProperty("name", player.getName().getString());
            p.addProperty("uuid", player.getUUID().toString());
            p.addProperty("is_premium", true);
            playersArray.add(p);
        }
        info.add("players", playersArray);
        return info;
    }

    /**
     * 玩家统计处理器 - GET /api/stats/{player}
     * 注意：路径参数解析在 handler 中处理
     */
    private class StatsHandler extends BaseHandler {
        @Override
        protected void doHandle(HttpExchange exchange) throws Exception {
            if (!validateMethod(exchange, "GET")) return;
            if (!validateAuth(exchange)) return;

            String path = exchange.getRequestURI().getPath();
            String[] segments = path.split("/");
            if (segments.length < 4) {
                throw new InvalidParameterException(ErrorCode.MISSING_PLAYER_NAME);
            }
            String playerName = segments[3];

            MinecraftServer server = ServerProviderHolder.get().getCurrentServer();
            if (server == null) {
                throw new BusinessException(ErrorCode.SERVER_NOT_AVAILABLE);
            }

            Map<String, Object> statsMap;
            // 在线玩家的统计读取必须在主线程做（StatsCounter 为非线程安全 map，
            // 主线程 tick 中并发累加，HTTP 线程直接读可能拿到 rehash 中间态）
            Map<String, Object> onlineStats = MainThread.call(3000, srv -> {
                ServerPlayer online = srv.getPlayerList().getPlayerByName(playerName);
                return online == null ? null : com.poso.qqbind.utils.StatUtils.getPlayerStats(online);
            });
            if (onlineStats != null) {
                statsMap = onlineStats;
            } else {
                // 玩家离线：从磁盘读取
                statsMap = com.poso.qqbind.utils.OfflineStatsReader.getPlayerStatsFromDisk(server, playerName);
                if (statsMap == null) {
                    throw new ResourceNotFoundException(ErrorCode.PLAYER_NOT_FOUND);
                }
            }

            JsonObject response = new JsonObject();
            for (Map.Entry<String, Object> entry : statsMap.entrySet()) {
                Object val = entry.getValue();
                if (val instanceof Number) {
                    response.addProperty(entry.getKey(), (Number) val);
                } else if (val instanceof Boolean) {
                    response.addProperty(entry.getKey(), (Boolean) val);
                } else {
                    response.addProperty(entry.getKey(), val.toString());
                }
            }
            sendSuccess(exchange, response);
        }
    }

    /**
     * 全服批量统计处理器 - GET /api/stats/all?keys=play_time,deaths,mob_kills,fish_caught
     * 排行榜用：一次取回全服玩家的累计值，排序与名次由插件侧计算。
     */
    private class StatsAllHandler extends BaseHandler {
        @Override
        protected void doHandle(HttpExchange exchange) throws Exception {
            if (!validateMethod(exchange, "GET")) return;
            if (!validateAuth(exchange)) return;

            MinecraftServer server = ServerProviderHolder.get().getCurrentServer();
            if (server == null) {
                throw new BusinessException(ErrorCode.SERVER_NOT_AVAILABLE);
            }

            String raw = getQueryParam(exchange.getRequestURI().getQuery(), "keys");
            List<String> keys = new ArrayList<>();
            if (raw == null || raw.isEmpty()) {
                keys.addAll(StatUtils.RANK_STAT_KEYS.keySet());
            } else {
                for (String part : raw.split(",")) {
                    String key = part.trim();
                    if (StatUtils.RANK_STAT_KEYS.containsKey(key) && !keys.contains(key)) {
                        keys.add(key);
                    }
                }
                if (keys.isEmpty()) {
                    throw new InvalidParameterException("未知的统计项");
                }
            }
            sendSuccess(exchange, StatsBulkReader.collect(server, keys));
        }
    }

    /**
     * TPS 处理器 - GET /api/tps
     */
    private class TpsHandler extends BaseHandler {
        @Override
        protected void doHandle(HttpExchange exchange) throws Exception {
            if (!validateMethod(exchange, "GET")) return;
            if (!validateAuth(exchange)) return;

            MinecraftServer server = ServerProviderHolder.get().getCurrentServer();
            if (server == null) {
                throw new BusinessException(ErrorCode.SERVER_NOT_AVAILABLE);
            }

            // 指标由主线程每 tick 发布，这里只读 volatile，不必再回主线程（也就不存在
            // 主线程卡住时 HTTP 等 3 秒的问题）；主线程卡住会让 TickTracker 判定为"未测得"
            JsonObject data = new JsonObject();
            addTickMetrics(data);
            sendSuccess(exchange, data);
        }
    }

    /**
     * 广播处理器 - POST /api/broadcast
     * 请求体: {"message": "Hello"}
     * 在游戏屏幕中央显示消息（Title）
     */
    private class BroadcastHandler extends BaseHandler {
        @Override
        protected void doHandle(HttpExchange exchange) throws Exception {

            if (!validateMethod(exchange, "POST")) return;
            if (!validateAuth(exchange)) return;

            String body = readRequestBody(exchange);
            JsonObject json = gson.fromJson(body, JsonObject.class);
            String message = json.has("message") ? json.get("message").getAsString() : null;
            if (message == null || message.isEmpty()) {
                throw new InvalidParameterException(ErrorCode.MISSING_PARAMETER);
            }

            MinecraftServer server = ServerProviderHolder.get().getCurrentServer();
            if (server == null) {
                throw new BusinessException(ErrorCode.SERVER_NOT_AVAILABLE);
            }

            // 构建屏幕中央显示的消息
            Component titleComponent = Component.literal(message);

            // 发包整体在主线程执行；HTTP 线程只通过主线程快照拿一个展示用人数
            int playerCount = MainThread.call(3000, srv -> srv.getPlayerList().getPlayers().size());
            MainThread.post(() -> {
                for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                    // 发送大标题
                    player.connection.send(new ClientboundSetTitleTextPacket(titleComponent));
                    // 设置动画：淡入10 tick，停留200 tick，淡出10 tick
                    player.connection.send(new ClientboundSetTitlesAnimationPacket(10, 200, 10));
                }
            });

            LOGGER.info("Broadcast title queued for {} players: {}", playerCount, message);

            // 返回成功响应
            JsonObject data = new JsonObject();
            data.addProperty("message", "广播已发送");
            data.addProperty("player_count", playerCount);
            sendSuccess(exchange, data);
        }
    }

    /**
     * 令牌验证处理器 - GET /api/validate_token
     * 用于机器人端查询令牌的有效性，并返回对应的 gameId 和 serverId。
     * 请求参数: ?token=123456
     */
    private class ValidateTokenHandler extends BaseHandler {
        @Override
        protected void doHandle(HttpExchange exchange) throws Exception {
            if (!validateMethod(exchange, "GET")) return;
            if (!validateAuth(exchange)) return;

            String query = exchange.getRequestURI().getQuery();
            String token = getQueryParam(query, "token");
            if (token == null || token.isEmpty()) {
                throw new InvalidParameterException(ErrorCode.MISSING_PARAMETER);
            }

            TokenManager.TokenInfo info = TokenManager.validateTokenOnly(token);
            String ip = clientIp(exchange);
            if (TokenRateLimiter.isBlocked(ip) || TokenRateLimiter.isTokenBlocked(token)) {
                throw new BusinessException(ErrorCode.RATE_LIMITED);
            }
            if (info == null) {
                TokenRateLimiter.recordFailure(ip, token);
                throw new InvalidParameterException(ErrorCode.INVALID_TOKEN);
            }
            TokenRateLimiter.recordSuccess(ip);

            JsonObject data = new JsonObject();
            data.addProperty("valid", true);
            data.addProperty("gameId", info.getGameId());
            data.addProperty("serverId", info.getServerId());
            sendSuccess(exchange, data);
        }
    }

    /**
     * 白名单校验开关 - POST /api/whitelist_check
     * 请求体: {"enabled": false}
     *
     * 各读取点（进服判定、在线重校验）都是即时读这个静态字段，所以改完即时生效，不需要重启。
     * 同时写回配置文件，否则服务器下次重启会回到旧值。
     * 关闭时必须顺手放开当前在线的受限玩家：负责解除限制的重校验本身也被这个开关拦着，
     * 不顺手处理的话，玩家会停在「已经动不了」的状态，看上去就像开关没起作用。
     */
    private class WhitelistCheckHandler extends BaseHandler {
        @Override
        protected void doHandle(HttpExchange exchange) throws Exception {
            if (!validateMethod(exchange, "POST")) return;
            if (!validateAuth(exchange)) return;

            String body = readRequestBody(exchange);
            JsonObject json = body == null || body.isEmpty() ? null : gson.fromJson(body, JsonObject.class);
            if (json == null || !json.has("enabled") || !json.get("enabled").isJsonPrimitive()) {
                throw new InvalidParameterException("缺少 enabled 字段（true/false）");
            }
            boolean enabled = json.get("enabled").getAsBoolean();
            // 官方模式下旧 setWhitelistCheck 会直接返回 false 且不改内存值，导致面板显示
            // 已开启、实际登录校验仍关闭。这里按当前绑定平台走各自的安全入口。
            boolean official = QQBindConfig.isOfficialBindingSelected();
            boolean persisted = official
                    ? QQBindConfig.applyOfficialWhitelistCheck(enabled)
                    : QQBindConfig.setWhitelistCheck(enabled);

            int online = 0;
            int released = 0;
            try {
                if (official) {
                    // 官方模式只重校验登录限制，不触碰旧 BindingManager。
                    int[] counts = MainThread.call(3000,
                            s -> PlayerStateManager.revalidateOfficialWhitelist(enabled));
                    online = counts[0];
                    released = counts[1];
                } else if (enabled) {
                    // 打开：让在线玩家重新按绑定状态判定（未绑定的当场重新受限）
                    bindingManager.revalidateOnlinePlayers();
                    online = MainThread.call(3000, s -> s.getPlayerList().getPlayers().size());
                } else {
                    online = MainThread.call(3000, s -> {
                        int n = 0;
                        for (ServerPlayer player : s.getPlayerList().getPlayers()) {
                            if (PlayerStateManager.isRestricted(player)) {
                                PlayerStateManager.setRestricted(player, false);
                                n++;
                            }
                        }
                        return n;
                    });
                    released = online;
                    online = MainThread.call(3000, s -> s.getPlayerList().getPlayers().size());
                }
            } catch (Exception e) {
                // 开关本身已经改成功，玩家快照失败不该让整个请求失败
                LOGGER.warn("白名单开关已切换，但在线玩家处理未完成: {}", e.getMessage());
            }

            JsonObject data = new JsonObject();
            data.addProperty("enabled", enabled);
            data.addProperty("persisted", persisted);
            data.addProperty("online_players", online);
            data.addProperty("released", released);
            LOGGER.info("[whitelist_check] enabled={} persisted={} online={} released={}",
                    enabled, persisted, online, released);
            sendSuccess(exchange, data);
        }
    }

    private class CacheInvalidateHandler extends BaseHandler {
        @Override
        protected void doHandle(HttpExchange exchange) throws Exception {
            if (!validateMethod(exchange, "POST")) return;
            if (!validateAuth(exchange)) return;

            String body = readRequestBody(exchange);
            JsonObject json = gson.fromJson(body, JsonObject.class);
            String gameId = json.has("gameId") ? json.get("gameId").getAsString() : null;
            if (gameId == null || gameId.isEmpty()) {
                sendError(exchange, 400, "Missing gameId");
                return;
            }

            // 1. 清除本地缓存（确保后续查询走数据库）
            CacheManager.invalidate(gameId);
            LOGGER.info("Cache invalidated for gameId: {}", gameId);

            // 2. 获取在线玩家
            MinecraftServer server = ServerProviderHolder.get().getCurrentServer();
            if (server == null) {
                sendSuccess(exchange);
                return;
            }
            ServerPlayer player = server.getPlayerList().getPlayerByName(gameId);
            if (player == null) {
                LOGGER.info("Player {} is not online.", gameId);
                sendSuccess(exchange);
                return;
            }

            // 3. 查询当前绑定状态（缓存已清，会查数据库）
            boolean isBound = bindingManager.isBound(gameId);

            // 4. 根据绑定状态实时调整玩家限制
            if (isBound) {
                // 已绑定：如果玩家受限，则解除限制
                if (PlayerStateManager.isRestricted(player)) {
                    PlayerStateManager.setRestricted(player, false);
                    LOGGER.info("Player {} is now bound, restriction removed.", gameId);
                } else {
                    LOGGER.info("Player {} is bound and already unrestricted.", gameId);
                }
            } else {
                // 未绑定：如果玩家未受限，则应用限制
                if (!PlayerStateManager.isRestricted(player)) {
                    PlayerStateManager.setRestricted(player, true);
                    PlayerStateManager.sendRestrictionMessage(player);
                    LOGGER.info("Player {} is now unbound, restriction applied.", gameId);
                } else {
                    LOGGER.info("Player {} is unbound and already restricted.", gameId);
                }
            }

            sendSuccess(exchange);
        }
    }

    /**
     * 下行同步处理器 - POST /api/sync_binding
     * 插件直写中心库成功后，将权威绑定结果推送到本服（仅写本地镜像，不写 DB）。
     * 请求体: {"gameId": "player", "qq": "123456789"}；qq 为空/缺失表示同步解绑删除。
     */
    private class SyncBindingHandler extends BaseHandler {
        @Override
        protected void doHandle(HttpExchange exchange) throws Exception {
            if (!validateMethod(exchange, "POST")) return;
            if (!validateAuth(exchange)) return;

            String body = readRequestBody(exchange);
            JsonObject json = gson.fromJson(body, JsonObject.class);
            String gameId = json.has("gameId") ? json.get("gameId").getAsString() : null;
            String qq = json.has("qq") ? json.get("qq").getAsString() : null;

            if (gameId == null || gameId.isEmpty()) {
                throw new InvalidParameterException(ErrorCode.MISSING_GAME_ID_OR_TOKEN);
            }

            JsonObject data = new JsonObject();
            data.addProperty("gameId", gameId);
            if (qq == null || qq.isEmpty()) {
                bindingManager.applySyncedUnbind(gameId);
                data.addProperty("action", "unbind");
            } else {
                bindingManager.applySyncedBinding(qq, gameId);
                data.addProperty("action", "bind");
            }
            if (bindingManager.getStorage() instanceof RemoteStorage) {
                data.addProperty("db_available",
                        ((RemoteStorage) bindingManager.getStorage()).isDbAvailable());
            }
            sendSuccess(exchange, data);
        }
    }

    // ========== 工具方法 ==========

    /**
     * 把 TickTracker 的三个指标写进 JSON；未测得（NaN）的项直接省略，
     * 让机器人端走"没有这个字段"的分支，而不是拿 20.0 冒充测量值。
     */
    private void addTickMetrics(JsonObject target) {
        double tps = com.poso.qqbind.core.TickTracker.getTps();
        double mspt = com.poso.qqbind.core.TickTracker.getMspt();
        double realTps = com.poso.qqbind.core.TickTracker.getRealTps();
        if (!Double.isNaN(tps)) target.addProperty("tps", tps);
        if (!Double.isNaN(mspt)) target.addProperty("mspt", mspt);
        if (!Double.isNaN(realTps)) target.addProperty("tps_real", realTps);
    }
}
