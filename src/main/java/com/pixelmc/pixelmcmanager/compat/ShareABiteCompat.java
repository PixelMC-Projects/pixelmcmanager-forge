package com.pixelmc.pixelmcmanager.compat;

import com.google.gson.JsonObject;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.fml.ModList;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.UUID;

/**
 * Optional zero-dependency server-thread adapter for Share-a-Bite ({@code treats} leaderboard) and
 * StarlampCards presence detection.
 *
 * <p>Reads only aggregate first-taste counts via {@code
 * ShareABiteStatsApi.getAllFirstTasteCounts(MinecraftServer)}; recipient identities and food
 * history are never read or transmitted.
 */
public final class ShareABiteCompat {
    private volatile MinecraftServer server;
    private volatile Method getAllCounts;
    private boolean shareABiteInstalled;
    private String shareABiteVersion = "";
    private boolean starlampInstalled;
    private String starlampVersion = "";
    private boolean readFailed;
    private Map<UUID, Integer> cachedTotals = Map.of();
    private long lastSampleMs;

    public void start(MinecraftServer server) {
        clear();
        this.server = server;
        shareABiteInstalled = ModList.get().isLoaded("shareabite");
        if (shareABiteInstalled) {
            shareABiteVersion =
                    ModList.get()
                            .getModContainerById("shareabite")
                            .map(c -> c.getModInfo().getVersion().toString())
                            .orElse("");
            try {
                Class<?> api = Class.forName("cn.pixelmc.shareabite.ShareABiteStatsApi");
                getAllCounts = api.getMethod("getAllFirstTasteCounts", MinecraftServer.class);
            } catch (ReflectiveOperationException | LinkageError unsupported) {
                getAllCounts = null;
            }
        }
        starlampInstalled = ModList.get().isLoaded("starlampcards");
        if (starlampInstalled) {
            starlampVersion =
                    ModList.get()
                            .getModContainerById("starlampcards")
                            .map(c -> c.getModInfo().getVersion().toString())
                            .orElse("");
        }
    }

    public void clear() {
        server = null;
        getAllCounts = null;
        shareABiteInstalled = false;
        shareABiteVersion = "";
        starlampInstalled = false;
        starlampVersion = "";
        readFailed = false;
        cachedTotals = Map.of();
        lastSampleMs = 0L;
    }

    /** Samples aggregate Share-a-Bite counts on the server thread at most once every 5 seconds. */
    @SuppressWarnings("unchecked")
    public void sampleIfDue(long nowMs) {
        MinecraftServer srv = server;
        Method method = getAllCounts;
        if (srv == null || method == null || nowMs - lastSampleMs < 5_000L) return;
        lastSampleMs = nowMs;
        try {
            Object raw = method.invoke(null, srv);
            if (raw instanceof Map<?, ?> map) {
                cachedTotals = Map.copyOf((Map<UUID, Integer>) map);
                readFailed = false;
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError err) {
            readFailed = true;
        }
    }

    public JsonObject treatsCapability() {
        JsonObject out = new JsonObject();
        out.addProperty("id", "shareabite.firstTaste");
        out.addProperty("version", 1);
        out.addProperty("modVersion", shareABiteVersion);
        out.addProperty(
                "status",
                !shareABiteInstalled
                        ? "unsupported"
                        : getAllCounts == null || readFailed ? "unavailable" : "ready");
        return out;
    }

    public JsonObject starlampCapability() {
        JsonObject out = new JsonObject();
        out.addProperty("id", "starlampcards.humanWins");
        out.addProperty("version", 1);
        out.addProperty("modVersion", starlampVersion);
        out.addProperty("status", starlampInstalled ? "ready" : "unsupported");
        return out;
    }

    /** The immutable map may be encoded by the bridge worker after this tick ends. */
    public Map<UUID, Integer> snapshotTotals() {
        return shareABiteInstalled && getAllCounts != null && !readFailed ? cachedTotals : Map.of();
    }

    public void appendPlayer(ServerPlayer player, JsonObject stats) {
        if (!shareABiteInstalled || getAllCounts == null || readFailed || player == null) return;
        Integer count = cachedTotals.get(player.getUUID());
        if (count != null && count >= 0) {
            stats.addProperty("treatsCount", count);
        }
    }
}
