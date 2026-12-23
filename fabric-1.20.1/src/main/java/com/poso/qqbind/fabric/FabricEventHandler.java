package com.poso.qqbind.fabric;

import com.poso.qqbind.QQBindConfig;
import com.poso.qqbind.core.BindingBootstrap;
import com.poso.qqbind.core.BindingManager;
import com.poso.qqbind.core.PlayerActivityManager;
import com.poso.qqbind.core.PlayerStateManager;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 玩家登录/登出事件处理（Fabric 版）。
 * 在玩家加入服务器时检查绑定状态，未绑定则限制其操作并发送绑定提示。
 */
public class FabricEventHandler {
    private static final Logger LOGGER = LoggerFactory.getLogger("qqbind-fabric-event");

    /**
     * 玩家登录时调用
     */
    public static void onPlayerLogin(ServerPlayer player) {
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
            // 官方模式在这里完成限制/取码提示；OneBot 模式返回 false 继续走下面的旧逻辑。
            if (PlayerStateManager.handleRuntimeLogin(player)) return;

            BindingManager manager = FabricModInitializer.getBindingManager();
            if (manager == null) {
                LOGGER.warn("绑定管理器未就绪，跳过 {} 的登录校验（{}）",
                        gameId, BindingBootstrap.statusSummary());
                return;
            }

            // 跳过 OP 玩家（权限等级 >= 4）
            if (player.hasPermissions(4)) return;

            // 非阻塞判定（只读缓存/本地镜像），绝不因 DB 查询阻塞主线程 tick。
            // 缓存未热时先按未绑定处理，再异步回源校正，避免误限已绑定玩家。
            if (!manager.isBoundFast(gameId)) {
                // 未绑定 → 限制
                PlayerStateManager.setRestricted(player, true);
                PlayerStateManager.sendRestrictionMessage(player);

                // 异步回源：若实际已绑定（镜像滞后），解除限制
                manager.verifyBindingAsync(gameId);

                LOGGER.info("玩家 {} 未绑定，已应用限制并发送提示（平台：OneBot）", gameId);
            } else {
                // 已绑定，但若之前因某种原因仍处于受限状态，解除限制
                PlayerStateManager.setRestricted(player, false);
            }
        } catch (Throwable error) {
            // 登录事件里抛出的异常会中断玩家加入流程，必须只记录不让它冒出事件总线。
            LOGGER.error("处理玩家 {} 登录绑定校验时发生异常: {}",
                    player.getScoreboardName(), error.toString());
        }
    }

    /**
     * 玩家登出时清理资源
     */
    public static void onPlayerLogout(ServerPlayer player) {
        PlayerStateManager.removePlayer(player);
        try {
            PlayerActivityManager.onPlayerLogout(player.getUUID(), player.getScoreboardName());
        } catch (Exception e) {
            LOGGER.warn("记录玩家退出活动失败: {}", e.getMessage());
        }
    }
}
