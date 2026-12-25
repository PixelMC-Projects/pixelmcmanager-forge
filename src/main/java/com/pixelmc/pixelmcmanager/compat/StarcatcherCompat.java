package com.pixelmc.pixelmcmanager.compat;

import com.google.gson.JsonObject;

import net.minecraft.core.Registry;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraftforge.event.OnDatapackSyncEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.ItemFishedEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.ModList;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.*;
import java.util.function.Predicate;

/**
 * Optional zero-dependency server-thread adapter for Starcatcher 5.4.
 *
 * <p>Reads each admitted real player's {@code FishingGuideAttachment.getFishesCaught(Player)} and
 * derives verifiable fish species counts plus real best-fish records from the dynamic {@code
 * Starcatcher.FISH_REGISTRY_KEY} {@code SizeAndWeight} table. Never fabricates length or weight
 * when real measurements are unavailable.
 */
public final class StarcatcherCompat {
    private record Access(
            Method getFishesCaught,
            Method counterCount,
            Method counterPercentile,
            ResourceKey<?> fishRegistryKey,
            Method propsHasGuideEntry,
            Method propsSizeWeight,
            Method propsDisplayName,
            Method swSizeAverage,
            Method swWeightAverage,
            Method swSizeForPercentile,
            Method swWeightForPercentile) {}

    public record BestFishSample(
            String fishId, String fishName, double lengthCm, double weightKg, double percentile) {}

    private record Sample(ServerPlayer owner, int speciesCount, BestFishSample bestFish) {}

    private final Predicate<UUID> admitted;
    private final Map<UUID, Sample> samples = new HashMap<>();
    private final Set<UUID> pending = new LinkedHashSet<>();
    private final Set<UUID> failed = new LinkedHashSet<>();
    private volatile MinecraftServer server;
    private static volatile Access access;
    private boolean installed;
    private String version = "";
    private long tickCounter;

    public StarcatcherCompat(Predicate<UUID> admitted) {
        this.admitted = admitted;
    }

    public void start(MinecraftServer server) {
        clear();
        this.server = server;
        installed = ModList.get().isLoaded("starcatcher");
        if (!installed) return;
        version =
                ModList.get()
                        .getModContainerById("starcatcher")
                        .map(c -> c.getModInfo().getVersion().toString())
                        .orElse("");
        try {
            Class<?> guideClass =
                    Class.forName("com.wdiscute.starcatcher.data.attachments.FishingGuideAttachment");
            Class<?> counterClass =
                    Class.forName("com.wdiscute.starcatcher.data.FishCaughtCounter");
            Class<?> mainClass = Class.forName("com.wdiscute.starcatcher.Starcatcher");
            Class<?> propsClass = Class.forName("com.wdiscute.starcatcher.fish.FishProperties");
            Class<?> swClass = Class.forName("com.wdiscute.starcatcher.fish.SizeAndWeight");

            Field regField = mainClass.getField("FISH_REGISTRY_KEY");
            Object keyObj = regField.get(null);
            ResourceKey<?> fishKey = keyObj instanceof ResourceKey<?> rk ? rk : null;

            access =
                    new Access(
                            guideClass.getMethod("getFishesCaught", Player.class),
                            counterClass.getMethod("count"),
                            counterClass.getMethod("percentile"),
                            fishKey,
                            propsClass.getMethod("hasGuideEntry"),
                            propsClass.getMethod("sizeWeight"),
                            propsClass.getMethod("getDisplayName"),
                            swClass.getMethod("sizeAverage"),
                            swClass.getMethod("weightAverage"),
                            swClass.getMethod("getSizeForPercentile", float.class),
                            swClass.getMethod("getWeightForPercentile", float.class));
        } catch (ReflectiveOperationException | LinkageError unsupportedVersion) {
            access = null;
        }
    }

    public void clear() {
        samples.clear();
        pending.clear();
        failed.clear();
        server = null;
        access = null;
        installed = false;
        version = "";
        tickCounter = 0;
    }

    public void login(ServerPlayer player) {
        if (access != null && admitted.test(player.getUUID())) pending.add(player.getUUID());
    }

    public void logout(UUID player) {
        samples.remove(player);
        pending.remove(player);
        failed.remove(player);
    }

    public JsonObject capability() {
        JsonObject out = new JsonObject();
        out.addProperty("id", "starcatcher.fishing");
        out.addProperty("version", 1);
        out.addProperty("modVersion", version);
        out.addProperty(
                "status",
                !installed
                        ? "unsupported"
                        : access == null || !failed.isEmpty() ? "unavailable" : "ready");
        return out;
    }

