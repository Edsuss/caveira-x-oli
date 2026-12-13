package com.caveirax.micbooster;

/**
 * Motor de audio em Java puro (sem Android): roda dentro do servico do Shizuku e tambem pode ser
 * testado no computador. Tudo mono, 48 kHz, float -1..1.
 */
public final class CxDsp {
    private CxDsp() {}

    public static final int RATE = 48000;
    static final double PI2 = Math.PI * 2;

    static float dbToLin(double db) { return (float) Math.pow(10, db / 20.0); }

    static double linToDb(double l) { return 20 * Math.log10(l + 1e-12); }

    // ------------------------------------------------------------------ biquad

    static final class Biquad {
        double b0 = 1, b1, b2, a1, a2, z1, z2;
        boolean on;

        void peak(double f, double gDb, double q) {
            if (Math.abs(gDb) < 0.05) { on = false; return; }
            double A = Math.pow(10, gDb / 40), w = PI2 * f / RATE, al = Math.sin(w) / (2 * q), a0 = 1 + al / A;
            b0 = (1 + al * A) / a0; b1 = -2 * Math.cos(w) / a0; b2 = (1 - al * A) / a0; a1 = b1; a2 = (1 - al / A) / a0;
            on = true;
        }

        void highpass(double f, double q) {
            double w = PI2 * f / RATE, al = Math.sin(w) / (2 * q), c = Math.cos(w), a0 = 1 + al;
            b0 = (1 + c) / 2 / a0; b1 = -(1 + c) / a0; b2 = b0; a1 = -2 * c / a0; a2 = (1 - al) / a0;
            on = true;
        }

        /** shelf (RBJ, S=1); high = true: shelf de agudos */
        void shelf(boolean high, double f, double gDb) {
            if (Math.abs(gDb) < 0.05) { on = false; return; }
            double A = Math.pow(10, gDb / 40), w = PI2 * f / RATE, c = Math.cos(w), s = Math.sin(w);
            double al = s / 2 * Math.sqrt(2), sq = 2 * Math.sqrt(A) * al, a0;
            if (high) {
                a0 = (A + 1) - (A - 1) * c + sq;
                b0 = A * ((A + 1) + (A - 1) * c + sq) / a0; b1 = -2 * A * ((A - 1) + (A + 1) * c) / a0;
                b2 = A * ((A + 1) + (A - 1) * c - sq) / a0; a1 = 2 * ((A - 1) - (A + 1) * c) / a0; a2 = ((A + 1) - (A - 1) * c - sq) / a0;
            } else {
                a0 = (A + 1) + (A - 1) * c + sq;
                b0 = A * ((A + 1) - (A - 1) * c + sq) / a0; b1 = 2 * A * ((A - 1) - (A + 1) * c) / a0;
                b2 = A * ((A + 1) - (A - 1) * c - sq) / a0; a1 = -2 * ((A - 1) + (A + 1) * c) / a0; a2 = ((A + 1) + (A - 1) * c - sq) / a0;
            }
            on = true;
        }

        float run(float x) {
            if (!on) return x;
            double o = b0 * x + z1;
            z1 = b1 * x - a1 * o + z2;
            z2 = b2 * x - a2 * o;
            return (float) o;
        }
    }

    // ------------------------------------------------------------------ FFT

