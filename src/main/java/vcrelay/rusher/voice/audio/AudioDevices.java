package vcrelay.rusher.voice.audio;

import vcrelay.rusher.voice.codec.SvcConstants;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.Line;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.Mixer;
import javax.sound.sampled.SourceDataLine;
import javax.sound.sampled.TargetDataLine;
import java.util.ArrayList;
import java.util.List;

public final class AudioDevices {
    public static final int FRAME = SvcConstants.FRAME_SIZE;
    public static final AudioFormat MIC_FORMAT = new AudioFormat(SvcConstants.SAMPLE_RATE, 16, 1, true, false);
    public static final AudioFormat SPEAKER_FORMAT = new AudioFormat(SvcConstants.SAMPLE_RATE, 16, 2, true, false);

    private AudioDevices() {
    }

    public static List<String> microphones() {
        return names(TargetDataLine.class, MIC_FORMAT);
    }

    public static List<String> speakers() {
        return names(SourceDataLine.class, SPEAKER_FORMAT);
    }

    public static TargetDataLine openMicrophone(String name) throws LineUnavailableException {
        TargetDataLine line = (TargetDataLine) find(TargetDataLine.class, MIC_FORMAT, name);
        line.open(MIC_FORMAT, FRAME * 2 * 8);
        return line;
    }

    public static SourceDataLine openSpeaker(String name) throws LineUnavailableException {
        SourceDataLine line = (SourceDataLine) find(SourceDataLine.class, SPEAKER_FORMAT, name);
        line.open(SPEAKER_FORMAT, FRAME * 4 * 4);
        return line;
    }

    private static List<String> names(Class<? extends DataLine> type, AudioFormat format) {
        DataLine.Info info = new DataLine.Info(type, format);
        List<String> out = new ArrayList<>();
        for (Mixer.Info mixer : AudioSystem.getMixerInfo()) {
            try {
                if (AudioSystem.getMixer(mixer).isLineSupported(info)) {
                    out.add(mixer.getName());
                }
            } catch (RuntimeException ignored) {
            }
        }
        return out;
    }

    private static Line find(Class<? extends DataLine> type, AudioFormat format, String name) throws LineUnavailableException {
        DataLine.Info info = new DataLine.Info(type, format);
        if (name != null && !name.isBlank()) {
            for (Mixer.Info mixer : AudioSystem.getMixerInfo()) {
                if (mixer.getName().equals(name)) {
                    Mixer m = AudioSystem.getMixer(mixer);
                    if (m.isLineSupported(info)) {
                        return m.getLine(info);
                    }
                }
            }
        }
        return AudioSystem.getLine(info);
    }
}
