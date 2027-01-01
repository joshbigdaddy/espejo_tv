package com.espejotv.mirror;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;

import java.nio.ByteBuffer;

/** Un fotograma AAC en silencio para que la Samsung acepte el vídeo. */
public final class SilentAac {
    public final byte[] adts;

    private SilentAac(byte[] adts) {
        this.adts = adts;
    }

    public static SilentAac create() {
        MediaCodec codec = null;
        try {
            codec = MediaCodec.createEncoderByType("audio/mp4a-latm");
            MediaFormat format = MediaFormat.createAudioFormat("audio/mp4a-latm", 48000, 2);
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            format.setInteger(MediaFormat.KEY_BIT_RATE, 64000);
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            byte[] pcm = new byte[1024 * 2 * 2];
            int in = codec.dequeueInputBuffer(1500);
            if (in < 0) return null;
            ByteBuffer input = codec.getInputBuffer(in);
            input.clear();
            input.put(pcm);
            codec.queueInputBuffer(in, 0, pcm.length, 0, 0);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            byte[] raw = null;
            for (int i = 0; i < 30 && raw == null; i++) {
                int out = codec.dequeueOutputBuffer(info, 200);
                if (out == MediaCodec.INFO_TRY_AGAIN_LATER) continue;
                if (out < 0) continue;
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                    ByteBuffer encoded = codec.getOutputBuffer(out);
                    raw = new byte[info.size];
                    encoded.position(info.offset);
                    encoded.get(raw);
                }
                codec.releaseOutputBuffer(out, false);
            }
            if (raw == null || raw.length == 0) return null;
            return new SilentAac(adts(raw));
        } catch (Exception error) {
            Diag.log("AAC silencio: " + error.getClass().getSimpleName());
            return null;
        } finally {
            if (codec != null) {
                try {
                    codec.stop();
                } catch (Exception ignored) {
                }
                codec.release();
            }
        }
    }

    private static byte[] adts(byte[] raw) {
        int length = raw.length + 7;
        byte[] out = new byte[length];
        out[0] = (byte) 0xFF;
        out[1] = (byte) 0xF1;
        out[2] = (byte) 0x4C;
        out[3] = (byte) 0x80;
        out[4] = (byte) ((length >> 3) & 0xFF);
        out[5] = (byte) (((length & 7) << 5) | 0x1F);
        out[6] = (byte) 0xFC;
        System.arraycopy(raw, 0, out, 7, raw.length);
        return out;
    }
}
