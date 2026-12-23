package com.poso.qqbind.core;

import com.poso.qqbind.QQBindConfig;
import com.poso.qqbind.official.OfficialLoginCodes;
import com.poso.qqbind.official.OfficialTokenService;
import com.poso.qqbind.server.ServerProviderHolder;
import com.poso.qqbind.utils.GameIdValidator;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitlesAnimationPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.GameType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 玩家状态管理类，用于跟踪玩家是否处于“受限”状态（未绑定）。
 * 纯服务端实现，通过游戏模式（旁观者）和标记共同限制操作。
 */
public class PlayerStateManager {
    private static final Logger LOGGER = LoggerFactory.getLogger(PlayerStateManager.class);
    private static final String MODE_MARKER_PREFIX = "qqbind-official-restriction-v1:";

    // 26.2 把 Entity#getTags() 改名为 entityTags()，旧平台仍是 getTags()。
    // 生产环境中 Forge 1.20.1 使用 SRG 名 m_19880_，Fabric 使用 intermediary
    // 名 method_5752，字符串反射不会被重映射，因此需要同时列出这些名字。
    // 解析失败绝不能放进静态初始化：否则一个平台的名字对不上，会让整个
    // PlayerStateManager 不可用（连 OneBot 登录路径也会被一起拖垮）。
    private static volatile Method playerTagsMethod;
    private static volatile boolean playerTagsUnavailable;

    private static Method resolvePlayerTagsMethod(Class<?> playerType) {
        for (String name : new String[]{"entityTags", "getTags", "m_19880_", "method_5752"}) {
            try {
                return playerType.getMethod(name);
            } catch (NoSuchMethodException ignored) {
                // 尝试下一个名字
            }
        }
        // 最后按签名兜底：public 无参、返回 Set，且来自 Minecraft 类。
        for (Method method : playerType.getMethods()) {
            if (method.getParameterCount() == 0
                    && Set.class.isAssignableFrom(method.getReturnType())
                    && method.getDeclaringClass().getName().startsWith("net.minecraft.")) {
                return method;
            }
        }
        throw new IllegalStateException("ServerPlayer 上找不到标签读取方法");
    }

    private static Method playerTagsMethod() {
        Method method = playerTagsMethod;
        if (method != null || playerTagsUnavailable) return method;
        synchronized (PlayerStateManager.class) {
            method = playerTagsMethod;
            if (method == null && !playerTagsUnavailable) {
                try {
                    method = resolvePlayerTagsMethod(ServerPlayer.class);
                    playerTagsMethod = method;
                } catch (RuntimeException error) {
                    playerTagsUnavailable = true;
                    LOGGER.warn("找不到玩家标签读取方法，本次跳过限制标记持久化: {}", error.getMessage());
                }
            }
        }
        return method;
    }

    @SuppressWarnings("unchecked")
    private static Set<String> tagsOf(ServerPlayer player) {
        Method method = playerTagsMethod();
        if (method == null) return Set.of();
        try {
            return (Set<String>) method.invoke(player);
        } catch (ReflectiveOperationException | RuntimeException error) {
            // 标签只用于重启后恢复原游戏模式；读取失败不能阻止旁观限制与绑定提示。
            LOGGER.warn("读取玩家标签失败，本次跳过限制标记: {}", player.getScoreboardName());
            return Set.of();
        }
    }

    // 存储受限玩家的 UUID
    private static final Map<UUID, Boolean> restrictedPlayers = new ConcurrentHashMap<>();
    private record PreviousMode(GameType mode, String marker) { }
    private record OfficialConnection(ServerGamePacketListenerImpl connection, OfficialLoginCodes.Login login, PreviousMode previous) { }
    private static final Map<UUID, OfficialConnection> officialRestrictions = new ConcurrentHashMap<>();
    private record PendingOfficialLogin(ServerGamePacketListenerImpl connection, int deadlineTick) { }
    private static final Map<UUID, PendingOfficialLogin> pendingOfficialLogins = new ConcurrentHashMap<>();