    static void fft(float[] re, float[] im, boolean inverse) {
        int n = re.length;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) { float t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t; }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = PI2 / len * (inverse ? 1 : -1);
            float wr = (float) Math.cos(ang), wi = (float) Math.sin(ang);
            for (int i = 0; i < n; i += len) {
                float cr = 1, ci = 0;
                for (int k = 0; k < len / 2; k++) {
                    int a = i + k, b = i + k + len / 2;
                    float xr = re[b] * cr - im[b] * ci, xi = re[b] * ci + im[b] * cr;
                    re[b] = re[a] - xr; im[b] = im[a] - xi; re[a] += xr; im[a] += xi;
                    float t = cr * wr - ci * wi; ci = cr * wi + ci * wr; cr = t;
                }
            }
        }
        if (inverse) for (int i = 0; i < n; i++) { re[i] /= n; im[i] /= n; }
    }

    // ------------------------------------------------------------------ reducao de ruido (gate espectral)

    public static final class NoiseReducer {
        static final int N = 512, HOP = 256, B = N / 2 + 1;
        final float[] win = new float[N], frame = new float[N], ola = new float[N], im = new float[N], re = new float[N];
        final float[] noise = new float[B], acc = new float[B], gs = new float[B], outQ = new float[HOP], window = new float[N];
        int fill, outI, calibLeft, calibFrames;
        public volatile boolean hasProfile;
        public volatile float amount; // 0..1

        NoiseReducer() {
            for (int i = 0; i < N; i++) window[i] = (float) Math.sin(Math.PI * (i + 0.5) / N); // raiz de Hann
            java.util.Arrays.fill(gs, 1f);
        }

        /** mede o ruido do ambiente pelos proximos "ms" milissegundos (fique em silencio) */
        public void calibrate(int ms) {
            java.util.Arrays.fill(acc, 0f);
            calibFrames = 0;
            calibLeft = Math.max(1, ms * RATE / 1000 / HOP);
        }

        public void copyProfileFrom(NoiseReducer o) {
            System.arraycopy(o.noise, 0, noise, 0, B);
            hasProfile = o.hasProfile;
        }

        public int calibRemainingMs() { return calibLeft * HOP * 1000 / RATE; }

        public void process(float[] x, int n) {
            for (int i = 0; i < n; i++) {
                float in = x[i];
                x[i] = outQ[outI++ % HOP];
                frame[fill++] = in;
                if (fill == HOP) { fill = 0; runFrame(); outI = 0; }
            }
        }

        private void runFrame() {
            System.arraycopy(win, HOP, win, 0, N - HOP);
            System.arraycopy(frame, 0, win, N - HOP, HOP);
            for (int i = 0; i < N; i++) { re[i] = win[i] * window[i]; im[i] = 0; }
            fft(re, im, false);
            boolean calib = calibLeft > 0;
            float amt = amount;
            float alpha = 1f + 2.5f * amt, floor = 0.35f - 0.3f * amt;
            for (int k = 0; k < B; k++) {
                float mag = (float) Math.sqrt(re[k] * re[k] + im[k] * im[k]) + 1e-9f;
                float g = 1f;
                if (calib) acc[k] += mag;
                else if (hasProfile && amt > 0.001f) {
                    g = 1f - alpha * noise[k] / mag;
                    if (g < floor) g = floor;
                    if (g > 1f) g = 1f;
                }
                gs[k] = g < gs[k] ? 0.5f * gs[k] + 0.5f * g : 0.8f * gs[k] + 0.2f * g; // ataque rapido, solta suave
                re[k] *= gs[k]; im[k] *= gs[k];
                if (k > 0 && k < N / 2) { re[N - k] = re[k]; im[N - k] = -im[k]; }
            }
            if (calib) {
                calibFrames++;
                if (--calibLeft == 0) {
                    for (int k = 0; k < B; k++) noise[k] = acc[k] / Math.max(1, calibFrames) * 1.2f;
                    hasProfile = true;
                }
            }
            fft(re, im, true);
            for (int i = 0; i < N; i++) ola[i] += re[i] * window[i];
            System.arraycopy(ola, 0, outQ, 0, HOP);
            System.arraycopy(ola, HOP, ola, 0, N - HOP);
            java.util.Arrays.fill(ola, N - HOP, N, 0f);
        }
    }

    // ------------------------------------------------------------------ pitch (dois pontos de leitura com janela)

    public static final class Pitch {
        static final int W = 2048, MASK = 8191;
        final float[] buf = new float[8192];
        int w;
        double phase;
        public volatile double ratio = 1;

        float run(float x) {
            double r = ratio;
            if (Math.abs(r - 1) < 0.001) { buf[w & MASK] = x; w++; return x; }
            buf[w & MASK] = x;
            double p2 = phase + 0.5;
            if (p2 >= 1) p2 -= 1;
            float o = tap(phase) * (float) (0.5 - 0.5 * Math.cos(PI2 * phase)) + tap(p2) * (float) (0.5 - 0.5 * Math.cos(PI2 * p2));
            phase += (1 - r) / W;
            if (phase >= 1) phase -= 1;
            if (phase < 0) phase += 1;
            w++;
            return o;
        }

        private float tap(double ph) {
            double d = ph * W + 1;
            double pos = w - d;
            int i = (int) Math.floor(pos);
            float f = (float) (pos - i);
            return buf[i & MASK] * (1 - f) + buf[(i + 1) & MASK] * f;
        }
    }

    // ------------------------------------------------------------------ dinamica

    static final class Comp {
        double thr = -20, ratio = 2, atk = 0.99, rel = 0.999, env, mk = 1;
        boolean on;

        void set(boolean on, double thr, double ratio, double atkMs, double relMs) {
            this.on = on; this.thr = thr; this.ratio = Math.max(1, ratio);
            // ganho automatico de compensacao: sem isso o compressor so abaixa o volume (o limiter segura os picos depois)
            this.mk = on ? Math.pow(10, Math.min(12.0, Math.max(0.0, -thr * (1 - 1 / this.ratio) * 0.6)) / 20.0) : 1;
            atk = Math.exp(-1.0 / (RATE * Math.max(0.1, atkMs) / 1000)); rel = Math.exp(-1.0 / (RATE * Math.max(1, relMs) / 1000));
        }

        float run(float x) {
            if (!on) return x;
            double a = Math.abs(x);
            env = a > env ? atk * env + (1 - atk) * a : rel * env + (1 - rel) * a;
            double over = linToDb(env) - thr;
            if (over <= 0) return (float) (x * mk);
            return (float) (x * mk * Math.pow(10, -(over * (1 - 1 / ratio)) / 20.0));
        }
    }

    static final class Agc {
        double ms, gain = 1;
        boolean on;
        double target = -18;

        float run(float x) {
            ms = 0.9998 * ms + 0.0002 * x * x; // ~100 ms
            if (!on) return x;
            double lvl = 10 * Math.log10(ms + 1e-12);
            double want = lvl < -58 ? 0 : Math.max(-12, Math.min(18, target - lvl));
            double g = Math.pow(10, want / 20.0);
            gain += (g - gain) * (g < gain ? 0.0008 : 0.00004);
            return (float) (x * gain);
        }
    }

    static final class Limiter {
        static final int L = 48;
        final float[] d = new float[L + 1];
        final float[] pk = new float[L + 1];
        int w;
        float g = 1, prev1, prev2, prev3;
        boolean on;
        double ceil = 0.89;

        float run(float x) {
            if (!on) return x;
            // pico verdadeiro aproximado: amostra + ponto central interpolado (cubico, 2x)
            float mid = Math.abs((-prev3 + 9 * prev2 + 9 * prev1 - x) / 16f);
            float p = Math.max(Math.abs(x), mid);
            prev3 = prev2; prev2 = prev1; prev1 = x;
            w = (w + 1) % (L + 1);
            d[w] = x; pk[w] = p;
            float gt = 1f;
            for (int i = 0; i <= L; i++) if (pk[i] > ceil) gt = Math.min(gt, (float) (ceil / pk[i]));
            if (gt < g) g += (gt - g) * 0.35f; else g += (gt - g) * 0.0006f;
            float out = d[(w + 1) % (L + 1)] * Math.min(g, 1f);
            return out;
        }
    }

    static final class Echo {
        final float[] buf = new float[RATE + 1];
        int w;
        boolean on;
        int delay = 12000;
        float fb = 0.3f, mix = 0.25f;

        float run(float x) {
            if (!on) return x;
            int r = (w - delay + buf.length) % buf.length;
            float y = buf[r];
            buf[w] = x + y * fb;
            w = (w + 1) % buf.length;
            return x + y * mix;
        }
    }

    // ------------------------------------------------------------------ cadeia do microfone

    /** ajustes de uma cadeia (lidos ao vivo) */
    public static final class Cfg {
        public int mode; // 0 processado, 1 direto 1:1, 2 RAW 1:1, 3 studio clean
        public float gainDb = 6, hpf = 80, nr = 0, micPitch = 0;
        public boolean useEq;
        public float[] eq = new float[8];
        public boolean c1On = true, c2On = false;
        public float c1Thr = -18, c1Ratio = 3, c1Atk = 5, c1Rel = 120, c2Thr = -12, c2Ratio = 2, c2Atk = 20, c2Rel = 250;
        public float par = 0, makeup = 0;
        public boolean agcOn;
        public float agcTarget = -18;
        public float sat = 0;
        public boolean limOn = true;
        public float limCeil = -1;
        public boolean echoOn;
        public float echoMs = 250, echoFb = 0.3f, echoMix = 0.25f;
        public volatile boolean dirty = true;
    }

    static final double[] EQ_HZ = {60, 170, 310, 600, 1000, 3000, 6000, 12000};

    public static final class Chain {
        public final Cfg cfg = new Cfg();
        public final NoiseReducer nr = new NoiseReducer();
        final Pitch pitch = new Pitch();
        final Biquad hp = new Biquad();
        final Biquad[] eqb = new Biquad[8];
        final Comp c1 = new Comp(), c2 = new Comp(), cp = new Comp();
        final Agc agc = new Agc();
        final Limiter lim = new Limiter();
        final Echo echo = new Echo();
        public volatile double inDb = -120, outDb = -120;

        public Chain() {
            for (int i = 0; i < 8; i++) eqb[i] = new Biquad();
        }

        void design() {
            Cfg c = cfg;
            boolean studio = c.mode == 3;
            if (studio) hp.highpass(90, 0.707);
            else if (c.hpf >= 20) hp.highpass(c.hpf, 0.707); else hp.on = false;
            for (int i = 0; i < 8; i++) eqb[i].peak(EQ_HZ[i], c.useEq && !studio ? c.eq[i] : 0, 1.0);
            if (studio) {
                c1.set(true, -22, 2.5, 8, 160); c2.set(false, 0, 1, 10, 100);
                agc.on = false; lim.on = true; lim.ceil = dbToLin(-1);
            } else {
                c1.set(c.c1On, c.c1Thr, c.c1Ratio, c.c1Atk, c.c1Rel);
                c2.set(c.c2On, c.c2Thr, c.c2Ratio, c.c2Atk, c.c2Rel);
                agc.on = c.agcOn; agc.target = c.agcTarget;
                lim.on = c.limOn; lim.ceil = dbToLin(c.limCeil);
            }
            cp.set(c.par > 0.005f, -32, 10, 2, 80);
            echo.on = c.echoOn && !studio;
            echo.delay = Math.max(1, Math.min(RATE - 1, (int) (c.echoMs * RATE / 1000)));
            echo.fb = Math.min(0.9f, c.echoFb);
            echo.mix = c.echoMix;
            nr.amount = studio ? Math.max(0.4f, c.nr) : c.nr;
            pitch.ratio = Math.pow(2, c.micPitch / 12.0);
            c.dirty = false;
        }

        /** processa "n" amostras no lugar */
        public void process(float[] x, int n) {
            Cfg c = cfg;
            double si = 0;
            for (int i = 0; i < n; i++) si += x[i] * x[i];
            inDb = 10 * Math.log10(si / Math.max(1, n) + 1e-12);
            if (c.mode == 1 || c.mode == 2) { outDb = inDb; return; } // 1:1, sem tocar em nada
            if (c.dirty) design();
            boolean studio = c.mode == 3;
            if (nr.amount > 0.001f || nr.calibLeft > 0) nr.process(x, n);
            float gain = dbToLin(c.gainDb);
            float mk = dbToLin(studio ? 0 : c.makeup);
            float par = studio ? 0 : c.par;
            float sat = studio ? 0 : c.sat;
            double drive = 1 + sat * 4;
            double nd = Math.tanh(drive);
            double so = 0;
            boolean usePitch = !studio && Math.abs(c.micPitch) > 0.05f;
            for (int i = 0; i < n; i++) {
                float v = hp.run(x[i]);
                if (usePitch) v = pitch.run(v);
                for (int k = 0; k < 8; k++) v = eqb[k].run(v);
                v *= gain;
                float dry = v;
                v = c1.run(v);
                v = c2.run(v);
                if (par > 0) v = (1 - par) * v + par * cp.run(dry) * 2.5f;
                v *= mk;
                v = agc.run(v);
                if (sat > 0.001f) v = (float) ((1 - sat) * v + sat * Math.tanh(drive * v) / nd);
                v = echo.run(v);
                v = lim.run(v);
                if (v > 1f) v = 1f; else if (v < -1f) v = -1f;
                x[i] = v;
                so += v * v;
            }
            outDb = 10 * Math.log10(so / Math.max(1, n) + 1e-12);
        }
    }

    // ------------------------------------------------------------------ reprodutor (musica e replay)

    /** toca um buffer de 16 bits com velocidade, pitch, formant (aproximado), loop */
    public static final class Player {
        public short[] data;
        public volatile int len;
        public volatile double pos;
        public volatile boolean playing, loop, ended;
        public volatile float speed = 1, pitchSt = 0, formant = 0;
        final Pitch pitch = new Pitch();
        final Biquad fLow = new Biquad(), fHigh = new Biquad();
        float lastFormant = 999;

        public void load(short[] d, int n) { data = d; len = n; pos = 0; playing = false; ended = false; }

        public void play(boolean loop) { this.loop = loop; if (ended || pos >= len) pos = 0; ended = false; playing = len > 0; }

        public void pause() { playing = false; }

        public void resume() { if (len > 0) playing = true; }

        public void stop() { playing = false; pos = 0; ended = false; }

        public int posMs() { return (int) (pos * 1000 / RATE); }

        public int lenMs() { return (int) ((long) len * 1000 / RATE); }

        /** @return true se tocou alguma coisa */
        public boolean read(float[] out, int n) {
            if (!playing || data == null || len < 2) { java.util.Arrays.fill(out, 0, n, 0f); return false; }
            double sp = Math.max(0.25, Math.min(4, speed));
            pitch.ratio = Math.pow(2, pitchSt / 12.0) / sp;
            float fm = formant;
            if (fm != lastFormant) {
                fLow.shelf(false, 500, -fm * 0.6); fHigh.shelf(true, 2500, fm * 0.6);
                lastFormant = fm;
            }
            boolean usePitch = Math.abs(pitch.ratio - 1) > 0.001;
            for (int i = 0; i < n; i++) {
                float v = 0;
                if (playing) {
                    int idx = (int) pos;
                    if (idx + 1 >= len) {
                        if (loop) { pos -= len - 1; idx = (int) pos; } else { playing = false; ended = true; pos = len; }
                    }
                    if (playing) {
                        float f = (float) (pos - idx);
                        v = (data[idx] * (1 - f) + data[idx + 1] * f) / 32768f;
                        pos += sp;
                    }
                }
                if (usePitch) v = pitch.run(v);
                if (fm != 0) v = fHigh.run(fLow.run(v));
                out[i] = v;
            }
            return true;
        }
    }

    // ------------------------------------------------------------------ gravador do replay (ate 10 min)

    public static final class Recorder {
        public static final int MAX = RATE * 60 * 10;
        public short[] buf;
        public volatile int len;
        public volatile boolean recording;

        public void start() {
            if (buf == null) buf = new short[MAX];
            len = 0;
            recording = true;
        }

        public void stop() { recording = false; }

        public void write(float[] x, int n) {
            if (!recording || buf == null) return;
            for (int i = 0; i < n && len < MAX; i++) {
                float v = x[i] * 32767f;
                buf[len++] = (short) Math.max(-32768, Math.min(32767, Math.round(v)));
            }
            if (len >= MAX) recording = false;
        }
    }

    // ------------------------------------------------------------------ gerador de tom

    public static final class Tone {
        double ph;
        public void fill(float[] out, int n, double hz, float amp) {
            for (int i = 0; i < n; i++) { out[i] = (float) (amp * Math.sin(ph)); ph += PI2 * hz / RATE; if (ph > PI2) ph -= PI2; }
        }
    }
}
