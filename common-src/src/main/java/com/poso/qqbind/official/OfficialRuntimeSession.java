package com.poso.qqbind.official;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.poso.qqbind.QQBindConfig;
import java.io.IOException;
import java.nio.file.*;
import java.sql.Driver;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Concrete hybrid core assembly with actual configuration/source leases.
 * The same on-demand I/O worker serves login codes and the local online-effect outbox.
 * Startup opens no database connection.
 */
public final class OfficialRuntimeSession implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(OfficialRuntimeSession.class);
    /** 正常维护节奏：成功完成后仍按旧行为每 2 秒检查一次，避免影响绑定/在线效果。 */
    private static final long NORMAL_MAINTENANCE_NANOS = 2_000_000_000L;
    /** 维护失败后的退避倍数；实际间隔 = dbRetryIntervalSeconds × 倍数，最高 300 秒。 */
    private static final int[] RETRY_FACTORS = {1, 2, 4, 10, 10};
    private static final long MAX_RETRY_NANOS = 300_000_000_000L;
    private final OfficialRuntimeRegistry registry;
    private final OfficialRuntimeSettings settings;
    private final BooleanSupplier onGameThread;
    private OfficialModState state;
    private OfficialMirrorAuthority source;
    private OfficialTokenService tokens;
    private OfficialLoginCodes loginCodes;
    private OfficialEffectQueue effects;
    private volatile OfficialWhitelistHost whitelistHost;
    private OfficialWhitelistFile whitelistFile;
    private OfficialWhitelistFile.Snapshot initialWhitelist;
    private volatile OfficialWhitelistQueue whitelist;
    private volatile String whitelistStatus = "not_installed";
    private Future<?> maintenance;
    private long nextMaintenance;
    private boolean maintenanceAttempted;
    /** I/O 线程写入、游戏线程读取，必须保证可见性。 */
    private volatile int maintenanceFailures;
    private volatile boolean snapshotReady;
    private volatile long nextSnapshotRefresh;
    private OfficialTokenApi api;
    private OfficialJdbcCenter.Connections reads;
    private OfficialJdbcCenter.Connections writes;
    private OfficialConnectionPool readPool;
    private OfficialConnectionPool writePool;
    private OfficialSchemaCache schemaCache;
    private OfficialNativeAdmin nativeAdmin;
    private OfficialMirrorService mirror;
    private OfficialLocalAuthority local;
    private OfficialBindingApi bindings;
    private OfficialCommandService commands;
    private volatile OfficialCommandService.Executor commandExecutor=(action,payload,active) -> { throw new OfficialException("NOT_SUPPORTED"); };
    /** Game-thread revalidation hook supplied by BindingBootstrap; returns {online,released}. */
    private volatile Function<Boolean,int[]> whitelistToggle = enabled -> new int[]{0,0};
    public OfficialRuntimeSession(OfficialRuntimeRegistry registry,OfficialRuntimeSettings settings,Path root,
                                  Supplier<Driver> driver,BooleanSupplier onGameThread) {
        this(registry, settings, root, driver, onGameThread, notice -> { });
    }

    public OfficialRuntimeSession(OfficialRuntimeRegistry registry, OfficialRuntimeSettings settings, Path root,
                                  Supplier<Driver> driver, BooleanSupplier onGameThread,
                                  Consumer<OfficialLoginCodes.Notice> notifyGame) {
        this.registry=Objects.requireNonNull(registry); this.settings=Objects.requireNonNull(settings);
        Objects.requireNonNull(root); Objects.requireNonNull(driver); Objects.requireNonNull(onGameThread);
        Objects.requireNonNull(notifyGame);
        this.onGameThread=onGameThread;
        if (!settings.official()) throw new OfficialException("NOT_SUPPORTED");
        Path stateDirectory = settings.stateDirectory();
        registry.register(this,settings);
        try {
            Path base=root.toAbsolutePath().normalize(),directory=base.resolve(stateDirectory).normalize();
            if (!directory.startsWith(base)) throw new OfficialException("STORAGE_ERROR");
            Path next=base;
            if (Files.isSymbolicLink(base)) throw new OfficialException("STORAGE_ERROR");
            for (Path segment : base.relativize(directory)) { next=next.resolve(segment); if (Files.isSymbolicLink(next)) throw new OfficialException("STORAGE_ERROR"); }
            migrateLegacyStateDirectory(base, settings);
            // 首次部署或切换 storageMode 时，作用域目录可能还不存在：自动创建初始状态，
            // 不再要求手动 createFreshState=true 再重启两次。目录存在但主文件缺失
            // （数据丢失/损坏）且不是失败初始化残留时，仍保持拒绝，保留防误重建底线。
            boolean exists = Files.exists(directory, LinkOption.NOFOLLOW_LINKS);
            // 显式 createFreshState=true 仍保持“只在目录不存在时初始化”，避免误重建；
            // 普通启动则允许首次部署/切模式自动初始化，并自愈只剩锁文件的失败残留。
            boolean create = settings.createFresh()
                    ? !exists
                    : (!exists || uninitializedStateDirectory(directory));
            if (create && !settings.createFresh()) {
                LOGGER.warn("官方状态目录未初始化，自动创建初始状态: {}", directory);
            }
            state=new OfficialModState(directory,settings.scope(),create,settings.mode().equals("local") ? "local" : "center");
            if (settings.mode().equals("local")) {
                mirror=new OfficialMirrorService(settings.scope(),state,null,onGameThread);
                local=new OfficialLocalAuthority(settings.scope(),mirror);
            } else {
                source=new OfficialMirrorAuthority(settings.scope(),state,scope -> registry.acquire(this,scope),onGameThread);
                mirror=source.mirror();
                var rawReads=registry.connections(this,settings,driver,OfficialJdbcConnections.Access.READ_ONLY);
                var rawWrites=registry.connections(this,settings,driver,OfficialJdbcConnections.Access.READ_WRITE);
                readPool=new OfficialConnectionPool(rawReads,() -> active());
                writePool=new OfficialConnectionPool(rawWrites,() -> active());
                schemaCache=new OfficialSchemaCache();
                var schema=new OfficialSchemaBootstrap(writePool,() -> registry.active(this),settings.allowCenterSync());
                reads=() -> { schema.ensureReady(); return readPool.open(); };
                writes=() -> { schema.ensureReady(); return writePool.open(); };
            }
            OfficialJdbcCenter center=local==null ? new OfficialJdbcCenter(settings.scope(),reads,schemaCache) : null;
            tokens=new OfficialTokenService(settings.scope(),state,id -> {
                try (var ignored=registry.acquire(this,settings.scope())) { return local==null ? center.find(id) : local.find(id); }
            });
            OfficialTokenApi.Authorizer authorizer=(scope,path) -> registry.active(this) && settings.scope().equals(scope);
            api=local==null ? OfficialTokenApi.withAuthority(tokens,authorizer,source) : new OfficialTokenApi(tokens,authorizer);
            loginCodes = new OfficialLoginCodes(tokens, this::mayIssueCodeFast, this::issueLoginCodeOnIo, notifyGame);
            effects = new OfficialEffectQueue(mirror);
            OfficialNativeAdmin.Repository repository=new OfficialNativeAdmin.Repository() {
                public com.google.gson.JsonArray rows() { return local==null ? source.snapshots(reads,schemaCache).load().rows() : local.rows(); }
                public JsonObject operation(String id) { return local==null ? center.readOperation(id) : local.operation(id); }
                public OfficialCenterMutations mutations(OfficialCenterMutations.PolicyGuard guard) {
                    return new OfficialCenterMutations(settings.scope(),local==null ? new OfficialJdbcTransactions(settings.scope(),writes,schemaCache) : local,guard);
                }
                public void committed(JsonObject operation) { refreshSnapshotOnIo(); }
                public com.google.gson.JsonArray operations() { if (local==null) throw new OfficialException("NOT_SUPPORTED"); return local.operations(); }
            };
            nativeAdmin = new OfficialNativeAdmin(settings.scope(),settings.revision(),repository);
            bindings=new OfficialBindingApi(settings,repository,tokens,this::requireBindingReady,this::bindingReadyOnIo);
            commands=new OfficialCommandService(settings.scope(),mirror,new OfficialCommandService.Executor() {
                public String execute(String action,String payload,BooleanSupplier active) { return commandExecutor.execute(action,payload,active); }
                public JsonObject takeOutput() { return commandExecutor.takeOutput(); }
            },this::active);
        } catch (Exception e) {
            registry.stop(this,this::release,1000);
            if (e instanceof OfficialException official) throw official;
            throw new OfficialException("STORAGE_ERROR");
        }
    }
    /** Cheap preflight before the HTTP host reads a potentially large body. */
    public void authorizeHttp(String authorization) {
        if (onGameThread.getAsBoolean()) throw new OfficialException("NOT_SUPPORTED");
        try (var ignored=registry.acquire(this,settings.scope())) {
            if (!settings.authenticates(authorization) && !settings.authenticatesConsole(authorization)) throw new OfficialException("UNAUTHORIZED");
        }
    }
    /** HTTP host passes the actual header, never an auth boolean. */
    public OfficialTokenApi.Reply dispatch(String method,String path,JsonObject request,String authorization) {
        if (onGameThread.getAsBoolean()) throw new OfficialException("NOT_SUPPORTED");
        // This route mutates the live settings snapshot and must not run under a
        // registry read lease (a write lock would deadlock the same thread).
        if (path.equals("/api/v2/binding/settings/whitelist")) return dispatchWhitelist(request,authorization);
        try (var ignored=registry.acquire(this,settings.scope())) {
            if (path.equals("/api/v2/binding/command")) {
                String action=OfficialModState.string(request,"action");
                if (!(action.equals("console") ? settings.authenticatesConsole(authorization) : settings.authenticates(authorization))) throw new OfficialException("UNAUTHORIZED");
                if (!settings.scope().wire().entrySet().stream().allMatch(e -> e.getValue().equals(request.get(e.getKey())))) throw new OfficialException("SCOPE_MISMATCH");
                JsonObject data=commands.dispatch(request);
                JsonObject body=new JsonObject(); body.addProperty("success",true); body.addProperty("code","OK"); body.addProperty("message","OK"); body.add("data",data); return new OfficialTokenApi.Reply(200,body);
            }
            if (OfficialMirrorAuthority.SYNC_PATH.equals(path)) {
                if (local!=null) throw new OfficialException("SCOPE_MISMATCH");
                return api.dispatchSync(method,path,request,authorization);
            }
            if (!settings.authenticates(authorization)) throw new OfficialException("UNAUTHORIZED");
            if (path.endsWith("/capabilities") || path.endsWith("/check") || path.endsWith("/bind") || path.endsWith("/unbind") || path.endsWith("/operations") || path.contains("/operations/")) {
                OfficialTokenApi.Reply reply=bindings.dispatch(method,path,request);
                if (local==null && method.equals("GET") && path.startsWith("/api/v2/binding/operations/")
                        && java.util.Set.of("DB_UNAVAILABLE","RESULT_UNKNOWN","SCOPE_MISMATCH").contains(reply.body().get("code").getAsString())) {
                    // The token route can still report this server's durable
                    // receipt when its center connection is unavailable. It
                    // never substitutes local state for a center decision.
                    OfficialTokenApi.Reply receipt=api.dispatch(method,path,request,true);
                    if (receipt.body().getAsJsonObject("data").has("reservation")) return receipt;
                }
                return reply;
            }
            return api.dispatch(method,path,request,true);
        }
    }
    /** Official-scoped live toggle; never touches legacy HTTP handlers. */
    private OfficialTokenApi.Reply dispatchWhitelist(JsonObject request,String authorization) {
        if (!active()) throw new OfficialException("NOT_SUPPORTED");
        if (request == null || !settings.authenticates(authorization)) throw new OfficialException("UNAUTHORIZED");
        JsonElement version=request.get("protocol_version");
        if (version == null || !version.isJsonPrimitive() || !version.getAsJsonPrimitive().isNumber()
                || version.getAsInt() != 2) throw new OfficialException("NOT_SUPPORTED");
        if (!settings.scope().wire().entrySet().stream().allMatch(e -> e.getValue().equals(request.get(e.getKey()))))
            throw new OfficialException("SCOPE_MISMATCH");
        Set<String> expected=new HashSet<>(settings.scope().wire().keySet()); expected.add("enabled");
        if (!request.keySet().equals(expected)) throw new OfficialException("INVALID_INPUT");
        JsonElement enabled=request.get("enabled");
        if (enabled == null || !enabled.isJsonPrimitive() || !enabled.getAsJsonPrimitive().isBoolean())
            throw new OfficialException("INVALID_INPUT");
        boolean value=enabled.getAsBoolean();
        settings.setWhitelistCheck(value);
        boolean persisted=QQBindConfig.applyOfficialWhitelistCheck(value);
        int online=0,released=0;
        try { int[] counts=whitelistToggle.apply(value); online=counts[0]; released=counts[1]; }
        catch (Exception ignored) {
            // The switch itself is already durable; online snapshot failure must not
            // turn a successful configuration change into a client-side retry.
        }
        JsonObject data=new JsonObject(); data.addProperty("protocol_version",2);
        data.add("scope",settings.scope().wire()); data.addProperty("enabled",value);
        data.addProperty("persisted",persisted); data.addProperty("online_players",online);
        data.addProperty("released",released);
        JsonObject body=new JsonObject(); body.addProperty("success",true); body.addProperty("code","OK");
        body.addProperty("message","OK"); body.add("data",data);
        return new OfficialTokenApi.Reply(200,body);
    }
    public void refreshSnapshotOnIo() {
        if (onGameThread.getAsBoolean()) throw new OfficialException("NOT_SUPPORTED");
        try (var ignored=registry.acquire(this,settings.scope())) {
            if (local==null) source.merge(source.snapshots(reads,schemaCache).load());
            else local.acknowledgeOnIo();
            snapshotReady = true;
            nextSnapshotRefresh=System.nanoTime()+settings.cacheTtlSeconds()*1_000_000_000L;
        }
    }
    /**
     * 旧版本默认把官方状态放在工作目录下的 qqbind/official。
     * 新默认目录在 config/qqbind/official；首次启动时若旧目录存在且新目录不存在，
     * 整体迁移旧目录并清理空的 qqbind 父目录。迁移失败则保持失败关闭，避免静默创建空状态。
     */
    private static void migrateLegacyStateDirectory(Path base, OfficialRuntimeSettings settings) {
        if (!OfficialRuntimeSettings.DEFAULT_DATA_DIRECTORY.equals(settings.dataDirectory())) return;
        Path legacy = base.resolve(OfficialRuntimeSettings.LEGACY_DATA_DIRECTORY).normalize();
        Path target = base.resolve(OfficialRuntimeSettings.DEFAULT_DATA_DIRECTORY).normalize();
        if (!legacy.startsWith(base) || !target.startsWith(base)) throw new OfficialException("STORAGE_ERROR");
        if (!Files.isDirectory(legacy, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            LOGGER.warn("检测到旧官方状态目录与新目录并存，保留两者不自动合并: {} 与 {}", legacy, target);
            return;
        }
        try {
            Files.createDirectories(target.getParent());
            try {
                Files.move(legacy, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(legacy, target);
            }
            LOGGER.info("已将官方状态目录迁移到配置目录: {} -> {}", legacy, target);
            Path parent = legacy.getParent();
            if (parent != null && !parent.equals(base)) {
                try { Files.deleteIfExists(parent); }
                catch (DirectoryNotEmptyException ignored) { }
            }
        } catch (Exception e) {
            LOGGER.warn("官方状态目录迁移失败，停止启动以避免丢失原状态: {}", e.toString());
            throw new OfficialException("STORAGE_ERROR");
        }
    }

    /** 目录不存在，或只剩上次失败留下的锁/临时文件时，视为尚未初始化。 */
    private static boolean uninitializedStateDirectory(Path directory) {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return false;
        try (var entries = Files.list(directory)) {
            return entries.allMatch(p -> {
                String name = p.getFileName().toString();
                return name.equals("official-state.lock") || name.startsWith(".official-state-");
            });
        } catch (IOException e) {
            return false;
        }
    }

    private boolean mayIssueCodeFast(String gameId) {
        return active() && settings.whitelistCheck() && snapshotReady && mirror.mayIssueCodeFast(gameId);
    }
    private OfficialTokenService.Issued issueLoginCodeOnIo(OfficialLoginCodes.Login login) {
        if (onGameThread.getAsBoolean()) throw new OfficialException("NOT_SUPPORTED");
        try (var ignored = registry.acquire(this, settings.scope())) {
            if (!mayIssueCodeFast(login.gameId)) throw new OfficialException("NOT_SUPPORTED");
            return tokens.issue(login);
        }
    }
    public OfficialLoginCodes loginCodes() { return loginCodes; }
    public boolean snapshotReady() { return active() && snapshotReady; }
    public boolean pendingReservationsFast() { return active() && tokens.hasPendingReservationsFast(); }
    /** Operator-requested read/terminal reconciliation, never a binding mutation. */
    public void requestReconcileOnGame() {
        if (!onGameThread.getAsBoolean() || !active()) throw new OfficialException("NOT_SUPPORTED");
        snapshotReady=false; maintenanceAttempted=false;
    }
    /** Called by a loader only after its real PlayerList is available. No I/O. */
    public void installWhitelistOnGame(OfficialWhitelistHost host) {
        if (!onGameThread.getAsBoolean() || !active()) throw new OfficialException("NOT_SUPPORTED");
        if (whitelistHost != null) throw new OfficialException("CONFLICT");
        Objects.requireNonNull(host);
        OfficialWhitelistFile file = new OfficialWhitelistFile(host.filePath(), settings.scope(),
                () -> active() && host.activeFast(), onGameThread);
        try {
            host.attachOnGame(file);
            initialWhitelist = file.captureOnGame(host.snapshotOnGame());
            whitelistFile = file; whitelistHost = host; whitelistStatus = "initializing";
        } catch (Exception error) {
            host.close(); file.close();
            whitelistStatus = "blocked_" + (error instanceof OfficialException o ? o.code() : "NOT_SUPPORTED");
            throw new OfficialException("NOT_SUPPORTED");
        }
    }
    public String whitelistStatus() {
        if (whitelist != null && whitelistFile != null) {
            if (!whitelistHost.activeFast()) return "blocked_CONFLICT";
            if (whitelistFile.needsRecoveryFast()) return "awaiting_confirmation";
            if (!whitelistFile.readyFast()) return "blocked_STORAGE_ERROR";
        }
        return whitelistStatus;
    }
    /** Called once per native server tick; never waits for I/O or a Future. */
    public void tick(OfficialMirrorService.GameEffects gameEffects) {
        if (!onGameThread.getAsBoolean()) throw new OfficialException("CONFLICT");
        if (!active()) return;
        nativeAdmin.tick();
        effects.executeOnGame(gameEffects);
        if (whitelistHost != null) {
            try {
                whitelistHost.tickOnGame();
                OfficialWhitelistQueue queue = whitelist;
                if (queue != null) queue.advanceOnGame();
            } catch (RuntimeException error) {
                whitelistStatus = "blocked_" + (error instanceof OfficialException o ? o.code() : "NOT_SUPPORTED");
            }
        }
        OfficialWhitelistQueue queue = whitelist;
        boolean whitelistIo = whitelistHost != null && (queue == null || queue.needsIo());
        boolean refreshDue=local==null && System.nanoTime()-nextSnapshotRefresh>=0;
        if (snapshotReady && !refreshDue && !effects.needsIo() && !whitelistIo && !tokens.hasPendingReservationsFast()
                || maintenance != null && !maintenance.isDone()) return;
        long now = System.nanoTime();
        if (maintenance != null) {
            // 上一次维护已完成：按它实际记录的失败次数决定下一次间隔。
            // 成功仍是 2 秒常规节奏；只有失败才使用 dbRetryIntervalSeconds 退避。
            maintenance = null;
            nextMaintenance = now + maintenanceDelayNanos();
        }
        if (maintenanceAttempted && now - nextMaintenance < 0) return;
        maintenanceAttempted = true;
        // 提交前先按正常节奏节流；完成后再按实际结果覆盖为成功节奏或失败退避。
        nextMaintenance = now + NORMAL_MAINTENANCE_NANOS;
        try {
            maintenance = loginCodes.submitMaintenance(this::processEffectsOnIo);
        } catch (RejectedExecutionException ignored) { /* Login requests own this bounded queue too. */ }
    }

    private void processEffectsOnIo() {
        try (var ignored = registry.acquire(this, settings.scope())) {
            boolean failed = false;
            if (!snapshotReady || local==null && System.nanoTime()-nextSnapshotRefresh>=0) {
                try { refreshSnapshotOnIo(); }
                catch (RuntimeException ignoredSnapshot) {
                    failed = true;
                    LOGGER.warn("官方绑定快照刷新失败: {}",
                            ignoredSnapshot instanceof OfficialException o ? o.code() : ignoredSnapshot.getClass().getSimpleName());
                }
            }
            // A center outage must not stall effects from this scope's durable mirror.
            try { effects.captureOnIo(); } catch (RuntimeException ignoredOnline) { failed = true; }
            // Finalize already-terminal center decisions even if the plugin's
            // original finalize response was lost or either process restarted.
            // Unresolved operations stay reserved; this is never a user action.
            if (tokens.hasPendingReservationsFast()) {
                try { if (!tokens.recoverTerminalReservationsOnIo(4)) failed=true; }
                catch (RuntimeException ignoredReservation) { failed=true; }
            }
            if (whitelistHost != null) {
                try {
                    if (whitelist == null) {
                        // A missing existing whitelist is never silently recreated.
                        whitelistFile.initializeOnIo(initialWhitelist);
                        whitelist = new OfficialWhitelistQueue(settings.scope(), mirror, whitelistFile,
                                whitelistHost, whitelistHost, () -> active() && whitelistHost.activeFast(), onGameThread);
                        initialWhitelist = null;
                    }
                    if (whitelist.needsIo() && !whitelist.advanceOnIo()) failed = true;
                    whitelistStatus = whitelistFile.needsRecoveryFast() ? "awaiting_confirmation"
                            : whitelistFile.readyFast() ? "ready" : "blocked_STORAGE_ERROR";
                } catch (RuntimeException error) {
                    failed = true;
                    whitelistStatus = "blocked_" + (error instanceof OfficialException o ? o.code() : "STORAGE_ERROR");
                }
            }
            if (local!=null) try { local.acknowledgeOnIo(); } catch (RuntimeException ignoredLocalAck) { failed=true; }
            maintenanceFailures = failed ? Math.min(maintenanceFailures + 1, 1000) : 0;
        } catch (RuntimeException ignored) {
            maintenanceFailures = Math.min(maintenanceFailures + 1, 1000);
            LOGGER.warn("官方维护任务失败: {}",
                    ignored instanceof OfficialException o ? o.code() : ignored.getClass().getSimpleName());
        }
    }
    private long maintenanceDelayNanos() {
        if (maintenanceFailures <= 0) return NORMAL_MAINTENANCE_NANOS;
        int step = Math.max(0, maintenanceFailures - 1);
        if (settings.dbMaxRetries() > 0 && maintenanceFailures > settings.dbMaxRetries()) {
            step = RETRY_FACTORS.length - 1;
        }
        step = Math.min(step, RETRY_FACTORS.length - 1);
        long seconds = Math.min(300L, (long) settings.dbRetryIntervalSeconds() * RETRY_FACTORS[step]);
        return Math.min(MAX_RETRY_NANOS, seconds * 1_000_000_000L);
    }
    /** Memory-only, no configuration lock or file/DB access on the game thread. */
    public boolean isBoundFast(String gameId) { return active() && mirror != null && mirror.isBoundFast(gameId); }
    public void commandExecutor(OfficialCommandService.Executor executor) { commandExecutor=Objects.requireNonNull(executor); }
    public void whitelistToggle(Function<Boolean,int[]> handler) { whitelistToggle=Objects.requireNonNull(handler); }
    public boolean bindingReadyFast() {
        return active() && snapshotReady && whitelist!=null && "ready".equals(whitelistStatus()) && (local!=null || settings.allowCenterSync());
    }
    /** Capabilities report initialized runtime state without a redundant SQL
     * transaction. Actual mutations still validate the database below and in
     * their own transactions; a successful handshake is not a commit receipt. */
    private void requireBindingReady() {
        if (!bindingReadyFast()) throw new OfficialException("NOT_SUPPORTED");
    }
    private void bindingReadyOnIo() {
        requireBindingReady();
        if (local==null) new OfficialJdbcTransactions(settings.scope(),writes,schemaCache).transact(tx -> null);
    }
    public String restrictionMarker(String playerId, String mode) {
        return active() ? settings.restrictionMarker(playerId, mode) : null;
    }
    public boolean verifiesRestrictionMarker(String playerId, String mode, String marker) {
        return active() && settings.verifiesRestrictionMarker(playerId, mode, marker);
    }
    public void reconcileActiveOnline(String gameId, Runnable restore) {
        if (active()) mirror.reconcileActiveOnline(gameId, restore);
    }
    public boolean active() { return registry.active(this) && !settings.createFresh(); }
    public boolean nativeRequest(String action,String argument,String actor,BooleanSupplier permission,Consumer<String> reply) {
        if (!onGameThread.getAsBoolean() || !active()) return false;
        return nativeAdmin.enqueue(action,argument,actor,permission,reply,work -> loginCodes.submitMaintenance(() -> {
            try (var ignored=registry.acquire(this,settings.scope())) { work.run(); }
        }));
    }
    public boolean stop(long timeoutMillis) {
        if (whitelist != null) whitelist.close();
        if (effects != null) effects.close();
        if (loginCodes != null) loginCodes.close();
        return registry.stop(this, this::release, timeoutMillis);
    }
    private void release() {
        if (readPool != null) readPool.close();
        if (writePool != null) writePool.close();
        if (nativeAdmin != null) nativeAdmin.close();
        if (whitelist != null) whitelist.close();
        if (whitelistHost != null) whitelistHost.close();
        if (whitelistFile != null) whitelistFile.close();
        if (effects != null) effects.close();
        if (loginCodes != null) loginCodes.close();
        if (source != null) source.close();
        else if (mirror != null) mirror.close();
        if (state != null) state.close();
    }
    @Override public void close() { if (!stop(5000)) throw new OfficialException("RESULT_UNKNOWN"); }
    @Override public String toString() { return "OfficialRuntimeSession[redacted]"; }
}