    /** Return true when this login must not enter the old binding/token path. */
    public static boolean handleRuntimeLogin(ServerPlayer player) {
        if (BindingBootstrap.legacyActive()) return false;
        // 只有官方运行时确实在跑、只是快照暂未就绪时才延迟判定；运行期初始化失败（配置/存储/
        // 中心连接被阻断）时直接进入官方登录分支，至少立即限制并提示“暂不可用”，
        // 不能永远停在“正在核对”状态。
        if (QQBindConfig.isOfficialBindingSelected() && BindingBootstrap.officialActive()
                && !BindingBootstrap.officialSnapshotReady()
                && !(GameIdValidator.isValid(player.getScoreboardName())
                     && BindingBootstrap.officialBoundFast(player.getScoreboardName()))) {
            deferUntilOfficialSnapshot(player);
            return true;
        }
        MinecraftServer server = ServerProviderHolder.get().getCurrentServer();
        if (server == null || player.connection == null) return true;
        if (server.isSameThread()) {
            // Some JOIN hooks can run before the online list is fully populated.
            applyOfficialLogin(player);
        } else {
            var playerId = player.getUUID();
            var connection = player.connection;
            server.execute(() -> {
                ServerPlayer online = server.getPlayerList().getPlayer(playerId);
                if (online != null && online.connection == connection) applyOfficialLogin(online);
            });
        }
        return true;
    }

    /**
     * 官方绑定快照尚未就绪时不能在这里直接判定：登录回调里 server.execute 可能内联执行，
     * 此时玩家还没进入在线列表，查不到就永远不会再校验。登记后由每 tick 的
     * {@link #processPendingOfficialLogins()} 重试，直到玩家可查或超时。
     */
    private static void deferUntilOfficialSnapshot(ServerPlayer requested) {
        MinecraftServer server = ServerProviderHolder.get().getCurrentServer();
        if (server == null || requested.connection == null) return;
        pendingOfficialLogins.put(requested.getUUID(),
                new PendingOfficialLogin(requested.connection, server.getTickCount() + 200));
        BindingBootstrap.setPendingOfficialLogins(true);
        processPendingOfficialLogins();
    }

    static void clearPendingOfficialLogins() {
        pendingOfficialLogins.clear();
        BindingBootstrap.setPendingOfficialLogins(false);
    }

    /** 每 tick 由 BindingBootstrap.tickOfficial 在主线程调用。 */
    static void processPendingOfficialLogins() {
        MinecraftServer server = ServerProviderHolder.get().getCurrentServer();
        if (server == null || !server.isSameThread() || pendingOfficialLogins.isEmpty()) {
            if (pendingOfficialLogins.isEmpty()) BindingBootstrap.setPendingOfficialLogins(false);
            return;
        }
        int now = server.getTickCount();
        for (var it = pendingOfficialLogins.entrySet().iterator(); it.hasNext(); ) {
            var entry = it.next();
            PendingOfficialLogin pending = entry.getValue();
            ServerPlayer player = server.getPlayerList().getPlayer(entry.getKey());
            if (player == null) {
                if (now >= pending.deadlineTick()) it.remove();
                continue;
            }
            if (player.connection != pending.connection() || !pending.connection().isAcceptingMessages()) {
                it.remove();
                continue;
            }
            it.remove();
            try {
                if (BindingBootstrap.officialSnapshotReady()
                        || GameIdValidator.isValid(player.getScoreboardName())
                           && BindingBootstrap.officialBoundFast(player.getScoreboardName())) {
                    applyOfficialLogin(player);
                    continue;
                }
                if (!BindingBootstrap.officialActive()) {
                    // 等待期间官方运行时被阻断/关闭：走普通官方登录分支，提示暂不可用而不是继续核对。
                    applyOfficialLogin(player);
                    continue;
                }
                if (QQBindConfig.ENABLE_WHITELIST_CHECK && !PlayerPermissions.isOperator(player)) {
                    try {
                        restrictOfficialPlayer(player, restrictionFor(player));
                    } catch (RuntimeException error) {
                        // 即使限制失败也必须把“正在核对”的提示发给玩家，避免完全无提示。
                        LOGGER.warn("官方登录延迟限制失败 {}: {}", player.getScoreboardName(), error.getMessage());
                    }
                }
                player.connection.send(new ClientboundSetTitleTextPacket(Component.literal("§c官方绑定状态正在核对")));
                player.connection.send(new ClientboundSetSubtitleTextPacket(Component.literal("§e请稍后重试；未知的服务器状态不会视为未绑定")));
                player.connection.send(new ClientboundSetActionBarTextPacket(Component.literal("§e正在核对绑定来源与版本")));
            } catch (RuntimeException error) {
                LOGGER.warn("官方登录延迟校验失败: {}", error.getMessage());
            }
        }
        BindingBootstrap.setPendingOfficialLogins(!pendingOfficialLogins.isEmpty());
    }

