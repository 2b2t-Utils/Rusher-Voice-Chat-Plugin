package vcrelay.rusher.voice.net;

import vcrelay.rusher.voice.VcLog;
import vcrelay.rusher.voice.codec.CodecException;
import vcrelay.rusher.voice.codec.ControlPayload;
import vcrelay.rusher.voice.codec.Secret;
import vcrelay.rusher.voice.codec.VoiceFrame;
import vcrelay.rusher.voice.codec.VoicePacket;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public final class VoiceConnection {
    public interface Listener {
        void onConnected(VoiceConnection connection);

        void onAudio(VoiceConnection connection, VoicePacket packet);

        void onClosed(VoiceConnection connection, String reason, boolean retry);
    }

    public enum Phase { AUTHENTICATING, CHECKING, CONNECTED, CLOSED }

    private static final long RESEND_MS = 500;
    private static final long HANDSHAKE_TIMEOUT_MS = 15_000;
    static final double INBOUND_PER_SECOND = 3500;
    static final double INBOUND_BURST = 7000;

    private final InetSocketAddress server;
    private final UUID player;
    private final Secret secret;
    private final long keepAliveMs;
    private final Listener listener;
    private final DatagramSocket socket;
    private final ScheduledExecutorService timer;

    private volatile Phase phase = Phase.AUTHENTICATING;
    private volatile long phaseStarted;
    private volatile long lastKeepAlive;
    private double tokens = INBOUND_BURST; // receive thread only
    private long lastRefill = System.nanoTime();
    private volatile long dropped;  // over the rate limit, never decrypted
    private volatile long rejected;

    public VoiceConnection(InetSocketAddress server, ControlPayload.SecretInfo info, Listener listener) throws SocketException {
        if (server.isUnresolved()) {
            throw new SocketException("can't resolve voice host " + server.getHostString());
        }
        this.server = server;
        this.player = info.player();
        this.secret = info.secret();
        this.keepAliveMs = Math.max(250, info.keepAlive());
        this.listener = listener;
        this.socket = new DatagramSocket();
        try {
            this.socket.connect(server); // only accept datagrams from the relay
        } catch (SocketException | RuntimeException e) {
            socket.close();
            throw e;
        }
        this.timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "2b2tVC voice voice timer");
            t.setDaemon(true);
            return t;
        });
    }

    public void start() {
        phaseStarted = System.currentTimeMillis();
        Thread receiver = new Thread(this::receiveLoop, "2b2tVC voice voice receiver");
        receiver.setDaemon(true);
        receiver.start();
        timer.scheduleAtFixedRate(this::tick, 0, RESEND_MS, TimeUnit.MILLISECONDS);
    }

    public Phase phase() {
        return phase;
    }

    public InetSocketAddress server() {
        return server;
    }

    public void sendMic(byte[] opus, long sequence, boolean whispering) {
        if (phase == Phase.CONNECTED) {
            send(new VoicePacket.Mic(opus, sequence, whispering));
        }
    }

    public void close() {
        shutdown(null, false);
    }

    private void tick() {
        long now = System.currentTimeMillis();
        switch (phase) {
            case AUTHENTICATING -> {
                if (now - phaseStarted > HANDSHAKE_TIMEOUT_MS) {
                    shutdown("no answer from the voice relay at " + server.getHostString() + ":" + server.getPort()
                            + " over UDP (blocked by a firewall?)", true);
                } else {
                    send(new VoicePacket.Authenticate(player, secret));
                }
            }
            case CHECKING -> {
                if (now - phaseStarted > HANDSHAKE_TIMEOUT_MS) {
                    shutdown("voice relay accepted the login but the connection check never finished", true);
                } else {
                    send(new VoicePacket.ConnectionCheck());
                }
            }
            case CONNECTED -> {
                if (now - lastKeepAlive > keepAliveMs * 10) {
                    shutdown("voice relay stopped responding", true);
                }
            }
            case CLOSED -> {
            }
        }
    }

    private void receiveLoop() {
        byte[] buf = new byte[4096];
        DatagramPacket packet = new DatagramPacket(buf, buf.length);
        while (phase != Phase.CLOSED) {
            try {
                packet.setLength(buf.length);
                socket.receive(packet);
            } catch (IOException e) {
                if (phase != Phase.CLOSED) {
                    shutdown("voice socket error: " + e.getMessage(), true);
                }
                return;
            }
            if (!allowInbound()) {
                dropped++;
                continue;
            }
            VoicePacket decoded;
            try {
                decoded = VoiceFrame.decodeClientBound(secret, packet.getData(), packet.getOffset(), packet.getLength());
            } catch (CodecException e) {
                rejected++;
                continue; // not for us / tampered / garbage
            }
            handle(decoded);
        }
    }

    private void handle(VoicePacket packet) {
        long now = System.currentTimeMillis();
        switch (packet) {
            case VoicePacket.AuthenticateAck ignored -> {
                if (phase == Phase.AUTHENTICATING) {
                    phase = Phase.CHECKING;
                    phaseStarted = now;
                    send(new VoicePacket.ConnectionCheck());
                }
            }
            case VoicePacket.ConnectionCheckAck ignored -> {
                if (phase == Phase.CHECKING) {
                    lastKeepAlive = now;
                    phase = Phase.CONNECTED;
                    listener.onConnected(this);
                }
            }
            case VoicePacket.KeepAlive keepAlive -> {
                lastKeepAlive = now;
                send(keepAlive);
            }
            case VoicePacket.Ping ping -> send(ping);
            case VoicePacket.PlayerSound ignored -> deliver(packet);
            case VoicePacket.GroupSound ignored -> deliver(packet);
            case VoicePacket.LocationSound ignored -> deliver(packet);
            default -> {
            }
        }
    }

    private boolean allowInbound() {
        long now = System.nanoTime();
        tokens = Math.min(INBOUND_BURST, tokens + (now - lastRefill) * INBOUND_PER_SECOND / 1e9);
        lastRefill = now;
        if (tokens >= 1) {
            tokens -= 1;
            return true;
        }
        return false;
    }

    public long droppedDatagrams() {
        return dropped;
    }

    public long rejectedDatagrams() {
        return rejected;
    }

    private void deliver(VoicePacket packet) {
        if (phase == Phase.CONNECTED) {
            listener.onAudio(this, packet);
        }
    }

    private void send(VoicePacket packet) {
        try {
            byte[] datagram = VoiceFrame.encodeServerBound(player, secret, packet);
            socket.send(new DatagramPacket(datagram, datagram.length));
        } catch (IOException | CodecException e) {
            VcLog.LOG.debug("voice send failed", e);
        }
    }

    private void shutdown(String reason, boolean retry) {
        synchronized (this) {
            if (phase == Phase.CLOSED) {
                return;
            }
            phase = Phase.CLOSED;
        }
        timer.shutdownNow();
        socket.close();
        if (reason != null) {
            listener.onClosed(this, reason, retry);
        }
    }
}
