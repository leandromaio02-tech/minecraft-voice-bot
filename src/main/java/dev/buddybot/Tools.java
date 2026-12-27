package dev.buddybot;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingInput;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.PlacementInfo;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.ShapedRecipe;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/** The functions Gemini may call, and what they do. All run on the server thread. */
final class Tools {
    private Tools() {
    }

    static JsonArray declarations() {
        JsonArray all = new JsonArray();
        add(all, "follow_me", "Follow the player.");
        add(all, "stay", "Stop whatever you are doing and wait here.");
        add(all, "come_here", "Teleport right next to the player.");
        add(all, "mine_blocks", "Find and mine blocks, for example oak_log, wood, stone, iron, diamond, dirt.",
                "block:STRING", "count:INTEGER");
        add(all, "attack", "Attack nearby creatures. target is an id like zombie or cow, or 'hostile'.",
                "target:STRING", "count:INTEGER");
        add(all, "set_guard", "Turn automatic defence of the player on or off.", "enabled:BOOLEAN");
        add(all, "collect_items", "Pick up items lying nearby.");
        add(all, "craft", "Craft an item from your inventory, for example oak_planks, stick, crafting_table, stone_pickaxe.",
                "item:STRING", "times:INTEGER");
        add(all, "give_items", "Walk to the player and drop items for them. item is an id or 'all'.",
                "item:STRING", "count:INTEGER");
        add(all, "go_to", "Walk to coordinates.", "x:INTEGER", "y:INTEGER", "z:INTEGER");
        add(all, "check_inventory", "List what you are carrying, your health and current task.");
        add(all, "look_around", "Report position, time, nearby creatures, ores and trees, and the player's health and held item.");
        return all;
    }

    private static void add(JsonArray all, String name, String description, String... params) {
        JsonObject f = new JsonObject();
        f.addProperty("name", name);
        f.addProperty("description", description);
        if (params.length > 0) {
            JsonObject properties = new JsonObject();
            JsonArray required = new JsonArray();
            for (String param : params) {
                String[] p = param.split(":");
                JsonObject type = new JsonObject();
                type.addProperty("type", p[1]);
                properties.add(p[0], type);
                required.add(p[0]);
            }
            JsonObject schema = new JsonObject();
            schema.addProperty("type", "OBJECT");
            schema.add("properties", properties);
            schema.add("required", required);
            f.add("parameters", schema);
        }
        all.add(f);
    }

    static String run(BuddyEntity buddy, String name, JsonObject args) {
        ServerLevel level = (ServerLevel) buddy.level();
        ServerPlayer owner = level.getServer().getPlayerList().getPlayer(buddy.ownerId());
        if (owner == null) return "The player is not here.";
        return switch (name) {
            case "follow_me" -> {
                buddy.order(BuddyEntity.Task.FOLLOW);
                yield "Following.";
            }
            case "stay" -> {
                buddy.order(BuddyEntity.Task.STAY);
                yield "Waiting here.";
            }
            case "come_here" -> {
                buddy.order(BuddyEntity.Task.FOLLOW);
                if (owner.level() == level) buddy.teleportTo(owner.getX(), owner.getY(), owner.getZ());
                yield "You are next to the player.";
            }
            case "mine_blocks" -> {
                String block = id(args, "block");
                int count = number(args, "count", 1);
                buddy.mine(state -> matches(BuddyEntity.blockId(state.getBlock()), block), block, count);
                yield "Started mining. A game event will tell you when it ends.";
            }
            case "attack" -> {
                String target = id(args, "target");
                buddy.attack(e -> isTarget(e, target), number(args, "count", 1));
                yield "Attacking.";
            }
            case "set_guard" -> {
                buddy.setGuard(args.get("enabled").getAsBoolean());
                yield "Done.";
            }
            case "collect_items" -> {
                buddy.order(BuddyEntity.Task.COLLECT);
                yield "Collecting.";
            }
            case "craft" -> craft(buddy, level, id(args, "item"), number(args, "times", 1));
            case "give_items" -> {
                buddy.give(id(args, "item"), number(args, "count", 64));
                yield "Bringing it over.";
            }
            case "go_to" -> {
                buddy.goTo(new BlockPos(args.get("x").getAsInt(), args.get("y").getAsInt(), args.get("z").getAsInt()));
                yield "Walking there.";
            }
            case "check_inventory" -> "Carrying: " + inventory(buddy) + ". Holding: "
                    + (buddy.getMainHandItem().isEmpty() ? "nothing" : BuddyEntity.itemId(buddy.getMainHandItem()))
                    + ". Health " + (int) buddy.getHealth() + "/" + (int) buddy.getMaxHealth() + ". Task: " + buddy.describeTask() + ".";
            case "look_around" -> look(buddy, level, owner);
            default -> "Unknown function.";
        };
    }

