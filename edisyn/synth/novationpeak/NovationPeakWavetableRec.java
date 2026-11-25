/***
    Copyright 2026 by Adam Schabtach
    Licensed under the Apache License version 2.0
*/

package edisyn.synth.novationpeak;
import edisyn.*;

/**
   Recognizes Novation Peak user wavetables: a 0x06 wave message (531 bytes) or a 0x07 table-name
   message (23 bytes) on its own, as files and MIDI deliver them, or a whole table (six of them
   joined), as the librarian hands one over after flattening emitAll(). Peak patch messages
   (527 bytes, 0x00/0x01) are never claimed: NovationPeakRec has those.
*/
public class NovationPeakWavetableRec extends Recognize
    {
    public static boolean recognize(byte[] data)
        {
        if (PeakWave.isTableMessage(data)) return true;
        return recognizeWholeTable(data);
        }

    /** Exactly six messages that make one table (five waves and the name, same table). */
    static boolean recognizeWholeTable(byte[] data)
        {
        if (data == null || data.length < PeakWave.WAVE_LENGTH) return false;
        byte[][] messages = PeakWave.split(data);
        if (messages.length != PeakWave.WAVES + 1) return false;
        int total = 0;
        for (byte[] m : messages) total += m.length;
        if (total != data.length) return false;       // nothing between or around the messages
        return PeakWave.tableFromMessages(messages, null) != null;
        }

    /** A table in a file is six consecutive messages of the same table (any order, either name
        form): returns start + 6 for one, else start. */
    public static int getNextSysexPatchGroup(byte[][] sysex, int start)
        {
        if (start + PeakWave.WAVES + 1 > sysex.length) return start;
        byte[][] six = new byte[PeakWave.WAVES + 1][];
        System.arraycopy(sysex, start, six, 0, six.length);
        return PeakWave.tableFromMessages(six, null) != null ? start + six.length : start;
        }
    }
