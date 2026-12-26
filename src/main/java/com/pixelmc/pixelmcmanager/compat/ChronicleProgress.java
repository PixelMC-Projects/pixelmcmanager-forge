package com.pixelmc.pixelmcmanager.compat;

import com.google.gson.*;
import com.pixelmc.pixelmcmanager.config.ChronicleConfigManager.MilestoneRule;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.registries.ForgeRegistries;

import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Only the game thread reads these sources. Labels never decide completion. */
final class ChronicleProgress {
    private static final JsonObject GUIDES = load();

    private static JsonObject load() {
        try (var in =
                new InputStreamReader(
                        Objects.requireNonNull(
                                ChronicleProgress.class.getResourceAsStream(
                                        "/chronicle-guides.json")),
                        StandardCharsets.UTF_8)) {
            return JsonParser.parseReader(in).getAsJsonObject();
        } catch (Exception ex) {
            return new JsonObject();
        }
    }

    static void warm() {
        GUIDES.size();
    }

    private static void require(boolean ok) {
        if (!ok) throw new IllegalStateException("任务规则与当前资料不一致");
    }

    private static String s(JsonObject o, String key) {
        return o.get(key).getAsString();
    }

    private static boolean done(JsonObject r) {
        return r.get("done").getAsBoolean();
    }

    private static void set(JsonObject r, boolean value) {
        r.addProperty("done", value);
    }

    private static int count(JsonArray rows) {
        int n = 0;
        for (var e : rows) if (done(e.getAsJsonObject())) n++;
        return n;
    }

