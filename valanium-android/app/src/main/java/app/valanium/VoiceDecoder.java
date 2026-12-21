package app.valanium;

import android.media.MediaCodec;
import android.media.MediaDataSource;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.SystemClock;
import android.util.Base64;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.*;

/** Old AAC and desktop Opus clips have no peaks. Decode off the UI thread, in
 * memory, with a bounded queue and no audio output or persistent cache. */
final class VoiceDecoder {
    private static final ThreadPoolExecutor queue = new ThreadPoolExecutor(
            0,1,10,TimeUnit.SECONDS,new LinkedBlockingQueue<>(8),
            new ThreadPoolExecutor.DiscardOldestPolicy());

    static void load(VoiceProgress view, String data) {
        if (data.isEmpty() || data.length()>1_200_000) return;
        WeakReference<VoiceProgress> target = new WeakReference<>(view);
        queue.execute(() -> {
            if (target.get()==null) return;
            try {
                byte[] peaks = decode(Base64.decode(data,Base64.DEFAULT));
                VoiceProgress current = target.get();
                if (current!=null) current.post(() -> current.setLevels(peaks));
            } catch (Exception unsupported) { /* Quiet baseline for damaged clips. */ }
        });
    }

    static byte[] decode(byte[] audio) throws Exception {
        MediaExtractor input = new MediaExtractor();
        MediaCodec decoder = null;
        try {
            input.setDataSource(new MediaDataSource() {
                public int readAt(long at, byte[] dst, int offset, int count) {
                    if (at<0 || at>=audio.length) return -1;
                    int n = Math.min(count,audio.length-(int)at);
                    System.arraycopy(audio,(int)at,dst,offset,n);
                    return n;
                }
                public long getSize() { return audio.length; }
                public void close() {}
            });
            MediaFormat format = input.getTrackFormat(0);
            String mime = format.getString(MediaFormat.KEY_MIME);
            if (mime==null || !mime.startsWith("audio/")) throw new IllegalArgumentException();
            input.selectTrack(0);
            decoder = MediaCodec.createDecoderByType(mime);
            decoder.configure(format,null,null,0);
            decoder.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            VoiceEnvelope output = new VoiceEnvelope();
            boolean ended=false;
            int samples=0, peak=0;
            int perBin=binSamples(format);
            long deadline=SystemClock.elapsedRealtime()+8000;
            while (SystemClock.elapsedRealtime()<deadline) {
                if (!ended) {
                    int i=decoder.dequeueInputBuffer(1500);
                    if (i>=0) {
                        ByteBuffer buffer=decoder.getInputBuffer(i);
                        int size=input.readSampleData(buffer,0);
                        ended=size<0;
                        decoder.queueInputBuffer(i,0,Math.max(size,0),ended?0:input.getSampleTime(),
                                ended?MediaCodec.BUFFER_FLAG_END_OF_STREAM:0);
                        if (!ended) input.advance();
                    }
                }
                int i=decoder.dequeueOutputBuffer(info,1500);
                if (i==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) perBin=binSamples(decoder.getOutputFormat());
                if (i<0) continue;
                ByteBuffer pcm=decoder.getOutputBuffer(i);
                if (pcm!=null && info.size>0) {
                    pcm.order(ByteOrder.nativeOrder());
                    while (pcm.remaining()>=2) {
                        peak=Math.max(peak,Math.abs((int)pcm.getShort()));
                        if (++samples>=perBin) { output.push(peak); peak=samples=0; }
                    }
                }
                decoder.releaseOutputBuffer(i,false);
                if ((info.flags&MediaCodec.BUFFER_FLAG_END_OF_STREAM)!=0) break;
            }
            if (samples>0) output.push(peak);
            return output.finish();
        } finally {
            if(decoder!=null) decoder.release();
            input.release();
            java.util.Arrays.fill(audio,(byte)0);
        }
    }

    private static int binSamples(MediaFormat format) {
        return Math.max(1,format.getInteger(MediaFormat.KEY_SAMPLE_RATE)/20
                * format.getInteger(MediaFormat.KEY_CHANNEL_COUNT));
    }
}
