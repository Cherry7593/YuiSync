package cn.zenoxs.yuisync.core.audio;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.Line;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.Mixer;
import javax.sound.sampled.SourceDataLine;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/** JavaSound 枚举与选线边界。保留 Mixer.Info，避免同名的录音端口被重新按名称解析。 */
class JavaSoundDevices {
    private static final Logger LOG = Logger.getLogger("YuiSync/Audio");
    private static final Pattern SPACE = Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);

    Mixer.Info[] mixers() {
        return AudioSystem.getMixerInfo();
    }

    boolean supports(Mixer.Info info, Line.Info line) {
        return AudioSystem.getMixer(info).isLineSupported(line);
    }

    SourceDataLine line(AudioFormat format, Mixer.Info info) throws LineUnavailableException {
        return info == null ? AudioSystem.getSourceDataLine(format) : AudioSystem.getSourceDataLine(format, info);
    }

    List<Mixer.Info> outputs(AudioFormat format) {
        List<Mixer.Info> result = new ArrayList<>();
        Line.Info any = new Line.Info(SourceDataLine.class);
        Line.Info target = format == null ? null : new DataLine.Info(SourceDataLine.class, format);
        try {
            for (Mixer.Info info : mixers()) {
                try {
                    if ((target != null && supports(info, target)) || supports(info, any)) result.add(info);
                } catch (RuntimeException e) {
                    LOG.warning("跳过不可用的混音器 " + info.getName() + "：" + e);
                }
            }
        } catch (RuntimeException e) {
            LOG.warning("无法枚举音频设备：" + e);
        }
        return result;
    }

    /** 三档全局优先级；同档沿用系统顺序。null 表示走系统默认。 */
    static Mixer.Info match(String requested, List<Mixer.Info> outputs) {
        if (requested == null || requested.isBlank()) return null;
        String name = requested.strip().toLowerCase(Locale.ROOT);
        String compact = SPACE.matcher(name).replaceAll("");
        if (compact.isEmpty()) return null;
        Mixer.Info spaced = null;
        Mixer.Info partial = null;
        for (Mixer.Info info : outputs) {
            String candidate = info.getName().toLowerCase(Locale.ROOT);
            if (candidate.equals(name)) return info;
            String key = SPACE.matcher(candidate).replaceAll("");
            if (spaced == null && key.equals(compact)) spaced = info;
            if (partial == null && key.contains(compact)) partial = info;
        }
        return spaced != null ? spaced : partial;
    }
}
