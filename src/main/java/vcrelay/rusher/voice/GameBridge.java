package vcrelay.rusher.voice;

import vcrelay.rusher.voice.audio.ListenerPose;
import vcrelay.rusher.voice.codec.ControlPayload;
import vcrelay.rusher.voice.relay.ProfileKeys;

import java.util.List;
import java.util.UUID;

public interface GameBridge {
    String currentServerHost();

    void joinServer(String serverId) throws Exception;

    String username();

    List<ControlPayload.Seen> visiblePlayers(int cap);

    ListenerPose listenerPose();

    String playerName(UUID id);

    void chat(String text, boolean error);

    void actionBar(String text);

    ProfileKeys profileKeys();
}
