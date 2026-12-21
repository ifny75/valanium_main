package app.valanium;

import org.junit.Test;
import static org.junit.Assert.*;

public class VoiceEnvelopeTest {
    @Test public void capturesRelativeSpeechPeaksAndSilence() {
        VoiceEnvelope env=new VoiceEnvelope();
        for (int i=0;i<2400;i++) env.push(i<800 ? 0 : i<1600 ? 3600 : 32767);
        byte[] bins=env.finish();
        assertEquals(96,bins.length);
        assertEquals(0,bins[0]);
        assertTrue((bins[42]&255)>0 && (bins[42]&255)<(bins[94]&255));
        assertEquals(255,bins[95]&255);
        assertArrayEquals(new byte[96],env.finish());
    }
    @Test public void shortRecordingFillsTrackAndResetsBetweenClips() {
        VoiceEnvelope env=new VoiceEnvelope();
        env.push(0);env.push(8192);env.push(0);
        assertEquals(128,env.recent(1));
        byte[] bins=env.finish();
        assertEquals(0,bins[10]);
        assertEquals(128,bins[40]&255);
        assertEquals(0,bins[90]);
        assertEquals(0,env.recent(1));
    }
}
