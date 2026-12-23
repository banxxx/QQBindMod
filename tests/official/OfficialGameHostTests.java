package com.poso.qqbind.official;

import com.google.gson.JsonObject;
import com.poso.qqbind.QQBindConfig;
import com.poso.qqbind.core.BindingBootstrap;
import com.poso.qqbind.core.PlayerPermissions;
import com.poso.qqbind.core.PlayerStateManager;
import com.poso.qqbind.server.ServerProviderHolder;
import net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameType;

import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.poso.qqbind.official.OfficialCenterTests.*;

/** Invokes the real game host against in-memory players and an in-memory HTTP exchange. */
final class OfficialGameHostTests {
    private static final String BASE = "/api/v2/binding/";
    private static final String AUTH = "Bearer " + OfficialRuntimeTests.TOKEN;

    private static ServerPlayer join(MinecraftServer server, UUID uuid, String name) {
        return join(server, uuid, name, null);
    }

    private static ServerPlayer join(MinecraftServer server, UUID uuid, String name, GameType initialMode) {
        var player = new ServerPlayer(uuid, name);
        if (initialMode != null) player.mode = initialMode;
        server.getPlayerList().put(player);
        check(PlayerStateManager.handleRuntimeLogin(player));
        return player;
    }

    private static JsonObject activeSync(String gameId, String userId) {
        JsonObject sync = S.wire(), effect = new JsonObject();
        effect.addProperty("game_id", gameId);
        effect.addProperty("game_key", gameId.toLowerCase(java.util.Locale.ROOT));
        effect.addProperty("state", "active");
        effect.addProperty("revision", "1");
        effect.addProperty("user_id", userId);
        var effects = new com.google.gson.JsonArray();
        effects.add(effect);
        sync.add("effects", effects);
        sync.addProperty("operation_id", UUID.randomUUID().toString());
        return sync;
    }

    private static void tickUntilReleased(ServerPlayer player) throws InterruptedException {
        for (int attempt = 0; attempt < 400 && PlayerStateManager.isRestricted(player); attempt++) {
            BindingBootstrap.tickOfficial();
            Thread.sleep(20);
        }
        check(!PlayerStateManager.isRestricted(player));
    }

    private static void quit(ServerPlayer player) {
        PlayerStateManager.removePlayer(player);
        player.connection.accepting = false;
    }

    /** 官方提示与 OneBot 共用模板，绑定码夹在整句提示里；取独立的 6 位 Crockford Base32 绑定码。 */
    private static String subtitle(ServerPlayer player) {
        String code = null;
        for (var packet : player.connection.packets) {
            if (!(packet instanceof ClientboundSetSubtitleTextPacket subtitle)) continue;
            var matcher = java.util.regex.Pattern.compile("(?<![0-9A-Za-z])([0-9A-HJKMNP-TV-Z]{6})(?![0-9A-Za-z])")
                    .matcher(subtitle.text().text().toUpperCase(java.util.Locale.ROOT));
            if (matcher.find()) code = matcher.group(1);
        }
        return code;
    }

    private static OfficialTokenApi.Reply call(ExecutorService io, String path, JsonObject body) throws Exception {
        return io.submit(() -> BindingBootstrap.dispatchOfficialHttp("POST", BASE + path, body, AUTH)).get(5, TimeUnit.SECONDS);
    }

    private static String validate(ExecutorService io, String code) throws Exception {
        var body = S.wire();
        body.addProperty("token_code", code);
        return call(io, "token/validate", body).body().get("code").getAsString();
    }

    private static final class ObfuscatedTagsPlayer {
        public java.util.Set<String> m_19880_() { return java.util.Set.of(); }
    }

    private static final class IntermediaryTagsPlayer {
        public java.util.Set<String> method_5752() { return java.util.Set.of(); }
    }