    static JsonObject snapshot(
            ServerPlayer sp, MilestoneRule rule, ChronicleDelivery delivery, Object file)
            throws ReflectiveOperationException {
        JsonObject g = GUIDES.getAsJsonObject(rule.id());
        require(g != null && s(g, "mode").equals(rule.matchType()));
        var targets = g.getAsJsonArray("targets");
        require(targets.size() == rule.matchTargets().size());
        for (int i = 0; i < targets.size(); i++)
            require(targets.get(i).getAsString().equals(rule.matchTargets().get(i)));
        JsonArray rows = g.getAsJsonArray("rows").deepCopy();
        JsonObject out = new JsonObject();
        out.add("rows", rows);
        out.add("hint", g.get("hint"));
        boolean complete = false;
        switch (rule.matchType()) {
            case "quest", "quest_all" -> {
                Ftb ftb = new Ftb(file, sp);
                out.addProperty("team", ftb.party());
                complete = true;
                for (String key : rule.matchTargets()) {
                    if (!ftb.completed(ftb.object(key))) complete = false;
                }
                Map<Object, Map<String, Object>> byQuest = new IdentityHashMap<>();
                for (var el : rows) {
                    var r = el.getAsJsonObject();
                    String key = s(r, "qid");
                    Object quest = ftb.object(key);
                    boolean parent = ftb.completed(quest);
                    if (r.has("pre")) {
                        set(r, parent);
                        continue;
                    }
                    if (!parent && !ftb.canStart(quest)) {
                        StringJoiner req = new StringJoiner("、");
                        if (r.has("deps"))
                            for (var dep : r.getAsJsonObject("deps").entrySet()) {
                                if (!ftb.completed(ftb.object(dep.getKey())))
                                    req.add(dep.getValue().getAsString());
                            }
                        r.addProperty(
                                "blocked", req.length() == 0 ? "先在任务书中解锁此任务" : "先完成「" + req + "」");
                    }
                    Map<String, Object> tasks = byQuest.get(quest);
                    if (tasks == null) {
                        tasks = ftb.tasks(quest);
                        byQuest.put(quest, tasks);
                    }
                    if (r.has("parts")) {
                        var parts = r.getAsJsonArray("parts");
                        for (var part : parts) ftb.task(part.getAsJsonObject(), tasks, parent);
                        require(tasks.isEmpty());
                        set(r, parent);
                    } else {
                        ftb.task(r, tasks, parent);
                        if (rule.matchType().equals("quest_all")) {
                            require(tasks.isEmpty());
                            set(r, parent);
                        }
                    }
                }
                for (var unmatched : byQuest.values()) require(unmatched.isEmpty());
            }
            case "order_count" -> {
                require(ChronicleSources.ordersReady());
                int n = delivery.orderCount(sp.getUUID());
                complete = n >= 100;
                set(rows.get(0).getAsJsonObject(), complete);
                out.addProperty("count", n);
                out.addProperty("total", 100);
                out.addProperty("unit", "单");
            }
            case "advancement_all" -> {
                complete = true;
                for (String id : rule.matchTargets()) {
                    var adv =
                            sp.serverLevel()
                                    .getServer()
                                    .getAdvancements()
                                    .getAdvancement(new ResourceLocation(id));
                    require(adv != null);
                    var progress = sp.getAdvancements().getOrStartProgress(adv);
                    complete &= progress.isDone();
                    if (id.equals("tarotcards:deck_collector")) {
                        require(adv.getRequirements().length == 1 && rows.size() == 22);
                        var match = progress.isDone() ? Set.<String>of() : deck(sp, rows);
                        for (var e : rows) {
                            var r = e.getAsJsonObject();
                            set(r, progress.isDone() || match.contains(s(r, "card")));
                        }
                        out.addProperty("unit", "张");
                        out.addProperty("hint", "打开牌组，放入 22 种不同的牌。只看随身最齐的一副，散牌与重复牌不计。");
                    } else {
                        Set<String> recorded = new HashSet<>();
                        progress.getCompletedCriteria().forEach(recorded::add);
                        Set<Set<String>> expected = new HashSet<>();
                        for (var e : rows) {
                            var r = e.getAsJsonObject();
                            if (r.has("parts")) {
                                if (!id.endsWith(":catch_every_biome")) continue;
                                Set<String> group = new HashSet<>();
                                for (var child : r.getAsJsonArray("parts")) {
                                    var part = child.getAsJsonObject();
                                    String key = s(part, "criterion");
                                    group.add(key);
                                    set(part, recorded.contains(key));
                                }
                                expected.add(group);
                                set(r, count(r.getAsJsonArray("parts")) > 0);
                            } else if (!id.endsWith(":catch_every_biome")) {
                                String key = s(r, "criterion");
                                expected.add(Set.of(key));
                                set(r, recorded.contains(key));
                            }
                        }
                        require(adv.getRequirements().length == expected.size());
                        for (String[] a : adv.getRequirements())
                            require(expected.remove(Set.of(a)));
                    }
                }
            }
            default -> throw new IllegalArgumentException();
        }
        if (!out.has("count")) {
            out.addProperty("count", count(rows));
            out.addProperty("total", rows.size());
        }
        out.addProperty("credited", complete);
        for (var el : rows) {
            var r = el.getAsJsonObject();
            r.remove("deps");
            r.remove("qid");
            r.remove("tid");
            r.remove("pre");
            r.remove("card");
            r.remove("criterion");
            if (r.has("parts"))
                for (var p : r.getAsJsonArray("parts")) {
                    p.getAsJsonObject().remove("tid");
                    p.getAsJsonObject().remove("criterion");
                }
        }
        return out;
    }

    private static Set<String> deck(ServerPlayer sp, JsonArray rows)
            throws ReflectiveOperationException {
        Set<String> allowed = new HashSet<>();
        for (var e : rows) allowed.add(s(e.getAsJsonObject(), "card"));
        Set<String> best = Set.of();
        var inv = sp.getInventory();
        for (int i = -1; i < inv.getContainerSize(); i++) {
            var stack =
                    i < 0
                            ? (ItemStack)
                                    Class.forName(
                                                    "io.github.suel_ki.tarotcards.core.accessories.AccessoriesHandler")
                                            .getMethod("getDeck", LivingEntity.class)
                                            .invoke(null, sp)
                            : inv.getItem(i);
            if (stack.isEmpty()
                    || !"tarotcards:tarot_deck"
                            .equals(String.valueOf(ForgeRegistries.ITEMS.getKey(stack.getItem())))
                    || !stack.hasTag()) continue;
            var items = stack.getTag().getCompound("TarotDeckInventory").getList("Items", 10);
            String[] slots = new String[22];
            for (int j = 0; j < items.size(); j++) {
                var item = items.getCompound(j);
                int slot = item.getByte("Slot") & 255;
                if (slot < 22)
                    slots[slot] = item.getByte("Count") > 0 ? item.getString("id") : null;
            }
            var cards = new HashSet<>(Arrays.asList(slots));
            cards.retainAll(allowed);
            if (cards.size() > best.size()) best = cards;
        }
        return best;
    }

