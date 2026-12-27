package dev.buddybot;

import com.google.gson.JsonObject;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import java.util.UUID;

/** Connects the in-game body to the Gemini Live session. */
public final class Brain {
    /** Implemented by the voice chat plugin. */
    public interface Speaker {
        void play(byte[] pcm24k);
        void turnDone();
        void interrupt();
    }

    public static volatile Speaker speaker;
    private static volatile BuddyEntity buddy;
    private static volatile MinecraftServer server;
    private static volatile GeminiLive live;
    private static volatile String resumeHandle;
    private static long lastEvent;

    private Brain() {
    }

    public static BuddyEntity buddy() {
        BuddyEntity b = buddy;
        return b == null || b.isRemoved() ? null : b;
    }

    public static UUID owner() {
        BuddyEntity b = buddy();
        return b == null ? null : b.ownerId();
    }

    static void attach(BuddyEntity b) {
        buddy = b;
        if (b.level() instanceof ServerLevel level) server = level.getServer();
    }

    static void hear(ServerPlayer player, String text) {
        if (player.getUUID().equals(owner())) {
            GeminiLive session = session();
            if (session != null) session.sendText(player.getPlainTextName() + " says: " + text);
        }
    }

    /** Microphone audio, 16 kHz mono 16-bit. */
    public static void hearAudio(byte[] pcm16k) {
        GeminiLive session = session();
        if (session != null) session.sendAudio(pcm16k);
    }

    /** Something happened in the game that the bot should know about. */
    static void event(String text) {
        GeminiLive session = session();
        if (session != null) session.sendText("[game event] " + text);
    }

    static synchronized void minorEvent(String text) {
        if (System.currentTimeMillis() - lastEvent < 15_000) return;
        lastEvent = System.currentTimeMillis();
        event(text);
    }

    private static synchronized GeminiLive session() {
        if (buddy() == null) return null;
        if (live != null && !live.isClosed()) return live;
        if (Config.get().apiKey.isBlank()) {
            tell("Add your Gemini API key to config/buddybot.json, then run /buddy reload.");
            return null;
        }
        live = new GeminiLive(Config.get(), resumeHandle);
        return live;
    }

    static void onAudio(byte[] pcm) {
        Speaker s = speaker;
        if (s != null) s.play(pcm);
    }

    static void onTurnDone(String transcript) {
        Speaker s = speaker;
        if (s != null) s.turnDone();
        if (!transcript.isBlank()) tell(transcript.strip());
    }

    static void onInterrupted() {
        Speaker s = speaker;
        if (s != null) s.interrupt();
    }

    static void onResumeHandle(String handle) {
        resumeHandle = handle;
    }

    static void onClosed(GeminiLive which, String reason) {
        if (which != live) return;
        // A stale resume handle would make every reconnect fail.
        if (!which.wasReady()) resumeHandle = null;
        if (!reason.isBlank()) tell("(voice link closed: " + reason + ")");
    }

    static void onToolCall(GeminiLive session, String id, String name, JsonObject args) {
        MinecraftServer s = server;
        if (s == null) return;
        s.execute(() -> {
            String result;
            try {
                BuddyEntity b = buddy();
                result = b == null ? "You have no body in the world right now." : Tools.run(b, name, args);
            } catch (RuntimeException e) {
                BuddyMod.LOG.warn("Tool {} failed", name, e);
                result = "That failed: " + e.getMessage();
            }
            session.sendToolResult(id, name, result);
        });
    }

    static void tell(String text) {
        MinecraftServer s = server;
        UUID owner = owner();
        if (s == null || owner == null) return;
        s.execute(() -> {
            ServerPlayer p = s.getPlayerList().getPlayer(owner);
            if (p != null) p.sendSystemMessage(Component.literal("<" + Config.get().name + "> " + text));
        });
    }

    static synchronized void disconnect() {
        GeminiLive old = live;
        live = null;
        resumeHandle = null;
        if (old != null) old.close();
        onInterrupted();
    }

    static void shutdown() {
        disconnect();
        buddy = null;
    }
}
