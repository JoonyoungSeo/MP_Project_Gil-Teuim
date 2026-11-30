package com.gilteuim.logger.collect;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.SystemClock;

/** 동기음(1 kHz, 0.35 s). 마이크는 사용하지 않는다. 반환값 = play() 직전 elapsedRealtimeNanos. */
public final class SyncBeep {
    private SyncBeep() {}

    public static long play() {
        final int rate = 44100;
        int n = (int) (rate * 0.35);
        short[] pcm = new short[n];
        for (int i = 0; i < n; i++) {
            double env = Math.min(1.0, Math.min(i, n - i) / (rate * 0.01));
            pcm[i] = (short) (Math.sin(2 * Math.PI * 1000.0 * i / rate) * 0.8 * 32767 * env);
        }
        AudioTrack t = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(n * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build();
        t.write(pcm, 0, n);
        long ns = SystemClock.elapsedRealtimeNanos();
        t.play();
        try { Thread.sleep(450); } catch (InterruptedException ignored) { }
        t.release();
        return ns;
    }
}
