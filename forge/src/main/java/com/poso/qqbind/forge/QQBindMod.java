package com.poso.qqbind.forge;

import com.mojang.logging.LogUtils;
import com.poso.qqbind.QQBindConfig;
import com.poso.qqbind.api.WebServer;
import com.poso.qqbind.api.holder.PlatformInfoHolder;
import com.poso.qqbind.core.BindingManager;
import com.poso.qqbind.core.BindingBootstrap;
import com.poso.qqbind.core.PlayerActivityManager;
import com.poso.qqbind.core.PlayerPermissions;
import com.poso.qqbind.core.PlayerPing;
import com.poso.qqbind.core.PlayerStats;
import com.poso.qqbind.server.ServerProviderHolder;
import com.poso.qqbind.storage.DataStorage;
import com.poso.qqbind.storage.JsonStorage;
import com.poso.qqbind.storage.RemoteStorage;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.stats.Stats;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.FMLCommonSetupEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import org.slf4j.Logger;

import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 模组主类，Forge 模组入口.
 * 负责模组的初始化、注册事件监听器、启动 HTTP API 服务器，并在服务器关闭时释放资源.
 * 通过 {@link #commonSetup(FMLCommonSetupEvent)} 在游戏加载阶段完成配置加载、
 * 绑定管理器初始化以及 WebServer 的启动.
 * @author : Ban
 * @version : 1.0
 * @createTime: 2026-09-05  00:30
 * @since : 1.0
 */
@Mod(QQBindMod.MODID)
public class QQBindMod {
    public static final String MODID = "qqbind";
    private static final Logger LOGGER = LogUtils.getLogger();

    private static WebServer webServer;
    private static BindingManager bindingManager;

    public QQBindMod() {
        PlatformInfoHolder.setDisplay("Forge 1.20.1");
        IEventBus modEventBus = FMLJavaModLoadingContext.get().getModEventBus();

        // 注册通用设置事件
        modEventBus.addListener(this::commonSetup);
        // 注册本类到 Forge 事件总线（这样才能收到 ServerStoppedEvent）
        MinecraftForge.EVENT_BUS.register(this);

        // 注册事件处理器到 Forge 事件总线
        MinecraftForge.EVENT_BUS.register(new EventHandler());
        MinecraftForge.EVENT_BUS.register(new ServerCommands());
        MinecraftForge.EVENT_BUS.register(new RestrictionHandler());

        // 延迟读取口：1.20.1 这里是 ServerPlayer 上的公开字段
        PlayerPing.register(player -> player.latency);

        // 统计读取口：统计标识对象的类型随版本变，这里按本平台的类型收口
        PlayerStats.register((player, statKey) -> player.getStats().getValue(Stats.CUSTOM, (ResourceLocation) statKey));

        // 管理员判定读取口：本平台用权限等级 4
        PlayerPermissions.register(player -> player.hasPermissions(4));

        LOGGER.info("QQBindMod (Forge) initialized!");
    }

    private void commonSetup(final FMLCommonSetupEvent event) {
        event.enqueueWork(() -> {
            ServerProviderHolder.setProvider(new ForgeServerProvider());
            QQBindConfig.load();

            try {
                PlayerActivityManager.init();
            } catch (Exception e) {
                LOGGER.error("初始化 PlayerActivityManager 失败", e);
            }

            // ---- 根据配置选择存储 ----
            try {
                bindingManager = BindingBootstrap.start(() -> {
                    DataStorage storage;
                    if ("local".equalsIgnoreCase(QQBindConfig.STORAGE_MODE)) {
                        storage = new JsonStorage();
                        LOGGER.info("Using local JsonStorage.");
                    } else {
                        storage = new RemoteStorage();
                        LOGGER.info("Using RemoteStorage with TiDB.");
                    }
                    return storage;
                });
            } catch (Throwable error) {
                bindingManager = null;
                LOGGER.error("绑定运行时启动异常，登录校验不可用: {}", error.toString());
            }
            // 启动期只打印平台/状态摘要（不含令牌、密码与身份），便于区分配置选中了哪个平台。
            LOGGER.info("绑定配置状态: platform={}, whitelistCheck={}, configLoadFailed={}",
                    QQBindConfig.isOfficialBindingSelected() ? "qq_official"
                            : QQBindConfig.isLegacyBindingEnabled() ? "onebot" : "unavailable",
                    QQBindConfig.ENABLE_WHITELIST_CHECK, QQBindConfig.getLoadError() != null);
            LOGGER.info("绑定运行时状态: {}", BindingBootstrap.statusSummary());

            webServer = new WebServer(bindingManager);
            webServer.start();

            LOGGER.info("QQBindMod common setup completed! HTTP server started on port {}", QQBindConfig.HTTP_PORT);
        });
    }

    public static BindingManager getBindingManager() {
        return bindingManager;
    }

    @SubscribeEvent
    public void onServerStopped(ServerStoppedEvent event) {
        // 先标记所有在线玩家为已退出
        try {
            MinecraftServer server = event.getServer();
            if (server != null) {
                Set<UUID> onlineUuids = server.getPlayerList().getPlayers()
                        .stream().map(ServerPlayer::getUUID).collect(Collectors.toSet());
                PlayerActivityManager.markAllOnlinePlayersAsQuit(onlineUuids);
            }
        } catch (Exception e) {
            LOGGER.warn("标记在线玩家退出时异常: {}", e.getMessage());
        }

        // 关闭管理器（最后一次同步写盘）
        try {
            PlayerActivityManager.shutdown();
        } catch (Exception e) {
            LOGGER.error("关闭 PlayerActivityManager 失败", e);
        }

        if (webServer != null) {
            webServer.stop();
        }
        BindingBootstrap.stop();
        bindingManager = null;
        LOGGER.info("QQBindMod resources released.");
    }
}
