package com.poso.qqbind.testing;

import com.google.gson.*;
import com.poso.qqbind.nativebridge.OfficialWhitelistAccess;
import com.poso.qqbind.official.*;
import net.minecraft.server.notifications.NotificationService;
import net.minecraft.server.players.*;
import java.lang.reflect.Proxy;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Run in a real Fabric 26.2 Knot class loader, with a NEW synthetic working directory.
 * Never starts Minecraft, invokes mod entrypoints, authenticates or reads user files.
 */
public final class Fabric26WhitelistSmoke {
    static void check(boolean value) { if (!value) throw new AssertionError("Fabric 26.2 whitelist regression"); }
    interface Action { void run() throws Exception; }
    static void confirm(OfficialWhitelistFile file,Action action) throws Exception {
        // Native saves deliberately report pending until the I/O worker confirms them.
        try { action.run(); throw new AssertionError("Expected pending native save"); }
        catch (Exception expected) { check(expected instanceof com.mojang.brigadier.exceptions.CommandSyntaxException); }
        try (var worker=Executors.newSingleThreadExecutor()) {
            check(worker.submit(file::recoverOnIo).get(10,TimeUnit.SECONDS).outcome()==OfficialWhitelistFile.Outcome.APPLIED);
        }
    }
    public static void run() throws Exception {
        Path directory=Files.createTempDirectory("qqbind-native-synthetic-");
        Files.writeString(directory.resolve("whitelist.json"),"[]");
        Thread game=Thread.currentThread();
        var scope=new OfficialScope("11111111-1111-4111-8111-111111111111","SYNTHETIC_GROUP_A","33333333-3333-4333-8333-333333333333");
        List<String> notifications=new ArrayList<>();
        NotificationService notify=(NotificationService)Proxy.newProxyInstance(Fabric26WhitelistSmoke.class.getClassLoader(),
                new Class<?>[]{NotificationService.class},(p,m,a) -> { notifications.add(m.getName()); return null; });
        UserWhiteList list=new UserWhiteList(directory.resolve("whitelist.json").toFile(),notify);
        check(list instanceof OfficialWhitelistAccess);
        OfficialWhitelistAccess access=(OfficialWhitelistAccess)list;
        NameAndId profile=new NameAndId(UUID.fromString("77777777-7777-4777-8777-777777777777"),"Player_Synthetic");
        var entry=new UserWhiteListEntry(profile);
        // With no official attachment the vanilla/OneBot boolean behavior is unchanged.
        check(list.add(entry)); check(!list.add(entry)); check(list.remove(profile)); check(!list.remove(profile));
        try (var file=new OfficialWhitelistFile(list.getFile().toPath(),scope,() -> true,() -> Thread.currentThread()==game)) {
            access.qqbind$attach(file,() -> true,() -> Thread.currentThread()==game);
            var initial=file.captureOnGame(access.qqbind$snapshot());
            try (var worker=Executors.newSingleThreadExecutor()) {
                worker.submit(() -> file.initializeOnIo(initial)).get(10,TimeUnit.SECONDS);
            }
            confirm(file,() -> list.add(entry)); check(!list.add(entry));
            check(list.isWhiteListed(profile) && access.qqbind$snapshot().size()==1);
            check(Files.readString(list.getFile().toPath()).contains("Player_Synthetic"));
            confirm(file,() -> list.remove(profile)); check(!list.remove(profile));
            check(access.qqbind$snapshot().isEmpty());
            confirm(file,() -> list.add(new UserWhiteListEntry(profile))); confirm(file,list::clear);
            check(access.qqbind$snapshot().isEmpty() && Files.readString(list.getFile().toPath()).trim().equals("[]"));
            access.qqbind$apply(new OfficialWhitelistFile.Profile(profile.id(),profile.name()),true);
            confirm(file,list::save); confirm(file,list::load); check(list.isWhiteListed(profile));
            check(notifications.contains("playerAddedToAllowlist") && notifications.contains("playerRemovedFromAllowlist"));
            access.qqbind$detach(file);
        }
        // Public method references and the relocated driver must also resolve in production loading.
        Class.forName("com.poso.qqbind.nativebridge.OfficialMinecraftWhitelist").getDeclaredMethods();
        Class.forName("com.poso.qqbind.fabric.FabricOfficialWhitelist").getDeclaredMethods();
        Class.forName("com.poso.qqbind.libs.mysql.cj.jdbc.Driver");
        // Verify the packaged schema fix inside Fabric's actual class loader.
        JsonObject fixture=JsonParser.parseString(Files.readString(Path.of("official_center_v1.json"))).getAsJsonObject();
        check(fixture.get("synthetic").getAsBoolean());
        JsonObject metadata=fixture.getAsJsonObject("metadata");
        for (JsonElement value : metadata.getAsJsonArray("indexes")) {
            JsonObject row=value.getAsJsonObject(); row.addProperty("non_unique",row.get("non_unique").getAsString());
        }
        OfficialCenterSchema.validate(metadata.getAsJsonArray("tables"),metadata.getAsJsonArray("columns"),
                metadata.getAsJsonArray("indexes"),metadata.getAsJsonObject("session"));
        System.out.println("PASS Fabric 26.2 actual mixin: add/remove boolean, clear, save/load, bridge and shaded JDBC driver");
        System.out.println("PASS packaged TiDB string index metadata validation in Fabric 26.2");
    }
}
