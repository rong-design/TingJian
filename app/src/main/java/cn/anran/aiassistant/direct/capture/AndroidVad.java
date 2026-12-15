package cn.anran.aiassistant.direct.capture;

import com.konovalov.vad.webrtc.VadWebRTC;
import com.konovalov.vad.webrtc.config.SampleRate;
import com.konovalov.vad.webrtc.config.FrameSize;
import com.konovalov.vad.webrtc.config.Mode;
import java.io.Closeable;

/** Java ABI boundary for the vendor Kotlin 2.2 metadata; no compiler checks are disabled. */
public final class AndroidVad implements Closeable {
    private final VadWebRTC detector;
    public AndroidVad() {
        this(300, 50);
    }
    public AndroidVad(int speechMillis, int silenceMillis) {
        detector = new VadWebRTC(SampleRate.SAMPLE_RATE_16K, FrameSize.FRAME_SIZE_320,
                Mode.VERY_AGGRESSIVE, speechMillis, silenceMillis);
    }
    public boolean isSpeech(short[] frame) { return detector.isSpeech(frame); }
    @Override public void close() { detector.close(); }
}