    /** Appends previously captured fishing metrics to the bridge player stats entry. */
    public void append(ServerPlayer player, JsonObject stats) {
        Sample sample = samples.get(player.getUUID());
        if (sample == null || sample.owner != player) return;
        stats.addProperty("fishingSpecies", sample.speciesCount);
        if (sample.bestFish != null) {
            JsonObject fish = new JsonObject();
            fish.addProperty("fishId", sample.bestFish.fishId);
            fish.addProperty("fishName", sample.bestFish.fishName);
            fish.addProperty("lengthCm", sample.bestFish.lengthCm);
            fish.addProperty("weightKg", sample.bestFish.weightKg);
            fish.addProperty("percentile", sample.bestFish.percentile);
            // caughtGolden is a species lifetime flag. It cannot identify this record catch.
            stats.add("bestFish", fish);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void capture(UUID id) {
        Access current = access;
        if (current == null || server == null || !admitted.test(id)) return;
        ServerPlayer player = server.getPlayerList().getPlayer(id);
        if (player == null || player.hasDisconnected()) return;
        try {
            Object rawMap = current.getFishesCaught.invoke(null, player);
            if (!(rawMap instanceof Map<?, ?> caughtMap)) {
                throw new IllegalStateException("Starcatcher guide missing");
            }
            Registry<?> fishRegistry = null;
            if (current.fishRegistryKey != null) {
                fishRegistry =
                        (Registry<?>)
                                server.registryAccess()
                                        .registry((ResourceKey) current.fishRegistryKey)
                                        .orElse(null);
            }
            if (fishRegistry == null)
                throw new IllegalStateException("Starcatcher registry missing");
            int speciesCount = 0;
            BestFishSample best = null;
            for (var entry : caughtMap.entrySet()) {
                if (!(entry.getKey() instanceof ResourceLocation fishLoc) || entry.getValue() == null)
                    continue;
                int count = ((Number) current.counterCount.invoke(entry.getValue())).intValue();
                if (count <= 0) continue;

                Object props = fishRegistry.get(fishLoc);
                if (props == null || !(Boolean) current.propsHasGuideEntry.invoke(props)) continue;
                speciesCount++;
                    Object sw = current.propsSizeWeight.invoke(props);
                    if (sw != null) {
                        float avgSize = ((Number) current.swSizeAverage.invoke(sw)).floatValue();
                        float avgWeight = ((Number) current.swWeightAverage.invoke(sw)).floatValue();
                        if (Float.isFinite(avgSize)
                                && Float.isFinite(avgWeight)
                                && avgSize > 0f
                                && avgWeight > 0f) {
                            float pct = ((Number) current.counterPercentile.invoke(entry.getValue())).floatValue();
                        if (!Float.isFinite(pct) || pct < 0f || pct > 100f) continue;
                            float sizeCm = ((Number) current.swSizeForPercentile.invoke(sw, pct)).floatValue();
                            float weightG = ((Number) current.swWeightForPercentile.invoke(sw, pct)).floatValue();
                            if (Float.isFinite(sizeCm)
                                    && Float.isFinite(weightG)
                                    && sizeCm > 0f
                                    && weightG > 0f) {
                            double weightKg = weightG / 1000.0;
                            double lenCm = sizeCm;
                            if (best == null
                                    || weightKg > best.weightKg
                                    || (weightKg == best.weightKg
                                            && (lenCm > best.lengthCm
                                                    || lenCm == best.lengthCm
                                                            && (pct < best.percentile
                                                                    || pct == best.percentile
                                                                            && fishLoc.toString()
                                                                                            .compareTo(
                                                                                                    best.fishId)
                                                                                    < 0)))) {
                                    Object disp = current.propsDisplayName.invoke(props);
                                    String name =
                                            disp instanceof Component comp
                                                    ? comp.getString()
                                                    : fishLoc.getPath();

                                // Never treat firstCatch (species first-seen date) as record date;
                                // Starcatcher guide only persists best percentile, so omit
                                // caughtAt.
                                best =
                                        new BestFishSample(
                                                fishLoc.toString(), name, lenCm, weightKg, pct);
                                }
                            }
                        }
                    }
            }
            samples.put(id, new Sample(player, speciesCount, best));
            failed.remove(id);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            samples.remove(id);
            failed.add(id);
        }
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void fished(ItemFishedEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) login(player);
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void respawned(PlayerEvent.PlayerRespawnEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) login(player);
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void reloaded(OnDatapackSyncEvent event) {
        if (server == null || access == null) return;
        if (event.getPlayer() != null) login(event.getPlayer());
        else for (ServerPlayer player : server.getPlayerList().getPlayers()) login(player);
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void endTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END || access == null || server == null) return;
        // Starcatcher minigame awards fish via custom packet rather than vanilla ItemFishedEvent,
        // so refresh online admitted players gently every 10 seconds (200 ticks).
        if ((++tickCounter % 200L) == 0L) {
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (admitted.test(player.getUUID())) pending.add(player.getUUID());
            }
        }
        if (pending.isEmpty()) return;
        var it = pending.iterator();
        for (int n = 0; n < 16 && it.hasNext(); n++) {
            UUID id = it.next();
            it.remove();
            capture(id);
        }
    }
}
