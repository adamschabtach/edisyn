/***
    Copyright 2026 by Adam Schabtach
    Licensed under the Apache License version 2.0
*/

package edisyn.synth.novationpeak;

import java.io.*;
import java.nio.file.*;

/**
   A minimal RIFF/WAVE reader for the wavetable editor's Import WAV: a port of peak-editor's
   core/WavFile.cpp parsing. Reads 8/16/24/32-bit PCM and 32/64-bit float (also as
   WAVE_FORMAT_EXTENSIBLE) and keeps channel 0 only, as floats nominally -1..1, converted the
   same way as the C++ (8-bit (s-128)/128, other PCM x / 2^(bits-1)).
*/
public final class PeakWav
    {
    private PeakWav() { }

    /** Channel 0 of a WAV file, or an error. */
    public static final class Data
        {
        public float[] samples;
        public int sampleRate, channels, bitsPerSample;
        public boolean isFloat;
        public String error;            // null when samples were read
        }

    public static Data read(File file)
        {
        try { return parse(Files.readAllBytes(file.toPath())); }
        catch (IOException e) { Data d = new Data(); d.error = "cannot read the file (" + e.getMessage() + ")"; return d; }
        }

    static int u16(byte[] b, int at) { return (b[at] & 0xFF) | (b[at + 1] & 0xFF) << 8; }
    static long u32(byte[] b, int at) { return (b[at] & 0xFFL) | (b[at + 1] & 0xFFL) << 8 | (b[at + 2] & 0xFFL) << 16 | (b[at + 3] & 0xFFL) << 24; }
    static boolean tagIs(byte[] b, int at, String tag)
        {
        if (at + 4 > b.length) return false;
        for (int i = 0; i < 4; i++) if (b[at + i] != (byte)tag.charAt(i)) return false;
        return true;
        }

    public static Data parse(byte[] b)
        {
        Data w = new Data();
        if (b.length < 12 || !tagIs(b, 0, "RIFF") || !tagIs(b, 8, "WAVE")) { w.error = "not a RIFF/WAVE file"; return w; }

        int format = 0, blockAlign = 0;
        boolean haveFmt = false;
        int dataAt = -1, dataSize = 0;
        for (long at = 12; at + 8 <= b.length; )
            {
            long size = u32(b, (int)at + 4);
            long body = at + 8;
            if (body + size > b.length) { w.error = "chunk at " + at + " runs past the end of the file"; return w; }
            int bi = (int)body;
            if (tagIs(b, (int)at, "fmt ") && size >= 16)
                {
                format = u16(b, bi);
                w.channels = u16(b, bi + 2);
                w.sampleRate = (int)u32(b, bi + 4);
                blockAlign = u16(b, bi + 12);
                w.bitsPerSample = u16(b, bi + 14);
                if (format == 0xFFFE && size >= 40) format = u16(b, bi + 24);    // extensible: subformat GUID starts with the code
                haveFmt = true;
                }
            else if (tagIs(b, (int)at, "data"))
                {
                dataAt = bi;
                dataSize = (int)size;
                }
            at = body + size + (size % 2);
            }

        if (!haveFmt || dataAt < 0) { w.error = haveFmt ? "no data chunk" : "no fmt chunk"; return w; }
        w.isFloat = format == 3;
        if (format != 1 && format != 3) { w.error = "unsupported WAV format code " + format + " (PCM and float only)"; return w; }
        int bytesPer = w.bitsPerSample / 8;
        boolean ok = w.isFloat ? (w.bitsPerSample == 32 || w.bitsPerSample == 64)
                               : (w.bitsPerSample == 8 || w.bitsPerSample == 16 || w.bitsPerSample == 24 || w.bitsPerSample == 32);
        if (!ok || w.channels < 1 || blockAlign < bytesPer * w.channels)
            {
            w.error = "unsupported sample format: " + w.bitsPerSample + "-bit" + (w.isFloat ? " float" : " PCM") + ", " + w.channels + " channel(s)";
            return w;
            }

        int frames = dataSize / blockAlign;
        float[] out = new float[frames];
        for (int f = 0; f < frames; f++)
            {
            int s = dataAt + f * blockAlign;                    // channel 0
            float v;
            if (w.isFloat && bytesPer == 4) v = Float.intBitsToFloat((int)u32(b, s));
            else if (w.isFloat)
                {
                long bits = 0;
                for (int i = 0; i < 8; i++) bits |= (b[s + i] & 0xFFL) << (8 * i);
                v = (float)Double.longBitsToDouble(bits);
                }
            else if (bytesPer == 1) v = ((float)(b[s] & 0xFF) - 128.0f) / 128.0f;
            else
                {
                int x = 0;
                for (int i = 0; i < bytesPer; i++) x |= (b[s + i] & 0xFF) << (8 * i);
                int shift = 32 - 8 * bytesPer;
                x = (x << shift) >> shift;                      // sign-extend
                v = (float)((double)x / Math.scalb(1.0, 8 * bytesPer - 1));
                }
            out[f] = v;
            }
        w.samples = out;
        return w;
        }
    }
