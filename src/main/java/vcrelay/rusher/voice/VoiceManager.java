package vcrelay.rusher.voice;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

public final class VoiceManager {
    private static final String CLIENT_VERSION = "2b2tVC-rusher/1.0.0";

    private final VoiceConfig config = new VoiceConfig();
    private final VoiceClient client;
    private final Path file;

    public VoiceManager() {
        this.client = new VoiceClient(config, new McBridge(config), CLIENT_VERSION);
        this.file = FabricLoader.getInstance().getConfigDir().resolve("2b2tvc-voice.json");
        load();
    }

    public VoiceConfig config() {
        return config;
    }

    public VoiceClient client() {
        return client;
    }

    public synchronized void save() {
        JsonObject root = new JsonObject();
        JsonObject volumes = new JsonObject();
        config.playerVolumes().forEach((id, volume) -> volumes.addProperty(id.toString(), Math.round(volume * 100)));
        root.add("playerVolumes", volumes);
        try {
            Files.writeString(file, root.toString());
        } catch (IOException e) {
            VcLog.LOG.warn("couldn't save {}: {}", file.getFileName(), e.toString());
        }
    }

    private void load() {
        if (!Files.exists(file)) {
            return;
        }
        try {
            JsonObject root = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
            JsonObject volumes = root.getAsJsonObject("playerVolumes");
            Map<UUID, Float> loaded = new HashMap<>();
            if (volumes != null) {
                for (Map.Entry<String, com.google.gson.JsonElement> e : volumes.entrySet()) {
                    try {
                        int percent = e.getValue().getAsInt();
                        loaded.put(UUID.fromString(e.getKey()), Math.max(0, Math.min(200, percent)) / 100f);
                    } catch (RuntimeException ignored) {
                        // skip a malformed entry
                    }
                }
            }
            config.loadPlayerVolumes(loaded);
        } catch (Exception e) {
            VcLog.LOG.warn("couldn't read {}: {}", file.getFileName(), e.toString());
        }
    }
}
