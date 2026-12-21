package vcrelay.rusher.voice;

import vcrelay.rusher.voice.audio.ListenerPose;
import vcrelay.rusher.voice.audio.MicCapture;
import vcrelay.rusher.voice.audio.Playback;
import vcrelay.rusher.voice.net.VoiceConnection;
import vcrelay.rusher.voice.codec.Buf;
import vcrelay.rusher.voice.codec.CodecException;
import vcrelay.rusher.voice.codec.ControlPayload;
import vcrelay.rusher.voice.codec.PlayerState;
import vcrelay.rusher.voice.codec.ServerName;
import vcrelay.rusher.voice.codec.SvcConstants;
import vcrelay.rusher.voice.codec.VoicePacket;
import vcrelay.rusher.voice.relay.RelayLink;
import vcrelay.rusher.voice.relay.SafeText;
import vcrelay.rusher.voice.relay.ServerMatcher;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

public final class VoiceClient {
    public enum Status { OFF, CONNECTING, JOINING_VOICE, CONNECTED, OFFLINE }

    public static final URI RELAY_URL = URI.create("wss://2b2tvc.fun/v1/control");
    public static final ServerMatcher SERVERS = ServerMatcher.parse("2b2t.org, *.2b2t.org");

    private static final int VISIBILITY_INTERVAL_TICKS = 10; // 2x per second, like the shim
    private static final int MAX_VISIBLE = 256;
    private static final long[] RETRY_DELAYS_MS = {3_000, 10_000, 30_000, 60_000};
    private static final long KEYS_STALE_NANOS = 500_000_000L; // a key held when the game froze isn't trusted
    private static final long SECRET_TIMEOUT_NANOS = 15_000_000_000L;
    private static final long MIC_RETRY_NANOS = 3_000_000_000L;

    private final VoiceConfig config;
    private final GameBridge game;
    private final String clientVersion;
    private final Playback playback;
    private final ScheduledExecutorService scheduler;
    private final Map<UUID, PlayerState> states = new ConcurrentHashMap<>();

    private volatile RelayLink link;      // written under this; read anywhere
    private ScheduledFuture<?> retryTask; // guarded by this
    private int retries;                  // guarded by this
    private volatile boolean inSession;
    private volatile VoiceConnection udp;
    private volatile ControlPayload.SecretInfo secretInfo;
    private volatile MicCapture mic;
    private volatile String voiceProblem;
    private volatile boolean voiceStopped;
    private int voiceAttempts;            // guarded by this
    private volatile boolean pushToTalk;
    private volatile boolean whisperKey;
    private volatile long keysAt;
    private volatile long secretAskedAt; // 0 = not waiting for a voice key
    private long nextMicRestart;
    private volatile boolean active;
    private volatile String fatalServer;
    private int ticks;

