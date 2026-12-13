package com.caveirax.micbooster;

import android.content.Context;
import android.database.Cursor;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileOutputStream;
import java.io.BufferedOutputStream;
import java.nio.ByteBuffer;
import org.json.JSONArray;
import org.json.JSONObject;

/** Biblioteca de musicas: converte o arquivo para PCM 16 bits mono 48 kHz (o servico do Shizuku nao le arquivos do app). */
final class MusicLib {
    static final int RATE = 48000, MAX_SEC = 8 * 60;

    private MusicLib() {}

    static File dir(Context c) {
        File d = new File(c.getFilesDir(), "musiclib");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    static File pcm(Context c, String id) {
        return new File(dir(c), id + ".pcm");
    }

    static JSONArray list(Context c) {
        try {
            File f = new File(dir(c), "index.json");
            if (!f.exists()) return new JSONArray();
            byte[] b = java.nio.file.Files.readAllBytes(f.toPath());
            return new JSONArray(new String(b, "UTF-8"));
        } catch (Throwable t) {
            return new JSONArray();
        }
    }

    static void save(Context c, JSONArray a) {
        try {
            FileOutputStream o = new FileOutputStream(new File(dir(c), "index.json"));
            o.write(a.toString().getBytes("UTF-8"));
            o.close();
        } catch (Throwable t) { /* ignora */ }
    }

    static void remove(Context c, String id) {
        JSONArray a = list(c), n = new JSONArray();
        for (int i = 0; i < a.length(); i++) if (!id.equals(a.optJSONObject(i).optString("id"))) n.put(a.optJSONObject(i));
        save(c, n);
        pcm(c, id).delete();
    }

    static String nameOf(Context c, Uri u) {
        try (Cursor q = c.getContentResolver().query(u, null, null, null, null)) {
            if (q != null && q.moveToFirst()) {
                int i = q.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (i >= 0) return q.getString(i);
            }
        } catch (Throwable t) { /* ignora */ }
        return "musica";
    }

    /** adiciona uma musica a biblioteca; devolve o item (id, name, ms) */
    static JSONObject add(Context c, Uri u) throws Exception {
        String id = Long.toString(System.currentTimeMillis(), 36) + Integer.toString((int) (Math.random() * 1000), 36);
        int ms = decode(c, u, pcm(c, id));
        JSONObject o = new JSONObject();
        o.put("id", id);
        o.put("name", nameOf(c, u));
        o.put("ms", ms);
        JSONArray a = list(c);
        a.put(o);
        save(c, a);
        return o;
    }

    static int decode(Context c, Uri u, File out) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec codec = null;
        BufferedOutputStream os = null;
        try {
            ex.setDataSource(c, u, null);
            int tr = -1;
            MediaFormat fmt = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String m = f.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("audio/")) { tr = i; fmt = f; break; }
            }
            if (tr < 0) throw new IllegalStateException("Arquivo sem audio.");
            ex.selectTrack(tr);
            codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME));
            codec.configure(fmt, null, null, 0);
            codec.start();
            int inRate = fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : RATE;
            int ch = fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
            os = new BufferedOutputStream(new FileOutputStream(out), 1 << 16);
            MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
            boolean inDone = false, outDone = false;
            double step = (double) inRate / RATE, pos = 0; // pos em amostras de entrada (relativo ao bloco)
            double prev = 0;
            long total = 0;
            boolean havePrev = false;
            while (!outDone && total < (long) RATE * MAX_SEC) {
                if (!inDone) {
                    int ii = codec.dequeueInputBuffer(10000);
                    if (ii >= 0) {
                        ByteBuffer b = codec.getInputBuffer(ii);
                        int n = ex.readSampleData(b, 0);
                        if (n < 0) { codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true; }
                        else { codec.queueInputBuffer(ii, 0, n, ex.getSampleTime(), 0); ex.advance(); }
                    }
                }
                int oi = codec.dequeueOutputBuffer(bi, 10000);
                if (oi >= 0) {
                    ByteBuffer b = codec.getOutputBuffer(oi);
                    b.position(bi.offset);
                    b.limit(bi.offset + bi.size);
                    java.nio.ShortBuffer sb = b.order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer();
                    int frames = sb.remaining() / Math.max(1, ch);
                    double[] mono = new double[frames];
                    for (int i = 0; i < frames; i++) {
                        double s = 0;
                        for (int k = 0; k < ch; k++) s += sb.get(i * ch + k);
                        mono[i] = s / ch;
                    }
                    // reamostragem linear para 48 kHz (continua entre blocos)
                    byte[] ob = new byte[(int) (frames / step + 4) * 2];
                    int on = 0;
                    if (!havePrev && frames > 0) { prev = mono[0]; havePrev = true; }
                    while (true) {
                        int i0 = (int) Math.floor(pos);
                        if (i0 + 1 >= frames) break;
                        double fr = pos - i0;
                        double a0 = i0 < 0 ? prev : mono[i0];
                        double v = a0 * (1 - fr) + mono[i0 + 1] * fr;
                        short sv = (short) Math.max(-32768, Math.min(32767, Math.round(v)));
                        if (on + 2 > ob.length) break;
                        ob[on++] = (byte) (sv & 0xff);
                        ob[on++] = (byte) ((sv >> 8) & 0xff);
                        pos += step;
                    }
                    pos -= frames;
                    if (frames > 0) prev = mono[frames - 1];
                    os.write(ob, 0, on);
                    total += on / 2;
                    codec.releaseOutputBuffer(oi, false);
                    if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true;
                }
            }
            os.flush();
            return (int) (total * 1000 / RATE);
        } finally {
            try { if (os != null) os.close(); } catch (Throwable t) { /* ignora */ }
            try { if (codec != null) { codec.stop(); codec.release(); } } catch (Throwable t) { /* ignora */ }
            ex.release();
        }
    }
}
