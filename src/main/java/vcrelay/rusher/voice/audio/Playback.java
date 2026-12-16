package vcrelay.rusher.voice.audio;

import vcrelay.rusher.voice.VoiceConfig;
import vcrelay.rusher.voice.VcLog;
import io.github.jaredmdobson.concentus.OpusDecoder;
import io.github.jaredmdobson.concentus.OpusException;
import vcrelay.rusher.voice.codec.SvcConstants;
import vcrelay.rusher.voice.codec.VoicePacket;

import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.SourceDataLine;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class Playback {
    private static final int FRAME = AudioDevices.FRAME;
    private static final int JITTER_FRAMES = 3;
    static final int MAX_STREAMS = 64;
    private static final float[] SILENT = {0f, 0f};
    static final float CEILING = 16384f;
    private static final float KNEE = CEILING / 2;
    static final float RMS_TARGET = 6500f;
    private static final int MAX_DECODE_FAILURES = 50;
    private static final long MAX_SEQUENCE = Long.MAX_VALUE / 2;

    private enum Kind { ENTITY, LOCATION, STATIC }

    public record Talker(UUID id, boolean whisper) {
    }

    private final VoiceConfig config;
    private final Map<UUID, Stream> streams = new ConcurrentHashMap<>();
    private volatile ListenerPose pose;
    private volatile SourceDataLine line;
    private volatile String error;
    private final java.util.concurrent.atomic.AtomicLong decoded = new java.util.concurrent.atomic.AtomicLong();
    private boolean running;  // guarded by this
    private int generation;   // guarded by this

    public Playback(VoiceConfig config) {
        this.config = config;
    }

    public synchronized void start() {
        if (running) {
            return;
        }
        running = true;
        error = null;
        int gen = ++generation;
        Thread thread = new Thread(() -> run(gen), "2b2tVC voice playback");
        thread.setDaemon(true);
        thread.start();
    }

    public synchronized void stop() {
        running = false;
        generation++;
        SourceDataLine l = line;
        if (l != null) {
            l.stop();
            l.close();
        }
        streams.clear();
    }

    public void setPose(ListenerPose pose) {
        this.pose = pose;
    }

    public void clear() {
        streams.clear();
    }

    public String error() {
        return error;
    }

    public long decodedFrames() {
        return decoded.get();
    }

    public List<Talker> talking() {
        long now = System.currentTimeMillis();
        List<Talker> out = new ArrayList<>();
        List<UUID> seen = new ArrayList<>();
        for (Stream s : streams.values()) {
            if (s.heard(now) && !seen.contains(s.sender)) {
                seen.add(s.sender);
                out.add(new Talker(s.sender, s.whisper));
            }
        }
        return out;
    }

    public void push(VoicePacket packet) {
        long now = System.currentTimeMillis();
        if (packet instanceof VoicePacket.PlayerSound p && (p.sequence() < 0 || p.sequence() > MAX_SEQUENCE)) {
            return;
        }
        switch (packet) {
            case VoicePacket.PlayerSound p -> {
                Stream s = stream(p.channelId(), p.sender());
                if (s != null) {
                    s.push(now, p.sequence(), p.opus(), Kind.ENTITY, p.distance(), null, p.whispering());
                }
            }
            case VoicePacket.LocationSound p -> {
                Stream s = stream(p.channelId(), p.sender());
                if (s != null) {
                    s.push(now, p.sequence(), p.opus(), Kind.LOCATION, p.distance(), new double[]{p.x(), p.y(), p.z()}, false);
                }
            }
            case VoicePacket.GroupSound p -> {
                Stream s = stream(p.channelId(), p.sender());
                if (s != null) {
                    s.push(now, p.sequence(), p.opus(), Kind.STATIC, 0f, null, false);
                }
            }
            default -> {
            }
        }
    }

    private synchronized boolean alive(int gen) {
        return running && gen == generation;
    }

    private Stream stream(UUID channel, UUID sender) {
        Stream existing = streams.get(channel);
        if (existing != null) {
            return existing;
        }
        if (streams.size() >= MAX_STREAMS) {
            return null;
        }
        return streams.computeIfAbsent(channel, k -> new Stream(sender));
    }

    public int streamCount() {
        return streams.size();
    }

    private void run(int gen) {
        SourceDataLine l;
        try {
            l = AudioDevices.openSpeaker(config.speakerDevice);
        } catch (LineUnavailableException | IllegalArgumentException | SecurityException e) {
            error = "no speaker (" + e.getMessage() + ")";
            VcLog.LOG.warn("Could not open the speaker", e);
            return;
        }
        line = l;
        if (!alive(gen)) {
            l.close();
            return;
        }
        float[] left = new float[FRAME];
        float[] right = new float[FRAME];
        byte[] out = new byte[FRAME * 4];
        l.start();
        try {
            while (alive(gen)) {
                Arrays.fill(left, 0f);
                Arrays.fill(right, 0f);
                mix(left, right);
                for (int i = 0; i < FRAME; i++) {
                    int lv = Math.round(limit(left[i]));
                    int rv = Math.round(limit(right[i]));
                    out[4 * i] = (byte) lv;
                    out[4 * i + 1] = (byte) (lv >> 8);
                    out[4 * i + 2] = (byte) rv;
                    out[4 * i + 3] = (byte) (rv >> 8);
                }
                l.write(out, 0, out.length);
            }
        } catch (RuntimeException | AssertionError e) {
            if (alive(gen)) {
                error = "speaker stopped (" + e.getMessage() + ")";
                VcLog.LOG.warn("Playback thread died", e);
            }
        } finally {
            l.close();
            synchronized (this) {
                if (gen == generation) {
                    running = false; // a later start() can bring the mixer back
                }
            }
        }
    }

    private void mix(float[] left, float[] right) {
        long now = System.currentTimeMillis();
        ListenerPose p = pose;
        float master = (float) config.volume;
        boolean deaf = config.disabled;
        for (Iterator<Stream> it = streams.values().iterator(); it.hasNext(); ) {
            Stream s = it.next();
            if (s.dead(now) || s.broken()) {
                it.remove();
                continue;
            }
            short[] pcm = s.next(now);
            if (pcm == null) {
                continue;
            }
            decoded.incrementAndGet();
            if (deaf) {
                continue;
            }
            float[] gains;
            if (s.kind == Kind.STATIC) {
                gains = new float[]{1f, 1f};
            } else {
                double[] source = s.kind == Kind.ENTITY ? (p == null ? null : p.heads().get(s.sender)) : s.location;
                if (source == null || p == null) {
                    continue; // speaker not loaded on our client
                }
                gains = spatial(p, source, s.range, config.directional);
            }
            float player = config.playerVolume(s.sender) * s.agc;
            float gl = gains[0] * master * player;
            float gr = gains[1] * master * player;
            if (gl <= 0f && gr <= 0f) {
                continue; // out of range, or muted
            }
            s.heardAt = now;
            for (int i = 0; i < FRAME; i++) {
                left[i] += pcm[i] * gl;
                right[i] += pcm[i] * gr;
            }
        }
    }

    static float[] spatial(ListenerPose p, double[] src, float range, boolean directional) {
        double r = range > 0 ? range : SvcConstants.DEFAULT_VOICE_DISTANCE;
        double dx = src[0] - p.x();
        double dy = src[1] - p.y();
        double dz = src[2] - p.z();
        double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (!(distance < r)) { // also a NaN position from a hostile server
            return SILENT;
        }
        double near = Math.min(3.0, r * 0.1);
        double volume = distance <= near ? 1.0 : 1.0 - (distance - near) / (r - near);
        if (!directional) {
            return new float[]{(float) volume, (float) volume};
        }

        double yaw = Math.toRadians(Double.isFinite(p.yaw()) ? p.yaw() : 0);
        double rightX = -Math.cos(yaw);
        double rightZ = -Math.sin(yaw);
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        double pan = horizontal < 1e-3 ? 0 : (dx * rightX + dz * rightZ) / horizontal; // -1 left .. +1 right
        pan *= Math.min(1.0, horizontal / 2.0);
        double angle = (pan + 1) * Math.PI / 4;
        float l = (float) (volume * Math.min(1.0, Math.cos(angle) * Math.sqrt(2)));
        float rr = (float) (volume * Math.min(1.0, Math.sin(angle) * Math.sqrt(2)));
        return new float[]{l, rr};
    }

    static float limit(float v) {
        float a = Math.abs(v);
        if (!(a > KNEE)) {
            return Float.isNaN(v) ? 0f : v;
        }
        float bent = KNEE + (CEILING - KNEE) * (float) Math.tanh((a - KNEE) / (CEILING - KNEE));
        return Math.copySign(Math.min(bent, CEILING - 1), v);
    }

    private static final class Stream {
        final UUID sender;
        final short[] pcm = new short[FRAME];
        final TreeMap<Long, byte[]> pending = new TreeMap<>();
        OpusDecoder decoder;
        volatile Kind kind = Kind.ENTITY;
        volatile float range;
        volatile double[] location;
        volatile boolean whisper;
        volatile long lastPacketAt;
        volatile long heardAt;
        volatile float agc = 1f;
        volatile boolean ended;
        int decodeFailures;
        long nextSeq;
        boolean playing;
        int misses;

        Stream(UUID sender) {
            this.sender = sender;
            this.lastPacketAt = System.currentTimeMillis();
            decoder = newDecoder();
        }

        private static OpusDecoder newDecoder() {
            try {
                return new OpusDecoder(SvcConstants.SAMPLE_RATE, 1);
            } catch (OpusException | RuntimeException | AssertionError e) {
                return null;
            }
        }

        synchronized void push(long now, long seq, byte[] opus, Kind kind, float range, double[] location, boolean whisper) {
            lastPacketAt = now;
            this.kind = kind;
            this.range = range;
            if (location != null) {
                this.location = location;
            }
            if (opus.length == 0) {
                ended = true;
                return;
            }
            this.whisper = whisper;
            ended = false;
            if (playing && seq < nextSeq) {
                return; // arrived too late
            }
            pending.put(seq, opus);
            while (pending.size() > 50) {
                pending.pollFirstEntry();
            }
        }

        synchronized short[] next(long now) {
            if (decoder == null) {
                return null;
            }
            if (!playing) {
                if (pending.isEmpty()) {
                    return null;
                }
                if (pending.size() < JITTER_FRAMES && !ended && now - lastPacketAt < 60) {
                    return null; // build up a little cushion first
                }
                playing = true;
                nextSeq = pending.firstKey();
                misses = 0;
            }
            while (!pending.isEmpty() && pending.firstKey() < nextSeq) {
                pending.pollFirstEntry();
            }
            byte[] opus = pending.remove(nextSeq);
            if (opus == null && !pending.isEmpty() && pending.firstKey() - nextSeq > 5) {
                nextSeq = pending.firstKey();
                opus = pending.remove(nextSeq);
            }
            if (opus != null) {
                misses = 0;
                nextSeq++;
                if (!decode(opus)) {
                    return null;
                }
                levelPcm();
                return pcm;
            }
            if (pending.isEmpty() && (ended || ++misses > 3)) {
                playing = false;
                if (decoder != null) {
                    decoder.resetState();
                }
                return null;
            }
            nextSeq++;
            return decode(null) ? pcm : null; // packet loss concealment
        }

        boolean heard(long now) {
            return !ended && now - heardAt < 300;
        }

        private void levelPcm() {
            double sum = 0;
            for (short v : pcm) {
                sum += (double) v * v;
            }
            float rms = (float) Math.sqrt(sum / pcm.length);
            float wanted = rms > RMS_TARGET ? RMS_TARGET / rms : 1f;
            agc = wanted < agc ? wanted : Math.min(wanted, agc + 0.02f);
        }

        synchronized boolean broken() {
            return decoder == null || decodeFailures > MAX_DECODE_FAILURES;
        }

        synchronized boolean dead(long now) {
            return !playing && pending.isEmpty() && now - lastPacketAt > 5000;
        }

        private boolean decode(byte[] data) {
            if (decoder == null) {
                return false;
            }
            try {
                int n = decoder.decode(data, 0, data == null ? 0 : data.length, pcm, 0, FRAME, false);
                if (n < FRAME) {
                    Arrays.fill(pcm, Math.max(n, 0), FRAME, (short) 0);
                }
                return n > 0;
            } catch (OpusException | RuntimeException | AssertionError e) {
                decodeFailures++;
                decoder = newDecoder();
                return false;
            }
        }
    }
}
