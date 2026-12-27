package dev.buddybot;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Settings from config/buddybot.json. The API key lives only here, on your device. */
public class Config {
    public String apiKey = "";
    public String model = "gemini-live-1";
    public String voice = "Puck";
    public String name = "Buddy";
    public boolean roasts = true;

    private static Config current;

    public static synchronized Config get() {
        if (current == null) reload();
        return current;
    }

    public static synchronized void reload() {
        Gson gson = new GsonBuilder().setPrettyPrinting().create();
        Path file = FabricLoader.getInstance().getConfigDir().resolve("buddybot.json");
        current = new Config();
        try {
            if (Files.exists(file)) {
                Config read = gson.fromJson(Files.readString(file), Config.class);
                if (read != null) current = read;
            } else {
                Files.writeString(file, gson.toJson(current));
            }
        } catch (IOException | RuntimeException e) {
            BuddyMod.LOG.warn("Could not read config/buddybot.json ({})", e.getClass().getSimpleName());
        }
    }
}
