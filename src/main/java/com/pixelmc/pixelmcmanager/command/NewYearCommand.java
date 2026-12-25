package com.pixelmc.pixelmcmanager.command;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.CommandDispatcher;
import com.pixelmc.pixelmcmanager.api.PlayerHubNewYearApi;

import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.UUID;
import java.util.concurrent.CompletionException;

/**
 * Discoverable server-side fallback commands ({@code /newyear status} &amp; {@code /newyear claim})
 * so players on the previous official Hub client can inspect 2027 New Year event status and claim
 * the limited title via the exact same Manager atomic transaction and receipt.
 */
public final class NewYearCommand {
    private NewYearCommand() {}

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(
                Commands.literal("newyear")
                        .requires(source -> source.getEntity() instanceof ServerPlayer)
                        .executes(ctx -> runStatus(ctx.getSource()))
                        .then(
                                Commands.literal("status")
                                        .executes(ctx -> runStatus(ctx.getSource())))
                        .then(
                                Commands.literal("claim")
                                        .executes(ctx -> runClaim(ctx.getSource()))));
    }

    private static int runStatus(CommandSourceStack source) {
        ServerPlayer player;
        try {
            player = source.getPlayerOrException();
        } catch (Exception e) {
            return 0;
        }
        UUID uuid = player.getUUID();
        MinecraftServer server = source.getServer();
        PlayerHubNewYearApi.commandRequest(uuid, "snapshot", "{}")
                .whenComplete(
                        (raw, error) ->
                                server.execute(
                                        () -> {
                                            ServerPlayer live =
                                                    server.getPlayerList().getPlayer(uuid);
                                            if (live == null) return;
                                            if (error != null) {
                                                live.sendSystemMessage(
                                                        Component.literal(
                                                                        "[2027 新岁活动] "
                                                                                + unwrapError(error))
                                                                .withStyle(ChatFormatting.RED));
                                                return;
                                            }
                                            live.sendSystemMessage(formatStatusMessage(raw));
                                        }));
        return 1;
    }

    private static int runClaim(CommandSourceStack source) {
        ServerPlayer player;
        try {
            player = source.getPlayerOrException();
        } catch (Exception e) {
            return 0;
        }
        UUID uuid = player.getUUID();
        MinecraftServer server = source.getServer();
        JsonObject payload = new JsonObject();
        payload.addProperty("operationId", UUID.randomUUID().toString());
        PlayerHubNewYearApi.commandRequest(uuid, "claim", payload.toString())
                .whenComplete(
                        (raw, error) ->
                                server.execute(
                                        () -> {
                                            ServerPlayer live =
                                                    server.getPlayerList().getPlayer(uuid);
                                            if (live == null) return;
                                            if (error != null) {
                                                live.sendSystemMessage(
                                                        Component.literal(
                                                                        "[2027 新岁活动] "
                                                                                + unwrapError(error))
                                                                .withStyle(ChatFormatting.RED));
                                                return;
                                            }
                                            live.sendSystemMessage(formatClaimMessage(raw));
                                        }));
        return 1;
    }

    static Component formatStatusMessage(String raw) {
        JsonObject snap = JsonParser.parseString(raw).getAsJsonObject();
        String mode = snap.has("mode") ? snap.get("mode").getAsString() : "off";
        if ("off".equals(mode)) {
            return Component.literal("[2027 新岁活动] 当前活动未开放。")
                    .withStyle(ChatFormatting.GRAY);
        }
        JsonObject ticket = snap.getAsJsonObject("ticket");
        boolean claimed = ticket != null && ticket.get("claimed").getAsBoolean();
        String serial =
                ticket != null && ticket.has("serialNo") ? ticket.get("serialNo").getAsString() : "";
        String windowLabel =
                snap.has("window") && snap.getAsJsonObject("window").has("label")
                        ? snap.getAsJsonObject("window").get("label").getAsString()
                        : "2026.12.31 — 2027.01.04";
        String titleName =
                snap.has("rewardTitle")
                                && snap.get("rewardTitle").isJsonObject()
                                && snap.getAsJsonObject("rewardTitle").has("name")
                        ? snap.getAsJsonObject("rewardTitle").get("name").getAsString()
                        : "初岁听雪";
        if ("readonly".equals(mode)) {
            String suffix =
                    claimed
                            ? "你已领取限定称号「" + titleName + "」（" + serial + "）。"
                            : "活动已封存留念，未领取记录已归档。";
            return Component.literal("[2027 新岁活动] 当前处于只读留念阶段（" + windowLabel + "）。" + suffix)
                    .withStyle(ChatFormatting.AQUA);
        }
        if (claimed) {
            return Component.literal(
                            "[2027 新岁活动] 活动开放中（"
                                    + windowLabel
                                    + "），你已盖章领取限定称号「"
                                    + titleName
                                    + "」（"
                                    + serial
                                    + "）。")
                    .withStyle(ChatFormatting.GREEN);
        }
        return Component.literal(
                        "[2027 新岁活动] 活动开放中（"
                                + windowLabel
                                + "），输入 /newyear claim 即可盖章领取限定称号「"
                                + titleName
                                + "」。")
                .withStyle(ChatFormatting.GOLD);
    }

    static Component formatClaimMessage(String raw) {
        JsonObject snap = JsonParser.parseString(raw).getAsJsonObject();
        JsonObject ticket = snap.getAsJsonObject("ticket");
        boolean already =
                snap.has("alreadyClaimed") && snap.get("alreadyClaimed").getAsBoolean();
        String serial =
                ticket != null && ticket.has("serialNo") ? ticket.get("serialNo").getAsString() : "";
        String titleName =
                snap.has("rewardTitle")
                                && snap.get("rewardTitle").isJsonObject()
                                && snap.getAsJsonObject("rewardTitle").has("name")
                        ? snap.getAsJsonObject("rewardTitle").get("name").getAsString()
                        : "初岁听雪";
        if (already) {
            return Component.literal(
                            "[2027 新岁活动] 你已领取过限定称号「" + titleName + "」（" + serial + "），无需重复领取。")
                    .withStyle(ChatFormatting.AQUA);
        }
        return Component.literal(
                        "[2027 新岁活动] 盖章成功！限定称号「" + titleName + "」（" + serial + "）已存入你的称号库。")
                .withStyle(ChatFormatting.GREEN);
    }

    private static String unwrapError(Throwable error) {
        Throwable cur = error;
        while (cur instanceof CompletionException && cur.getCause() != null) cur = cur.getCause();
        return cur.getMessage() == null || cur.getMessage().isBlank()
                ? "活动服务暂不可用，请稍后重试"
                : cur.getMessage();
    }
}
