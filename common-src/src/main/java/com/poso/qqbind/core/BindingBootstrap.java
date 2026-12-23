package com.poso.qqbind.core;

import com.google.gson.JsonObject;
import com.poso.qqbind.QQBindConfig;
import com.poso.qqbind.official.*;
import com.poso.qqbind.server.ServerProviderHolder;
import com.poso.qqbind.storage.DataStorage;
import java.nio.file.Path;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Native host assembly shared by all four loaders. Legacy storage stays lazy. */
public final class BindingBootstrap {
    private static final Logger LOGGER = LoggerFactory.getLogger(BindingBootstrap.class);
    private static volatile OfficialRuntimeSession official;
    private static volatile BindingManager legacy;
    private static boolean started;
    private static volatile String status="not_started";
    /** 上一次 tick 看到的官方快照状态，用于在快照由未就绪转为就绪时补发登录校验。 */
    private static boolean officialSnapshotSeen;
    /** 是否有官方登录正在等待快照就绪；避免 OneBot 模式每 tick 触发 PlayerStateManager 类初始化。 */
    private static volatile boolean pendingOfficialLogins;
    private static long lastOfficialTickErrorLog;
    private static final OfficialMirrorService.GameEffects ONLINE_EFFECTS = new OfficialMirrorService.GameEffects() {
        public void whitelist(String gameId, boolean active) {
            // Vanilla add/remove synchronously saves. Only online tickets are scheduled here.
            throw new OfficialException("NOT_SUPPORTED");
        }
        public void online(String gameId, boolean active) { PlayerStateManager.applyOfficialBindingState(gameId, active); }
    };
    private BindingBootstrap() { }
    public static synchronized BindingManager start(Supplier<DataStorage> legacyStorage) {
        if (started) throw new OfficialException("CONFLICT");
        OfficialRuntimeSettings settings;
        try { settings=QQBindConfig.bindingRuntime().pin(); }
        catch (OfficialException e) { started=true; status="binding_blocked_" + e.code(); return null; }
        started=true;
        officialSnapshotSeen=false;
        if (!settings.official()) {
            // OneBot 存储/连接池异常不能让整个加载流程中断：否则 WebServer 不会启动，
            // 登录事件也会落进没有官方运行时的空路径，表现成“所有功能失效且无提示”。
            try {
                legacy=new BindingManager(legacyStorage.get()); status="onebot"; return legacy;
            } catch (Throwable error) {
                legacy=null;
                status="binding_blocked_STORAGE_ERROR";
                LOGGER.error("OneBot 绑定运行时初始化失败（HTTP API 仍会启动，但登录校验与绑定功能不可用）: {}",
                        error.getClass().getSimpleName());
                return null;
            }
        }
        try {
            official=new OfficialRuntimeSession(QQBindConfig.bindingRuntime(),settings,Path.of(""),() -> {
                try { return new com.mysql.cj.jdbc.Driver(); }
                catch (java.sql.SQLException e) {
                    LOGGER.warn("MySQL 驱动初始化失败: {}", e.toString());
                    throw new OfficialException("DB_UNAVAILABLE");
                } catch (LinkageError e) {
                    LOGGER.warn("MySQL 驱动不可用（类加载失败）: {}", e.toString());
                    throw new OfficialException("DB_UNAVAILABLE");
                }
            },() -> {
                var server=ServerProviderHolder.get().getCurrentServer(); return server != null && server.isSameThread();
            }, PlayerStateManager::queueOfficialCodeNotice);
            official.commandExecutor(new OfficialCommandService.Executor() {
                private final ThreadLocal<JsonObject> output=new ThreadLocal<>();
                public String execute(String action,String payload,java.util.function.BooleanSupplier active) {
                    output.remove(); JsonObject result=CommandExecutor.executeOfficialResult(action,payload,active);
                    output.set(result); return result.get("state").getAsString();
                }
                public JsonObject takeOutput() { JsonObject value=output.get(); output.remove(); return value; }
            });
            official.whitelistToggle(enabled -> {
                try {
                    return MainThread.call(3000, server -> PlayerStateManager.revalidateOfficialWhitelist(enabled));
                } catch (Exception error) {
                    // The switch is already durable; an online snapshot failure must not
                    // make the HTTP caller retry a successful configuration change.
                    LOGGER.warn("官方登录限制已切换，但在线玩家重校验未完成: {}", error.getMessage());
                    return new int[]{0,0};
                }
            });
            status=settings.createFresh() ? "official_initialized_restart_required" : "official_core_only";
        } catch (OfficialException e) {
            status="official_blocked_" + e.code();
            LOGGER.warn("官方绑定运行时初始化失败: {}", e.code(), e);
        } catch (Exception e) {
            status="official_blocked_STORAGE_ERROR";
            LOGGER.warn("官方绑定运行时初始化失败", e);
        }
        return null; // Never create/read old storage as an official fallback.
    }
    public static boolean officialBoundFast(String gameId) {
        OfficialRuntimeSession value=official; return value != null && value.isBoundFast(gameId);
    }
    public static boolean officialActive() {
        OfficialRuntimeSession value = official; return value != null && value.active();
    }
    /** The loader supplies its real whitelist; a test map never enables this path. */
    public static void installOfficialWhitelist(OfficialWhitelistHost host) {
        OfficialRuntimeSession value = official;
        if (value == null || !value.active()) { host.close(); return; }
        try { value.installWhitelistOnGame(host); }
        catch (OfficialException error) { status = "official_whitelist_blocked_" + error.code(); }
    }
    static OfficialLoginCodes officialLoginCodes() {
        OfficialRuntimeSession value = official;
        return value == null ? null : value.loginCodes();
    }
    static void setPendingOfficialLogins(boolean pending) { pendingOfficialLogins = pending; }
    static boolean hasPendingOfficialLogins() { return pendingOfficialLogins; }
    public static void tickOfficial() {
        try {
            // 仅在确有官方登录等待时访问 PlayerStateManager；OneBot 模式不应依赖官方标签逻辑。
            if (pendingOfficialLogins) PlayerStateManager.processPendingOfficialLogins();
            OfficialRuntimeSession value = official;
            if (value != null && value.active()) value.tick(ONLINE_EFFECTS);
            boolean ready = value != null && value.snapshotReady();
            boolean wasReady = officialSnapshotSeen;
            officialSnapshotSeen = ready;
            // 快照从“未就绪”变为“已就绪”（例如中心库恢复或首次同步完成）时，
            // 已经在线的玩家不会再次触发登录事件，需要主动补一次官方登录校验/提示。
            if (ready && !wasReady) PlayerStateManager.revalidateOfficialOnline("官方快照就绪");
        } catch (RuntimeException | LinkageError error) {
            // 单次 tick 失败不能把整个服务端 tick 事件链打断（否则会触发崩溃/无限重启）。
            long now = System.currentTimeMillis();
            if (now - lastOfficialTickErrorLog >= 60_000L) {
                lastOfficialTickErrorLog = now;
                LOGGER.error("官方绑定 tick 执行失败（每分钟最多记录一次）: {}", error.getClass().getSimpleName());
            }
        }
    }
    public static boolean officialSnapshotReady() {
        OfficialRuntimeSession value = official;
        return value != null && value.snapshotReady();
    }
    public static boolean officialBindingReadyFast() {
        OfficialRuntimeSession value=official;return value!=null && value.bindingReadyFast();
    }
    static String officialRestrictionMarker(String playerId, String mode) {
        OfficialRuntimeSession value = official;
        return value == null ? null : value.restrictionMarker(playerId, mode);
    }
    static boolean verifiesOfficialRestrictionMarker(String playerId, String mode, String marker) {
        OfficialRuntimeSession value = official;
        return value != null && value.verifiesRestrictionMarker(playerId, mode, marker);
    }
    static void reconcileOfficialOnline(String gameId, Runnable restore) {
        OfficialRuntimeSession value = official;
        if (value != null) value.reconcileActiveOnline(gameId, restore);
    }
    public static void authorizeOfficialHttp(String authorization) {
        OfficialRuntimeSession value=official;
        if (value == null) throw new OfficialException("NOT_SUPPORTED");
        value.authorizeHttp(authorization);
    }
    public static OfficialTokenApi.Reply dispatchOfficialHttp(String method,String path,JsonObject request,String authorization) {
        OfficialRuntimeSession value=official;
        if (value == null) throw new OfficialException("NOT_SUPPORTED");
        return value.dispatch(method,path,request,authorization);
    }
    public static boolean legacyActive() { return QQBindConfig.isLegacyBindingEnabled() && legacy != null; }
    public static String status() {
        OfficialRuntimeSession value = official;
        return value != null && value.active() ? status + ":whitelist_" + value.whitelistStatus() : status;
    }
    /** Operator-visible progress without opening configs, identities or bindings. */
    public static String statusSummary() {
        OfficialRuntimeSession value = official;
        if (value == null) return legacyActive() ? "当前绑定平台：OneBot" : "绑定服务未就绪（" + status + "）";
        String whitelist = switch (value.whitelistStatus()) {
            case "ready" -> "已接通";
            case "initializing" -> "正在初始化";
            case "awaiting_confirmation" -> "正在确认保存结果";
            case "not_installed" -> "加载器尚未安装访问桥";
            default -> "暂停（" + value.whitelistStatus() + "）";
        };
        return "当前绑定平台：QQ 官方；中心镜像：" + (value.snapshotReady() ? "已就绪" : "未就绪")
                + "；原版白名单：" + whitelist
                + "；预占对账：" + (value.pendingReservationsFast() ? "存在待确认项" : "无本地未决预占")
                + (value.bindingReadyFast() ? "；运行条件已就绪，实际兼容须完成部署验收。" : "；绑定运行条件尚未齐备，入口保持关闭。");
    }
    public static boolean requestOfficialReconcile() {
        OfficialRuntimeSession value=official;
        if (value == null || !value.active()) return false;
        try { value.requestReconcileOnGame(); return true; }
        catch (OfficialException ignored) { return false; }
    }
    public static boolean officialAdmin(String action,String argument,String actor,java.util.function.BooleanSupplier permission,java.util.function.Consumer<String> reply) {
        OfficialRuntimeSession value=official;
        try { return value != null && value.nativeRequest(action,argument,actor,permission,reply); }
        catch (OfficialException ignored) { return false; }
    }
    public static synchronized boolean stop() {
        if (official != null || pendingOfficialLogins) {
            PlayerStateManager.clearPendingOfficialLogins();
            PlayerStateManager.clearOfficialLogins();
        }
        if (official != null) {
            if (!official.stop(5000)) { status="official_stopping"; return false; }
            official=null;
        }
        if (legacy != null) { legacy.close(); legacy=null; }
        started=false; officialSnapshotSeen=false; pendingOfficialLogins=false; status="stopped"; return true;
    }
}