    private static final class Ftb {
        final Object file, data;
        final Map<String, Object> objects = new HashMap<>();
        final Method get, completed, start, tasks, id, optional, progress, max;

        Ftb(Object f, ServerPlayer sp) throws ReflectiveOperationException {
            file = Objects.requireNonNull(f);
            var cls = f.getClass();
            data =
                    cls.getMethod("getOrCreateTeamData", net.minecraft.world.entity.Entity.class)
                            .invoke(f, sp);
            var td = Class.forName("dev.ftb.mods.ftbquests.quest.TeamData");
            var qo = Class.forName("dev.ftb.mods.ftbquests.quest.QuestObject");
            var q = Class.forName("dev.ftb.mods.ftbquests.quest.Quest");
            var t = Class.forName("dev.ftb.mods.ftbquests.quest.task.Task");
            get = cls.getMethod("get", long.class);
            completed = td.getMethod("isCompleted", qo);
            start = td.getMethod("canStartTasks", q);
            tasks = q.getMethod("getTasks");
            id = t.getMethod("getId");
            optional = t.getMethod("isOptionalForProgression", td);
            progress = td.getMethod("getProgress", t);
            max = t.getMethod("getMaxProgress");
        }

        boolean party() throws ReflectiveOperationException {
            UUID team = (UUID) data.getClass().getMethod("getTeamId").invoke(data);
            var api = Class.forName("dev.ftb.mods.ftbteams.api.FTBTeamsAPI");
            var inst = api.getMethod("api").invoke(null);
            var manager =
                    Class.forName("dev.ftb.mods.ftbteams.api.FTBTeamsAPI$API")
                            .getMethod("getManager")
                            .invoke(inst);
            var mgr = Class.forName("dev.ftb.mods.ftbteams.api.TeamManager");
            var obj =
                    ((Optional<?>) mgr.getMethod("getTeamByID", UUID.class).invoke(manager, team))
                            .orElseThrow();
            return (boolean)
                    Class.forName("dev.ftb.mods.ftbteams.api.Team")
                            .getMethod("isPartyTeam")
                            .invoke(obj);
        }

        Object object(String k) throws ReflectiveOperationException {
            if (!objects.containsKey(k))
                objects.put(
                        k, Objects.requireNonNull(get.invoke(file, Long.parseUnsignedLong(k, 16))));
            return objects.get(k);
        }

        boolean completed(Object o) throws ReflectiveOperationException {
            return (boolean) completed.invoke(data, o);
        }

        boolean canStart(Object q) throws ReflectiveOperationException {
            return (boolean) start.invoke(data, q);
        }

        Map<String, Object> tasks(Object quest) throws ReflectiveOperationException {
            Map<String, Object> result = new HashMap<>();
            for (Object t : (Collection<?>) tasks.invoke(quest))
                if (!(boolean) optional.invoke(t, data))
                    result.put(String.format(Locale.ROOT, "%016X", (long) id.invoke(t)), t);
            return result;
        }

        void task(JsonObject r, Map<String, Object> tasks, boolean parent)
                throws ReflectiveOperationException {
            Object t = Objects.requireNonNull(tasks.remove(s(r, "tid")));
            boolean ok = parent || completed(t);
            set(r, ok);
            long goal = (long) max.invoke(t);
            if (!ok && goal > 1) {
                long got = (long) progress.invoke(data, t);
                r.addProperty("remaining", Math.max(0, goal - got));
                r.addProperty("goal", goal);
            }
        }
    }
}
