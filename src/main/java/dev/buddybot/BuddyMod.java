package dev.buddybot;

import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.fabric.api.object.builder.v1.entity.FabricDefaultAttributeRegistry;
import net.minecraft.commands.Commands;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class BuddyMod implements ModInitializer {
    public static final Logger LOG = LoggerFactory.getLogger("buddybot");
    private static final ResourceKey<EntityType<?>> BUDDY_KEY =
            ResourceKey.create(Registries.ENTITY_TYPE, Identifier.fromNamespaceAndPath("buddybot", "buddy"));
    public static final EntityType<BuddyEntity> BUDDY = Registry.register(BuiltInRegistries.ENTITY_TYPE, BUDDY_KEY,
            EntityType.Builder.<BuddyEntity>of(BuddyEntity::new, MobCategory.MISC)
                    .sized(0.6f, 1.8f).eyeHeight(1.62f).clientTrackingRange(10).build(BUDDY_KEY));

    @Override
    public void onInitialize() {
        FabricDefaultAttributeRegistry.register(BUDDY, BuddyEntity.attributes());
        Config.get();

        CommandRegistrationCallback.EVENT.register((dispatcher, registry, environment) -> dispatcher.register(
                Commands.literal("buddy")
                        .then(Commands.literal("spawn").executes(c -> {
                            spawn(c.getSource().getPlayerOrException());
                            return 1;
                        }))
                        .then(Commands.literal("dismiss").executes(c -> {
                            BuddyEntity buddy = Brain.buddy();
                            if (buddy != null) {
                                buddy.dropEverything();
                                buddy.discard();
                            }
                            Brain.shutdown();
                            return 1;
                        }))
                        .then(Commands.literal("reload").executes(c -> {
                            Config.reload();
                            Brain.disconnect();
                            c.getSource().getPlayerOrException().sendSystemMessage(Component.literal("BuddyBot settings reloaded."));
                            return 1;
                        }))
                        .then(Commands.literal("say").then(Commands.argument("text", StringArgumentType.greedyString()).executes(c -> {
                            Brain.hear(c.getSource().getPlayerOrException(), StringArgumentType.getString(c, "text"));
                            return 1;
                        })))));

        ServerMessageEvents.CHAT_MESSAGE.register((message, sender, params) -> Brain.hear(sender, message.signedContent()));
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> Brain.shutdown());
    }

    private static void spawn(ServerPlayer player) {
        BuddyEntity buddy = Brain.buddy();
        if (buddy != null && buddy.isAlive() && buddy.level() == player.level()) {
            buddy.setOwner(player.getUUID());
            buddy.teleportTo(player.getX(), player.getY(), player.getZ());
        } else {
            buddy = BUDDY.create(player.level(), EntitySpawnReason.COMMAND);
            if (buddy == null) return;
            buddy.setPos(player.getX(), player.getY(), player.getZ());
            buddy.setOwner(player.getUUID());
            buddy.setCustomName(Component.literal(Config.get().name));
            buddy.setCustomNameVisible(true);
            player.level().addFreshEntity(buddy);
        }
        Brain.attach(buddy);
        Brain.event("You just joined " + player.getPlainTextName() + " in the world. Greet them in one short line.");
    }
}
