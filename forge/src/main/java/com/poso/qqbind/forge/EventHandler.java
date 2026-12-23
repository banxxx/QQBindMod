package com.poso.qqbind.forge;

import com.mojang.logging.LogUtils;
import com.poso.qqbind.QQBindConfig;
import com.poso.qqbind.core.BindingManager;
import com.poso.qqbind.core.BindingBootstrap;
import com.poso.qqbind.core.PlayerActivityManager;
import com.poso.qqbind.core.PlayerStateManager;
import com.poso.qqbind.core.TickTracker;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import org.slf4j.Logger;

/**
 * 事件监听类，用于处理玩家登录事件以实施绑定验证.
 *
 * @author : Ban
 * @version : 1.0
 * @createTime: 2026-09-05  00:30
 * @since : 1.0
 */
public class EventHandler {

    private static final Logger LOGGER = LogUtils.getLogger();

    @SubscribeEvent
    public void onPlayerLogin(PlayerEvent.PlayerLoggedInEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer player)) return;
        try {
            PlayerActivityManager.onPlayerLogin(player.getUUID(), player.getScoreboardName());
        } catch (Exception e) {
            LOGGER.warn("记录玩家登录活动失败: {}", e.getMessage());
        }
        try {
            String gameId = player.getScoreboardName();
            LOGGER.info("登录校验 {}: officialSelected={} whitelist={} officialActive={} snapshotReady={} status={} bound={} operator={} accepting={}",
                    gameId, QQBindConfig.isOfficialBindingSelected(), QQBindConfig.ENABLE_WHITELIST_CHECK,
                    BindingBootstrap.officialActive(), BindingBootstrap.officialSnapshotReady(),
                    BindingBootstrap.status(), BindingBootstrap.officialBoundFast(gameId),
                    player.hasPermissions(4), player.connection != null && player.connection.isAcceptingMessages());
            if (!QQBindConfig.ENABLE_WHITELIST_CHECK) return;
            if (PlayerStateManager.handleRuntimeLogin(player)) return;

            BindingManager bindingManager = QQBindMod.getBindingManager();
            if (bindingManager == null) {
                LOGGER.warn("绑定管理器未就绪，跳过 {} 的登录校验（{}）",
                        gameId, BindingBootstrap.statusSummary());
                return;
            }

            if (player.hasPermissions(4)) return;

            // 非阻塞判定（只读缓存/本地镜像），绝不因 DB 查询阻塞主线程 tick。
            // 缓存未热时先按未绑定处理，再异步回源校正，避免误限已绑定玩家。
            if (!bindingManager.isBoundFast(gameId)) {
                // 1. 标记为受限状态（旁观者模式）
                PlayerStateManager.setRestricted(player, true);

                // 2. 发送提示消息（自动生成令牌）
                PlayerStateManager.sendRestrictionMessage(player);

                // 3. 异步回源：若实际已绑定（镜像滞后），解除限制
                bindingManager.verifyBindingAsync(gameId);

                LOGGER.info("玩家 {} 未绑定，已应用限制并发送提示（平台：OneBot）", player.getScoreboardName());
            } else {
                // 已绑定玩家，确保不受限制（若之前因故被限制）
                PlayerStateManager.setRestricted(player, false);
            }
        } catch (Throwable error) {
            // 登录事件里抛出的异常会中断 PlayerList 流程，必须只记录不让它冒出事件总线。
            LOGGER.error("处理玩家 {} 登录绑定校验时发生异常: {}", player.getScoreboardName(), error.toString());
        }
    }

    @SubscribeEvent
    public void onPlayerLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            PlayerStateManager.removePlayer(player);
            try {
                PlayerActivityManager.onPlayerLogout(player.getUUID(), player.getScoreboardName());
            } catch (Exception e) {
                LOGGER.warn("记录玩家退出活动失败: {}", e.getMessage());
            }
        }
    }

    // START/END 之间的耗时就是 /forge tps 用的那个 mspt 样本
    private long lastOfficialTickErrorLog;

    @SubscribeEvent
    public void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase == TickEvent.Phase.START) {
            TickTracker.onTickStart();
        } else {
            TickTracker.onTickEnd();
            try {
                BindingBootstrap.tickOfficial();
            } catch (RuntimeException | LinkageError error) {
                // 单次 tick 失败不能把整个服务端 tick 事件链打断（否则会触发崩溃/无限重启）。
                long now = System.currentTimeMillis();
                if (now - lastOfficialTickErrorLog >= 60_000L) {
                    lastOfficialTickErrorLog = now;
                    LOGGER.error("官方绑定 tick 执行失败（每分钟最多记录一次）: {}", error.toString());
                }
            }
        }
    }

    @SubscribeEvent
    public void onServerStarted(ServerStartedEvent event) {
        try { ForgeOfficialWhitelist.install(event.getServer()); }
        catch (com.poso.qqbind.official.OfficialException error) {
            LOGGER.warn("Official whitelist bridge unavailable: {}",error.code());
        } catch (RuntimeException | LinkageError error) {
            LOGGER.warn("Official whitelist bridge unavailable: {}",error.getClass().getSimpleName());
        }
        TickTracker.reset();
    }
}
