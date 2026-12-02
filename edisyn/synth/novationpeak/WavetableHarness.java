/***
    Copyright 2026 by Adam Schabtach
    Licensed under the Apache License version 2.0
*/

package edisyn.synth.novationpeak;

import edisyn.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import javax.sound.midi.*;

/**
   Headless tests for the Novation Peak wavetable editor. Not part of Edisyn's UI.

       java -cp libraries/coremidi4j-1.6.jar:. edisyn.synth.novationpeak.WavetableHarness /path/to/peak-editor

   The encoder against tests/fixtures/edisyn/wave_vectors.json (peak-editor's
   coefficientsFromSpectrum, exactly), a round trip over every user table in peak-editor's
   backups/waves and captures/waves, the six-request read, the audition table (backup first,
   then uploads to it only), the outbound guard, and the mutation policy. Exit status 0 when
   everything passes.
*/
public class WavetableHarness
    {
    static int failures = 0, checks = 0;
    /** Everything any editor in this run was allowed to send. */
    static final List<Object> allSent = new ArrayList<>();

    static void check(boolean ok, String what)
        {
        checks++;
        if (!ok)
            {
            failures++;
            if (failures <= 40) System.out.println("FAIL: " + what);
            }
        }

    public static void main(String[] args)
        {
        try { run(args); }
        catch (Throwable t) { t.printStackTrace(System.out); System.out.println("WAVETABLE HARNESS CRASHED"); System.exit(3); }
        }

    static void run(String[] args) throws Exception
        {
        if (args.length != 1 && !(args.length == 4 && (args[1].equals("--snapshot") || args[1].equals("--import"))))
            { System.err.println("usage: WavetableHarness <peak-editor dir> [--snapshot <table.syx> <png dir> | --import <five-cycle.wav> <out.syx>]"); System.exit(2); }
        Path repo = Paths.get(args[0]);
        if (args.length == 4 && args[1].equals("--import"))
            {
            // The table Import WAV makes of a file, as it would be uploaded to the audition table
            // (User 10), for recording at the synth (tools/wavecal/make_import_run.py).
            NovationPeakWavetable.testMode = true;
            NovationPeakWavetable s = newSynth();
            s.getModel().set("number", 9);
            String error = s.importWav(new File(args[2]));
            if (error != null) { System.err.println(args[2] + ": " + error); System.exit(1); }
            Files.write(Paths.get(args[3]), PeakWave.join(PeakWave.uploadMessages(s.tableOf(s.getModel(), 9))));
            System.out.println("wrote " + args[3] + " (\"" + s.getModel().get("name", "") + "\", User 10)");
            System.exit(0);
            }
        if (args.length == 4)
            {
            NovationPeakWavetable.testMode = true;
            NovationPeakWavetable s = newSynth();
            check(s.parse(Files.readAllBytes(Paths.get(args[2])), true) == Synth.PARSE_SUCCEEDED, "snapshot table loads");
            PeakHarness.snapshotTabs(s, Paths.get(args[3]));
            System.exit(failures == 0 ? 0 : 1);
            }

        Path folder = Files.createTempDirectory("peak-wavetable-harness");
        Files.createDirectories(folder.resolve("backups/waves"));
        NovationPeakWavetable.testMode = true;
        NovationPeakWavetable.testFolder = folder.toFile();

        NovationPeakWavetable synth = newSynth();
        check(synth.getModel().get("name", "").equals("Sine   "), "init table loaded (name '" + synth.getModel().get("name", "") + "')");
        check(PeakWave.isDefaultTable(synth.tableOf(synth.getModel(), 9)), "init table is the default sine, byte for byte");

        // The Shape hint on each Wave tab agrees with the measured crossfade the preview uses.
        for (int w = 1; w <= PeakWave.WAVES; w++)
            {
            double[] weights = WaveViews.shapeWeights(NovationPeakWavetable.shapeAlone(w));
            double expected = w < PeakWave.WAVES ? 1.0 : 31.0 / 32.0;
            check(Math.abs(weights[w - 1] - expected) < 1e-12, "wave " + w + " is " + expected + " of the sound at Shape " + NovationPeakWavetable.shapeAlone(w));
            check(NovationPeakWavetable.shapeHint(w).contains("Shape " + NovationPeakWavetable.shapeAlone(w)), "wave " + w + " hint names Shape " + NovationPeakWavetable.shapeAlone(w));
            }

        int vectors = codec(repo.resolve("tests/fixtures/edisyn/wave_vectors.json"));
        System.out.println("codec: " + vectors + " cases match peak-editor exactly");
        List<Model> pool = new ArrayList<>();
        int tables = roundTrip(repo, pool);
        System.out.println("round trip: " + tables + " tables");
        int imported = wavImport(repo, folder);
        System.out.println("wav import: " + imported + " fixture tables match peak-editor");
        requests();
        System.out.println("requests: done");
        audition();
        System.out.println("audition and guard: done");
        policy(pool);
        System.out.println("policy: done");

        for (Object o : allSent)
            {
            byte[] raw = o instanceof byte[] ? (byte[])o : ((MidiMessage)o).getMessage();
            if ((raw[0] & 0xFF) == 0xF0)
                {
                check(!(NovationPeak.hasPeakHeader(raw) && (raw[8] == 0x00 || raw[8] == 0x01)), "a patch message went out");
                check(PeakWave.isRequest(raw) || PeakWave.isWaveMessage(raw) || PeakWave.isNameMessage(raw), "an unknown sysex went out");
                }
            else
                {
                int status = raw[0] & 0xF0;
                check(status != 0xC0, "a program change went out");
                check(!(status == 0xB0 && (raw[1] == 0 || raw[1] == 32)), "a bank select went out");
                }
            }
        System.out.println("everything sent: " + allSent.size() + " messages, all allowed");

        System.out.println((failures == 0 ? "WAVETABLE HARNESS OK" : "WAVETABLE HARNESS FAILED") + ": " + checks + " checks, " + failures + " failures");
        System.exit(failures == 0 ? 0 : 1);
        }

    // ------------------------------------------------------------------------------------
    // Import WAV

    /** A WAV of one channel's samples (plus a second channel of other values if stereo), in
        the given format, for the reader checks. */
    static byte[] wavBytes(float[] x, int bits, boolean isFloat, boolean stereo, boolean extensible)
        {
        int ch = stereo ? 2 : 1, bytesPer = bits / 8, block = ch * bytesPer;
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        java.util.function.BiConsumer<Long, Integer> le = (v, n) -> { for (int i = 0; i < n; i++) o.write((int)(v >> (8 * i)) & 0xFF); };
        o.writeBytes("RIFF".getBytes()); le.accept(0L, 4); o.writeBytes("WAVE".getBytes());
        o.writeBytes("fmt ".getBytes()); le.accept((long)(extensible ? 40 : 16), 4);
        le.accept((long)(extensible ? 0xFFFE : isFloat ? 3 : 1), 2); le.accept((long)ch, 2); le.accept(48000L, 4);
        le.accept(48000L * block, 4); le.accept((long)block, 2); le.accept((long)bits, 2);
        if (extensible) { le.accept(22L, 2); le.accept((long)bits, 2); le.accept(1L, 4); le.accept((long)(isFloat ? 3 : 1), 2); for (int i = 0; i < 14; i++) o.write(0); }
        o.writeBytes("LIST".getBytes()); le.accept(3L, 4); o.writeBytes(new byte[] { 'a', 'b', 'c', 0 });   // odd chunk + pad
        o.writeBytes("data".getBytes()); le.accept((long)x.length * block, 4);
        for (int f = 0; f < x.length; f++)
            for (int c = 0; c < ch; c++)
                {
                double v = c == 0 ? x[f] : -0.5 * x[f];
                if (isFloat && bits == 32) le.accept((long)Float.floatToIntBits((float)v), 4);
                else if (isFloat) le.accept(Double.doubleToLongBits(v), 8);
                else if (bits == 8) o.write((int)Math.max(0, Math.min(255, Math.round(v * 128.0) + 128)));
                else le.accept(Math.max(-(1L << (bits - 1)), Math.min((1L << (bits - 1)) - 1, Math.round(v * (1L << (bits - 1))))), bytesPer);
                }
        byte[] b = o.toByteArray();
        long riff = b.length - 8;
        for (int i = 0; i < 4; i++) b[4 + i] = (byte)(riff >> (8 * i));
        return b;
        }

    static float[] fiveCycles(int n, java.util.function.IntFunction<java.util.function.DoubleUnaryOperator> wave)
        {
        float[] x = new float[5 * n];
        for (int w = 0; w < 5; w++)
            for (int i = 0; i < n; i++) x[w * n + i] = (float)wave.apply(w).applyAsDouble((double)i / n);
        return x;
        }

    @SuppressWarnings("unchecked")
    static int wavImport(Path repo, Path tmp) throws Exception
        {
        // 1. The same tables as peak-editor's tableFromWav (Five), within 1 per value.
        Path fixture = repo.resolve("tests/fixtures/edisyn/wav_import_vectors.json");
        Map<String, Object> j = (Map<String, Object>)new PeakHarness.Json(new String(Files.readAllBytes(fixture), "UTF-8")).value();
        int n = 0, exact = 0, values = 0;
        for (Object o : (List<Object>)j.get("tables"))
            {
            Map<String, Object> t = (Map<String, Object>)o;
            String file = (String)t.get("file");
            PeakWav.Data wav = PeakWav.read(repo.resolve(file).toFile());
            check(wav.error == null, file + ": " + wav.error);
            if (wav.error != null) continue;
            String stem = Paths.get(file).getFileName().toString().replaceAll("\\.wav$", "");
            String[] err = new String[1];
            PeakWave.Table got = PeakWave.tableFromFiveCycles(wav.samples, stem, 9, err);
            check(got != null, file + ": " + err[0]);
            if (got == null) continue;
            check(got.name.equals(t.get("name")), file + ": name '" + got.name + "', expected '" + t.get("name") + "'");
            List<Object> waves = (List<Object>)t.get("waves");
            for (int w = 0; w < PeakWave.WAVES; w++)
                {
                Map<String, Object> e = (Map<String, Object>)waves.get(w);
                PeakWave.Coefficients c = PeakWave.decode(got.waves[w]);
                int[] er = ints(e.get("re")), ei = ints(e.get("im"));
                int edc = ((Number)e.get("dc")).intValue();
                int worst = Math.abs(c.dc - edc);
                for (int h = 0; h < PeakWave.HARMONICS; h++) worst = Math.max(worst, Math.max(Math.abs(c.re[h] - er[h]), Math.abs(c.im[h] - ei[h])));
                check(worst <= 1, file + " wave " + (w + 1) + ": a value differs by " + worst + " from tableFromWav");
                PeakWave.Coefficients ec = new PeakWave.Coefficients();
                ec.dc = edc; System.arraycopy(er, 0, ec.re, 0, er.length); System.arraycopy(ei, 0, ec.im, 0, ei.length);
                double corr = PeakWave.correlation(PeakWave.render(c), PeakWave.render(ec));
                check(corr >= 0.99999 || (PeakWave.renderedPeak(c) < 1e-9 && PeakWave.renderedPeak(ec) < 1e-9), file + " wave " + (w + 1) + ": correlation " + corr);
                check(PeakWave.renderedPeak(c) <= PeakWave.SAFE_PEAK, file + " wave " + (w + 1) + ": rendered peak " + PeakWave.renderedPeak(c));
                if (worst == 0) exact++;
                values++;
                }
            n++;
            }
        System.out.println("  " + exact + " of " + values + " waves identical to tableFromWav, the rest within 1 per value");

        // 2. The reader: every format gives the same cycle, within its quantisation.
        float[] ref = fiveCycles(500, w -> t -> 0.8 * Math.sin(2 * Math.PI * (w + 1) * t) + 0.1 * (2 * t - 1));
        int[][] formats = { { 8, 0 }, { 16, 0 }, { 24, 0 }, { 32, 0 }, { 32, 1 }, { 64, 1 } };
        PeakWave.Table refTable = PeakWave.tableFromFiveCycles(ref, "ref", 9, new String[1]);
        for (int[] f : formats)
            for (int variant = 0; variant < 3; variant++)
                {
                boolean stereo = variant == 1, ext = variant == 2;
                String what = f[0] + "-bit " + (f[1] == 1 ? "float" : "PCM") + (stereo ? " stereo" : "") + (ext ? " extensible" : "");
                PeakWav.Data d = PeakWav.parse(wavBytes(ref, f[0], f[1] == 1, stereo, ext));
                check(d.error == null && d.samples.length == ref.length, what + ": " + d.error);
                if (d.error != null) continue;
                double tol = f[1] == 1 ? 1e-7 : 1.0 / (1L << (f[0] - 1)) + 1e-7;
                double maxErr = 0;
                for (int i = 0; i < ref.length; i++) maxErr = Math.max(maxErr, Math.abs(d.samples[i] - ref[i]));
                check(maxErr <= tol, what + ": channel 0 differs by " + maxErr);
                if (f[0] >= 16)
                    {
                    PeakWave.Table t = PeakWave.tableFromFiveCycles(d.samples, "ref", 9, new String[1]);
                    for (int w = 0; w < PeakWave.WAVES; w++)
                        check(PeakWave.correlation(PeakWave.render(PeakWave.decode(t.waves[w])), PeakWave.render(PeakWave.decode(refTable.waves[w]))) >= 0.99999,
                              what + " wave " + (w + 1) + " encodes differently");
                    }
                }

        // 3. Known spectra: a sine, a cosine and the Nyquist alternation land where they should,
        //    and cycles at different levels all come out at full level (each wave on its own).
        float[] known = new float[5 * 256];
        for (int i = 0; i < 256; i++)
            {
            known[i] = (float)(0.5 * Math.sin(2 * Math.PI * i / 256));
            known[256 + i] = (float)(0.5 * Math.cos(2 * Math.PI * i / 256));
            known[512 + i] = i % 2 == 0 ? 0.25f : -0.25f;
            known[768 + i] = (float)(0.02 * Math.sin(2 * Math.PI * 3 * i / 256));
            known[1024 + i] = (float)(0.9 * (2.0 * i / 256 - 1));
            }
        PeakWave.Table kt = PeakWave.tableFromFiveCycles(known, "known", 9, new String[1]);
        PeakWave.Coefficients k0 = PeakWave.decode(kt.waves[0]), k1 = PeakWave.decode(kt.waves[1]), k2 = PeakWave.decode(kt.waves[2]), k3 = PeakWave.decode(kt.waves[3]);
        check(k0.im[0] == -8191 && Math.abs(k0.re[0]) <= 1, "a sine imports as im_1 = -8191 (got " + k0.re[0] + "/" + k0.im[0] + ")");
        check(k1.re[0] == 8191 && Math.abs(k1.im[0]) <= 1, "a cosine imports as re_1 = 8191 (got " + k1.re[0] + "/" + k1.im[0] + ")");
        check(k2.re[127] == 8191 && k2.im[127] == 0 && k2.re[0] == 0, "the alternation at 256 samples imports as re_128 = 8191 (got " + k2.re[127] + ")");
        check(k3.im[2] == -8191, "a quiet third harmonic comes out at full level (got " + k3.im[2] + ")");
        for (int w = 0; w < PeakWave.WAVES; w++)
            {
            PeakWave.Coefficients c = PeakWave.decode(kt.waves[w]);
            int largest = Math.abs(c.dc);
            for (int h = 0; h < PeakWave.HARMONICS; h++) largest = Math.max(largest, Math.max(Math.abs(c.re[h]), Math.abs(c.im[h])));
            check(PeakWave.renderedPeak(c) > 0.98 * PeakWave.SAFE_PEAK || largest >= PeakWave.VALUE_MAX - 2, "known wave " + (w + 1) + " is at full level");
            }

        // 4. The editor: importWav loads the table under the file's name, as one undo step, and
        //    refuses bad files with the model untouched.
        NovationPeakWavetable synth = newSynth();
        synth.getUndo().setWillPush(true);
        synth.getModel().set("number", 4);
        Model before = synth.getModel().copy();
        Path good = tmp.resolve("Bright Saws.wav");
        Files.write(good, wavBytes(known, 24, false, false, false));
        check(synth.importWav(good.toFile()) == null, "importWav loads a five-cycle file");
        check(synth.getModel().get("name", "").equals("Bright "), "the name comes from the file name (got '" + synth.getModel().get("name", "") + "')");
        check(synth.getModel().get("number", -1) == 4, "the table number is kept");
        PeakWave.Table loaded = synth.tableOf(synth.getModel(), 4);
        for (int w = 0; w < PeakWave.WAVES; w++)
            {
            PeakWave.Coefficients c = PeakWave.decode(loaded.waves[w]);
            check(PeakWave.renderedPeak(c) <= PeakWave.SAFE_PEAK, "imported wave " + (w + 1) + " stays within the safe peak");
            check(PeakWave.correlation(PeakWave.render(c), PeakWave.render(PeakWave.decode(kt.waves[w]))) >= 0.9999 || PeakWave.renderedPeak(c) < 1e-9,
                  "imported wave " + (w + 1) + " is sent as imported");
            }
        synth.doUndo(false);
        check(synth.getModel().get("name", "").equals(before.get("name", "")) && NovationPeakWavetable.sameSound(synth.getModel(), before), "one undo restores the previous table");
        Model kept = synth.getModel().copy();
        byte[] goodBytes = wavBytes(known, 24, false, false, false);
        byte[][] bad =
            {
            "not a wav at all".getBytes(),
            Arrays.copyOf(goodBytes, goodBytes.length - 100),                                   // data runs past the end
            wavBytes(Arrays.copyOf(known, known.length - 3), 24, false, false, false),          // not five equal cycles
            wavBytes(new float[0], 16, false, false, false),                                    // no audio
            };
        byte[] adpcm = goodBytes.clone(); adpcm[20] = 2;                                         // format code 2
        byte[] bits12 = wavBytes(known, 16, false, false, false); bits12[34] = 12;               // 12-bit
        List<byte[]> bads = new ArrayList<>(Arrays.asList(bad)); bads.add(adpcm); bads.add(bits12);
        List<String> reasons = new ArrayList<>();
        for (int i = 0; i < bads.size(); i++)
            {
            Path f = tmp.resolve("bad" + i + ".wav");
            Files.write(f, bads.get(i));
            String why = synth.importWav(f.toFile());
            reasons.add(why);
            check(why != null, "bad file " + i + " is refused");
            check(NovationPeakWavetable.sameSound(synth.getModel(), kept) && synth.getModel().get("name", "").equals(kept.get("name", "")), "bad file " + i + " leaves the table unchanged (" + why + ")");
            }
        System.out.println("  bad files refused: " + String.join("; ", reasons));
        synth.getUndo().setWillPush(false);
        return n;
        }

    static NovationPeakWavetable newSynth()
        {
        NovationPeakWavetable s = new NovationPeakWavetable();
        s.setSendMIDI(false);
        s.getUndo().setWillPush(false);
        return s;
        }

    // ------------------------------------------------------------------------------------
    @SuppressWarnings("unchecked")
    static int codec(Path fixture) throws IOException
        {
        Map<String, Object> j = (Map<String, Object>)new PeakHarness.Json(new String(Files.readAllBytes(fixture), "UTF-8")).value();
        Map<String, Object> trig = (Map<String, Object>)j.get("trig");
        List<Object> cos = (List<Object>)trig.get("cos"), sin = (List<Object>)trig.get("sin");
        for (int k = 0; k < PeakWave.RENDER_LENGTH; k++)
            {
            check(Double.doubleToRawLongBits(PeakWave.COS[k]) == Long.parseUnsignedLong((String)cos.get(k), 16), "cos table differs from C++ at " + k);
            check(Double.doubleToRawLongBits(PeakWave.SIN[k]) == Long.parseUnsignedLong((String)sin.get(k), 16), "sin table differs from C++ at " + k);
            }
        int n = 0;
        for (Object o : (List<Object>)j.get("cases"))
            {
            Map<String, Object> c = (Map<String, Object>)o;
            Map<String, Object> in = (Map<String, Object>)c.get("in"), out = (Map<String, Object>)c.get("out");
            PeakWave.Coefficients got = PeakWave.fromSpectrum(((Number)in.get("dc")).doubleValue(), doubles(in.get("re")), doubles(in.get("im")),
                ((Number)c.get("target")).doubleValue());
            int[] re = ints(out.get("re")), im = ints(out.get("im"));
            boolean same = got.dc == ((Number)out.get("dc")).intValue() && Arrays.equals(got.re, re) && Arrays.equals(got.im, im);
            check(same, "encoder differs from coefficientsFromSpectrum for '" + c.get("name") + "'");
            n++;
            }
        // Payload encode/decode round trip, including the extremes.
        PeakWave.Coefficients c = new PeakWave.Coefficients();
        c.dc = -8192; c.re[0] = 8191; c.im[0] = -1; c.re[127] = 1; c.im[126] = -8192;
        PeakWave.Coefficients back = PeakWave.decode(PeakWave.encode(c));
        check(back.dc == c.dc && Arrays.equals(back.re, c.re) && Arrays.equals(back.im, c.im), "payload round trip");
        check(Arrays.equals(PeakWave.decode(PeakWave.defaultPayload()).im, sine()), "default payload is im1 = 8191");
        return n;
        }

    static int[] sine() { int[] im = new int[PeakWave.HARMONICS]; im[0] = 8191; return im; }

    @SuppressWarnings("unchecked")
    static double[] doubles(Object o)
        {
        List<Object> l = (List<Object>)o;
        double[] d = new double[l.size()];
        for (int i = 0; i < d.length; i++) d[i] = ((Number)l.get(i)).doubleValue();
        return d;
        }

    static int[] ints(Object o)
        {
        double[] d = doubles(o);
        int[] v = new int[d.length];
        for (int i = 0; i < d.length; i++) v[i] = (int)d[i];
        return v;
        }

    // ------------------------------------------------------------------------------------
    /** Every complete table in the .syx files under backups/waves and captures/waves. */
    static List<byte[][]> tables(Path repo) throws IOException
        {
        List<Path> files = new ArrayList<>();
        for (String root : new String[] { "backups/waves", "captures/waves" })
            try (java.util.stream.Stream<Path> s = Files.walk(repo.resolve(root)))
                {
                s.filter(p -> p.toString().endsWith(".syx")).sorted().forEach(files::add);
                }
        List<byte[][]> out = new ArrayList<>();
        for (Path f : files)
            {
            byte[][] m = PeakWave.split(Files.readAllBytes(f));
            for (int i = 0; i < m.length; )
                {
                int next = NovationPeakWavetableRec.getNextSysexPatchGroup(m, i);
                if (next > i) { out.add(Arrays.copyOfRange(m, i, next)); i = next; }
                else i++;
                }
            }
        return out;
        }

    static int roundTrip(Path repo, List<Model> pool) throws IOException
        {
        NovationPeakWavetable a = newSynth(), b = newSynth();
        List<byte[][]> all = tables(repo);
        check(all.size() >= 80, "found only " + all.size() + " tables");
        int defaults = 0;
        double worst = 1.0;
        for (byte[][] messages : all)
            {
            PeakWave.Table original = PeakWave.tableFromMessages(messages, null);
            String where = "User " + (original.table + 1) + " \"" + original.name.trim() + "\"";
            for (byte[] m : messages) check(NovationPeakWavetableRec.recognize(m), where + ": a message is not recognized");
            byte[] joined = PeakWave.join(messages);
            check(NovationPeakWavetableRec.recognize(joined), where + ": the whole table is not recognized");
            check(!NovationPeakRec.recognize(joined) && !NovationPeakRec.recognize(messages[0]), where + ": the patch editor claims it");

            check(a.parse(joined, true) == Synth.PARSE_SUCCEEDED, where + ": joined parse failed");
            for (int i = 0; i < messages.length; i++)
                {
                int r = b.parse(messages[i], false);
                check(r == (i == messages.length - 1 ? Synth.PARSE_SUCCEEDED : Synth.PARSE_INCOMPLETE), where + ": message " + i + " parse gave " + r);
                }
            for (String k : a.getModel().getKeys())
                check(a.getModel().isString(k) ? a.getModel().get(k, "").equals(b.getModel().get(k, ""))
                                               : a.getModel().get(k, 0) == b.getModel().get(k, 0), where + ": " + k + " differs between joined and one-at-a-time parses");
            check(a.getModel().get("number", -1) == original.table, where + ": number not set");

            PeakWave.Table sent = a.tableOf(a.getModel(), original.table);
            check(sent.name.equals(original.name.replaceAll("[^ -~]", " ")), where + ": name changed to '" + sent.name + "'");
            check(Arrays.deepEquals(PeakWave.uploadMessages(sent), PeakWave.uploadMessages(a.tableOf(a.getModel(), original.table))), where + ": emit not deterministic");
            if (PeakWave.isDefaultTable(original))
                {
                defaults++;
                check(PeakWave.isDefaultTable(sent), where + ": the default sine does not round-trip byte for byte");
                }
            for (int w = 0; w < PeakWave.WAVES; w++)
                {
                PeakWave.Coefficients o = PeakWave.decode(original.waves[w]);
                o.im[127] = 0;                              // silent at 256 samples; written as 0
                PeakWave.Coefficients e = PeakWave.decode(sent.waves[w]);
                check(PeakWave.renderedPeak(e) <= PeakWave.SAFE_PEAK, where + " wave " + (w + 1) + ": emitted peak " + PeakWave.renderedPeak(e));
                double[] ro = PeakWave.render(o), re = PeakWave.render(e);
                boolean silent = PeakWave.peakOf(ro) < 1e-9;
                if (silent) { check(PeakWave.peakOf(re) < 1e-9, where + " wave " + (w + 1) + ": silence became sound"); continue; }
                double corr = PeakWave.correlation(ro, re);
                worst = Math.min(worst, corr);
                check(corr >= 0.9999, where + " wave " + (w + 1) + ": emitted wave correlates " + corr + " with the original");
                }
            // Load what was sent: it must send the same again (no drift).
            b.apply(sent);
            check(NovationPeakWavetable.sameSound(a.getModel(), b.getModel()), where + ": a second round trip drifts");
            pool.add(a.getModel().copy());
            }
        check(defaults > 0, "no default tables among the backups");
        System.out.println("  worst correlation of an emitted wave with its original: " + worst + "; " + defaults + " default tables byte for byte");
        return all.size();
        }

    // ------------------------------------------------------------------------------------
    static List<Object> capture(NovationPeakWavetable s)
        {
        s.captureOutgoing = new ArrayList<Object>()
            {
            public boolean add(Object o) { allSent.add(o); return super.add(o); }
            };
        return s.captureOutgoing;
        }

    static PeakWave.Table someTable(int table, String name, int harmonic)
        {
        PeakWave.Table t = new PeakWave.Table();
        t.table = table;
        t.name = name;
        for (int w = 0; w < PeakWave.WAVES; w++)
            {
            PeakWave.Coefficients c = new PeakWave.Coefficients();
            c.im[harmonic - 1 + w] = 8191;
            t.waves[w] = PeakWave.encode(c);
            }
        return t;
        }

    static PeakWave.Table defaultTable(int table)
        {
        PeakWave.Table t = new PeakWave.Table();
        t.table = table;
        t.name = "User " + (table + 1) + (table < 9 ? " " : "");
        for (int w = 0; w < PeakWave.WAVES; w++) t.waves[w] = PeakWave.defaultPayload();
        return t;
        }

    /** The replies the Peak sends for a table, in request order: name (reply form), waves 1-5. */
    static byte[][] replies(PeakWave.Table t)
        {
        byte[][] b = PeakWave.backupMessages(t);
        return new byte[][] { b[5], b[0], b[1], b[2], b[3], b[4] };
        }

    static void requests()
        {
        NovationPeakWavetable s = newSynth();
        List<Object> out = capture(s);
        Model where = s.buildModel();
        where.set("number", 3);
        s.performRequestDump(where, false);
        check(out.size() == 1 && Arrays.equals((byte[])out.get(0), PeakWave.nameRequest(3)), "the read starts with the name request for User 4");

        PeakWave.Table t = someTable(3, "Chain  ", 2);
        byte[][] r = replies(t);
        // An unrelated wave (another table) arriving meanwhile is not mistaken for the reply.
        check(s.parse(PeakWave.waveMessage(7, 0, PeakWave.defaultPayload()), false) == Synth.PARSE_INCOMPLETE, "unrelated wave is collected, not taken as the reply");
        check(out.size() == 1, "an unrelated message sent a request");
        for (int i = 0; i < r.length; i++)
            {
            int res = s.parse(r[i], false);
            check(res == (i == r.length - 1 ? Synth.PARSE_SUCCEEDED : Synth.PARSE_INCOMPLETE), "reply " + i + " gave " + res);
            if (i < r.length - 1)
                check(out.size() == i + 2 && Arrays.equals((byte[])out.get(i + 1), PeakWave.waveRequest(3, i)), "after reply " + i + " the next request is wave " + (i + 1));
            }
        check(out.size() == 6, "six requests for one table (" + out.size() + ")");
        check(s.getModel().get("name", "").equals("Chain  ") && s.getModel().get("number", -1) == 3, "the read table is loaded");
        check(NovationPeakWavetable.RequestChain.active == null, "the chain finished");

        // A missing reply ends the read cleanly.
        s.performRequestCurrentDump();
        check(Arrays.equals((byte[])out.get(out.size() - 1), PeakWave.nameRequest(s.auditionTable)), "Request Current reads the audition table");
        NovationPeakWavetable.RequestChain.active.timedOut();
        check(NovationPeakWavetable.RequestChain.active == null, "a timeout ends the chain");
        int before = out.size();
        check(s.parse(r[0], false) == Synth.PARSE_INCOMPLETE && out.size() == before, "a late reply after a timeout sends nothing");
        }

    // ------------------------------------------------------------------------------------
    static File[] prePut()
        {
        File[] f = new File(NovationPeakWavetable.testFolder, "backups/waves/pre-put").listFiles();
        return f == null ? new File[0] : f;
        }

    static void audition() throws IOException
        {
        NovationPeakWavetable.testDialogs.clear();

        // 0. With sending off (Edisyn's mutate calls sendAllParameters anyway): nothing starts.
        NovationPeakWavetable quiet = newSynth();
        check(quiet.emitAll(quiet.getModel(), true, false).length == 0, "nothing to send with sending off");
        quiet.emitAll(NovationPeakWavetable.levelKey(1, 1));
        quiet.queueUpload();
        check(quiet.auditionState == NovationPeakWavetable.AUDITION_UNCHECKED && NovationPeakWavetable.RequestChain.active == null
            && NovationPeakWavetable.testDialogs.isEmpty() && !quiet.editTimer.isRunning(), "sending off starts no read, no dialog, no timer");

        // 1. A default-sine audition table: backup, no question, then uploads.
        NovationPeakWavetable s = newSynth();
        List<Object> out = capture(s);
        check(s.auditionTable == 9, "audition table defaults to User 10");
        check(!s.tryToSendSysex(PeakWave.waveMessage(9, 0, PeakWave.defaultPayload())), "upload refused before the backup");
        check(!s.refused.isEmpty(), "the refusal is logged");
        s.getModel().set("name", "Edited ");
        s.getModel().set(NovationPeakWavetable.levelKey(1, 3), 300);
        s.queueUpload();
        check(s.auditionState == NovationPeakWavetable.AUDITION_READING && s.uploadWanted, "the first upload starts the backup read");
        check(out.size() == 1 && Arrays.equals((byte[])out.get(0), PeakWave.nameRequest(9)), "the backup read asks for User 10's name");
        Object[] none = s.emitAll(s.getModel(), true, false);
        check(none.length == 0, "Send to Current sends nothing before the backup");
        byte[][] r = replies(defaultTable(9));
        for (int i = 0; i < r.length; i++)
            check(s.parse(r[i], false) == Synth.PARSE_IGNORE, "backup reply " + i + " is not loaded into the editor");
        check(s.getModel().get("name", "").equals("Edited ") && s.getModel().get(NovationPeakWavetable.levelKey(1, 3), 0) == 300, "the backup read left the editor alone");
        File[] files = prePut();
        check(files.length == 1 && files[0].getName().endsWith("_table10.syx"), "one pre-put backup for User 10");
        if (files.length == 1)
            check(Arrays.equals(Files.readAllBytes(files[0].toPath()), PeakWave.join(PeakWave.backupMessages(defaultTable(9)))), "the backup holds the table as read");
        check(s.auditionState == NovationPeakWavetable.AUDITION_READY, "a default sine needs no question");
        check(NovationPeakWavetable.testDialogs.isEmpty(), "no dialog for a default sine");
        check(s.sendQueue.size() == 6, "the wanted upload is queued once ready");
        int before = out.size();
        s.drainQueue();
        byte[][] up = PeakWave.uploadMessages(s.tableOf(s.getModel(), 9));
        check(out.size() == before + 6, "six upload messages");
        for (int i = 0; i < 6 && before + i < out.size(); i++) check(Arrays.equals((byte[])out.get(before + i), up[i]), "upload message " + i);

        // Newer edits replace an upload that has not gone yet.
        s.queueUpload();
        s.getModel().set(NovationPeakWavetable.levelKey(2, 5), 200);
        s.queueUpload();
        check(s.sendQueue.size() == 6, "a newer upload replaces the queued one");
        s.drainQueue();
        // Send to Current Patch (hill-climb, morph): the same messages with 50 ms pauses.
        Object[] now = s.emitAll(s.getModel(), true, false);
        check(now.length == 11 && Integer.valueOf(50).equals(now[1]) && now[0] instanceof byte[], "Send to Current: name, then waves 50 ms apart");
        check(s.tryToSendMIDI(now), "Send to Current passes the guard");

        // Only the audition table.
        check(!s.tryToSendSysex(PeakWave.waveMessage(3, 0, PeakWave.defaultPayload())), "upload to User 4 refused");
        check(!s.tryToSendSysex(PeakWave.nameUpload(3, "Other  ")), "name upload to User 4 refused");
        check(!s.tryToSendSysex(PeakWave.nameReply(9, "Sine   ")), "a name in reply form is refused");

        // Writes, patches, program changes, stray CCs.
        int dialogs = NovationPeakWavetable.testDialogs.size();
        check(s.emitAll(s.getModel(), false, false).length == 0, "write to a slot produces nothing");
        check(!s.gatherPatchInfo("Write", s.buildModel(), true), "Write Patch refused");
        check(NovationPeakWavetable.testDialogs.size() == dialogs + 2, "both write refusals told the user");
        byte[] patch = new byte[527];
        patch[0] = (byte)0xF0; System.arraycopy(NovationPeak.HEADER, 0, patch, 1, 7); patch[526] = (byte)0xF7;
        check(!s.tryToSendSysex(patch), "edit-buffer patch refused");
        patch[8] = 0x01;
        check(!s.tryToSendSysex(patch), "flash write refused");
        byte[] badRequest = PeakWave.waveRequest(9, 0); badRequest[PeakWave.REQUEST_TABLE_OFFSET] = 10;
        check(!s.tryToSendSysex(badRequest), "request for table 11 refused");
        check(!s.tryToSendSysex(new byte[] { (byte)0xF0, 0x7E, 0x7F, 0x06, 0x01, (byte)0xF7 }), "device inquiry refused");
        try
            {
            check(!s.tryToSendMIDI(new ShortMessage(ShortMessage.PROGRAM_CHANGE, 0, 5, 0)), "program change refused");
            check(!s.tryToSendMIDI(new ShortMessage(ShortMessage.CONTROL_CHANGE, 0, 0, 1)), "CC 0 refused");
            check(!s.tryToSendMIDI(new ShortMessage(ShortMessage.CONTROL_CHANGE, 0, 32, 1)), "CC 32 refused");
            check(!s.tryToSendMIDI(new ShortMessage(ShortMessage.CONTROL_CHANGE, 0, 74, 1)), "CC 74 refused");
            check(s.tryToSendMIDI(new ShortMessage(ShortMessage.NOTE_ON, 0, 45, 100)), "note on allowed");
            check(s.tryToSendMIDI(new ShortMessage(ShortMessage.CONTROL_CHANGE, 0, 123, 0)), "all notes off allowed");
            }
        catch (InvalidMidiDataException e) { check(false, e.toString()); }

        // Changing the audition table starts over.
        s.setAuditionTable(2);
        check(s.auditionState == NovationPeakWavetable.AUDITION_UNCHECKED, "a new audition table is unchecked");
        check(!s.tryToSendSysex(PeakWave.waveMessage(2, 0, PeakWave.defaultPayload())), "upload to the new table refused before its backup");
        check(!s.tryToSendSysex(PeakWave.waveMessage(9, 0, PeakWave.defaultPayload())), "the old audition table is no longer writable");
        NovationPeakWavetable.RequestChain.active = null;

        // 2. A table in use, and the answer is no: nothing is sent.
        NovationPeakWavetable.testDialogs.clear();
        NovationPeakWavetable.testConfirm = false;
        NovationPeakWavetable n = newSynth();
        List<Object> outN = capture(n);
        n.setAuditionTable(4);
        n.queueUpload();
        for (byte[] m : replies(someTable(4, "Mine   ", 3))) n.parse(m, false);
        check(NovationPeakWavetable.testDialogs.contains("Replace User 5?"), "asked before replacing a table in use");
        check(n.auditionState == NovationPeakWavetable.AUDITION_REFUSED, "no means no");
        n.queueUpload();
        n.drainQueue();
        for (Object o : outN) check(!PeakWave.isWaveMessage((byte[])o) && !PeakWave.isNameMessage((byte[])o), "an upload went out after no");
        check(prePut().length == 2, "the table in use was saved anyway");

        // 3. A table in use, and the answer is yes.
        NovationPeakWavetable.testConfirm = true;
        NovationPeakWavetable y = newSynth();
        List<Object> outY = capture(y);
        y.setAuditionTable(6);
        y.queueUpload();
        for (byte[] m : replies(someTable(6, "Mine   ", 3))) y.parse(m, false);
        check(y.auditionState == NovationPeakWavetable.AUDITION_READY, "yes makes it ready");
        y.drainQueue();
        int uploads = 0;
        for (Object o : outY) if (PeakWave.isWaveMessage((byte[])o) || PeakWave.isNameMessage((byte[])o)) uploads++;
        check(uploads == 6, "one upload after yes (" + uploads + ")");

        // 4. A failed backup read sends nothing and retries later.
        NovationPeakWavetable f = newSynth();
        List<Object> outF = capture(f);
        f.setAuditionTable(7);
        f.queueUpload();
        NovationPeakWavetable.RequestChain.active.timedOut();
        check(f.auditionState == NovationPeakWavetable.AUDITION_UNCHECKED && !f.uploadWanted, "a failed backup read leaves it unchecked");
        for (Object o : outF) check(PeakWave.isRequest((byte[])o), "only requests went out when the backup read failed");
        }

    // ------------------------------------------------------------------------------------
    static void policy(List<Model> pool)
        {
        NovationPeakWavetable synth = newSynth();
        Random r = new Random(20261125);
        String[] mutationKeys = synth.getMutationKeys();
        Set<String> mutable = new HashSet<>(Arrays.asList(mutationKeys));
        check(!mutable.contains("name"), "name not mutable");
        for (int w = 1; w <= PeakWave.WAVES; w++)
            {
            check(!mutable.contains(NovationPeakWavetable.dcKey(w)), "DC excluded by default");
            for (int h = 1; h <= NovationPeakWavetable.HARMONICS; h++)
                {
                check(!mutable.contains(NovationPeakWavetable.phaseKey(w, h)), "phase excluded by default");
                check(mutable.contains(NovationPeakWavetable.levelKey(w, h)), "level mutable");
                }
            }
        check(pool.get(0) instanceof NovationPeakWavetable.WavetableModel, "model copies keep the mutation hook");

        // Harmonic 128 is kept: it plays as level × cos(phase); im_128 is always written as 0.
        int H = NovationPeakWavetable.HARMONICS;
        check(H == PeakWave.HARMONICS, "every harmonic the payload holds is editable");
        Model hm = synth.getModel().copy();
        for (int w = 1; w <= PeakWave.WAVES; w++)
            for (int h = 1; h <= H; h++) hm.set(NovationPeakWavetable.levelKey(w, h), 0);
        hm.set(NovationPeakWavetable.levelKey(1, H), 300);
        int[] expectSign = { 1, -1, 0 };
        int[] phases = { 0, 180, 90 };
        for (int i = 0; i < phases.length; i++)
            {
            hm.set(NovationPeakWavetable.phaseKey(1, H), phases[i]);
            PeakWave.Coefficients hc = NovationPeakWavetable.coefficientsOf(hm, 1);
            check(Integer.signum(hc.re[H - 1]) == expectSign[i] && hc.im[H - 1] == 0,
                  "h128 at phase " + phases[i] + ": re " + hc.re[H - 1] + ", im " + hc.im[H - 1]);
            check(PeakWave.renderedPeak(hc) <= PeakWave.SAFE_PEAK, "h128 alone stays within the safe peak");
            }
        NovationPeakWavetable.WavetableModel wm = (NovationPeakWavetable.WavetableModel)pool.get(0);
        String k128 = NovationPeakWavetable.phaseKey(1, H), k127 = NovationPeakWavetable.phaseKey(1, H - 1);
        check(wm.reviseMutatedValue(k128, 0, 100) == 180 && wm.reviseMutatedValue(k128, 0, 80) == 0
              && wm.reviseMutatedValue(k128, 180, 300) == 0 && wm.reviseMutatedValue(k127, 0, 100) == 100,
              "mutation keeps h128's phase at 0 or 180 and leaves other phases alone");
        int withH128 = 0;
        for (Model pm : pool)
            for (int w = 1; w <= PeakWave.WAVES; w++)
                {
                int ph = pm.get(NovationPeakWavetable.phaseKey(w, H), 0);
                check(ph == 0 || ph == 180, "h128 read with phase " + ph);
                if (pm.get(NovationPeakWavetable.levelKey(w, H), 0) > 0) withH128++;
                }
        check(withH128 > 0, "some backed-up tables have harmonic 128 (e.g. User 7 \"Noisia\", 2026-12-02)");
        System.out.println("  harmonic 128: present in " + withH128 + " waves of the backed-up tables, kept on the round trip");

        String[] ops = { "mutate", "recombine", "crossover", "opposite", "morph" };
        String[] all = synth.getModel().getKeys();
        for (String op : ops)
            {
            int changed = 0;
            for (int round = 0; round < 1000; round++)
                {
                Model before = pool.get(r.nextInt(pool.size()));
                Model other = pool.get(r.nextInt(pool.size()));
                Model m = before.copy();
                switch (op)
                    {
                    case "mutate":    m.mutate(r, mutationKeys, 1.0); break;
                    case "recombine": m.recombine(r, other, mutationKeys, 1.0); break;
                    case "crossover": m.crossover(r, other, mutationKeys, 0.5); break;
                    case "opposite":  m.opposite(r, other, mutationKeys, 1.0, true); break;
                    default:
                        m.morph(r, new Model[] { before, other, before.copy(), other.copy() }, before, mutationKeys,
                            new double[] { r.nextDouble(), r.nextDouble(), r.nextDouble(), r.nextDouble() },
                            new double[] { 0.5, 0.5, 0.5, 0.5 }, Model.CATEGORICAL_STRATEGY_STRONGEST);
                    }
                for (String k : all)
                    {
                    if (m.isString(k)) { check(m.get(k, "").equals(before.get(k, "")), op + ": " + k + " changed"); continue; }
                    int was = before.get(k, 0), now = m.get(k, 0);
                    if (!mutable.contains(k)) check(was == now, op + ": " + k + " is not mutable but changed " + was + " -> " + now);
                    else if (was != now)
                        {
                        changed++;
                        check(now >= m.getMin(k) && now <= m.getMax(k), op + ": " + k + " = " + now + " out of range");
                        }
                    }
                if (round % 10 == 0)
                    for (int w = 1; w <= PeakWave.WAVES; w++)
                        {
                        PeakWave.Coefficients c = NovationPeakWavetable.coefficientsOf(m, w);
                        check(PeakWave.renderedPeak(c) <= PeakWave.SAFE_PEAK, op + ": wave " + w + " would wrap (" + PeakWave.renderedPeak(c) + ")");
                        int largest = Math.abs(c.dc);
                        for (int h = 0; h < PeakWave.HARMONICS; h++) largest = Math.max(largest, Math.max(Math.abs(c.re[h]), Math.abs(c.im[h])));
                        check(largest <= PeakWave.VALUE_MAX, op + ": wave " + w + " has a value beyond 8191");
                        }
                }
            System.out.println("  " + op + ": " + changed + " values changed in 1000 rounds");
            check(changed > 1000, op + " changed almost nothing");
            }
        }
    }
