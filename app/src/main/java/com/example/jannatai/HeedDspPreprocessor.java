package com.example.jannatai;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Heed streaming preprocessing.
 * Input: mono float PCM, 16 kHz.
 * Output: 40 x 101 bin-major log-Mel features.
 */
public final class HeedDspPreprocessor {
    private static final int SAMPLE_RATE = 16000;
    private static final int WINDOW_SAMPLES = 16000;
    private static final int N_FFT = 512;
    private static final int WIN_LENGTH = 400;
    private static final int HOP = 160;
    private static final int N_MELS = 40;
    private static final int N_FRAMES = 101;
    private static final int N_BINS = 257;

    private static final double LOG_FLOOR = 1.0e-9;
    private static final double TARGET_PEAK =
            0.7079457843841379;
    private static final double LP_ALPHA = 0.936;

    private final double rmsThresholdDbfs;
    private final double voiceBandMinFraction;

    private final double[] hann = new double[WIN_LENGTH];
    private final int[][] melBins = new int[N_MELS][];
    private final double[][] melWeights = new double[N_MELS][];
    private final Filter[] filters = new Filter[3];

    private final float[] filteredBuffer =
            new float[WINDOW_SAMPLES];

    private final double[] spectrumReal = new double[N_FFT];
    private final double[] spectrumImag = new double[N_FFT];
    private final double[] powers = new double[N_BINS];

    private final double[][] melPower =
            new double[N_MELS][N_FRAMES];

    private final float[] output =
            new float[N_MELS * N_FRAMES];

    private int pendingSamples;
    private int bufferedSamples;
    private boolean initialized;
    private double normalizationScale = 1.0;

    private static final class Filter {
        final double[][] c;
        final double[][] zi;
        final double[][] state;
        boolean initialized;

        Filter(JSONArray sections, JSONArray initial)
                throws Exception {
            int count = sections.length();
            c = new double[count][5];
            zi = new double[count][2];
            state = new double[count][2];

            for (int i = 0; i < count; i++) {
                JSONObject s = sections.getJSONObject(i);

                c[i][0] = s.getDouble("b0");
                c[i][1] = s.getDouble("b1");
                c[i][2] = s.getDouble("b2");
                c[i][3] = s.getDouble("a1");
                c[i][4] = s.getDouble("a2");

                JSONArray z = initial.getJSONArray(i);
                zi[i][0] = z.getDouble(0);
                zi[i][1] = z.getDouble(1);
            }
        }

        void initialize(double firstInput) {
            double x = firstInput;

            for (int i = 0; i < c.length; i++) {
                state[i][0] = zi[i][0] * x;
                state[i][1] = zi[i][1] * x;
                x = c[i][0] * x + state[i][0];
            }

            initialized = true;
        }

        void process(double[] samples) {
            if (samples.length == 0) return;

            // Each filter stage initializes from its own first input.
            if (!initialized) {
                initialize(samples[0]);
            }

            for (int section = 0; section < c.length; section++) {
                double[] a = c[section];
                double s1 = state[section][0];
                double s2 = state[section][1];

                for (int i = 0; i < samples.length; i++) {
                    double x = samples[i];
                    double y = a[0] * x + s1;

                    s1 = a[1] * x + s2 - a[3] * y;
                    s2 = a[2] * x - a[4] * y;

                    samples[i] = y;
                }

                state[section][0] = s1;
                state[section][1] = s2;
            }
        }

        void reset() {
            for (double[] s : state) {
                Arrays.fill(s, 0.0);
            }
            initialized = false;
        }
    }

