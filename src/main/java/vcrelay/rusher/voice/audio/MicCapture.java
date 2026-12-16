package vcrelay.rusher.voice.audio;

import vcrelay.rusher.voice.VoiceConfig;
import vcrelay.rusher.voice.VcLog;
import io.github.jaredmdobson.concentus.OpusApplication;
import io.github.jaredmdobson.concentus.OpusEncoder;
import io.github.jaredmdobson.concentus.OpusException;
import io.github.jaredmdobson.concentus.OpusSignal;
import vcrelay.rusher.voice.codec.AudioCodec;
import vcrelay.rusher.voice.codec.SvcConstants;

import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.TargetDataLine;
import java.util.Arrays;

public final class MicCapture {
    public interface Controls {
        boolean pushToTalk();

        boolean whisper();

        boolean muted();
    }

    public interface Sink {
        void send(byte[] opus, long sequence, boolean whisper);
    }

    private static final int FRAME = AudioDevices.FRAME;
    private static final int HANGOVER_FRAMES = 25;
    private static final int BITRATE = 24_000;
    private static final int MAX_ENCODE_FAILURES = 50;

    private final VoiceConfig config;
    private final Controls controls;
    private final Sink sink;
    private final OpusApplication application;
    private final int maxBytes;

    private volatile boolean running;
    private volatile TargetDataLine line;
    private volatile boolean transmitting;
    private volatile boolean whispering;
    private volatile float levelDb = -127f;
    private volatile String error;
    private volatile boolean finished;

    public MicCapture(VoiceConfig config, Controls controls, Sink sink, AudioCodec codec, int mtu) {
        this.config = config;
        this.controls = controls;
        this.sink = sink;
        this.application = switch (codec) {
            case VOIP -> OpusApplication.OPUS_APPLICATION_VOIP;
            case AUDIO -> OpusApplication.OPUS_APPLICATION_AUDIO;
            case RESTRICTED_LOWDELAY -> OpusApplication.OPUS_APPLICATION_RESTRICTED_LOWDELAY;
        };
        this.maxBytes = Math.max(128, Math.min(SvcConstants.MAX_OPUS_PAYLOAD, mtu - 128));
    }

    public void start() {
        running = true;
        Thread thread = new Thread(this::run, "2b2tVC voice microphone");
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() {
        running = false;
        TargetDataLine l = line;
        if (l != null) {
            l.stop();
            l.close();
        }
    }

    public boolean transmitting() {
        return transmitting;
    }

    public boolean whispering() {
        return whispering;
    }

    public float levelDb() {
        return levelDb;
    }

    public boolean finished() {
        return finished;
    }

    public String error() {
        return error;
    }

    private void run() {
        try {
            capture();
        } finally {
            finished = true;
        }
    }

    private void capture() {
        TargetDataLine l;
        try {
            l = AudioDevices.openMicrophone(config.micDevice);
        } catch (LineUnavailableException | IllegalArgumentException | SecurityException e) {
            error = "no microphone (" + e.getMessage() + ")";
            VcLog.LOG.warn("Could not open the microphone", e);
            return;
        }
        line = l;
        if (!running) {
            l.close();
            return;
        }

        OpusEncoder encoder;
        try {
            encoder = newEncoder();
        } catch (OpusException | RuntimeException | AssertionError e) {
            error = "opus encoder failed (" + e.getMessage() + ")";
            l.close();
            return;
        }
        int encodeFailures = 0;

        byte[] raw = new byte[FRAME * 2];
        short[] pcm = new short[FRAME];
        byte[] out = new byte[maxBytes];
        long sequence = 0;
        int hangover = 0;
        boolean wasSending = false;
        boolean wasWhisper = false;

        l.start();
        try {
            while (running) {
                if (!readFully(l, raw)) {
                    if (running) {
                        error = "microphone disconnected";
                    }
                    break;
                }
                double gain = config.micGain;
                double sumSquares = 0;
                for (int i = 0; i < FRAME; i++) {
                    int sample = (short) ((raw[2 * i] & 0xFF) | (raw[2 * i + 1] << 8));
                    sample = (int) Math.round(sample * gain);
                    sample = Math.max(-32768, Math.min(32767, sample));
                    pcm[i] = (short) sample;
                    sumSquares += (double) sample * sample;
                }
                double rms = Math.sqrt(sumSquares / FRAME);
                float db = rms < 1 ? -127f : (float) (20 * Math.log10(rms / 32768.0));
                levelDb = db;

                boolean whisper = controls.whisper();
                boolean send;
                if (controls.muted()) {
                    send = false;
                    hangover = 0;
                } else if (whisper) {
                    send = true;
                } else if (config.activation == VoiceConfig.Activation.PTT) {
                    send = controls.pushToTalk();
                } else {
                    if (db >= config.vadThresholdDb) {
                        hangover = HANGOVER_FRAMES;
                    } else if (hangover > 0) {
                        hangover--;
                    }
                    send = hangover > 0;
                }

                if (send) {
                    int length;
                    try {
                        length = encoder.encode(pcm, 0, FRAME, out, 0, out.length);
                        encodeFailures = 0;
                    } catch (OpusException | RuntimeException | AssertionError e) {
                        if (++encodeFailures > MAX_ENCODE_FAILURES) {
                            throw new IllegalStateException("opus encoder keeps failing", e);
                        }
                        encoder = newEncoder();
                        length = 0;
                    }
                    if (length > 0) {
                        sink.send(Arrays.copyOf(out, length), sequence++, whisper);
                    }
                } else if (wasSending) {
                    sink.send(new byte[0], sequence++, wasWhisper);
                    encoder.resetState();
                }
                wasSending = send;
                wasWhisper = send && whisper;
                transmitting = send;
                whispering = send && whisper;
            }
        } catch (OpusException | RuntimeException | AssertionError e) {
            if (running) {
                error = "microphone stopped (" + e.getMessage() + ")";
                VcLog.LOG.warn("Microphone thread died", e);
            }
        } finally {
            transmitting = false;
            whispering = false;
            line = null;
            l.stop();
            l.close();
        }
    }

    private OpusEncoder newEncoder() throws OpusException {
        OpusEncoder encoder = new OpusEncoder(SvcConstants.SAMPLE_RATE, 1, application);
        encoder.setBitrate(BITRATE);
        encoder.setSignalType(OpusSignal.OPUS_SIGNAL_VOICE);
        encoder.setComplexity(5);
        return encoder;
    }

    private boolean readFully(TargetDataLine l, byte[] buf) {
        int offset = 0;
        while (offset < buf.length) {
            int read = l.read(buf, offset, buf.length - offset);
            if (read <= 0) {
                return false; // line closed or stopped
            }
            offset += read;
        }
        return true;
    }
}
