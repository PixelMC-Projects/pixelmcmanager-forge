package com.pixelmc.pixelmcmanager.whitelist;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.pixelmc.pixelmcmanager.text.TextTemplateParser;

import net.minecraft.network.chat.Component;

import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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

            System.out.println("WhitelistGateLogicTest passed.");
        } finally {
            try (var walk = Files.walk(tempDir)) {
                walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
            }
        }
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
