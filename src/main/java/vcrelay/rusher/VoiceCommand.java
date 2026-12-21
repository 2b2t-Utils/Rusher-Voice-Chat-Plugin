package vcrelay.rusher;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import org.rusherhack.client.api.feature.command.Command;
import org.rusherhack.core.command.annotations.CommandExecutor;
import vcrelay.rusher.voice.VoiceClient;
import vcrelay.rusher.voice.VoiceConfig;
import vcrelay.rusher.voice.audio.AudioDevices;
import vcrelay.rusher.voice.relay.SafeText;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

public class VoiceCommand extends Command {
    public VoiceCommand() {
        super("vc", "Voice chat status and controls");
    }

    private static VoiceClient voice() {
        return VoiceChatPlugin.voice.client();
    }

    private static VoiceConfig config() {
        return VoiceChatPlugin.voice.config();
    }

    @CommandExecutor
    private String status() {
        VoiceClient voice = voice();
        return "relay " + voice.relayHost() + ": " + voice.status().name().toLowerCase(Locale.ROOT).replace('_', ' ')
                + " (voice " + voice.voiceServer() + "), " + voice.talking().size() + " talking";
    }

    // why you can or can't be heard and why each player can or can't be heard; the clock check follows in chat
    @CommandExecutor(subCommand = "debug")
    private String debug() {
        StringBuilder now = new StringBuilder();
        boolean[] answered = {false};
        voice().debug((text, problem) -> {
            synchronized (now) {
                if (!answered[0]) {
                    now.append(now.isEmpty() ? "" : "\n").append(text);
                    return;
                }
            }
            Minecraft mc = Minecraft.getInstance();
            mc.execute(() -> {
                if (mc.player != null) {
                    mc.player.displayClientMessage(Component.literal("[VC] " + text), false);
                }
            });
        });
        synchronized (now) {
            answered[0] = true;
            return now.toString();
        }
    }

    @CommandExecutor(subCommand = "reconnect")
    private String reconnect() {
        voice().reconnect();
        return "reconnecting";
    }

    @CommandExecutor(subCommand = "mute")
    @CommandExecutor.Argument("player")
    private String mute(String player) {
        UUID id = voice().findPlayer(player);
        if (id == null) {
            return player + " not found";
        }
        config().setPlayerVolume(id, 0);
        VoiceChatPlugin.voice.save();
        return "muted " + voice().nameOf(id);
    }

    @CommandExecutor(subCommand = "unmute")
    @CommandExecutor.Argument("player")
    private String unmute(String player) {
        UUID id = voice().findPlayer(player);
        if (id == null) {
            return player + " not found";
        }
        config().setPlayerVolume(id, 1);
        VoiceChatPlugin.voice.save();
        return "unmuted " + voice().nameOf(id);
    }

    @CommandExecutor(subCommand = "volume")
    @CommandExecutor.Argument({"player", "percent"})
    private String volume(String player, String percent) {
        UUID id = voice().findPlayer(player);
        if (id == null) {
            return player + " not found";
        }
        int value;
        try {
            value = Math.max(0, Math.min(200, Integer.parseInt(percent.trim())));
        } catch (NumberFormatException e) {
            return "percent must be 0-200";
        }
        config().setPlayerVolume(id, value / 100.0);
        VoiceChatPlugin.voice.save();
        return voice().nameOf(id) + " volume " + value + "%";
    }

    @CommandExecutor(subCommand = "mics")
    private String mics() {
        return devices("microphone", AudioDevices.microphones());
    }

    @CommandExecutor(subCommand = "speakers")
    private String speakers() {
        return devices("speaker", AudioDevices.speakers());
    }

    @CommandExecutor(subCommand = "mic")
    @CommandExecutor.Argument("index")
    private String mic(String index) {
        return pickDevice(index, AudioDevices.microphones(), VoiceChatPlugin.module.microphone, "microphone");
    }

    @CommandExecutor(subCommand = "speaker")
    @CommandExecutor.Argument("index")
    private String speaker(String index) {
        return pickDevice(index, AudioDevices.speakers(), VoiceChatPlugin.module.speaker, "speaker");
    }

    private static String devices(String kind, List<String> names) {
        if (names.isEmpty()) {
            return "no " + kind + "s found";
        }
        StringBuilder out = new StringBuilder(kind + "s (use .vc " + (kind.equals("microphone") ? "mic" : "speaker") + " <n>|default):");
        for (int i = 0; i < names.size(); i++) {
            out.append("\n ").append(i + 1).append(". ").append(SafeText.clean(names.get(i), 64));
        }
        return out.toString();
    }

    private static String pickDevice(String index, List<String> names, org.rusherhack.core.setting.StringSetting setting, String kind) {
        if (index.trim().equalsIgnoreCase("default")) {
            setting.setValue("");
            return kind + ": system default";
        }
        int n;
        try {
            n = Integer.parseInt(index.trim());
        } catch (NumberFormatException e) {
            return "use .vc " + (kind.equals("microphone") ? "mic" : "speaker") + " <n>|default";
        }
        if (n < 1 || n > names.size()) {
            return "no such " + kind + "; try .vc " + (kind.equals("microphone") ? "mics" : "speakers");
        }
        String name = names.get(n - 1);
        setting.setValue(name);
        return kind + ": " + SafeText.clean(name, 64);
    }
}
