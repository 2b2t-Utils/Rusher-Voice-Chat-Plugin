package vcrelay.rusher.voice;

import com.mojang.authlib.minecraft.MinecraftSessionService;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.User;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import vcrelay.rusher.voice.audio.ListenerPose;
import vcrelay.rusher.voice.codec.ControlPayload;
import vcrelay.rusher.voice.relay.SafeText;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class McBridge implements GameBridge {
    private final Minecraft mc = Minecraft.getInstance();
    private final VoiceConfig config;
    private volatile MinecraftSessionService sessionService;

    McBridge(VoiceConfig config) {
        this.config = config;
    }

    @Override
    public String currentServerHost() {
        ServerData server = mc.getCurrentServer();
        return server == null ? null : server.ip;
    }

    @Override
    public void joinServer(String serverId) throws Exception {
        User user = mc.getUser();
        sessionService().joinServer(user.getProfileId(), user.getAccessToken(), serverId);
    }

    private MinecraftSessionService sessionService() throws Exception {
        MinecraftSessionService cached = sessionService;
        if (cached != null) {
            return cached;
        }
        MinecraftSessionService found = findByType(mc, MinecraftSessionService.class);
        sessionService = found;
        return found;
    }

    // by type: Minecraft's method names are obfuscated at runtime, authlib's types never are
    static <T> T findByType(Object root, Class<T> type) throws ReflectiveOperationException {
        for (Method m : root.getClass().getMethods()) { // 1.21.4: getMinecraftSessionService()
            if (m.getParameterCount() == 0 && !Modifier.isStatic(m.getModifiers()) && type.isAssignableFrom(m.getReturnType())) {
                return type.cast(m.invoke(root));
            }
        }
        for (Method m : root.getClass().getMethods()) { // 1.21.11: services().sessionService()
            if (m.getParameterCount() != 0 || Modifier.isStatic(m.getModifiers()) || !m.getReturnType().isRecord()) {
                continue;
            }
            for (Method inner : m.getReturnType().getMethods()) {
                if (inner.getParameterCount() == 0 && !Modifier.isStatic(inner.getModifiers()) && type.isAssignableFrom(inner.getReturnType())) {
                    Object holder = m.invoke(root);
                    if (holder != null) {
                        return type.cast(inner.invoke(holder));
                    }
                }
            }
        }
        throw new NoSuchMethodException("no " + type.getSimpleName() + " on " + root.getClass().getName());
    }

    @Override
    public String username() {
        return mc.getUser().getName();
    }

    @Override
    public List<ControlPayload.Seen> visiblePlayers(int cap) {
        LocalPlayer self = mc.player;
        ClientLevel level = mc.level;
        if (self == null || level == null) {
            return null;
        }
        List<ControlPayload.Seen> seen = new ArrayList<>();
        for (AbstractClientPlayer other : level.players()) {
            if (other == self) {
                continue;
            }
            float distance = self.distanceTo(other);
            if (Float.isFinite(distance)) {
                seen.add(new ControlPayload.Seen(other.getUUID(), distance));
            }
        }
        seen.sort(Comparator.comparingDouble(ControlPayload.Seen::distance));
        return seen.size() > cap ? List.copyOf(seen.subList(0, cap)) : seen;
    }

    @Override
    public ListenerPose listenerPose() {
        LocalPlayer self = mc.player;
        ClientLevel level = mc.level;
        if (self == null || level == null) {
            return null;
        }
        Map<UUID, double[]> heads = new HashMap<>();
        for (AbstractClientPlayer p : level.players()) {
            heads.put(p.getUUID(), new double[]{p.getX(), p.getEyeY(), p.getZ()});
        }
        return new ListenerPose(self.getX(), self.getEyeY(), self.getZ(), self.getYRot(), heads);
    }

    @Override
    public String playerName(UUID id) {
        ClientLevel level = mc.level;
        if (level != null) {
            for (AbstractClientPlayer p : level.players()) {
                if (p.getUUID().equals(id)) {
                    return p.getName().getString();
                }
            }
        }
        ClientPacketListener connection = mc.getConnection();
        PlayerInfo info = connection == null ? null : connection.getPlayerInfo(id);
        return info == null ? null : profileName(info);
    }

    private static String profileName(PlayerInfo info) {
        Object profile = info.getProfile();
        for (String name : new String[]{"name", "getName"}) {
            try {
                return (String) profile.getClass().getMethod(name).invoke(profile);
            } catch (ReflectiveOperationException ignored) {
                // try the other accessor
            }
        }
        return null;
    }

    @Override
    public void chat(String text, boolean error) {
        if (!error && !config.statusMessages) {
            return;
        }
        mc.execute(() -> {
            if (mc.player != null) {
                mc.player.displayClientMessage(line(text, error), false);
            }
        });
    }

    @Override
    public void actionBar(String text) {
        mc.execute(() -> {
            if (mc.player != null) {
                mc.player.displayClientMessage(line(text, false), true);
            }
        });
    }

    static MutableComponent line(String text, boolean error) {
        return Component.empty()
                .append(Component.literal("[").withStyle(ChatFormatting.GRAY))
                .append(Component.literal("VC").withStyle(ChatFormatting.AQUA))
                .append(Component.literal("] ").withStyle(ChatFormatting.GRAY))
                .append(Component.literal(SafeText.forChat(text))
                        .withStyle(error ? ChatFormatting.RED : ChatFormatting.WHITE));
    }
}