    public HeedDspPreprocessor(Context context) throws Exception {
        JSONObject root;

        try (InputStream in = context.getAssets().open(
                "wakeword/dsp_constants.json")) {
            root = new JSONObject(
                    new String(readAll(in), StandardCharsets.UTF_8));
        }

        JSONObject meta;
        try (InputStream in = context.getAssets().open(
                "wakeword/wake.json")) {
            meta = new JSONObject(
                    new String(readAll(in), StandardCharsets.UTF_8));
        }

        JSONObject gate = meta.optJSONObject("energy_gate");
        rmsThresholdDbfs = gate != null
                ? gate.optDouble("rms_threshold_dbfs", -55.0)
                : -55.0;
        voiceBandMinFraction = gate != null
                ? gate.optDouble("voice_band_min_fraction", 0.15)
                : 0.15;

        if (meta.optInt("sample_rate", -1) != SAMPLE_RATE
                || meta.optInt("n_mels", -1) != N_MELS
                || meta.optInt("n_fft", -1) != N_FFT
                || meta.optInt("win_length", -1) != WIN_LENGTH
                || meta.optInt("hop_length", -1) != HOP
                || meta.optInt("window_frames", -1) != N_FRAMES
                || meta.optInt("audio_window_samples", -1)
                        != WINDOW_SAMPLES) {
            throw new IllegalArgumentException(
                    "wake.json dimensions do not match DSP");
        }

        JSONObject params = root.getJSONObject("PARAMS");
        if (params.optInt("sampleRate", -1) != SAMPLE_RATE
                || params.optInt("nFft", -1) != N_FFT
                || params.optInt("winLength", -1) != WIN_LENGTH
                || params.optInt("hop", -1) != HOP
                || params.optInt("nMels", -1) != N_MELS
                || params.optInt("nFrames", -1) != N_FRAMES
                || params.optInt("nBins", -1) != N_BINS) {
            throw new IllegalArgumentException(
                    "dsp_constants.json parameters do not match DSP");
        }

        JSONArray hannArray = root.getJSONArray("HANN_WINDOW");
        if (hannArray.length() != WIN_LENGTH) {
            throw new IllegalArgumentException(
                    "Hann window must contain 400 values");
        }

        for (int i = 0; i < WIN_LENGTH; i++) {
            hann[i] = hannArray.getDouble(i);
        }

        JSONArray melArray = root.getJSONArray("MEL_FB_SPARSE");
        if (melArray.length() != N_MELS) {
            throw new IllegalArgumentException(
                    "Expected 40 Mel filters");
        }

        for (int m = 0; m < N_MELS; m++) {
            JSONArray entries = melArray.getJSONArray(m);
            melBins[m] = new int[entries.length()];
            melWeights[m] = new double[entries.length()];

            for (int j = 0; j < entries.length(); j++) {
                JSONArray pair = entries.getJSONArray(j);
                melBins[m][j] = pair.getInt(0);
                melWeights[m][j] = pair.getDouble(1);
            }
        }

        JSONObject groups = root.getJSONObject("FILTERS");
        filters[0] = loadFilter(groups, "hpf_100");
        filters[1] = loadFilter(groups, "notch_50");
        filters[2] = loadFilter(groups, "notch_60");
    }

    private static Filter loadFilter(JSONObject groups, String name)
            throws Exception {
        JSONObject f = groups.getJSONObject(name);
        return new Filter(
                f.getJSONArray("sections"),
                f.getJSONArray("zi"));
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int count;

        while ((count = in.read(buffer)) != -1) {
            out.write(buffer, 0, count);
        }

        return out.toByteArray();
    }

    /**
     * Feed each new PCM chunk exactly once.
     * Typical chunk size: 1600 samples (100 ms).
     */
    public synchronized void ingest(float[] chunk) {
        if (chunk == null) {
            throw new IllegalArgumentException("Audio chunk is null");
        }
        if (chunk.length == 0) return;

        double[] temp = new double[chunk.length];

        for (int i = 0; i < chunk.length; i++) {
            float value = chunk[i];
            if (!Float.isFinite(value)) {
                throw new IllegalArgumentException(
                        "Audio contains non-finite sample");
            }
            temp[i] = value;
        }

        // Stateful causal cascade; each stage sees the previous stage output.
        for (Filter filter : filters) {
            filter.process(temp);
        }

        int n = temp.length;
        bufferedSamples = Math.min(WINDOW_SAMPLES, bufferedSamples + n);

        if (n >= WINDOW_SAMPLES) {
            int start = n - WINDOW_SAMPLES;

            for (int i = 0; i < WINDOW_SAMPLES; i++) {
                filteredBuffer[i] = (float) temp[start + i];
            }

            pendingSamples = WINDOW_SAMPLES;
        } else {
            System.arraycopy(
                    filteredBuffer, n,
                    filteredBuffer, 0,
                    WINDOW_SAMPLES - n);

            for (int i = 0; i < n; i++) {
                filteredBuffer[WINDOW_SAMPLES - n + i] =
                        (float) temp[i];
            }

            pendingSamples = Math.min(
                    WINDOW_SAMPLES, pendingSamples + n);
        }
    }

    public synchronized boolean isWindowReady() {
        return bufferedSamples >= WINDOW_SAMPLES;
    }

    /**
     * RMS + 100-7000 Hz voice-band power gate.
     * The 100 Hz lower bound is supplied by the HPF.
     */
    public synchronized boolean passesEnergyGate() {
        if (!isWindowReady()) return false;

        double sumSq = 0.0;

        for (float sample : filteredBuffer) {
            sumSq += (double) sample * sample;
        }

        double rms = Math.sqrt(sumSq / WINDOW_SAMPLES);
        double dbfs = rms < 1.0e-9
                ? Double.NEGATIVE_INFINITY
                : 20.0 * Math.log10(rms);

        if (dbfs < rmsThresholdDbfs) return false;

        double yLp = 0.0;
        double bandSumSq = 0.0;

        for (float sample : filteredBuffer) {
            yLp += LP_ALPHA * (sample - yLp);
            bandSumSq += yLp * yLp;
        }

        double bandFraction =
                bandSumSq / (sumSq + 1.0e-12);

        return bandFraction >= voiceBandMinFraction;
    }

