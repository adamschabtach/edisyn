/***
    Copyright 2026 by Adam Schabtach
    Licensed under the Apache License version 2.0
*/

package edisyn.synth.novationmininova;
import edisyn.*;

/** Recognizes Novation MiniNova patch dumps: 526 bytes, header F0 00 20 29 03 01 7F, type 00 (edit
    buffer, bank/slot 00 00) or 01 (stored, bank 1-3), with 09 04 at 9-10 and 00 2A at 13-14. Not
    the 46-byte globals dump, the 15-byte global-change notice, or any other Novation synth. */
public class NovationMiniNovaRec extends Recognize
    {
    public static boolean recognize(byte[] data)
        {
        return NovationMiniNova.isPatchMessage(data);
        }
    }
