package vcrelay.rusher;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import org.lwjgl.glfw.GLFW;
import org.rusherhack.client.api.bind.key.GLFWKey;
import org.rusherhack.client.api.bind.key.KeyboardKey;
import org.rusherhack.client.api.events.client.EventQuit;
import org.rusherhack.client.api.events.client.EventUpdate;
import org.rusherhack.client.api.events.client.input.EventKeyboard;
import org.rusherhack.client.api.feature.module.ModuleCategory;
import org.rusherhack.client.api.feature.module.ToggleableModule;
import org.rusherhack.client.api.setting.BindSetting;
import org.rusherhack.core.bind.key.IKey;
import org.rusherhack.core.event.subscribe.Subscribe;
import org.rusherhack.core.setting.BooleanSetting;
import org.rusherhack.core.setting.NumberSetting;
import org.rusherhack.core.setting.StringSetting;
import vcrelay.rusher.voice.VoiceClient;
import vcrelay.rusher.voice.VoiceConfig;

public class VoiceChatModule extends ToggleableModule {
    public final BooleanSetting openMic = new BooleanSetting("OpenMic", "Transmit whenever the mic hears you. Off = push to talk.", false);
    public final BindSetting pushToTalk = new BindSetting("PushToTalk", "Hold to talk (push-to-talk mode)", new KeyboardKey(GLFW.GLFW_KEY_V));
    public final NumberSetting<Double> threshold = new NumberSetting<>("Threshold", -45.0, -90.0, 0.0)
            .incremental(1.0)
            .setVisibility(this.openMic::getValue)
            .setDescription("Open mic opens above this level, in dB. Lower = more sensitive.");
    public final BindSetting whisper = new BindSetting("Whisper", "Hold to talk at whisper range (24 blocks), in either mode", new KeyboardKey(GLFW.GLFW_KEY_B));
    public final NumberSetting<Integer> micVolume = new NumberSetting<>("MicVolume", 100, 0, 400).setDescription("Microphone gain, in percent");
    public final NumberSetting<Integer> volume = new NumberSetting<>("Volume", 100, 0, 200).setDescription("Volume of everyone you hear, in percent");
    public final BooleanSetting muted = new BooleanSetting("Muted", "Microphone off (the device is released)", false);
    public final BindSetting muteKey = new BindSetting("MuteKey", "Toggles Muted", new KeyboardKey(GLFW.GLFW_KEY_M));
    public final BooleanSetting deafened = new BooleanSetting("Deafened", "You hear nobody and nobody hears you", false);
    public final BindSetting deafenKey = new BindSetting("DeafenKey", "Toggles Deafened", new KeyboardKey(GLFW.GLFW_KEY_N));
    public final BooleanSetting stereo = new BooleanSetting("Stereo", "Pan voices left/right by where the speaker is. Off = mono, voices only get quieter with distance.", false);
    public final StringSetting microphone = new StringSetting("Microphone", "").setDescription("Input device, empty = system default. Pick one with .vc mics / .vc mic <n>");
    public final StringSetting speaker = new StringSetting("Speaker", "").setDescription("Output device, empty = system default. Pick one with .vc speakers / .vc speaker <n>");
    public final BooleanSetting statusMessages = new BooleanSetting("StatusMessages", "Relay status lines in chat. Errors are always shown.", true);

    private boolean wasConnected;
    private Object lastServer;

    public VoiceChatModule() {
        super("VoiceChat", "Proximity voice chat on 2b2t (2b2tvc.fun relay)", ModuleCategory.getOrRegister("Voice"));
        this.registerSettings(openMic, pushToTalk, threshold, whisper, micVolume, volume,
                muted, muteKey, deafened, deafenKey, stereo, microphone, speaker, statusMessages);
    }

    private static VoiceClient voice() {
        return VoiceChatPlugin.voice.client();
    }

    @Override
    public void onEnable() {
        syncSettings();
        if (mc.getConnection() != null) {
            voice().onSessionStart();
            wasConnected = true;
            lastServer = mc.getCurrentServer();
        }
        voice().setActive(true);
    }

    @Override
    public void onDisable() {
        VoiceClient client = voice();
        client.setPushToTalk(false);
        client.setWhisperKey(false);
        client.setActive(false);
        wasConnected = false;
        lastServer = null;
    }

    @Subscribe
    public void onUpdate(EventUpdate event) {
        VoiceClient client = voice();

        boolean connected = mc.getConnection() != null;
        if (connected && !wasConnected) {
            client.onSessionStart();
            lastServer = null;
        } else if (!connected && wasConnected) {
            client.onDisconnect();
            lastServer = null;
        }
        wasConnected = connected;
        if (connected) {
            Object server = mc.getCurrentServer();
            if (server != lastServer) {
                lastServer = server;
                client.onJoin();
            }
        }

        syncSettings();

        boolean free = mc.screen == null && mc.player != null;
        client.setPushToTalk(free && !openMic.getValue() && isDown(pushToTalk.getValue()));
        client.setWhisperKey(free && isDown(whisper.getValue()));

        if (client.active()) {
            client.onTick();
        }
    }

    @Subscribe
    public void onKey(EventKeyboard event) {
        if (mc.screen != null || event.getAction() != GLFW.GLFW_PRESS) {
            return;
        }
        VoiceClient client = voice();
        if (matches(muteKey.getValue(), event.getKey())) {
            muted.setValue(!muted.getValue());
            client.setMuted(muted.getValue());
            actionBar(muted.getValue() ? "microphone muted" : "microphone on", muted.getValue());
        }
        if (matches(deafenKey.getValue(), event.getKey())) {
            deafened.setValue(!deafened.getValue());
            client.setDeafened(deafened.getValue());
            actionBar(deafened.getValue() ? "deafened" : "undeafened", deafened.getValue());
        }
    }

    @Subscribe
    public void onQuit(EventQuit event) {
        voice().shutdown();
    }

    private void syncSettings() {
        VoiceConfig config = VoiceChatPlugin.voice.config();
        VoiceClient client = voice();
        config.activation = openMic.getValue() ? VoiceConfig.Activation.VOICE : VoiceConfig.Activation.PTT;
        config.vadThresholdDb = threshold.getValue();
        config.micGain = micVolume.getValue() / 100.0;
        config.volume = volume.getValue() / 100.0;
        config.directional = stereo.getValue();
        config.statusMessages = statusMessages.getValue();

        String mic = microphone.getValue().trim();
        String out = speaker.getValue().trim();
        if (!mic.equals(config.micDevice) || !out.equals(config.speakerDevice)) {
            config.micDevice = mic;
            config.speakerDevice = out;
            client.restartAudio();
        }
        client.setMuted(muted.getValue());
        client.setDeafened(deafened.getValue());
    }

    private void actionBar(String text, boolean off) {
        if (mc.player == null) {
            return;
        }
        mc.player.displayClientMessage(Component.empty()
                .append(Component.literal("VC ").withStyle(ChatFormatting.AQUA))
                .append(Component.literal(text).withStyle(off ? ChatFormatting.RED : ChatFormatting.GREEN)), true);
    }

    private static boolean isDown(IKey key) {
        return key != null && key.isKeyDown();
    }

    private static boolean matches(IKey key, int keyCode) {
        return key instanceof GLFWKey glfw && glfw.getKeyCode() == keyCode;
    }
}