    /**
     * Returns null if the window is incomplete or the energy gate fails.
     * Otherwise returns 40 x 101 bin-major features.
     */
    public synchronized float[] computeMel() {
        if (!isWindowReady() || !passesEnergyGate()) {
            return null;
        }

        double peak = 0.0;

        for (float sample : filteredBuffer) {
            peak = Math.max(peak, Math.abs(sample));
        }

        normalizationScale = peak >= 1.0e-6
                ? TARGET_PEAK / peak
                : 1.0;

        int nAdvance = Math.min(
                N_FRAMES, pendingSamples / HOP);

        pendingSamples -= nAdvance * HOP;

        if (!initialized || nAdvance >= N_FRAMES - 3) {
            for (int frame = 0; frame < N_FRAMES; frame++) {
                computeFrame(frame);
            }
            initialized = true;
        } else if (nAdvance > 0) {
            shiftAndRecompute(nAdvance);
        }

        return cmnAndEmit();
    }

    private void shiftAndRecompute(int nAdvance) {
        for (int m = 0; m < N_MELS; m++) {
            System.arraycopy(
                    melPower[m], nAdvance,
                    melPower[m], 0,
                    N_FRAMES - nAdvance);
        }

        computeFrame(0);
        computeFrame(1);

        int start = Math.max(2, N_FRAMES - nAdvance - 2);

        for (int frame = start; frame < N_FRAMES; frame++) {
            computeFrame(frame);
        }
    }

    private void computeFrame(int frame) {
        Arrays.fill(spectrumReal, 0.0);
        Arrays.fill(spectrumImag, 0.0);

        int center = frame * HOP;

        for (int n = 0; n < WIN_LENGTH; n++) {
            int sampleIndex = center + n - 200;
            int reflected = reflect(sampleIndex, WINDOW_SAMPLES);

            spectrumReal[n + 56] =
                    filteredBuffer[reflected] * hann[n];
        }

        fft(spectrumReal, spectrumImag);

        for (int k = 0; k < N_BINS; k++) {
            double re = spectrumReal[k];
            double im = spectrumImag[k];
            powers[k] = re * re + im * im;
        }

        for (int m = 0; m < N_MELS; m++) {
            double energy = 0.0;

            for (int j = 0; j < melBins[m].length; j++) {
                int bin = melBins[m][j];

                if (bin >= 0 && bin < N_BINS) {
                    energy += powers[bin] * melWeights[m][j];
                }
            }

            // Cache raw Mel power; normalization is applied later.
            melPower[m][frame] = energy;
        }
    }

    private float[] cmnAndEmit() {
        double scale2 = normalizationScale * normalizationScale;

        for (int m = 0; m < N_MELS; m++) {
            double sum = 0.0;
            double[] row = melPower[m];

            for (int frame = 0; frame < N_FRAMES; frame++) {
                double normalizedPower = row[frame] * scale2;
                double value = Math.log(
                        Math.max(normalizedPower, LOG_FLOOR));

                output[m * N_FRAMES + frame] = (float) value;
                sum += value;
            }

            double mean = sum / N_FRAMES;

            for (int frame = 0; frame < N_FRAMES; frame++) {
                int index = m * N_FRAMES + frame;
                output[index] -= (float) mean;
            }
        }

        return output.clone();
    }

    public synchronized void reset() {
        for (Filter filter : filters) {
            filter.reset();
        }

        Arrays.fill(filteredBuffer, 0.0f);
        Arrays.fill(output, 0.0f);

        for (double[] row : melPower) {
            Arrays.fill(row, 0.0);
        }

        pendingSamples = 0;
        bufferedSamples = 0;
        initialized = false;
        normalizationScale = 1.0;
    }

    private static int reflect(int index, int length) {
        if (length <= 1) return 0;

        if (index < 0) index = -index;
        if (index >= length) {
            index = 2 * (length - 1) - index;
        }

        if (index < 0) index = 0;
        if (index >= length) index = length - 1;

        return index;
    }

    private static void fft(double[] re, double[] im) {
        int n = re.length;

        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;

            for (; (j & bit) != 0; bit >>= 1) {
                j ^= bit;
            }

            j ^= bit;

            if (i < j) {
                double tr = re[i];
                re[i] = re[j];
                re[j] = tr;

                double ti = im[i];
                im[i] = im[j];
                im[j] = ti;
            }
        }

        for (int len = 2; len <= n; len <<= 1) {
            double angle = -2.0 * Math.PI / len;
            double wLenRe = Math.cos(angle);
            double wLenIm = Math.sin(angle);

            for (int i = 0; i < n; i += len) {
                double wr = 1.0;
                double wi = 0.0;

                for (int j = 0; j < len / 2; j++) {
                    int u = i + j;
                    int v = u + len / 2;

                    double vr = re[v] * wr - im[v] * wi;
                    double vi = re[v] * wi + im[v] * wr;

                    re[v] = re[u] - vr;
                    im[v] = im[u] - vi;
                    re[u] += vr;
                    im[u] += vi;

                    double nextWr = wr * wLenRe - wi * wLenIm;
                    wi = wr * wLenIm + wi * wLenRe;
                    wr = nextWr;
                }
            }
        }
    }
}
