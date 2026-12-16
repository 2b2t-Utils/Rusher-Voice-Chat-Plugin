package vcrelay.rusher;

import org.rusherhack.client.api.feature.hud.ResizeableHudElement;
import org.rusherhack.client.api.render.IRenderer2D;
import org.rusherhack.client.api.render.RenderContext;
import org.rusherhack.client.api.render.font.IFontRenderer;
import vcrelay.rusher.voice.VoiceClient;
import vcrelay.rusher.voice.audio.Playback;

import java.util.List;

public class VoiceHud extends ResizeableHudElement {
    private static final int MAX_ROWS = 8;
    private static final int WIDTH = 150;
    private static final int PAD = 4;
    private static final int ROW = 11;

    private static final int BG = 0xCC0E1116;
    private static final int TITLE = 0xFF55FFFF;
    private static final int TEXT = 0xFFE6E6E6;
    private static final int DIM = 0xFF9AA0A6;
    private static final int GREEN = 0xFF5BD75B;
    private static final int RED = 0xFFF05454;
    private static final int PURPLE = 0xFFB07CFF;

    public VoiceHud() {
        super("VoiceHud");
    }

    private static VoiceClient voice() {
        return VoiceChatPlugin.voice == null ? null : VoiceChatPlugin.voice.client();
    }

    @Override
    public double getWidth() {
        return WIDTH;
    }

    @Override
    public double getHeight() {
        VoiceClient voice = voice();
        int rows = voice == null ? 0 : rowCount(voice);
        return PAD * 2 + ROW + rows * ROW;
    }

    private static int rowCount(VoiceClient voice) {
        int rows = 0;
        if (voice.transmitting()) {
            rows++;
        }
        rows += voice.talking().size();
        return Math.min(MAX_ROWS, rows);
    }

    @Override
    public void renderContent(RenderContext context, double mouseX, double mouseY) {
        VoiceClient voice = voice();
        if (voice == null) {
            return;
        }
        final IRenderer2D r = this.getRenderer();
        final IFontRenderer font = r.getFontRenderer();
        final double w = getWidth();
        final double h = getHeight();

        r.drawRectangle(0, 0, w, h, BG);

        // header: "Voice" + a status word
        font.drawString("Voice", PAD, PAD, TITLE);
        String[] status = status(voice);
        int statusColor = Integer.parseInt(status[1]);
        double statusW = font.getStringWidth(status[0]);
        font.drawString(status[0], w - PAD - statusW, PAD, statusColor);

        int y = PAD + ROW;
        int drawn = 0;
        if (voice.transmitting() && drawn < MAX_ROWS) {
            font.drawString(voice.whispering() ? "You (whisper)" : "You", PAD, y, GREEN);
            y += ROW;
            drawn++;
        }
        List<Playback.Talker> talking = voice.talking();
        for (Playback.Talker talker : talking) {
            if (drawn >= MAX_ROWS) {
                break;
            }
            String name = voice.nameOf(talker.id());
            font.drawString(name, PAD, y, talker.whisper() ? PURPLE : TEXT);
            if (talker.whisper()) {
                double nameW = font.getStringWidth(name);
                font.drawString(" (whisper)", PAD + nameW, y, DIM);
            }
            y += ROW;
            drawn++;
        }
    }

    private static String[] status(VoiceClient voice) {
        String problem = voice.problem();
        return switch (voice.status()) {
            case CONNECTED -> new String[]{voice.transmitting() ? "live" : "voice", String.valueOf(GREEN)};
            case CONNECTING, JOINING_VOICE -> new String[]{"connecting", String.valueOf(DIM)};
            case OFFLINE -> new String[]{problem != null ? "offline" : "offline", String.valueOf(RED)};
            case OFF -> new String[]{"off", String.valueOf(DIM)};
        };
    }
}