    public VoiceClient(VoiceConfig config, GameBridge game, String clientVersion) {
        this.config = config;
        this.game = game;
        this.clientVersion = clientVersion;
        this.playback = new Playback(config);
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "2b2tVC voice scheduler");
            t.setDaemon(true);
            return t;
        });
        VcLog.LOG.info("{} voice ready: relay {}, servers {}", clientVersion, relayHost(), SERVERS);
    }

    public VoiceConfig config() {
        return config;
    }

    public void setActive(boolean on) {
        if (active == on) {
            return;
        }
        active = on;
        if (on) {
            onJoin(); // already on a server: start the link now
            return;
        }
        synchronized (this) {
            if (link != null && link.stoppedFatally()) {
                fatalServer = link.mcServer();
            }
            stopLinkLocked();
            cancelRetryLocked();
            retries = 0;
        }
        stopVoice();
        states.clear();
        voiceProblem = null;
        voiceStopped = false;
    }

    public boolean active() {
        return active;
    }

    public void onSessionStart() {
        inSession = true;
    }

    public void onJoin() {
        RelayLink current = ensureLink();
        if (current != null && current.state() == RelayLink.State.AUTHED) {
            requestSecret(current);
        }
    }

    public void onDisconnect() {
        inSession = false;
        synchronized (this) {
            stopLinkLocked();
            cancelRetryLocked();
            retries = 0;
        }
        stopVoice();
        states.clear();
        voiceProblem = null;
        voiceStopped = false;
        fatalServer = null;
    }

    public void onTick() {
        RelayLink current = currentLink();
        if (udp != null && !authed(current)) {
            stopVoice();
        }
        long asked = secretAskedAt;
        if (asked != 0 && System.nanoTime() - asked > SECRET_TIMEOUT_NANOS && udp == null && authed(current)) {
            secretAskedAt = 0;
            fail("the voice relay didn't send a voice key", true);
        }
        MicCapture m = mic;
        if (m != null && m.finished()) {
            applyMicState();
        }
        if (current == null) {
            return;
        }
        if (udp != null) {
            ListenerPose pose = game.listenerPose();
            if (pose != null) {
                playback.setPose(pose);
            }
        }
        if (current.state() == RelayLink.State.AUTHED && ++ticks % VISIBILITY_INTERVAL_TICKS == 0
                && status() == Status.CONNECTED && !config.disabled) {
            List<ControlPayload.Seen> seen = game.visiblePlayers(MAX_VISIBLE);
            if (seen != null) {
                current.sendVisible(seen);
            }
        }
    }

    public void shutdown() {
        onDisconnect();
        scheduler.shutdownNow();
    }

    public void setPushToTalk(boolean down) {
        pushToTalk = down;
        keysAt = System.nanoTime();
    }

    public void setWhisperKey(boolean down) {
        whisperKey = down;
        keysAt = System.nanoTime();
    }

    public void setMuted(boolean muted) {
        if (config.muted == muted) {
            return;
        }
        config.muted = muted;
        applyMicState();
    }

    public void setDeafened(boolean deafened) {
        if (config.disabled == deafened) {
            return;
        }
        config.disabled = deafened;
        if (deafened) {
            playback.clear();
        }
        applyMicState();
        sendState();
    }

    public void reconnect() {
        RelayLink current = currentLink();
        if (current != null && current.stoppedFatally()) {
            stopVoice();
            game.chat("voice stays off after that relay problem; rejoin the server to try again", true);
            return;
        }
        if (current != null && current.state() == RelayLink.State.AUTHED) {
            synchronized (this) {
                retries = 0;
                cancelRetryLocked();
            }
            requestSecret(current);
        } else {
            synchronized (this) {
                stopLinkLocked();
            }
            stopVoice();
            ensureLink();
        }
    }

    public synchronized void restartAudio() {
        VoiceConnection c = udp;
        if (c != null && c.phase() == VoiceConnection.Phase.CONNECTED) {
            stopMic();
            applyMicState();
            playback.stop();
            playback.start();
        }
    }

    public Status status() {
        RelayLink current = currentLink();
        if (current == null) {
            return active && inSession && fatalServer != null ? Status.OFFLINE : Status.OFF;
        }
        return switch (current.state()) {
            case STOPPED -> Status.OFFLINE;
            case AUTHED -> {
                VoiceConnection c = udp;
                if (c != null && c.phase() == VoiceConnection.Phase.CONNECTED) {
                    yield Status.CONNECTED;
                }
                yield voiceStopped ? Status.OFFLINE : Status.JOINING_VOICE;
            }
            default -> Status.CONNECTING;
        };
    }

    public boolean transmitting() {
        MicCapture m = mic;
        return m != null && m.transmitting();
    }

    public boolean whispering() {
        MicCapture m = mic;
        return m != null && m.whispering();
    }

    public float micLevelDb() {
        MicCapture m = mic;
        return m == null ? -127f : m.levelDb();
    }

    public boolean micRunning() {
        return mic != null;
    }

    public String problem() {
        MicCapture m = mic;
        if (m != null && m.error() != null) {
            return m.error();
        }
        String speaker = playback.error();
        return speaker != null ? speaker : voiceProblem;
    }

    public List<Playback.Talker> talking() {
        return playback.talking();
    }

    public String nameOf(UUID id) {
        String name = game.playerName(id);
        if (name != null) {
            return SafeText.clean(name, 32);
        }
        PlayerState state = states.get(id);
        return state != null ? state.name() : id.toString().substring(0, 8);
    }

    // .vc debug: the whole readout through `out`, which also gets the clock check a moment later, from another thread
    public void debug(BiConsumer<String, Boolean> out) {
        RelayLink l = link;
        if (l == null) {
            out.accept("not connected to a voice relay right now (voice only runs on 2b2t)", true);
            return;
        }
        l.debug(this::nameOf, out);
    }

    public UUID findPlayer(String name) {
        ListenerPose pose = game.listenerPose();
        if (pose != null) {
            for (UUID id : pose.heads().keySet()) {
                String loaded = game.playerName(id);
                if (loaded != null && loaded.equalsIgnoreCase(name)) {
                    return id;
                }
            }
        }
        for (PlayerState state : states.values()) {
            if (state.name().equalsIgnoreCase(name)) {
                return state.uuid();
            }
        }
        return null;
    }

    public String relayHost() {
        return RELAY_URL.getHost();
    }

    public String voiceServer() {
        VoiceConnection c = udp;
        return c == null ? "-" : c.server().getHostString() + ":" + c.server().getPort();
    }

    private RelayLink currentLink() {
        return link;
    }

    private static boolean authed(RelayLink l) {
        return l != null && l.state() == RelayLink.State.AUTHED;
    }

    private synchronized RelayLink ensureLink() {
        if (!inSession || !active) {
            return null;
        }
        String host = game.currentServerHost();
        if (host == null || !SERVERS.matches(host)) {
            stopLinkLocked();
            return null;
        }
        String server = ServerName.normalize(host);
        if (server.equals(fatalServer)) {
            return null;
        }
        if (link != null && link.mcServer().equals(server)
                && (link.state() != RelayLink.State.STOPPED || link.stoppedFatally())) {
            return link;
        }
        stopLinkLocked();
        VcLog.LOG.info("voice for {} through {}", server, relayHost());
        LinkCallbacks callbacks = new LinkCallbacks();
        link = new RelayLink(RELAY_URL, server, clientVersion, callbacks, game.profileKeys());
        callbacks.owner = link;
        link.start();
        return link;
    }

    private void stopLinkLocked() {
        if (link != null) {
            link.close();
            link = null;
        }
    }

    private void cancelRetryLocked() {
        if (retryTask != null) {
            retryTask.cancel(false);
            retryTask = null;
        }
    }

    private void requestSecret(RelayLink owner) {
        stopVoice();
        voiceStopped = false;
        owner.sendVoicechat(ControlPayload.RequestSecret.CHANNEL,
                ControlPayload.encodeBody(new ControlPayload.RequestSecret(SvcConstants.COMPATIBILITY_VERSION)));
        secretAskedAt = System.nanoTime() | 1;
    }

    private void sendState() {
        RelayLink current = currentLink();
        if (current != null && current.state() == RelayLink.State.AUTHED) {
            current.sendVoicechat(ControlPayload.UpdateState.CHANNEL,
                    ControlPayload.encodeBody(new ControlPayload.UpdateState(config.disabled)));
        }
    }

    private synchronized void scheduleRetry() {
        RelayLink owner = link;
        if (owner == null) {
            return;
        }
        long delay = RETRY_DELAYS_MS[Math.min(retries, RETRY_DELAYS_MS.length - 1)];
        retries++;
        cancelRetryLocked();
        retryTask = scheduler.schedule(() -> {
            if (currentLink() == owner && owner.state() == RelayLink.State.AUTHED) {
                requestSecret(owner);
            }
        }, delay, TimeUnit.MILLISECONDS);
    }

    private final class LinkCallbacks implements RelayLink.Listener {
        volatile RelayLink owner;

        private boolean current() {
            RelayLink o = owner;
            return o != null && o == currentLink();
        }

        @Override
        public void joinServer(String serverId) throws Exception {
            game.joinServer(serverId);
        }

        @Override
        public String username() {
            return game.username();
        }

        @Override
        public void onVoicechat(String channel, byte[] body) {
            if (!current()) {
                return;
            }
            ControlPayload payload;
            try {
                payload = ControlPayload.decodeBody(channel, Buf.wrap(body));
            } catch (CodecException e) {
                VcLog.LOG.debug("ignoring undecodable {}", channel, e);
                return;
            }
            switch (payload) {
                case ControlPayload.SecretInfo info -> startVoice(owner, info);
                case ControlPayload.State s -> states.put(s.state().uuid(), s.state());
                case ControlPayload.States s -> {
                    states.clear();
                    s.states().forEach(p -> states.put(p.uuid(), p));
                }
                case ControlPayload.RemoveState r -> states.remove(r.player());
                default -> {
                }
            }
        }

        @Override
        public void onAuthenticated(UUID player, String name, boolean reconnect) {
            if (current()) {
                synchronized (VoiceClient.this) {
                    retries = 0;
                }
                states.clear();
                requestSecret(owner);
            }
        }

        @Override
        public void onStatus(String message, boolean error) {
            if (current()) {
                game.chat(message.replace("vcrelay shim", "2b2tVC"), error);
            }
        }
    }

    private void startVoice(RelayLink owner, ControlPayload.SecretInfo info) {
        secretAskedAt = 0;
        stopVoice();
        int attempt;
        synchronized (this) {
            attempt = ++voiceAttempts;
        }
        Thread.ofVirtual().name("2b2tVC voice address").start(() -> openVoice(owner, info, attempt));
    }

    private void openVoice(RelayLink owner, ControlPayload.SecretInfo info, int attempt) {
        InetSocketAddress address;
        try {
            address = voiceAddress(info.voiceHost(), info.serverPort(), relayHost());
        } catch (URISyntaxException | IllegalArgumentException e) {
            fail("the voice relay sent a bad voice address (" + SafeText.clean(info.voiceHost(), 64) + ")", false);
            return;
        }
        String problem = null;
        synchronized (this) {
            if (attempt != voiceAttempts) {
                return;
            }
            if (!inSession || owner != link || !authed(owner)) {
                return;
            }
            try {
                VoiceConnection connection = new VoiceConnection(address, info, udpCallbacks);
                VoiceConnection previous = udp;
                secretInfo = info;
                udp = connection;
                if (previous != null) {
                    previous.close(); // a second secret raced the first: don't leave its socket running
                }
                voiceProblem = null;
                connection.start();
            } catch (SocketException e) {
                problem = "can't open the voice connection: " + e.getMessage();
            }
        }
        if (problem != null) {
            fail(problem, true);
        }
    }

    private synchronized void stopVoice() {
        VoiceConnection c = udp;
        udp = null;
        if (c != null) {
            c.close();
        }
        stopMic();
        playback.stop();
    }

    private void fail(String reason, boolean retry) {
        boolean first;
        synchronized (this) {
            first = retries == 0;
        }
        voiceProblem = reason;
        if (!retry) {
            voiceStopped = true;
        }
        if (first) {
            game.chat(reason, true);
        }
        if (retry) {
            scheduleRetry();
        }
    }

    private void startMic() {
        ControlPayload.SecretInfo info = secretInfo;
        if (info == null) {
            return;
        }
        MicCapture capture = new MicCapture(config,
                new MicCapture.Controls() {
                    @Override
                    public boolean pushToTalk() {
                        return pushToTalk && keysFresh();
                    }

                    @Override
                    public boolean whisper() {
                        return whisperKey && keysFresh();
                    }

                    @Override
                    public boolean muted() {
                        return config.muted || config.disabled;
                    }
                },
                (opus, sequence, whisper) -> {
                    VoiceConnection c = udp;
                    RelayLink l = link;
                    if (c != null && inSession && authed(l)) {
                        byte[] sealed = l.e2e().seal(sequence, whisper, opus); // only ever leaves end-to-end sealed
                        if (sealed != null) {
                            c.sendMic(sealed, sequence, whisper);
                        }
                    }
                },
                info.codec(), info.mtuSize());
        mic = capture;
        capture.start();
    }

    private boolean keysFresh() {
        return System.nanoTime() - keysAt < KEYS_STALE_NANOS;
    }

    private synchronized void applyMicState() {
        VoiceConnection c = udp;
        boolean wanted = inSession && authed(link) && c != null && c.phase() == VoiceConnection.Phase.CONNECTED
                && !config.muted && !config.disabled;
        if (wanted && mic != null && mic.finished() && System.nanoTime() - nextMicRestart >= 0) {
            stopMic(); // the device went away or failed: try again, at most every few seconds
            nextMicRestart = System.nanoTime() + MIC_RETRY_NANOS;
        }
        if (wanted && mic == null) {
            startMic();
        } else if (!wanted && mic != null) {
            stopMic();
        }
    }

    public long decodedFrames() {
        return playback.decodedFrames();
    }

    private synchronized void stopMic() {
        MicCapture m = mic;
        mic = null;
        if (m != null) {
            m.stop();
        }
    }

    private final VoiceConnection.Listener udpCallbacks = new VoiceConnection.Listener() {
        @Override
        public void onConnected(VoiceConnection connection) {
            if (connection != udp) {
                return;
            }
            synchronized (VoiceClient.this) {
                retries = 0;
            }
            voiceProblem = null;
            applyMicState();
            playback.start();
            sendState();
        }

        @Override
        public void onAudio(VoiceConnection connection, VoicePacket packet) {
            if (connection != udp || config.disabled || !authed(link)) {
                return;
            }
            RelayLink l = link;
            if (l != null && packet instanceof VoicePacket.PlayerSound sound) {
                byte[] opus = l.e2e().open(sound.sender(), sound.sequence(), sound.whispering(), sound.opus());
                if (opus != null) {
                    playback.push(new VoicePacket.PlayerSound(sound.channelId(), sound.sender(), opus, sound.sequence(),
                            sound.distance(), sound.whispering(), sound.category()));
                }
            }
        }

        @Override
        public void onClosed(VoiceConnection connection, String reason, boolean retry) {
            synchronized (VoiceClient.this) {
                if (connection != udp) {
                    return;
                }
                udp = null;
                stopMic();
                playback.stop();
            }
            fail(reason, retry);
        }
    };

    static InetSocketAddress voiceAddress(String voiceHost, int defaultPort, String relayHost) throws URISyntaxException {
        String raw = voiceHost == null ? "" : voiceHost.trim();
        if (raw.isEmpty() || raw.chars().allMatch(Character::isDigit)) {
            throw new IllegalArgumentException("no voice host");
        }
        URI uri = new URI("voicechat://" + raw);
        if (uri.getHost() == null) {
            throw new URISyntaxException(raw, "no host");
        }
        InetSocketAddress address = new InetSocketAddress(uri.getHost(), uri.getPort() == -1 ? defaultPort : uri.getPort());
        InetAddress resolved = address.getAddress();
        if (resolved != null && isLocal(resolved) && !hostIsLocal(relayHost)) {
            throw new IllegalArgumentException("private network address");
        }
        return address;
    }

    static boolean isLocal(InetAddress a) {
        byte[] b = a.getAddress();
        boolean v4 = b.length == 4;
        return a.isLoopbackAddress() || a.isSiteLocalAddress() || a.isLinkLocalAddress() || a.isAnyLocalAddress()
                || a.isMulticastAddress()
                || (a instanceof Inet6Address && (b[0] & 0xfe) == 0xfc) // fc00::/7 unique local
                || (v4 && (b[0] & 0xff) == 100 && (b[1] & 0xc0) == 64) // 100.64.0.0/10 carrier-grade NAT
                || (v4 && b[0] == 0) // 0.0.0.0/8
                || (v4 && (b[0] & b[1] & b[2] & b[3] & 0xff) == 0xff); // broadcast
    }

    static boolean hostIsLocal(String host) {
        if (host == null) {
            return false;
        }
        String h = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        if (h.equalsIgnoreCase("localhost")) {
            return true;
        }
        if (!h.matches("[0-9.]+") && !h.contains(":")) {
            return false; // a name, not an address
        }
        try {
            return isLocal(InetAddress.getByName(h)); // a literal: parsed, not resolved
        } catch (java.net.UnknownHostException e) {
            return false;
        }
    }
}