    private static String id(JsonObject args, String key) {
        String value = args.get(key).getAsString().toLowerCase(Locale.ROOT).strip().replace(' ', '_');
        return value.substring(value.indexOf(':') + 1);
    }

    private static int number(JsonObject args, String key, int fallback) {
        int n = args.has(key) ? args.get(key).getAsInt() : fallback;
        return Math.max(1, Math.min(n, 256));
    }

    static boolean matches(String blockId, String wanted) {
        if (wanted.equals("wood") || wanted.equals("log") || wanted.equals("tree")) return blockId.endsWith("_log");
        return blockId.equals(wanted) || blockId.equals(wanted + "_ore") || blockId.equals("deepslate_" + wanted + "_ore");
    }

    private static boolean isTarget(LivingEntity e, String target) {
        if (target.equals("hostile") || target.equals("monsters") || target.equals("mobs")) return e instanceof Enemy;
        return BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath().equals(target);
    }

    private static Map<String, Integer> counts(BuddyEntity buddy) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (int i = 0; i < buddy.inventory.getContainerSize(); i++) {
            ItemStack stack = buddy.inventory.getItem(i);
            if (!stack.isEmpty()) counts.merge(BuddyEntity.itemId(stack), stack.getCount(), Integer::sum);
        }
        return counts;
    }

    private static String inventory(BuddyEntity buddy) {
        Map<String, Integer> counts = counts(buddy);
        if (counts.isEmpty()) return "nothing";
        return counts.entrySet().stream().map(e -> e.getValue() + " " + e.getKey()).collect(Collectors.joining(", "));
    }

    private static String look(BuddyEntity buddy, ServerLevel level, ServerPlayer owner) {
        BlockPos at = buddy.blockPosition();
        Map<String, Integer> creatures = new LinkedHashMap<>();
        for (LivingEntity e : level.getEntitiesOfClass(LivingEntity.class, buddy.getBoundingBox().inflate(20), e -> e != buddy && e != owner)) {
            creatures.merge(BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath(), 1, Integer::sum);
        }
        Map<String, Integer> blocks = new LinkedHashMap<>();
        for (BlockPos pos : BlockPos.betweenClosed(at.offset(-12, -6, -12), at.offset(12, 8, 12))) {
            String id = BuddyEntity.blockId(level.getBlockState(pos).getBlock());
            if (id.endsWith("_ore") || id.endsWith("_log") || id.equals("water") || id.equals("lava")) blocks.merge(id, 1, Integer::sum);
        }
        long time = level.getDefaultClockTime() % 24000;
        ItemStack held = owner.getMainHandItem();
        return "Position " + at.getX() + " " + at.getY() + " " + at.getZ() + ". " + (time < 12500 ? "Day" : "Night")
                + ". Creatures: " + creatures + ". Blocks: " + blocks
                + ". Player health " + (int) owner.getHealth() + ", holding "
                + (held.isEmpty() ? "nothing" : BuddyEntity.itemId(held)) + ", distance " + (int) buddy.distanceTo(owner) + ".";
    }

    // ---- crafting ----

    private static String craft(BuddyEntity buddy, ServerLevel level, String item, int times) {
        List<String> needs = new ArrayList<>();
        for (RecipeHolder<?> holder : level.getServer().getRecipeManager().getRecipes()) {
            if (!(holder.value() instanceof CraftingRecipe recipe)) continue;
            String recipeName = holder.id().identifier().getPath();
            if (!recipeName.equals(item) && !recipeName.startsWith(item + "_from_")) continue;
            PlacementInfo placement = recipe.placementInfo();
            if (placement.isImpossibleToPlace()) continue;

            int made = 0;
            String result = "";
            for (int n = 0; n < times; n++) {
                ItemStack output = craftOnce(buddy, level, recipe, placement);
                if (output == null) break;
                made += output.getCount();
                result = BuddyEntity.itemId(output);
            }
            if (made > 0) return "Crafted " + made + " " + result + ".";
            if (needsTable(recipe, placement) && !hasTable(buddy, level)) return "You need a crafting table nearby or in your inventory.";
            needs.add(placement.ingredients().stream().map(Tools::name).collect(Collectors.joining(" + ")));
        }
        return needs.isEmpty() ? "You know no crafting recipe called " + item + "."
                : "Missing materials. " + item + " needs: " + String.join(" or ", needs) + " (a shape may repeat them). You have " + inventory(buddy) + ".";
    }

    private static String name(Ingredient ingredient) {
        return ingredient.items().findFirst().map(h -> BuiltInRegistries.ITEM.getKey(h.value()).getPath()).orElse("?");
    }

    private static boolean needsTable(CraftingRecipe recipe, PlacementInfo placement) {
        if (recipe instanceof ShapedRecipe shaped) return shaped.getWidth() > 2 || shaped.getHeight() > 2;
        return placement.ingredients().size() > 4;
    }

    private static boolean hasTable(BuddyEntity buddy, ServerLevel level) {
        if (counts(buddy).containsKey("crafting_table")) return true;
        BlockPos at = buddy.blockPosition();
        for (BlockPos pos : BlockPos.betweenClosed(at.offset(-4, -2, -4), at.offset(4, 2, 4))) {
            if (BuddyEntity.blockId(level.getBlockState(pos).getBlock()).equals("crafting_table")) return true;
        }
        return false;
    }

    /** Returns what was made, or null if materials or a table are missing. */
    private static ItemStack craftOnce(BuddyEntity buddy, ServerLevel level, CraftingRecipe recipe, PlacementInfo placement) {
        if (needsTable(recipe, placement) && !hasTable(buddy, level)) return null;
        List<Ingredient> ingredients = placement.ingredients();
        int width = 3;
        int height = 3;
        List<Integer> slots = new ArrayList<>();
        if (recipe instanceof ShapedRecipe shaped) {
            width = shaped.getWidth();
            height = shaped.getHeight();
            for (int index : placement.slotsToIngredientIndex()) slots.add(index);
        } else {
            for (int i = 0; i < 9; i++) slots.add(i < ingredients.size() ? i : -1);
        }

        int[] used = new int[buddy.inventory.getContainerSize()];
        List<ItemStack> grid = new ArrayList<>();
        for (int index : slots) {
            if (index < 0) {
                grid.add(ItemStack.EMPTY);
                continue;
            }
            int found = -1;
            for (int i = 0; i < used.length; i++) {
                ItemStack stack = buddy.inventory.getItem(i);
                if (stack.getCount() > used[i] && ingredients.get(index).test(stack)) {
                    found = i;
                    break;
                }
            }
            if (found < 0) return null;
            used[found]++;
            grid.add(buddy.inventory.getItem(found).copyWithCount(1));
        }

        CraftingInput input = CraftingInput.of(width, height, grid);
        if (!recipe.matches(input, level)) return null;
        ItemStack output = recipe.assemble(input);
        if (output.isEmpty() || !buddy.inventory.canAddItem(output)) return null;
        List<ItemStack> leftovers = recipe.getRemainingItems(input);
        for (int i = 0; i < used.length; i++) buddy.inventory.getItem(i).shrink(used[i]);
        ItemStack made = output.copy();
        buddy.inventory.addItem(output);
        for (ItemStack leftover : leftovers) {
            if (!leftover.isEmpty()) buddy.inventory.addItem(leftover.copy());
        }
        return made;
    }
}
