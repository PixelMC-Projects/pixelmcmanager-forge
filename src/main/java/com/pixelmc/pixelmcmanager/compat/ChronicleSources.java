package com.pixelmc.pixelmcmanager.compat;

import com.pixelmc.pixelmcmanager.PixelMCManager;
import com.pixelmc.pixelmcmanager.config.ChronicleConfigManager.MilestoneRule;
import java.lang.reflect.Proxy;
import java.util.function.Predicate;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.entity.player.AdvancementEvent;

/** Server-only, optional integrations. Never accept a progress value from the client. */
final class ChronicleSources {
    private static boolean listening, orders;

    static synchronized boolean ordersReady() { return orders; }

    static synchronized void start() {
        if (!listening) {
            MinecraftForge.EVENT_BUS.addListener(ChronicleSources::earned);
            listening = true;
        }
        if (orders) return;
        try {
            String name = "cn.breezeth.ordertocook.api.OrderLifecycleApi";
            Class<?> api = Class.forName(name);
            Class<?> listener = Class.forName(name + "$Listener");
            var event = Class.forName(name + "$Event");
            var type = event.getMethod("type");
            var actor = event.getMethod("player");
            var view = event.getMethod("order");
            var orderId = Class.forName(name + "$OrderView").getMethod("orderId");
            Object hook =
                    Proxy.newProxyInstance(
                            listener.getClassLoader(),
                            new Class<?>[] {listener},
                            (proxy, method, args) -> {
                                switch (method.getName()) {
                                    case "toString":
                                        return "PixelMCChronicleOrders";
                                    case "hashCode":
                                        return System.identityHashCode(proxy);
                                    case "equals":
                                        return args != null && args.length == 1 && args[0] == proxy;
                                    case "onOrderEvent":
                                        var active = FtbQuestsChronicleCompat.active();
                                        if (active == null) return null;
                                        try {
                                            Object e = args[0];
                                            if (type.invoke(e) instanceof Enum<?> state
                                                    && "COMPLETED".equals(state.name())
                                                    && actor.invoke(e) instanceof ServerPlayer sp
                                                    && view.invoke(e) != null) {
                                                String key =
                                                        (String) orderId.invoke(view.invoke(e));
                                                if (key != null
                                                        && !key.isBlank()
                                                        && key.length() <= 128)
                                                    active.personal(sp, null, key);
                                            }
                                        } catch (ReflectiveOperationException
                                                | RuntimeException
                                                | LinkageError failed) {
                                            PixelMCManager.LOGGER.warn(
                                                    "Skipped invalid chronicle order: {}",
                                                    failed.getClass().getSimpleName());
                                        }
                                        return null;
                                    default:
                                        return null;
                                }
                            });
            api.getMethod("register", ResourceLocation.class, int.class, listener)
                    .invoke(
                            null,
                            new ResourceLocation("pixelmcmanager", "chronicle_orders"),
                            0,
                            hook);
            orders = true;
            PixelMCManager.LOGGER.info("Registered Order to Cook chronicle listener.");
        } catch (ClassNotFoundException absent) {
            PixelMCManager.LOGGER.debug("Order to Cook absent; skipping order chronicle.");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            PixelMCManager.LOGGER.warn(
                    "Order chronicle unavailable: {}", failure.getClass().getSimpleName());
        }
    }

    private static void earned(AdvancementEvent.AdvancementEarnEvent e) {
        var active = FtbQuestsChronicleCompat.active();
        if (active == null || !(e.getEntity() instanceof ServerPlayer sp)) return;
        try {
            active.personal(sp, e.getAdvancement().getId().toString(), null);
        } catch (RuntimeException | LinkageError failure) {
            PixelMCManager.LOGGER.warn(
                    "Advancement chronicle unavailable: {}", failure.getClass().getSimpleName());
        }
    }

    static boolean match(MilestoneRule rule, String earned, Predicate<String> done) {
        return rule.enabled()
                && "advancement_all".equals(rule.matchType())
                && rule.matchTargets().contains(earned)
                && rule.matchTargets().stream().allMatch(done);
    }

    static boolean done(ServerPlayer sp, String id) {
        var adv =
                sp.serverLevel()
                        .getServer()
                        .getAdvancements()
                        .getAdvancement(new ResourceLocation(id));
        return adv != null && sp.getAdvancements().getOrStartProgress(adv).isDone();
    }
}
