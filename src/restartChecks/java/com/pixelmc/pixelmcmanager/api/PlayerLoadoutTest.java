/* SPDX-License-Identifier: Apache-2.0 */
package com.pixelmc.pixelmcmanager.api;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.util.List;

public final class PlayerLoadoutTest {
    public static void main(String[] args) {
        var descriptor = JsonParser.parseString(PlayerGameplayApi.descriptor()).getAsJsonObject();
        var capability = descriptor.getAsJsonArray("capabilities").get(0).getAsJsonObject();
        var actions = capability.getAsJsonArray("actions");
        if (PlayerGameplayApi.protocolVersion() != 1
                || capability.get("version").getAsInt() != 1
                || !"self".equals(capability.get("audience").getAsString())
                || !"gameplay.read".equals(capability.get("id").getAsString())
                || !actions.contains(new JsonPrimitive("player_loadout"))
                || !actions.contains(new JsonPrimitive("food_book_stats")))
            throw new AssertionError("Missing v1 self-only capability or legacy action");
        if (!PlayerGameplayApi.allowedFields("player_loadout", new JsonObject()))
            throw new AssertionError("The loadout action accepts an empty object");
        for (String name :
                List.of("player", "uuid", "target", "view", "quantity", "page", "path")) {
            var input = new JsonObject();
            input.addProperty(name, "other");
            if (PlayerGameplayApi.allowedFields("player_loadout", input))
                throw new AssertionError("Unexpected player_loadout field: " + name);
        }
        System.out.println("Player loadout v1 contract passed");
    }
}
