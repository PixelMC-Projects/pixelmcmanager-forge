package com.pixelmc.pixelmcmanager.whitelist;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.authlib.GameProfile;
import com.pixelmc.pixelmcmanager.config.WelcomeConfigManager;
import com.pixelmc.pixelmcmanager.event.LoginAdmissionGate;
import com.pixelmc.pixelmcmanager.maintenance.MaintenanceScheduler;
import com.pixelmc.pixelmcmanager.maintenance.StopServerPlan;
import com.pixelmc.pixelmcmanager.maintenance.StopServerScheduler;
import com.pixelmc.pixelmcmanager.restart.IdleRestartScheduler;
import com.pixelmc.pixelmcmanager.restart.IdleRestartState;
import com.pixelmc.pixelmcmanager.text.TextTemplateParser;

import net.minecraft.network.chat.Component;

import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class WhitelistGateLogicTest {
    public static void main(String[] args) throws Exception {
        var logger = LoggerFactory.getLogger("WhitelistGateLogicTest");
        Path tempDir = Files.createTempDirectory("pm-whitelist-test-");
        try {
            Path cacheFile = tempDir.resolve("pixelmcmanager-whitelist-cache.json");
            Path serverDir = tempDir.resolve("server");
            Files.createDirectories(serverDir);

            TextTemplateParser parser = new TextTemplateParser(logger);
            WhitelistGate gate = new WhitelistGate(null, parser, logger, cacheFile);

            UUID allowedId = UUID.fromString("11111111-1111-1111-1111-111111111111");
            UUID blockedId = UUID.fromString("22222222-2222-2222-2222-222222222222");

            // 1. Default disabled allows everyone.
            assertTrue(gate.isAllowed(blockedId), "disabled whitelist must allow all");

            // 2. Apply sync enabling whitelist with 1 member and custom QQ group.
            JsonObject sync = new JsonObject();
            sync.addProperty("revision", "boot:2");
            sync.addProperty("enabled", true);
            sync.addProperty("codeEnabled", true);
            sync.addProperty("qqGroup", "123456789");
            sync.addProperty("codeTtlMinutes", 15);
            sync.addProperty("disconnectMessage", WhitelistGate.DEFAULT_DISCONNECT_MESSAGE);
            JsonArray members = new JsonArray();
            JsonObject m1 = new JsonObject();
            m1.addProperty("id", allowedId.toString());
            m1.addProperty("name", "LaoBai");
            members.add(m1);
            sync.add("members", members);

            gate.applySync(sync, serverDir, null);
            assertTrue(gate.isAllowed(allowedId), "whitelisted player must be allowed");
            assertTrue(!gate.isAllowed(blockedId), "non-whitelisted player must be blocked");
            assertTrue(Files.isRegularFile(cacheFile), "cache file must be written");
            assertTrue(
                    Files.isRegularFile(serverDir.resolve("whitelist.json")),
                    "vanilla whitelist.json mirror must be written");

            // Verify vanilla mirror JSON structure.
            JsonArray vanilla =
                    JsonParser.parseString(
                                    Files.readString(
                                            serverDir.resolve("whitelist.json"),
                                            StandardCharsets.UTF_8))
                            .getAsJsonArray();
            assertTrue(vanilla.size() == 1, "vanilla mirror must have 1 entry");
            assertTrue(
                    allowedId
                            .toString()
                            .equals(vanilla.get(0).getAsJsonObject().get("uuid").getAsString()),
                    "vanilla mirror uuid must match");

            // 3. Reload from local cache without network.
            WhitelistGate reloaded = new WhitelistGate(null, parser, logger, cacheFile);
            reloaded.load(null);
            assertTrue(reloaded.snapshot().enabled(), "reloaded snapshot must keep enabled=true");
            assertTrue(reloaded.isAllowed(allowedId), "reloaded snapshot must allow member");
            assertTrue(!reloaded.isAllowed(blockedId), "reloaded snapshot must block non-member");

            // 4. Verification code generation, charset, reuse while unexpired, regenerate after
            // expiry.
            long t0 = 1_700_000_000_000L;
            var first = gate.issueOrReuseCode(blockedId, gate.snapshot(), t0);
            assertTrue(
                    first.code()
                            .matches(
                                    "^[ABCDEFGHJKMNPQRSTUVWXYZ23456789]{3}-[ABCDEFGHJKMNPQRSTUVWXYZ23456789]{3}$"),
                    "code must match 6-char safe alphanumeric XXX-XXX: " + first.code());
            var second = gate.issueOrReuseCode(blockedId, gate.snapshot(), t0 + 60_000L);
            assertTrue(
                    first.code().equals(second.code()),
                    "code must be reused within TTL for same UUID");
            var expired =
                    gate.issueOrReuseCode(blockedId, gate.snapshot(), first.expiresAt() + 1_000L);
            assertTrue(
                    expired.expiresAt() > first.expiresAt(),
                    "expired code must issue a new expiration timestamp");

            // 5. Render disconnect message with placeholders.
            Component rendered =
                    gate.renderDisconnectMessage(
                            gate.snapshot(), "NewPlayer", blockedId, first.code());
            String plain = rendered.getString();
            assertTrue(plain.contains("PixelMC 白名单"), "must contain title");
            assertTrue(plain.contains("NewPlayer"), "must replace {player}");
            assertTrue(plain.contains(first.code()), "must replace {code}");
            assertTrue(plain.contains("123456789"), "must replace {group}");
            assertTrue(plain.split("\n", -1).length == 5, "must preserve 5 lines");

            // 6. Code disabled returns empty code and placeholder falls back gracefully.
            sync.addProperty("codeEnabled", false);
            gate.applySync(sync, serverDir, null);
            var noCode = gate.issueOrReuseCode(blockedId, gate.snapshot(), t0);
            assertTrue(noCode.code().isEmpty(), "codeEnabled=false must return empty code");

            // 7. Pre-login handshake checkJoinRejection(GameProfile) blocks without ServerPlayer
            // and reports code.
            sync.addProperty("codeEnabled", true);
            gate.applySync(sync, serverDir, null);
            List<JsonObject> reported = new ArrayList<>();
            gate.setBlockedReporter(reported::add);
            GameProfile allowedProfile = new GameProfile(allowedId, "LaoBai");
            GameProfile blockedProfile = new GameProfile(blockedId, "Stranger");
            assertTrue(
                    gate.checkJoinRejection(allowedProfile) == null,
                    "whitelisted GameProfile must pass pre-login check");
            Component blockedReason = gate.checkJoinRejection(blockedProfile);
            assertTrue(
                    blockedReason != null,
                    "non-whitelisted GameProfile must be rejected pre-login");
            assertTrue(
                    blockedReason.getString().contains("Stranger")
                            && blockedReason.getString().contains("123456789"),
                    "pre-login rejection must format player name and QQ group");
            assertTrue(reported.size() == 1, "pre-login rejection must report blocked event");
            assertTrue(
                    reported.get(0).get("id").getAsString().equals(blockedId.toString()),
                    "reported UUID must match blocked player");

            // 8. LoginAdmissionGate priority: stopserver > restart > maintenance > whitelist.
            WelcomeConfigManager configManager = new WelcomeConfigManager(logger, tempDir);
            StopServerScheduler stopScheduler = new StopServerScheduler(configManager, parser);
            MaintenanceScheduler maintenanceScheduler =
                    new MaintenanceScheduler(configManager, parser);
            IdleRestartScheduler restartScheduler =
                    new IdleRestartScheduler(configManager, stopScheduler, null);
            LoginAdmissionGate admission =
                    new LoginAdmissionGate(
                            stopScheduler, null, restartScheduler, maintenanceScheduler, gate);

            // Only whitelist active -> whitelisted passes, stranger rejected with whitelist
            // message.
            assertTrue(
                    admission.evaluate(allowedProfile) == null,
                    "whitelisted player passes when no maintenance/stop/restart is active");
            Component wlOnly = admission.evaluate(blockedProfile);
            assertTrue(
                    wlOnly != null && wlOnly.getString().contains("PixelMC 白名单"),
                    "stranger hits whitelist when no higher-priority lock is active");

            // Manual maintenance active -> blocks even whitelisted player and takes priority over
            // whitelist.
            setField(maintenanceScheduler, "manualMaintenanceActive", true);
            Component maintReason = admission.evaluate(allowedProfile);
            assertTrue(
                    maintReason != null && maintReason.getString().contains("服务器正在维护中"),
                    "manual maintenance must reject whitelisted player pre-login");
            Component maintOverWl = admission.evaluate(blockedProfile);
            assertTrue(
                    maintOverWl != null && maintOverWl.getString().contains("服务器正在维护中"),
                    "manual maintenance must take priority over whitelist");

            // Restart dispatched -> takes priority over manual maintenance.
            IdleRestartState restartState = (IdleRestartState) getField(restartScheduler, "state");
            restartState.markDispatched();
            Component restartReason = admission.evaluate(allowedProfile);
            assertTrue(
                    restartReason != null && restartReason.getString().contains("服务器正在重启"),
                    "idle restart dispatched must take priority over maintenance");

            // Stopserver maintenance active -> highest priority.
            StopServerPlan activeStopPlan =
                    new StopServerPlan(System.currentTimeMillis(), Duration.ofMinutes(1));
            activeStopPlan.activateMaintenance();
            setField(stopScheduler, "plan", activeStopPlan);
            Component stopReason = admission.evaluate(allowedProfile);
            assertTrue(
                    stopReason != null && stopReason.getString().contains("服务器即将停机维护"),
                    "stopserver must have highest login rejection priority");

            System.out.println("WhitelistGateLogicTest passed.");
        } finally {
            try (var walk = Files.walk(tempDir)) {
                walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
            }
        }
    }

    private static void setField(Object target, String name, Object value)
            throws ReflectiveOperationException {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static Object getField(Object target, String name) throws ReflectiveOperationException {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
