package vcrelay.rusher;

import org.rusherhack.client.api.RusherHackAPI;
import org.rusherhack.client.api.plugin.Plugin;
import vcrelay.rusher.voice.VoiceManager;

public class VoiceChatPlugin extends Plugin {
    public static VoiceManager voice;
    public static VoiceChatModule module;

    @Override
    public void onLoad() {
        this.getLogger().info("2b2tVC loaded");

        voice = new VoiceManager();

        module = new VoiceChatModule();
        RusherHackAPI.getModuleManager().registerFeature(module);
        RusherHackAPI.getHudManager().registerFeature(new VoiceHud());
        RusherHackAPI.getCommandManager().registerFeature(new VoiceCommand());
    }

    @Override
    public void onUnload() {
        if (voice != null) {
            voice.client().shutdown();
        }
        this.getLogger().info("2b2tVC unloaded");
    }
}
