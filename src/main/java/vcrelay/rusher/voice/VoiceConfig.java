package vcrelay.rusher.voice;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class VoiceConfig {
    public enum Activation { PTT, VOICE }

    static final int MAX_PLAYER_VOLUMES = 1000;

    public volatile Activation activation = Activation.PTT;
    public volatile double vadThresholdDb = -45.0;
    public volatile double micGain = 1.0;
    public volatile double volume = 1.0;
    public volatile String micDevice = "";
    public volatile String speakerDevice = "";
    public volatile boolean muted;
    public volatile boolean disabled;
    public volatile boolean directional;
    public volatile boolean friendsOnly;
    public volatile boolean statusMessages = true;

    private volatile Set<UUID> friends = Set.of();
    private volatile Map<UUID, Float> playerVolumes = Map.of();

    public float playerVolume(UUID player) {
        if (friendsOnly && !friends.contains(player)) {
            return 0f;
        }
        return savedPlayerVolume(player);
    }

    public float savedPlayerVolume(UUID player) {
        Float v = playerVolumes.get(player);
        return v == null ? 1f : v;
    }

    public int mutedPlayers() {
        return (int) playerVolumes.values().stream().filter(v -> v == 0f).count();
    }

    public synchronized void setPlayerVolume(UUID player, double volume) {
        Map<UUID, Float> next = new HashMap<>(playerVolumes);
        float v = (float) Math.max(0, Math.min(2, volume));
        if (v == 1f) {
            next.remove(player);
        } else if (next.size() < MAX_PLAYER_VOLUMES || next.containsKey(player)) {
            next.put(player, v);
        }
        playerVolumes = Map.copyOf(next);
    }

    public Map<UUID, Float> playerVolumes() {
        return playerVolumes;
    }

    public synchronized void loadPlayerVolumes(Map<UUID, Float> loaded) {
        Map<UUID, Float> next = new HashMap<>();
        for (Map.Entry<UUID, Float> e : loaded.entrySet()) {
            if (next.size() >= MAX_PLAYER_VOLUMES) {
                break;
            }
            float v = e.getValue();
            if (Float.isFinite(v) && v != 1f) {
                next.put(e.getKey(), Math.max(0f, Math.min(2f, v)));
            }
        }
        playerVolumes = Map.copyOf(next);
    }

    public void setFriends(Set<UUID> ids) {
        friends = Set.copyOf(ids);
    }
}
