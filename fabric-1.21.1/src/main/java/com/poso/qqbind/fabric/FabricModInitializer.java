package com.poso.qqbind.fabric;

import com.poso.qqbind.QQBindConfig;
import com.poso.qqbind.api.WebServer;
import com.poso.qqbind.api.holder.PlatformInfoHolder;
import com.poso.qqbind.core.BindingManager;
import com.poso.qqbind.core.BindingBootstrap;
import com.poso.qqbind.core.TickTracker;
import com.poso.qqbind.core.PlayerPermissions;
import com.poso.qqbind.core.PlayerPing;
import com.poso.qqbind.core.PlayerStats;
import com.poso.qqbind.server.ServerProviderHolder;
import com.poso.qqbind.storage.DataStorage;
import com.poso.qqbind.storage.JsonStorage;
import com.poso.qqbind.storage.RemoteStorage;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.stats.Stats;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fabric 模组主入口，实现 ModInitializer。
 * 负责初始化配置、绑定管理器、HTTP 服务，并注册事件监听和命令。
 */
public class FabricModInitializer implements ModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("qqbind-fabric");
    private static BindingManager bindingManager;
    private static WebServer webServer;

    @Override
    public void onInitialize() {
        PlatformInfoHolder.setDisplay("Fabric 1.21.1");
        // 1. 设置服务器提供者（Fabric 实现）
        ServerProviderHolder.setProvider(new FabricServerProvider());

        // 延迟读取口：1.21.1 字段已移到 connection 上，用公开 getter
        PlayerPing.register(player -> player.connection.latency());

        // 统计读取口：统计标识对象的类型随版本变，这里按本平台的类型收口
        PlayerStats.register((player, statKey) -> player.getStats().getValue(Stats.CUSTOM, (ResourceLocation) statKey));

        // 管理员判定读取口：本平台用权限等级 4
        PlayerPermissions.register(player -> player.hasPermissions(4));

        // 2. 加载配置（若不存在则创建默认配置）
        QQBindConfig.load();
        LOGGER.info("QQBind 配置状态: officialSelected={} whitelist={} configLoadFailed={}",
                QQBindConfig.isOfficialBindingSelected(), QQBindConfig.ENABLE_WHITELIST_CHECK,
                QQBindConfig.getLoadError() != null);

        // 3. 初始化玩家活动管理器
        try {
            com.poso.qqbind.core.PlayerActivityManager.init();
        } catch (Exception e) {
            LOGGER.error("初始化 PlayerActivityManager 失败", e);
        }
        // 4. 初始化存储和绑定管理器
        // 根据配置选择存储实现
        try {
            bindingManager = BindingBootstrap.start(() -> {
                DataStorage storage;
                String mode = QQBindConfig.STORAGE_MODE;
                if ("remote".equalsIgnoreCase(mode) || "hybrid".equalsIgnoreCase(mode)) {
                    storage = new RemoteStorage();
                    LOGGER.info("Using RemoteStorage (mode: {})", mode);
                } else {
                    storage = new JsonStorage();
                    LOGGER.info("Using local JsonStorage");
                }

                return storage;
            });
        } catch (Throwable error) {
            bindingManager = null;
            LOGGER.error("绑定运行时启动异常，登录校验不可用: {}", error.toString());
        }
        LOGGER.info("绑定配置状态: platform={}, whitelistCheck={}, configLoadFailed={}",
                QQBindConfig.isOfficialBindingSelected() ? "qq_official"
                        : QQBindConfig.isLegacyBindingEnabled() ? "onebot" : "unavailable",
                QQBindConfig.ENABLE_WHITELIST_CHECK, QQBindConfig.getLoadError() != null);
        LOGGER.info("绑定运行时状态: {}", BindingBootstrap.statusSummary());

        // 5. 启动 HTTP API 服务
        webServer = new WebServer(bindingManager);
        webServer.start();
        LOGGER.info("HTTP server started on port {}", QQBindConfig.HTTP_PORT);

        // 6. 注册事件监听（玩家登录/登出）
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) ->
                FabricEventHandler.onPlayerLogin(handler.getPlayer()));
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) ->
                FabricEventHandler.onPlayerLogout(handler.getPlayer()));

        // 6b. 自测 tick 环：TPS/mspt 由模组自己计时，不再反射原版字段（反射名在生产环境已被改名）
        ServerTickEvents.START_SERVER_TICK.register(server -> TickTracker.onTickStart());
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            TickTracker.onTickEnd();
            BindingBootstrap.tickOfficial();
        });

        // 7. 注册命令
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                FabricServerCommands.register(dispatcher));

        // 8. 注册操作限制（所有拦截回调）
        FabricRestrictionHandler.register();

        // 9. 监听服务器启动事件，将服务器实例缓存到 FabricServerProvider
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            FabricServerProvider.setServer(server);
            try { FabricOfficialWhitelist.install(server); }
            catch (com.poso.qqbind.official.OfficialException error) {
                LOGGER.warn("Official whitelist bridge unavailable: {}",error.code());
            } catch (RuntimeException | LinkageError error) {
                LOGGER.warn("Official whitelist bridge unavailable: {}",error.getClass().getSimpleName());
            }
            TickTracker.reset();
            LOGGER.info("Fabric server instance cached.");
        });

        // 10. 注册服务器停止时关闭 HTTP 服务，并清理缓存的服务器实例
        ServerLifecycleEvents.SERVER_STOPPING.register((server) -> {
            // 先标记所有在线玩家为已退出
            try {
                java.util.Set<java.util.UUID> onlineUuids = server.getPlayerList().getPlayers()
                        .stream().map(net.minecraft.server.level.ServerPlayer::getUUID)
                        .collect(java.util.stream.Collectors.toSet());
                com.poso.qqbind.core.PlayerActivityManager.markAllOnlinePlayersAsQuit(onlineUuids);
            } catch (Exception e) {
                LOGGER.warn("标记在线玩家退出时异常: {}", e.getMessage());
            }

            // 关闭活动管理器（最后一次同步写盘）
            try {
                com.poso.qqbind.core.PlayerActivityManager.shutdown();
            } catch (Exception e) {
                LOGGER.error("关闭 PlayerActivityManager 失败", e);
            }

            if (webServer != null) {
                webServer.stop();
                LOGGER.info("HTTP server stopped");
            }
            BindingBootstrap.stop();
            bindingManager = null;
            // 清理缓存，避免内存泄漏
            FabricServerProvider.setServer(null);
        });

        LOGGER.info("QQBindMod (Fabric) initialized successfully!");
    }

    public static BindingManager getBindingManager() {
        return bindingManager;
    }
}