    /**
     * 官方快照由未就绪转为就绪时，对已在线的玩家补一次官方登录判定。
     * 玩家不会因为快照延迟而重新触发登录事件，必须在主线程主动补校验与提示。
     */
    static void revalidateOfficialOnline(String reason) {
        MinecraftServer server = ServerProviderHolder.get().getCurrentServer();
        if (server == null || !server.isSameThread()) return;
        int checked = 0;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            checked++;
            try {
                applyOfficialLogin(player);
            } catch (RuntimeException error) {
                LOGGER.warn("官方登录重校验失败 {}（{}）: {}", player.getScoreboardName(), reason, error.getMessage());
            }
        }
        if (checked > 0) LOGGER.info("{}，已重新校验在线玩家 {} 人", reason, checked);
    }

    private static void applyOfficialLogin(ServerPlayer player) {
        if (!player.connection.isAcceptingMessages()) return;
        OfficialConnection previous = restrictionFor(player);
        if (!QQBindConfig.ENABLE_WHITELIST_CHECK || PlayerPermissions.isOperator(player)) {
            // 关闭限制/OP 放行不是“绑定成功”，只恢复模式，不发成功提示。
            if (previous != null) reconcileOfficialMode(player, previous, false);
            return;
        }

        String gameId = player.getScoreboardName();
        if (GameIdValidator.isValid(gameId) && BindingBootstrap.officialBoundFast(gameId)) {
            if (previous == null) {
                var saved = savedOfficialMode(player);
                if (saved == null) {
                    // 已绑定玩家若仍以旁观者重进（旧限制残留或旧标记失效），按 OneBot 的
                    // 解除限制行为回到生存，避免永久卡在旁观；正常模式登录不受影响。
                    releaseStaleSpectator(player, "已绑定玩家登录");
                    return; // 无遗留旁观态的普通登录保持原模式。
                }
                previous = new OfficialConnection(player.connection, null, saved);
                officialRestrictions.put(player.getUUID(), previous);
            }
            reconcileOfficialMode(player, previous, true);
            return;
        }

        restrictOfficialPlayer(player, previous);
        doSendOfficialPrompt(player, true);
    }

    private static OfficialConnection restrictionFor(ServerPlayer player) {
        UUID id = player.getUUID();
        var entry = officialRestrictions.get(id);
        if (entry == null || entry.connection() == player.connection) return entry;
        forgetOfficialRestriction(id, entry);
        return null;
    }

    private static boolean restrictOfficialPlayer(ServerPlayer player, OfficialConnection entry) {
        String gameId = player.getScoreboardName();
        var codes = BindingBootstrap.officialLoginCodes();
        var login = entry == null ? null : entry.login();
        if (login == null && codes != null && GameIdValidator.isValid(gameId)) login = codes.login(player.getUUID(), gameId);
        GameType current = player.gameMode.getGameModeForPlayer();
        if (entry == null) {
            var previous = savedOfficialMode(player);
            if (previous == null) {
                tagsOf(player).stream().filter(tag -> tag.startsWith(MODE_MARKER_PREFIX))
                        .toList().forEach(player::removeTag);
                // 旁观者是限制本身，不能当作“之前的模式”保存：旧数据/旧标记丢失时，
                // 玩家可能正以旁观者身份重进；恢复目标应与 OneBot 一致回到生存。
                GameType savedMode = current == GameType.SPECTATOR ? GameType.SURVIVAL : current;
                String marker = BindingBootstrap.officialRestrictionMarker(player.getUUID().toString(), savedMode.name());
                if (marker != null && !player.addTag(marker)) marker = null;
                previous = new PreviousMode(savedMode, marker);
            }
            officialRestrictions.put(player.getUUID(), new OfficialConnection(player.connection, login, previous));
            LOGGER.info("官方登录限制 {}: {} -> SPECTATOR（绑定后恢复 {}）",
                    gameId, current, previous.mode());
        } else if (entry.login() != login) {
            officialRestrictions.replace(player.getUUID(), entry, new OfficialConnection(player.connection, login, entry.previous()));
        }
        if (current != GameType.SPECTATOR) player.setGameMode(GameType.SPECTATOR);
        return player.gameMode.getGameModeForPlayer() == GameType.SPECTATOR;
    }

    // Called by the I/O worker with identifiers only. Player lookup happens in the game task.
    static void queueOfficialCodeNotice(OfficialLoginCodes.Notice notice) {
        MinecraftServer server = ServerProviderHolder.get().getCurrentServer();
        if (server != null) server.execute(() -> showOfficialCodeNotice(server, notice));
    }

    private static void showOfficialCodeNotice(MinecraftServer server, OfficialLoginCodes.Notice notice) {
        if (!server.isSameThread()) return;
        ServerPlayer player = server.getPlayerList().getPlayer(notice.login().playerId());
        if (player == null) return;
        OfficialConnection connection = promptTarget(player);
        var codes = BindingBootstrap.officialLoginCodes();
        if (connection == null || connection.login() != notice.login() || codes == null || !codes.eligible(notice.login())) return;
        var current = codes.current(notice.login());
        if (current != null && current.tokenGeneration().equals(notice.tokenGeneration())) showOfficialCode(player, current, true);
        else if (current == null && notice.tokenGeneration() == null) {
            officialActionBar(player, notice.awaitingConfirmation() ? "绑定操作待确认，请等待后再取码" : "暂时无法生成官方绑定码，稍后重试");
        }
    }

    private static OfficialConnection promptTarget(ServerPlayer player) {
        OfficialConnection connection = officialRestrictions.get(player.getUUID());
        if (connection == null || connection.connection() != player.connection || !player.connection.isAcceptingMessages()) return null;
        if (!QQBindConfig.ENABLE_WHITELIST_CHECK || PlayerPermissions.isOperator(player)) {
            if (connection.login() != null) connection.login().leave();
            return null;
        }
        return connection;
    }

    private static void doSendOfficialPrompt(ServerPlayer player, boolean full) {
        OfficialConnection connection = promptTarget(player);
        if (connection == null) return;
        String gameId = player.getScoreboardName();
        if (GameIdValidator.isValid(gameId) && BindingBootstrap.officialBoundFast(gameId)) {
            reconcileOfficialMode(player, connection, true);
            return;
        }
        var codes = BindingBootstrap.officialLoginCodes();
        var login = connection.login();
        if (codes == null || login == null || !codes.eligible(login)) {
            officialActionBar(player, "官方绑定暂不可用，请联系管理员");
            return;
        }
        var current = codes.current(login);
        if (current != null) showOfficialCode(player, current, full);
        else if (codes.request(login)) officialActionBar(player, "正在准备官方绑定码");
        else officialActionBar(player, "官方绑定码暂不可用，稍后重试");
    }

    private static void showOfficialCode(ServerPlayer player, OfficialTokenService.Issued issued, boolean full) {
        try {
            String code = issued.tokenCode();
            // 与 OneBot 共用同一套模板：群提示来自 qq_official.groupHint，
            // 不把官方群 openid 暴露给玩家。
            String groupHint = QQBindConfig.OFFICIAL_GROUP_HINT;
            String bindCommand = "/绑定 " + code;
            if (full) {
                player.connection.send(new ClientboundSetTitlesAnimationPacket(10, 100, 20));
                player.connection.send(new ClientboundSetTitleTextPacket(Component.literal(
                        QQBindConfig.formatMessage(officialTemplate(QQBindConfig.TITLE_TEMPLATE,
                                QQBindConfig.OFFICIAL_DEFAULT_TITLE_TEMPLATE), code, groupHint, bindCommand))));
                player.connection.send(new ClientboundSetSubtitleTextPacket(Component.literal(
                        QQBindConfig.formatMessage(officialTemplate(QQBindConfig.SUBTITLE_TEMPLATE,
                                QQBindConfig.OFFICIAL_DEFAULT_SUBTITLE_TEMPLATE), code, groupHint, bindCommand))));
            }
            player.connection.send(new ClientboundSetActionBarTextPacket(Component.literal(
                    QQBindConfig.formatMessage(officialTemplate(QQBindConfig.ACTION_BAR_TEMPLATE,
                            QQBindConfig.OFFICIAL_DEFAULT_ACTION_BAR_TEMPLATE), code, groupHint, bindCommand))));
        } catch (RuntimeException ignored) {
            // A send failure can include the packet text. The next prompt can display the current code again.
        }
    }

    /**
     * 旧配置没有 {bindCommand} 时官方模式改用内置文案，避免把 OneBot 的群号或旧指令
     * 发给官方玩家；完全中性的自定义文案没有这些内容，可以照常复用。
     */
    private static String officialTemplate(String configured, String fallback) {
        if (configured == null) return fallback;
        if (configured.contains("{bindCommand}")) return configured;
        return configured.contains("{qqGroup}") || configured.contains("/绑定") ? fallback : configured;
    }

    private static void officialActionBar(ServerPlayer player, String message) {
        player.connection.send(new ClientboundSetActionBarTextPacket(Component.literal("§e" + message)));
    }

    private static PreviousMode savedOfficialMode(ServerPlayer player) {
        PreviousMode saved = null;
        for (String tag : tagsOf(player)) {
            if (!tag.startsWith(MODE_MARKER_PREFIX)) continue;
            if (saved != null) return null;
            for (GameType mode : GameType.values()) {
                if (BindingBootstrap.verifiesOfficialRestrictionMarker(player.getUUID().toString(), mode.name(), tag)) {
                    // 旧版本可能把 SPECTATOR 写进标记；旁观是限制态而非可恢复的原模式。
                    GameType restore = mode == GameType.SPECTATOR ? GameType.SURVIVAL : mode;
                    saved = new PreviousMode(restore, tag);
                }
            }
        }
        return saved;
    }

    private static void reconcileOfficialMode(ServerPlayer player, OfficialConnection entry, boolean announceSuccess) {
        BindingBootstrap.reconcileOfficialOnline(player.getScoreboardName(), () -> {
            if (restoreOfficialMode(player, entry) && announceSuccess) sendOfficialBindSuccess(player);
        });
    }

    /** 无有效恢复记录时，不让遗留旁观态继续；与 OneBot 解除限制的结果保持一致。 */
    private static boolean releaseStaleSpectator(ServerPlayer player, String reason) {
        if (player.gameMode.getGameModeForPlayer() != GameType.SPECTATOR) return false;
        tagsOf(player).stream().filter(tag -> tag.startsWith(MODE_MARKER_PREFIX))
                .toList().forEach(player::removeTag);
        player.setGameMode(GameType.SURVIVAL);
        if (player.gameMode.getGameModeForPlayer() != GameType.SURVIVAL) {
            throw new IllegalStateException("Official restriction not released");
        }
        LOGGER.info("官方{} {}: 清理遗留旁观态 -> SURVIVAL", reason, player.getScoreboardName());
        return true;
    }

    /** @return true 仅当本次调用确实解除了该连接的官方限制 */
    private static boolean restoreOfficialMode(ServerPlayer player, OfficialConnection entry) {
        UUID id = player.getUUID();
        if (officialRestrictions.get(id) != entry || entry.connection() != player.connection
                || !player.connection.isAcceptingMessages()) return false;
        var previous = entry.previous();
        GameType restore = previous.mode() == GameType.SPECTATOR ? GameType.SURVIVAL : previous.mode();
        GameType current = player.gameMode.getGameModeForPlayer();
        if (current == GameType.SPECTATOR) {
            player.setGameMode(restore);
            if (player.gameMode.getGameModeForPlayer() != restore) {
                throw new IllegalStateException("Official restriction not released");
            }
            LOGGER.info("官方绑定解除限制 {}: {} -> {}", player.getScoreboardName(), current, restore);
        }
        if (previous.marker() != null) player.removeTag(previous.marker());
        forgetOfficialRestriction(id, entry);
        return true;
    }

    /** 官方绑定生效并解除旁观限制后的成功提示，与 OneBot 共用 bindSuccess* 模板。 */
    private static void sendOfficialBindSuccess(ServerPlayer player) {
        try {
            if (!player.connection.isAcceptingMessages()) return;
            String groupHint = QQBindConfig.OFFICIAL_GROUP_HINT;
            player.connection.send(new ClientboundSetTitlesAnimationPacket(10, 70, 20));
            player.connection.send(new ClientboundSetTitleTextPacket(Component.literal(
                    QQBindConfig.formatMessage(QQBindConfig.BIND_SUCCESS_TITLE, null, groupHint, null))));
            player.connection.send(new ClientboundSetSubtitleTextPacket(Component.literal(
                    QQBindConfig.formatMessage(QQBindConfig.BIND_SUCCESS_SUBTITLE, null, groupHint, null))));
            player.connection.send(new ClientboundSetActionBarTextPacket(Component.literal(
                    QQBindConfig.formatMessage(QQBindConfig.BIND_SUCCESS_ACTION_BAR, null, groupHint, null))));
        } catch (RuntimeException ignored) {
            // 模式已经恢复；提示发送失败不能反过来把玩家留在限制状态。
        }
    }

    private static void forgetOfficialRestriction(UUID playerId, OfficialConnection entry) {
        if (officialRestrictions.remove(playerId, entry) && entry.login() != null) entry.login().leave();
    }

    static void clearOfficialLogins() {
        officialRestrictions.values().forEach(connection -> {
            if (connection.login() != null) connection.login().leave();
        });
        officialRestrictions.clear();
    }

    /** Invoked only inside the mirror's version-checked game callback. */
    static void applyOfficialBindingState(String gameId, boolean active) {
        MinecraftServer server = ServerProviderHolder.get().getCurrentServer();
        if (server == null || !server.isSameThread()) throw new IllegalStateException("Game thread required");
        if (!GameIdValidator.isValid(gameId)) throw new IllegalArgumentException("Invalid game key");
        ServerPlayer player = server.getPlayerList().getPlayerByName(gameId);
        if (player == null || !player.connection.isAcceptingMessages()) return;
        OfficialConnection entry = restrictionFor(player);
        if (!active && QQBindConfig.ENABLE_WHITELIST_CHECK && !PlayerPermissions.isOperator(player)) {
            if (!restrictOfficialPlayer(player, entry)) {
                throw new IllegalStateException("Server rejected official restriction");
            }
            doSendOfficialPrompt(player, true);
        } else if (entry != null) {
            // 绑定状态转为 active 且此前确实受限：解除限制并提示成功。
            if (!restoreOfficialMode(player, entry)) {
                throw new IllegalStateException("Official restriction not released");
            }
            sendOfficialBindSuccess(player);
        } else if (active) {
            // 限制记录在重连/维护间隙丢失时，仍尝试按签名标记恢复，避免永久停在旁观。
            PreviousMode saved = savedOfficialMode(player);
            if (saved != null) {
                OfficialConnection recovered = new OfficialConnection(player.connection, null, saved);
                officialRestrictions.put(player.getUUID(), recovered);
                if (restoreOfficialMode(player, recovered)) sendOfficialBindSuccess(player);
            } else if (releaseStaleSpectator(player, "绑定生效")) {
                sendOfficialBindSuccess(player);
            }
        }
    }

    /**
     * 官方模式在线切换登录限制后的重校验，必须在服务端主线程执行。
     * 关闭时立即释放所有已记录的官方受限玩家；打开时只在绑定快照已就绪后
     * 重新判定在线玩家，避免把“未知状态”误当成未绑定而全场踢成旁观者。
     *
     * @return {在线人数, 本次释放人数}
     */
    public static int[] revalidateOfficialWhitelist(boolean enabled) {
        MinecraftServer server = ServerProviderHolder.get().getCurrentServer();
        if (server == null || !server.isSameThread()) throw new IllegalStateException("Game thread required");
        int online = 0, released = 0;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            online++;
            if (!enabled) {
                OfficialConnection entry = officialRestrictions.get(player.getUUID());
                if (entry == null) continue;
                try { restoreOfficialMode(player, entry); released++; }
                catch (RuntimeException error) { LOGGER.warn("释放官方登录限制失败: {}", error.getMessage()); }
                continue;
            }
            if (!BindingBootstrap.officialSnapshotReady()) continue;
            boolean wasRestricted = officialRestrictions.containsKey(player.getUUID());
            try { applyOfficialLogin(player); }
            catch (RuntimeException error) { LOGGER.warn("重新校验官方登录限制失败: {}", error.getMessage()); }
            if (wasRestricted && !officialRestrictions.containsKey(player.getUUID())) released++;
        }
        return new int[]{online, released};
    }

    /**
     * 设置玩家的受限状态。游戏模式切换排队到服务端主线程执行。
     * @param player   目标玩家
     * @param restricted true 表示限制，false 表示解除限制
     */
    public static void setRestricted(ServerPlayer player, boolean restricted) {
        MainThread.post(() -> applyRestricted(player, restricted));
    }

    private static void applyRestricted(ServerPlayer player, boolean restricted) {
        UUID uuid = player.getUUID();
        if (restricted) {
            restrictedPlayers.put(uuid, true);
            player.setGameMode(GameType.SPECTATOR);
            if (QQBindConfig.isLegacyBindingEnabled()) LOGGER.info("玩家 {} 已被限制（未绑定），切换为旁观者模式", player.getScoreboardName());
        } else {
            restrictedPlayers.remove(uuid);
            player.setGameMode(GameType.SURVIVAL);
            if (QQBindConfig.isLegacyBindingEnabled()) LOGGER.info("玩家 {} 解除限制，恢复生存模式", player.getScoreboardName());
        }
    }

    /**
     * 检查玩家是否处于受限状态。
     */
    public static boolean isRestricted(ServerPlayer player) {
        if (BindingBootstrap.legacyActive()) return restrictedPlayers.containsKey(player.getUUID());
        if (!QQBindConfig.ENABLE_WHITELIST_CHECK || PlayerPermissions.isOperator(player)) return false;
        OfficialConnection connection = officialRestrictions.get(player.getUUID());
        return connection != null && connection.connection() == player.connection;
    }

    /**
     * 玩家退出时清理状态。
     */
    public static void removePlayer(ServerPlayer player) {
        UUID uuid = player.getUUID();
        pendingOfficialLogins.remove(uuid);
        BindingBootstrap.setPendingOfficialLogins(!pendingOfficialLogins.isEmpty());
        if (!QQBindConfig.isLegacyBindingEnabled()) {
            officialRestrictions.computeIfPresent(uuid, (id, connection) -> {
                if (connection.connection() != player.connection) return connection;
                if (connection.login() != null) connection.login().leave();
                return null;
            });
            return;
        }
        if (restrictedPlayers.remove(uuid) != null) {
            if (QQBindConfig.isLegacyBindingEnabled()) LOGGER.info("玩家 {} 退出，已清理受限状态", player.getScoreboardName());
        }
        // 同时清理令牌
        if (QQBindConfig.isLegacyBindingEnabled()) TokenManager.removeTokenForPlayer(player);
    }

    /**
     * 向受限玩家发送完整提示消息（Title + Subtitle + ActionBar + Chat），
     * 包含令牌信息。此方法自动获取或刷新令牌。
     * 排队到主线程执行，保证与 setRestricted 的先后顺序。
     * @param player 目标玩家
     */
    public static void sendRestrictionMessage(ServerPlayer player) {
        MainThread.post(() -> doSendRestrictionMessage(player));
    }

    private static void doSendRestrictionMessage(ServerPlayer player) {
        if (!BindingBootstrap.legacyActive()) { doSendOfficialPrompt(player, true); return; }
        // 获取或刷新令牌
        String token = TokenManager.getOrRefreshToken(player);

        // 构建消息：占位符由 OneBot 平台上下文填写，与官方共用同一套模板。
        // OneBot 的 {groupHint} 优先取 onebot.groupHint；留空时自动使用 qqGroup。
        String groupHint = oneBotGroupHint();
        String bindCommand = "/绑定 " + token;
        String title = QQBindConfig.formatMessage(QQBindConfig.TITLE_TEMPLATE, token, groupHint, bindCommand);
        String subtitle = QQBindConfig.formatMessage(QQBindConfig.SUBTITLE_TEMPLATE, token, groupHint, bindCommand);
        String actionBar = QQBindConfig.formatMessage(QQBindConfig.ACTION_BAR_TEMPLATE, token, groupHint, bindCommand);

        // 发送 Title
        player.connection.send(new ClientboundSetTitleTextPacket(Component.literal(title)));
        player.connection.send(new ClientboundSetSubtitleTextPacket(Component.literal(subtitle)));
        player.connection.send(new ClientboundSetTitlesAnimationPacket(10, 100, 20));

        // ActionBar
        player.connection.send(new ClientboundSetActionBarTextPacket(Component.literal(actionBar)));

    }

    /**
     * 发送简短的 ActionBar 提醒（用于操作拦截时快速反馈）
     */
    public static void sendActionBarReminder(ServerPlayer player) {
        MainThread.post(() -> doSendActionBarReminder(player));
    }

    private static void doSendActionBarReminder(ServerPlayer player) {
        if (!BindingBootstrap.legacyActive()) { doSendOfficialPrompt(player, false); return; }
        String token = TokenManager.getOrRefreshToken(player);
        String actionBar = QQBindConfig.formatMessage(QQBindConfig.ACTION_BAR_TEMPLATE, token,
                oneBotGroupHint(), "/绑定 " + token);
        player.connection.send(new ClientboundSetActionBarTextPacket(Component.literal(actionBar)));
    }

    private static String oneBotGroupHint() {
        String hint = QQBindConfig.ONEBOT_GROUP_HINT;
        return hint == null || hint.isEmpty() ? QQBindConfig.QQ_GROUP : hint;
    }
}