    static void run() throws Exception {
        MinecraftServer server = new MinecraftServer();
        ServerProviderHolder.server = server;
        PlayerPermissions.register(player -> player.operator);
        ExecutorService io = Executors.newSingleThreadExecutor();
        try {
            for (int attempt = 0; attempt < 300 && !BindingBootstrap.officialSnapshotReady(); attempt++) {
                BindingBootstrap.tickOfficial();
                Thread.sleep(10);
            }
            check(BindingBootstrap.officialSnapshotReady());
            test("player_tag_lookup_accepts_obfuscated_runtime_method_names", () -> {
                var resolver = PlayerStateManager.class.getDeclaredMethod("resolvePlayerTagsMethod", Class.class);
                resolver.setAccessible(true);
                check(((java.lang.reflect.Method) resolver.invoke(null, ObfuscatedTagsPlayer.class)).getName().equals("m_19880_"));
                check(((java.lang.reflect.Method) resolver.invoke(null, IntermediaryTagsPlayer.class)).getName().equals("method_5752"));
            });
            test("official_game_login_gets_a_code_validated_by_the_same_session", () -> {
                var player = join(server, new UUID(1, 1), "Player_A");
                check(PlayerStateManager.isRestricted(player) && player.mode == GameType.SPECTATOR);
                server.takeTask().run();
                String code = subtitle(player);
                check(code != null && validate(io, code).equals("OK"));
                quit(player);
                check(validate(io, code).equals("TOKEN_INVALID"));
            });
            test("official_prompt_uses_the_configured_group_hint", () -> {
                String previous = QQBindConfig.OFFICIAL_GROUP_HINT;
                QQBindConfig.OFFICIAL_GROUP_HINT = "987654321";
                try {
                    var player = join(server, new UUID(1, 9), "Player_H");
                    server.takeTask().run();
                    String prompt = player.connection.packets.stream()
                            .filter(ClientboundSetSubtitleTextPacket.class::isInstance)
                            .map(ClientboundSetSubtitleTextPacket.class::cast)
                            .map(p -> p.text().text()).reduce((a, b) -> b).orElse(null);
                    check(prompt != null && prompt.contains("987654321") && subtitle(player) != null);
                    quit(player);
                } finally {
                    QQBindConfig.OFFICIAL_GROUP_HINT = previous;
                }
            });
            test("late_game_callback_and_logout_do_not_touch_the_replacement_connection", () -> {
                UUID uuid = new UUID(1, 2);
                var old = join(server, uuid, "Player_X");
                Runnable late = server.takeTask();
                PlayerStateManager.sendRestrictionMessage(old);
                String oldCode = subtitle(old);
                check(oldCode != null);
                quit(old);
                var replacement = join(server, uuid, "Player_X");
                int packets = replacement.connection.packets.size();
                late.run();
                PlayerStateManager.removePlayer(old);
                check(replacement.connection.packets.size() == packets && PlayerStateManager.isRestricted(replacement));
                server.takeTask().run();
                String replacementCode = subtitle(replacement);
                check(replacementCode != null && !replacementCode.equals(oldCode) && validate(io, replacementCode).equals("OK"));
                quit(replacement);
            });
            test("player_entity_replacement_on_the_same_connection_can_receive_its_code", () -> {
                UUID uuid = new UUID(1, 3);
                var original = join(server, uuid, "Player_C");
                Runnable ready = server.takeTask();
                var replacement = new ServerPlayer(uuid, "Player_C", original.connection);
                server.getPlayerList().put(replacement);
                ready.run();
                check(PlayerStateManager.isRestricted(replacement) && subtitle(replacement) != null);
                quit(replacement);
            });
            test("operator_login_and_operator_change_suppress_official_codes", () -> {
                var operator = new ServerPlayer(new UUID(1, 4), "Player_D");
                operator.operator = true;
                server.getPlayerList().put(operator);
                check(PlayerStateManager.handleRuntimeLogin(operator) && operator.mode == GameType.CREATIVE && operator.connection.packets.isEmpty());
                quit(operator);
                var promoted = join(server, new UUID(1, 5), "Player_E");
                Runnable ready = server.takeTask();
                promoted.operator = true;
                ready.run();
                PlayerStateManager.sendRestrictionMessage(promoted);
                check(subtitle(promoted) == null);
                quit(promoted);
            });
            test("bound_login_preserves_game_mode_and_sync_suppresses_a_queued_code", () -> {
                var player = join(server, new UUID(1, 6), "Player_F");
                Runnable ready = server.takeTask();
                JsonObject sync = S.wire(), effect = new JsonObject();
                effect.addProperty("game_id", "Player_F");
                effect.addProperty("game_key", "player_f");
                effect.addProperty("state", "active");
                effect.addProperty("revision", "1");
                effect.addProperty("user_id", "SYNTHETIC_USER_A");
                var effects = new com.google.gson.JsonArray();
                effects.add(effect);
                sync.add("effects", effects);
                sync.addProperty("operation_id", OP);
                check(call(io, "sync", sync).body().get("success").getAsBoolean());
                ready.run();
                check(subtitle(player) == null && PlayerStateManager.isRestricted(player));
                quit(player);
                var bound = join(server, new UUID(1, 6), "Player_F");
                check(!PlayerStateManager.isRestricted(bound) && bound.mode == GameType.CREATIVE && bound.connection.packets.isEmpty());
                quit(bound);
            });
            test("online_bind_releases_restricted_player_to_saved_mode", () -> {
                var player = join(server, new UUID(1, 10), "Player_Online", GameType.SURVIVAL);
                check(PlayerStateManager.isRestricted(player) && player.mode == GameType.SPECTATOR);
                check(player.savedTags().stream().anyMatch(tag -> tag.startsWith("qqbind-official-restriction-v1:")));
                check(call(io, "sync", activeSync("Player_Online", "SYNTHETIC_USER_ONLINE"))
                        .body().get("success").getAsBoolean());
                tickUntilReleased(player);
                check(player.mode == GameType.SURVIVAL && player.savedTags().isEmpty());
                quit(player);
            });
            test("stale_spectator_without_marker_is_released_to_survival", () -> {
                var player = join(server, new UUID(1, 11), "Player_Stale", GameType.SPECTATOR);
                check(PlayerStateManager.isRestricted(player) && player.mode == GameType.SPECTATOR);
                check(call(io, "sync", activeSync("Player_Stale", "SYNTHETIC_USER_STALE"))
                        .body().get("success").getAsBoolean());
                tickUntilReleased(player);
                check(player.mode == GameType.SURVIVAL && player.savedTags().isEmpty());
                quit(player);
            });
            test("legacy_spectator_marker_is_restored_to_survival_on_bound_login", () -> {
                var settings = OfficialRuntimeSettings.parse(OfficialRuntimeTests.config());
                UUID playerId = new UUID(1, 12);
                String marker = settings.restrictionMarker(playerId.toString(), "SPECTATOR");
                check(call(io, "sync", activeSync("Player_Legacy", "SYNTHETIC_USER_LEGACY"))
                        .body().get("success").getAsBoolean());
                var player = new ServerPlayer(playerId, "Player_Legacy",
                        new net.minecraft.server.network.ServerGamePacketListenerImpl(), java.util.Set.of(marker));
                player.mode = GameType.SPECTATOR;
                server.getPlayerList().put(player);
                check(PlayerStateManager.handleRuntimeLogin(player));
                check(!PlayerStateManager.isRestricted(player) && player.mode == GameType.SURVIVAL);
                check(player.savedTags().isEmpty());
                quit(player);
            });
            test("bound_spectator_login_without_marker_falls_back_to_survival", () -> {
                check(call(io, "sync", activeSync("Player_Stuck", "SYNTHETIC_USER_STUCK"))
                        .body().get("success").getAsBoolean());
                var player = join(server, new UUID(1, 13), "Player_Stuck", GameType.SPECTATOR);
                check(!PlayerStateManager.isRestricted(player) && player.mode == GameType.SURVIVAL);
                quit(player);
            });
            test("signed_scope_marker_restores_only_its_saved_mode_after_restart", () -> {
                var settings = OfficialRuntimeSettings.parse(OfficialRuntimeTests.config());
                UUID playerId = new UUID(1, 8);
                String marker = settings.restrictionMarker(playerId.toString(), "CREATIVE");
                check(BindingBootstrap.stop());
                check(BindingBootstrap.start(() -> { throw new AssertionError("Unexpected legacy storage"); }) == null);

                // No center read since restart: the same scope's durable active mirror suffices.
                check(!BindingBootstrap.officialSnapshotReady());
                String forged = marker.substring(0, marker.length() - 1) + (marker.endsWith("0") ? "1" : "0");
                var attacker = new ServerPlayer(playerId, "Player_B", new net.minecraft.server.network.ServerGamePacketListenerImpl(), java.util.Set.of(forged));
                attacker.mode = GameType.SURVIVAL;
                server.getPlayerList().put(attacker);
                check(PlayerStateManager.handleRuntimeLogin(attacker));
                check(attacker.mode == GameType.SURVIVAL && !PlayerStateManager.isRestricted(attacker));
                quit(attacker);

                var reconnect = new ServerPlayer(playerId, "Player_B", new net.minecraft.server.network.ServerGamePacketListenerImpl(), java.util.Set.of(marker));
                reconnect.mode = GameType.SPECTATOR;
                server.getPlayerList().put(reconnect);
                check(PlayerStateManager.handleRuntimeLogin(reconnect));
                check(!PlayerStateManager.isRestricted(reconnect) && reconnect.mode == GameType.CREATIVE);
                check(reconnect.savedTags().isEmpty());
                quit(reconnect);
                for (int attempt = 0; attempt < 300 && !BindingBootstrap.officialSnapshotReady(); attempt++) {
                    BindingBootstrap.tickOfficial(); Thread.sleep(10);
                }
                check(BindingBootstrap.officialSnapshotReady());
            });
            test("native_shutdown_discards_a_queued_code", () -> {
                var player = join(server, new UUID(1, 7), "Player_G");
                Runnable ready = server.takeTask();
                check(BindingBootstrap.stop());
                ready.run();
                check(subtitle(player) == null && !PlayerStateManager.isRestricted(player));
            });
        } finally {
            BindingBootstrap.stop();
            ServerProviderHolder.server = null;
            io.shutdownNow();
        }
    }
}
