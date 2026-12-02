/***
    Copyright 2026 by Adam Schabtach
    Licensed under the Apache License version 2.0
*/

package edisyn.synth.novationpeak;

import java.text.SimpleDateFormat;
import java.util.*;

/**
   The Peak's user wavetables: messages, the wave payload, rendering and the encoder. A port of
   peak-editor's core/Wave.h and core/WaveCodec.h (FW 2.1.0.8, measured 2026-11-15); see the
   comments there for the evidence.

   <p>Messages (absolute offsets, F0 = 0; bytes 0x09-0x0D are zero):
   <pre>
   wave request (0x46), 15 bytes:  table 0-9 at 0x0B, wave 0-4 at 0x0C
   name request (0x47), 15 bytes:  index 0x40+table at 0x0B
   wave (0x06), 531 bytes:         table at 0x0E, wave at 0x0F, 514-byte payload at 0x10
   name (0x07), 23 bytes:          index at 0x0E, 7 ASCII characters at 0x0F
   </pre>
   The Peak answers a wave request with a 0x06 message identical to the upload of that wave.
   Name indices differ by direction: replies use 0x40+table, uploads the plain table 0-9.

   <p>Payload: 257 values of 14 bits, two's complement, MSB first: DC, then re/im for harmonics
   1-128. The Peak plays x[n] = DC + Σ re·cos(2πhn/256) − im·sin(2πhn/256), as it is: a rendered
   sample beyond about ±8192 wraps (loud garbage), so every wave sent goes through
   {@link #fromSpectrum}, which keeps the rendered peak at or below 8191 and every value within
   ±8191, exactly as peak-editor's coefficientsFromSpectrum does (checked against
   tests/fixtures/edisyn/wave_vectors.json by WavetableHarness).
*/
public final class PeakWave
    {
    private PeakWave() { }

    public static final int CMD_WAVE = 0x06, CMD_NAME = 0x07, CMD_REQUEST_WAVE = 0x46, CMD_REQUEST_NAME = 0x47;
    public static final int WAVE_LENGTH = 531, NAME_MESSAGE_LENGTH = 23, REQUEST_LENGTH = 15;
    public static final int TABLE_OFFSET = 0x0E, WAVE_OFFSET = 0x0F, PAYLOAD_OFFSET = 0x10, PAYLOAD_LENGTH = 514;
    public static final int NAME_INDEX_OFFSET = 0x0E, NAME_TEXT_OFFSET = 0x0F;
    public static final int REQUEST_TABLE_OFFSET = 0x0B, REQUEST_WAVE_OFFSET = 0x0C, REQUEST_NAME_INDEX_OFFSET = 0x0B;
    public static final int TABLES = 10, WAVES = 5, HARMONICS = 128, RENDER_LENGTH = 256, NAME_CHARS = 7;
    public static final int NAME_BASE = 0x40;
    public static final int VALUE_MIN = -8192, VALUE_MAX = 8191;
    public static final double SAFE_PEAK = 8191.0;

    /** cos and sin of 2πk/256: rendering indexes these by (h·n) mod 256, as the C++ does. */
    public static final double[] COS = new double[RENDER_LENGTH], SIN = new double[RENDER_LENGTH];
    static
        {
        for (int k = 0; k < RENDER_LENGTH; k++)
            {
            COS[k] = Math.cos(2.0 * Math.PI * k / RENDER_LENGTH);
            SIN[k] = Math.sin(2.0 * Math.PI * k / RENDER_LENGTH);
            }
        }

    // ======================================================================================
    // Messages

    static byte[] message(int command, int length)
        {
        byte[] m = new byte[length];
        m[0] = (byte)0xF0;
        System.arraycopy(NovationPeak.HEADER, 0, m, 1, NovationPeak.HEADER.length);
        m[8] = (byte)command;
        m[length - 1] = (byte)0xF7;
        return m;
        }

    static boolean zeroGap(byte[] m)
        {
        for (int i = 9; i < TABLE_OFFSET; i++) if (m[i] != 0) return false;
        return true;
        }

    public static byte[] waveRequest(int table, int wave)
        {
        byte[] m = message(CMD_REQUEST_WAVE, REQUEST_LENGTH);
        m[REQUEST_TABLE_OFFSET] = (byte)table;
        m[REQUEST_WAVE_OFFSET] = (byte)wave;
        return m;
        }

    public static byte[] nameRequest(int table)
        {
        byte[] m = message(CMD_REQUEST_NAME, REQUEST_LENGTH);
        m[REQUEST_NAME_INDEX_OFFSET] = (byte)(NAME_BASE + table);
        return m;
        }

    public static byte[] waveMessage(int table, int wave, byte[] payload)
        {
        byte[] m = message(CMD_WAVE, WAVE_LENGTH);
        m[TABLE_OFFSET] = (byte)table;
        m[WAVE_OFFSET] = (byte)wave;
        System.arraycopy(payload, 0, m, PAYLOAD_OFFSET, PAYLOAD_LENGTH);
        return m;
        }

    /** The name as an upload (plain table index). */
    public static byte[] nameUpload(int table, String name) { return nameMessage(table, name); }

    /** The name as the Peak sends it back (index 0x40 + table). */
    public static byte[] nameReply(int table, String name) { return nameMessage(NAME_BASE + table, name); }

    static byte[] nameMessage(int index, String name)
        {
        byte[] m = message(CMD_NAME, NAME_MESSAGE_LENGTH);
        m[NAME_INDEX_OFFSET] = (byte)index;
        for (int i = 0; i < NAME_CHARS; i++)
            {
            char c = name != null && i < name.length() ? name.charAt(i) : ' ';
            m[NAME_TEXT_OFFSET + i] = (byte)(c >= 0x20 && c <= 0x7E ? c : '?');
            }
        return m;
        }

    public static boolean isWaveMessage(byte[] m)
        {
        return m != null && m.length == WAVE_LENGTH && NovationPeak.hasPeakHeader(m) && m[8] == CMD_WAVE
            && (m[WAVE_LENGTH - 1] & 0xFF) == 0xF7 && zeroGap(m)
            && m[TABLE_OFFSET] >= 0 && m[TABLE_OFFSET] < TABLES && m[WAVE_OFFSET] >= 0 && m[WAVE_OFFSET] < WAVES;
        }

    public static boolean isNameMessage(byte[] m)
        {
        return m != null && m.length == NAME_MESSAGE_LENGTH && NovationPeak.hasPeakHeader(m) && m[8] == CMD_NAME
            && (m[NAME_MESSAGE_LENGTH - 1] & 0xFF) == 0xF7 && zeroGap(m) && nameTable(m) >= 0;
        }

    /** A wave or name message from a user table, in either name form. */
    public static boolean isTableMessage(byte[] m) { return isWaveMessage(m) || isNameMessage(m); }

    /** The table 0-9 of a name message, in either form (reply 0x40+t or upload t), or -1. */
    public static int nameTable(byte[] m)
        {
        int index = m[NAME_INDEX_OFFSET];
        int t = index >= NAME_BASE ? index - NAME_BASE : index;
        return t >= 0 && t < TABLES ? t : -1;
        }

    /** True if the name message is in reply form (index 0x40 + table). */
    public static boolean isNameReply(byte[] m) { return m[NAME_INDEX_OFFSET] >= NAME_BASE; }

    public static int tableOf(byte[] m) { return isWaveMessage(m) ? m[TABLE_OFFSET] : isNameMessage(m) ? nameTable(m) : -1; }

    public static boolean isRequest(byte[] m)
        {
        if (m == null || m.length != REQUEST_LENGTH || !NovationPeak.hasPeakHeader(m) || (m[REQUEST_LENGTH - 1] & 0xFF) != 0xF7) return false;
        for (int i = 9; i < REQUEST_LENGTH - 1; i++)
            if (i != REQUEST_TABLE_OFFSET && i != REQUEST_WAVE_OFFSET && m[i] != 0) return false;
        if (m[8] == CMD_REQUEST_WAVE)
            return m[REQUEST_TABLE_OFFSET] >= 0 && m[REQUEST_TABLE_OFFSET] < TABLES && m[REQUEST_WAVE_OFFSET] >= 0 && m[REQUEST_WAVE_OFFSET] < WAVES;
        if (m[8] == CMD_REQUEST_NAME)
            return m[REQUEST_NAME_INDEX_OFFSET] >= NAME_BASE && m[REQUEST_NAME_INDEX_OFFSET] < NAME_BASE + TABLES && m[REQUEST_WAVE_OFFSET] == 0;
        return false;
        }

    /** Splits concatenated sysex into messages (F0 ... F7); anything between messages is dropped. */
    public static byte[][] split(byte[] data)
        {
        List<byte[]> out = new ArrayList<>();
        int start = -1;
        for (int i = 0; data != null && i < data.length; i++)
            {
            int b = data[i] & 0xFF;
            if (b == 0xF0) start = i;
            else if (b == 0xF7 && start >= 0)
                {
                out.add(Arrays.copyOfRange(data, start, i + 1));
                start = -1;
                }
            }
        return out.toArray(new byte[0][]);
        }

    public static byte[] join(byte[][] messages)
        {
        int n = 0;
        for (byte[] m : messages) n += m.length;
        byte[] out = new byte[n];
        int p = 0;
        for (byte[] m : messages) { System.arraycopy(m, 0, out, p, m.length); p += m.length; }
        return out;
        }

    // ======================================================================================
    // Tables

    /** A user table: its index 0-9, a 7-character name and five 514-byte payloads. */
    public static final class Table
        {
        public int table;
        public String name = "       ";
        public final byte[][] waves = new byte[WAVES][];
        }

    /** The table carried by exactly six messages (five waves and the name, any order, either
        name form), or null with the reason in error[0]. Mirrors tableFromMessages in C++. */
    public static Table tableFromMessages(byte[][] messages, String[] error)
        {
        if (messages.length != WAVES + 1) return fail(error, messages.length + " messages, expected 6 (5 waves + name)");
        Table out = new Table();
        int table = -1;
        boolean haveName = false;
        for (byte[] m : messages)
            {
            int t;
            if (isWaveMessage(m))
                {
                t = m[TABLE_OFFSET];
                int w = m[WAVE_OFFSET];
                if (out.waves[w] != null) return fail(error, "wave " + w + " appears twice");
                out.waves[w] = Arrays.copyOfRange(m, PAYLOAD_OFFSET, PAYLOAD_OFFSET + PAYLOAD_LENGTH);
                }
            else if (isNameMessage(m))
                {
                t = nameTable(m);
                if (haveName) return fail(error, "name appears twice");
                haveName = true;
                out.name = nameOf(m);
                }
            else return fail(error, "not a Peak wave or table-name message (" + (m == null ? 0 : m.length) + " bytes)");
            if (table < 0) table = t;
            if (table != t) return fail(error, "messages for more than one table");
            }
        for (byte[] w : out.waves) if (w == null || !haveName) return fail(error, "incomplete table (needs waves 0-4 and the name)");
        out.table = table;
        return out;
        }

    static Table fail(String[] error, String why)
        {
        if (error != null && error.length > 0) error[0] = why;
        return null;
        }

    public static String nameOf(byte[] nameMessage)
        {
        char[] c = new char[NAME_CHARS];
        for (int i = 0; i < NAME_CHARS; i++) c[i] = (char)(nameMessage[NAME_TEXT_OFFSET + i] & 0x7F);
        return new String(c);
        }

    /** The messages of a backup file, as peak-editor writes them: the five waves, then the name in reply form. */
    public static byte[][] backupMessages(Table t)
        {
        byte[][] out = new byte[WAVES + 1][];
        for (int w = 0; w < WAVES; w++) out[w] = waveMessage(t.table, w, t.waves[w]);
        out[WAVES] = nameReply(t.table, t.name);
        return out;
        }

    /** The messages of an upload: the name (plain index) first, then the five waves. */
    public static byte[][] uploadMessages(Table t)
        {
        byte[][] out = new byte[WAVES + 1][];
        out[0] = nameUpload(t.table, t.name);
        for (int w = 0; w < WAVES; w++) out[w + 1] = waveMessage(t.table, w, t.waves[w]);
        return out;
        }

    /** The payload of every unused user table on FW 2.1.0.8: im_1 = 8191, everything else 0. */
    public static byte[] defaultPayload()
        {
        byte[] p = new byte[PAYLOAD_LENGTH];
        p[4] = 0x3F;
        p[5] = 0x7F;
        return p;
        }

    /** True if all five waves are the default sine (what peak-editor calls an unused table). */
    public static boolean isDefaultTable(Table t)
        {
        byte[] d = defaultPayload();
        for (byte[] w : t.waves) if (!Arrays.equals(w, d)) return false;
        return true;
        }

    /** "20261125-120357413", local time, as peak-editor's timestampTag names backups. */
    public static String timestampTag(Date when)
        {
        return new SimpleDateFormat("yyyyMMdd-HHmmssSSS").format(when);
        }

    /** "table01.syx" for table 0. */
    public static String tableFileName(int table) { return String.format("table%02d.syx", table + 1); }

    // ======================================================================================
    // Payload

    /** Integer coefficients: dc, then re[0..127] and im[0..127] for harmonics 1..128. */
    public static final class Coefficients
        {
        public int dc;
        public final int[] re = new int[HARMONICS], im = new int[HARMONICS];
        }

    static int readValue(byte[] p, int i)
        {
        int u = (p[2 * i] & 0x7F) << 7 | (p[2 * i + 1] & 0x7F);
        return u >= 8192 ? u - 16384 : u;
        }

    static void writeValue(byte[] p, int i, int v)
        {
        int u = Math.max(VALUE_MIN, Math.min(VALUE_MAX, v)) & 0x3FFF;
        p[2 * i] = (byte)(u >> 7);
        p[2 * i + 1] = (byte)(u & 0x7F);
        }

    public static Coefficients decode(byte[] payload)
        {
        Coefficients c = new Coefficients();
        c.dc = readValue(payload, 0);
        for (int h = 0; h < HARMONICS; h++)
            {
            c.re[h] = readValue(payload, 1 + 2 * h);
            c.im[h] = readValue(payload, 2 + 2 * h);
            }
        return c;
        }

    /** Values are clamped to -8192..8191. */
    public static byte[] encode(Coefficients c)
        {
        byte[] p = new byte[PAYLOAD_LENGTH];
        writeValue(p, 0, c.dc);
        for (int h = 0; h < HARMONICS; h++)
            {
            writeValue(p, 1 + 2 * h, c.re[h]);
            writeValue(p, 2 + 2 * h, c.im[h]);
            }
        return p;
        }

    /** The 256 samples the Peak plays, in payload units. Same summation order as the C++. */
    public static double[] render(double dc, double[] re, double[] im)
        {
        double[] x = new double[RENDER_LENGTH];
        Arrays.fill(x, dc);
        for (int h = 1; h <= HARMONICS; h++)
            {
            double r = re[h - 1], i = im[h - 1];
            if (r == 0.0 && i == 0.0) continue;
            for (int n = 0; n < RENDER_LENGTH; n++)
                {
                int k = (h * n) % RENDER_LENGTH;
                x[n] += r * COS[k] - i * SIN[k];
                }
            }
        return x;
        }

    public static double[] render(Coefficients c) { return render(c.dc, toDouble(c.re), toDouble(c.im)); }

    static double[] toDouble(int[] v)
        {
        double[] d = new double[v.length];
        for (int i = 0; i < v.length; i++) d[i] = v[i];
        return d;
        }

    static double peakOf(double[] x)
        {
        double m = 0.0;
        for (double v : x) m = Math.max(m, Math.abs(v));
        return m;
        }

    public static double renderedPeak(Coefficients c) { return peakOf(render(c)); }

    /** std::lround: half away from zero. */
    static long lround(double v)
        {
        double a = Math.abs(v);
        long r = (long)a;
        if (a - r >= 0.5) r++;
        return v < 0 ? -r : r;
        }

    static int q(double v, double g)
        {
        long r = lround(v * g);
        return (int)Math.max(VALUE_MIN, Math.min(VALUE_MAX, r));
        }

    static Coefficients rounded(double dc, double[] re, double[] im, double g)
        {
        Coefficients c = new Coefficients();
        c.dc = q(dc, g);
        for (int h = 0; h < HARMONICS; h++)
            {
            c.re[h] = q(re[h], g);
            c.im[h] = q(im[h], g);
            }
        return c;
        }

    /** Scales a spectrum as far as both limits allow and rounds it, exactly as
        coefficientsFromSpectrum does: every harmonic is kept, but im_128 (silent at 256 samples)
        is written as 0; the gain is the largest that keeps the
        rendered peak at or below target and every value within ±8191; it then steps down by
        0.9999 until the rounded result fits. A silent spectrum gives all zeros. */
    public static Coefficients fromSpectrum(double dc, double[] reIn, double[] imIn, double target)
        {
        double[] re = Arrays.copyOf(reIn, HARMONICS), im = Arrays.copyOf(imIn, HARMONICS);
        im[HARMONICS - 1] = 0.0;

        double p = peakOf(render(dc, re, im));
        if (p < 1e-12) return new Coefficients();

        double largest = Math.abs(dc);
        for (int h = 0; h < HARMONICS; h++) largest = Math.max(largest, Math.max(Math.abs(re[h]), Math.abs(im[h])));
        double g = Math.min(target / p, VALUE_MAX / largest);

        Coefficients c = rounded(dc, re, im, g);
        for (int i = 0; i < 1000 && renderedPeak(c) > target; i++)
            {
            g *= 0.9999;
            c = rounded(dc, re, im, g);
            }
        return c;
        }

    public static Coefficients fromSpectrum(double dc, double[] re, double[] im) { return fromSpectrum(dc, re, im, SAFE_PEAK); }

    // ======================================================================================
    // WAV import: one cycle of any length to coefficients (a port of analyseCycle in
    // core/WaveSynth.cpp and coefficientsFromCycle in core/WaveCodec.cpp)

    /** sinAmp[k-1] and cosAmp[k-1] of harmonics k = 1..128 (k <= n/2 only) of one cycle, by a
        direct DFT: amplitude 2/n, or 1/n at exactly n/2, where the sine term is zero. */
    public static double[][] analyseCycle(float[] x)
        {
        double[] sinAmp = new double[HARMONICS], cosAmp = new double[HARMONICS];
        int n = x.length;
        for (int k = 1; k <= HARMONICS && 2 * k <= n; k++)
            {
            double a = 0.0, b = 0.0;
            for (int i = 0; i < n; i++)
                {
                double th = 2.0 * Math.PI * k * i / n;
                a += x[i] * Math.sin(th);
                b += x[i] * Math.cos(th);
                }
            double norm = (2 * k == n) ? 1.0 / n : 2.0 / n;
            sinAmp[k - 1] = a * norm;
            cosAmp[k - 1] = b * norm;
            }
        return new double[][] { sinAmp, cosAmp };
        }

    /** One cycle of any length to the integer coefficients the Peak plays: DC (the mean) and
        harmonics 1..128, scaled to full level by fromSpectrum, as Components does each wave. */
    public static Coefficients fromCycle(float[] x)
        {
        if (x.length == 0) return new Coefficients();
        double sum = 0.0;
        for (float v : x) sum += v;
        double dc = sum / x.length;
        double[][] s = analyseCycle(x);
        double[] re = new double[HARMONICS], im = new double[HARMONICS];
        for (int h = 0; h < HARMONICS; h++)
            {
            re[h] = s[1][h];
            im[h] = -s[0][h];
            }
        return fromSpectrum(dc, re, im);
        }

    /** A table from a WAV's samples holding five equal single cycles, one per wave (as
        tableFromWav with layout Five), or null with the reason in error[0]. */
    public static Table tableFromFiveCycles(float[] samples, String name, int table, String[] error)
        {
        int n = samples.length;
        if (n < 2 * WAVES) return fail(error, "the file has no audio (or under 10 samples)");
        if (n % WAVES != 0) return fail(error, "its length (" + n + " samples) is not five equal cycles");
        int f = n / WAVES;
        Table t = new Table();
        t.table = table;
        StringBuilder nm = new StringBuilder();
        for (int i = 0; i < Math.min(NAME_CHARS, name.length()); i++)
            {
            char c = name.charAt(i);
            nm.append(c >= 0x20 && c <= 0x7E ? c : '?');
            }
        while (nm.length() < NAME_CHARS) nm.append(' ');
        t.name = nm.toString();
        for (int w = 0; w < WAVES; w++)
            t.waves[w] = encode(fromCycle(Arrays.copyOfRange(samples, w * f, (w + 1) * f)));
        return t;
        }

    /** True if two renders sound the same: correlation at least 0.9999 and peaks within 1%
        (two silent waves are the same). */
    public static boolean similar(double[] a, double[] b)
        {
        double pa = peakOf(a), pb = peakOf(b);
        if (pa < 1e-9 || pb < 1e-9) return pa < 1e-9 && pb < 1e-9;
        if (Math.abs(pa - pb) > 0.01 * Math.max(pa, pb)) return false;
        return correlation(a, b) >= 0.9999;
        }

    public static double correlation(double[] a, double[] b)
        {
        double ma = 0, mb = 0;
        for (int i = 0; i < a.length; i++) { ma += a[i]; mb += b[i]; }
        ma /= a.length; mb /= b.length;
        double sab = 0, saa = 0, sbb = 0;
        for (int i = 0; i < a.length; i++)
            {
            double x = a[i] - ma, y = b[i] - mb;
            sab += x * y; saa += x * x; sbb += y * y;
            }
        if (saa == 0 || sbb == 0) return saa == sbb ? 1.0 : 0.0;
        return sab / Math.sqrt(saa * sbb);
        }

    // ======================================================================================
    // Level and phase (the editor's parameters)

    /** Levels are 0-360: 0 is off, 360 is a magnitude of 8191·√2 (re = im = 8191), 0.25 dB per step. */
    public static final int LEVEL_MAX = 360;
    public static final double LEVEL_REFERENCE = 8191.0 * Math.sqrt(2.0);
    public static final double DB_PER_STEP = 0.25;

    public static int levelOf(double magnitude)
        {
        if (magnitude <= 0.0) return 0;
        long l = Math.round(LEVEL_MAX + 20.0 * Math.log10(magnitude / LEVEL_REFERENCE) / DB_PER_STEP);
        return (int)Math.max(1, Math.min(LEVEL_MAX, l));
        }

    public static double magnitudeOf(int level)
        {
        if (level <= 0) return 0.0;
        return LEVEL_REFERENCE * Math.pow(10.0, (level - LEVEL_MAX) * DB_PER_STEP / 20.0);
        }

    /** Degrees 0-359, with re = m·cos φ and im = m·sin φ (so the harmonic plays as m·cos(θ + φ)). */
    public static int phaseOf(int re, int im)
        {
        if (re == 0 && im == 0) return 0;
        long d = Math.round(Math.toDegrees(Math.atan2(im, re)));
        return (int)(((d % 360) + 360) % 360);
        }
    }
