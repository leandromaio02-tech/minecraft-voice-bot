package dev.buddybot.client;

import dev.buddybot.BuddyMod;
import net.fabricmc.api.ClientModInitializer;
import net.minecraft.client.renderer.entity.EntityRenderers;

public class BuddyClient implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        EntityRenderers.register(BuddyMod.BUDDY, BuddyRenderer::new);
    }
}
