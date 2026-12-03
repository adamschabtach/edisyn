/***
    Copyright 2026 by Adam Schabtach
    Licensed under the Apache License version 2.0
*/

package edisyn.synth.novationmininova;

import edisyn.*;
import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import javax.swing.SwingUtilities;
import javax.sound.midi.*;

/**
   Tests for the Novation MiniNova editor. Not part of Edisyn's UI. Needs a display (Edisyn's
   panels can't be built headless), though no window is shown.

       java -cp libraries/coremidi4j-1.6.jar:. edisyn.synth.novationmininova.MiniNovaHarness /path/to/mininova-editor

   Checks: the generated tables match the schema; every MiniNova patch in mininova-editor's
   captures/ and backups/ round-trips; the recognizer; the outbound guard (the same refusals as
   mnvsysex.Guard) and every send path; the Memory Protect check after an S1; live CC/NRPN
   against schema/mininova-live-vectors.json (mnvpatch.live_controls, itself checked against
   the panel's own messages) and following those messages from the panel; choosers. Exit 0 when
   everything passes.
*/

public class MiniNovaHarness
    {
    static int failures = 0, checks = 0;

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
        catch (Throwable t) { t.printStackTrace(System.out); System.out.println("MININOVA HARNESS CRASHED"); System.exit(3); }
        }

    static void run(String[] args) throws Exception
        {
        if (args.length != 1) { System.err.println("usage: MiniNovaHarness <mininova-editor dir>"); System.exit(2); }
        Path repo = Paths.get(args[0]);

        NovationMiniNova.testMode = true;
        NovationMiniNova synth = new NovationMiniNova();
        synth.setSendMIDI(false);
        synth.getUndo().setWillPush(false);

        check(synth.getModel().get("name", "").startsWith("|nitial"), "the Initial Patch is loaded (name '" + synth.getModel().get("name", "") + "')");
        schema(repo);
        System.out.println("schema: " + NovationMiniNovaParams.PARAMS.length + " parameters");
        int patches = roundTrip(synth, repo);
        System.out.println("round trip: " + patches + " patch messages");
        recognizer(synth, repo);
        guard(synth);
        System.out.println("guard: done");
        writeGuard(synth);
        System.out.println("write guard: done");
        verify(synth, repo);
        System.out.println("Memory Protect check: done");
        int vectors = liveVectors(synth, repo.resolve("schema/mininova-live-vectors.json"));
        System.out.println("live vectors: " + vectors + " cases sent and followed");
        int shown = choosers(synth);
        System.out.println("choosers: " + shown + " values shown and picked");
        policy(synth, repo);
        System.out.println("policy: done");

        System.out.println((failures == 0 ? "MININOVA HARNESS OK" : "MININOVA HARNESS FAILED") + ": " + checks + " checks, " + failures + " failures");
        System.exit(failures == 0 ? 0 : 1);
        }

    // ------------------------------------------------------------------------------------
    static void schema(Path repo) throws Exception
        {
        byte[] bytes = Files.readAllBytes(repo.resolve("schema/mininova-patch.json"));
        StringBuilder hex = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) hex.append(String.format("%02x", b));
        check(hex.toString().equals(NovationMiniNovaParams.SCHEMA_SHA256), "the generated tables match the schema's SHA-256 (regenerate with edisyn_gen.py)");
        // Every byte from 31 to 524 is written by some parameter.
        boolean[] covered = new boolean[NovationMiniNovaParams.PATCH_LENGTH];
        for (NovationMiniNovaParams.P p : NovationMiniNovaParams.PARAMS)
            {
            covered[p.offset] = true;
            if (p.kind == NovationMiniNovaParams.KIND_U14) covered[p.offset + 1] = true;
            }
        for (int i = 31; i < 525; i++) check(covered[i], "byte " + i + " belongs to a parameter");
        }

    static List<byte[]> patchMessages(Path root) throws IOException
        {
        List<Path> files = new ArrayList<>();
        try (java.util.stream.Stream<Path> s = Files.walk(root))
            {
            s.filter(p -> p.toString().endsWith(".syx")).sorted().forEach(files::add);
            }
        List<byte[]> out = new ArrayList<>();
        for (Path f : files)
            for (byte[] m : split(Files.readAllBytes(f)))
                if (m.length == NovationMiniNova.PATCH_LENGTH && NovationMiniNova.hasHeader(m)) out.add(m);
        return out;
        }

    static List<byte[]> split(byte[] d)
        {
        List<byte[]> out = new ArrayList<>();
        for (int i = 0; i < d.length; )
            {
            if ((d[i] & 0xFF) != 0xF0) { i++; continue; }
            int j = i;
            while (j < d.length && (d[j] & 0xFF) != 0xF7) j++;
            if (j >= d.length) break;
            out.add(Arrays.copyOfRange(d, i, j + 1));
            i = j + 1;
            }
        return out;
        }

    /** Each patch parses and comes back byte for byte in the edit-buffer form (header bytes 7, 8,
        11, 12 become 00); its S1 form passes the guard. */
    static int roundTrip(NovationMiniNova synth, Path repo) throws IOException
        {
        List<byte[]> msgs = new ArrayList<>();
        msgs.addAll(patchMessages(repo.resolve("captures")));
        msgs.addAll(patchMessages(repo.resolve("backups")));
        check(msgs.size() >= 2500, "found " + msgs.size() + " patch messages");

        int n = 0, flagFixes = 0;
        for (byte[] m : msgs)
            {
            String where = (m[7] == 1 ? NovationMiniNova.BANKS[m[11] - 1] + String.format("%03d", m[12]) : "edit buffer") + " msg " + n;
            check(NovationMiniNovaRec.recognize(m), "recognize " + where);
            check(synth.parse(m, true) == Synth.PARSE_SUCCEEDED, "parse " + where);
            byte[] back = synth.emit(synth.getModel(), false, true);
            // The one input that breaks the arp-flag rule (325 bit 0 clear with 324-326 not all 0) is
            // the patch built for the milestone 5 test; the editor sets the flag. Real dumps all follow it.
            byte[] want = m.clone();
            boolean flagFixed = (want[325] & 1) == 0 && (want[324] | want[325] | want[326]) != 0;
            if (flagFixed) { want[325] |= 1; flagFixes++; }
            int first = -1;
            for (int i = 0; i < m.length && first < 0; i++)
                {
                boolean header = i == 7 || i == 8 || i == 11 || i == 12;
                if (back == null || (header ? back[i] != 0 : back[i] != want[i])) first = i;
                }
            check(first < 0, "round trip " + where + ": first difference at byte " + first);
            byte[] s1 = synth.emit(synth.getModel(), true, false);
            check(NovationMiniNova.sysexRefusal(s1) == null, "the S1 form of " + where + " passes the guard: " + NovationMiniNova.sysexRefusal(s1));
            n++;
            }
        check(flagFixes <= 1, "only the milestone 5 test patch breaks the arp-flag rule (" + flagFixes + ")");

        // An edited name is written as edited, padded to 16.
        synth.parse(msgs.get(0), true);
        synth.getModel().set("name", "MNV TEST");
        byte[] renamed = synth.emit(synth.getModel(), false, true);
        check(new String(renamed, NovationMiniNova.NAME_OFFSET, 16).equals("MNV TEST        "), "an edited name is written padded to 16");
        return n;
        }

    static void recognizer(NovationMiniNova synth, Path repo) throws IOException
        {
        byte[] m = patchMessages(repo.resolve("captures")).get(0);
        check(!NovationMiniNovaRec.recognize(Arrays.copyOf(m, m.length - 1)), "a short message is not recognized");
        byte[] longer = Arrays.copyOf(m, m.length + 1);
        longer[m.length] = (byte)0xF7;
        check(!NovationMiniNovaRec.recognize(longer), "a 527-byte message is not recognized");
        byte[] globals = split(Files.readAllBytes(repo.resolve("captures/20261129-160642704-dumpglobal/all.syx"))).get(0);
        check(globals.length == 46 && !NovationMiniNovaRec.recognize(globals), "the 46-byte globals dump is not recognized");
        byte[] notice = { (byte)0xF0, 0x00, 0x20, 0x29, 0x03, 0x01, 0x7F, 0x20, 0x00, 0x09, 0x04, 0x01, 0x01, 0x00, (byte)0xF7 };
        check(!NovationMiniNovaRec.recognize(notice), "the global-change notice is not recognized");
        byte[] other = m.clone();
        other[7] = 0x04;
        check(!NovationMiniNovaRec.recognize(other), "type 04 is not recognized");
        byte[] bank4 = m.clone();
        bank4[7] = 0x01; bank4[11] = 0x04;
        check(!NovationMiniNovaRec.recognize(bank4), "bank 4 is not recognized");
        byte[] peak = m.clone();
        peak[4] = 0x01; peak[5] = 0x10;
        check(synth.parse(peak, true) == Synth.PARSE_FAILED, "another Novation header is refused");
        }

    // ------------------------------------------------------------------------------------
    static byte[] with(byte[] d, int i, int v) { byte[] c = d.clone(); c[i] = (byte)v; return c; }

    /** The same approvals and refusals as mininova-editor's mnvsysex tests (R1, R2, S1). */
    static void guard(NovationMiniNova synth) throws Exception
        {
        byte[] s1 = synth.emit(synth.getModel(), true, false);
        byte[] r1 = NovationMiniNova.REQUEST_EDIT_BUFFER;
        check(NovationMiniNova.sysexRefusal(r1) == null, "R1 is approved");
        for (int bank = 1; bank <= 3; bank++)
            check(NovationMiniNova.sysexRefusal(NovationMiniNova.requestPatch(bank, bank == 3 ? 127 : 0)) == null, "R2 bank " + bank + " is approved");
        check(NovationMiniNova.sysexRefusal(s1) == null, "S1 is approved");
        Object[][] refused = {
            { "R1 with byte 8 = 00", with(r1, 8, 0) },
            { "R1 one byte short", Arrays.copyOfRange(with(r1, 12, 0xF7), 0, 13) },
            { "R2 for bank 0", NovationMiniNova.requestPatch(0, 0) },
            { "R2 for bank 4", NovationMiniNova.requestPatch(4, 0) },
            { "R2 with byte 8 = 01", with(NovationMiniNova.requestPatch(1, 0), 8, 1) },
            { "command 0x42", with(r1, 7, 0x42) },
            { "device detect 0x60", with(r1, 7, 0x60) },
            { "stored form (type 01, bank 1)", with(with(s1, 7, 1), 11, 1) },
            { "type 01 with bank/slot 00 00", with(s1, 7, 1) },
            { "type 04", with(s1, 7, 4) },
            { "bank 1 in an edit-buffer patch", with(s1, 11, 1) },
            { "slot 5", with(s1, 12, 5) },
            { "byte 8 = 21", with(s1, 8, 0x21) },
            { "bytes 9-10 not 09 04", with(s1, 10, 5) },
            { "byte 13 not 00", with(s1, 13, 1) },
            { "byte 14 not 2A", with(s1, 14, 0x2B) },
            { "another header", with(s1, 6, 0x7E) },
            { "a name byte 00", with(s1, 20, 0) },
            { "a name byte 7F", with(s1, 15, 0x7F) },
            { "a status byte in the data", with(s1, 200, 0x90) },
            { "no F7", with(s1, s1.length - 1, 0) },
            { "one byte short", Arrays.copyOfRange(with(s1, s1.length - 2, 0xF7), 0, s1.length - 1) },
            { "the Identity Request", new byte[] { (byte)0xF0, 0x7E, 0x7F, 0x06, 0x01, (byte)0xF7 } },
        };
        List<Object> sent = new ArrayList<>();
        synth.captureOutgoing = sent;       // so approved messages count as sent (MIDI is off in the harness)
        int before = synth.refused.size();
        for (Object[] r : refused)
            check(!synth.tryToSendSysex((byte[])r[1]), "guard refuses " + r[0]);
        for (int cc : new int[] { 0, 32, 96, 97, 100, 101, 122, 121, 124, 127 })
            check(!synth.tryToSendMIDI(new ShortMessage(ShortMessage.CONTROL_CHANGE, 0, cc, 1)), "guard refuses CC " + cc);
        for (int msb : new int[] { 63, 64, 3, 127 })
            check(!synth.tryToSendMIDI(new ShortMessage(ShortMessage.CONTROL_CHANGE, 0, 99, msb)), "guard refuses NRPN " + msb + ":x");
        check(!synth.tryToSendMIDI(new ShortMessage(ShortMessage.PROGRAM_CHANGE, 0, 5, 0)), "guard refuses program change");
        check(!synth.tryToSendMIDI(new ShortMessage(ShortMessage.PITCH_BEND, 0, 0, 64)), "guard refuses pitch bend");
        check(!synth.tryToSendMIDI(new SysexMessage(with(s1, 7, 1), s1.length)), "guard refuses a stored patch as a SysexMessage");
        int expected = refused.length + 10 + 4 + 2 + 1;
        check(synth.refused.size() - before == expected, "guard logged " + (synth.refused.size() - before) + " refusals, expected " + expected);
        check(synth.tryToSendMIDI(new ShortMessage(ShortMessage.NOTE_ON, 0, 60, 100)), "guard passes test notes");
        check(synth.tryToSendMIDI(new ShortMessage(ShortMessage.CONTROL_CHANGE, 0, 123, 0)), "guard passes All Notes Off");
        check(synth.tryToSendMIDI(new ShortMessage(ShortMessage.CONTROL_CHANGE, 0, 99, 60)), "guard passes NRPN 60:x (arp steps)");
        check(sent.size() == 3, "exactly the three approved messages were sent (" + sent.size() + ")");
        synth.captureOutgoing = null;
        }

    static void writeGuard(NovationMiniNova synth) throws Exception
        {
        List<Object> sent = new ArrayList<>();
        synth.captureOutgoing = sent;
        NovationMiniNova.testDialogs.clear();

        check(synth.emitAll(synth.getModel(), false, false).length == 0, "a slot write produces nothing");
        check(synth.emit(synth.getModel(), false, false) == null, "a slot write's emit() is null");
        check(!synth.gatherPatchInfo("Write", synth.getModel(), true), "gatherPatchInfo(writing) refuses");
        synth.writeAllParameters(synth.getModel());
        check(NovationMiniNova.testDialogs.size() >= 2, "write refusal dialogs shown (" + NovationMiniNova.testDialogs.size() + ")");
        boolean anyWritable = false;
        for (boolean b : synth.getWriteableBanks()) anyWritable |= b;
        check(!anyWritable && !synth.getSupportsPatchWrites() && !synth.getSupportsBankWrites(), "the librarian is read-only");

        // Everything a user can trigger: requests, send to current, every parameter, a debounced dump.
        synth.tryToSendSysex(synth.requestCurrentDump());
        Model loc = synth.buildModel();
        loc.set("bank", 2);
        loc.set("number", 127);
        synth.tryToSendSysex(synth.requestDump(loc));
        synth.changePatch(loc);
        synth.tryToSendMIDI(synth.emitAll(synth.getModel(), true, false));
        Random r = new Random(1);
        for (NovationMiniNovaParams.P p : NovationMiniNovaParams.PARAMS)
            {
            if (p.hidden) continue;
            synth.getModel().set(p.key, p.storeMin + r.nextInt(p.storeMax - p.storeMin + 1));
            synth.tryToSendMIDI(synth.emitAll(p.key));
            }
        synth.tryToSendMIDI(synth.emitAll("name"));
        synth.sendPendingDump();

        int patches = 0, requests = 0, shorts = 0;
        for (Object o : sent)
            {
            if (o instanceof byte[])
                {
                byte[] d = (byte[])o;
                check(NovationMiniNova.sysexRefusal(d) == null, "an unapproved sysex reached MIDI");
                if (d.length == NovationMiniNova.PATCH_LENGTH) { patches++; check(d[7] == 0 && d[11] == 0 && d[12] == 0, "a patch other than S1 reached MIDI"); }
                else requests++;
                }
            else if (o instanceof ShortMessage)
                {
                ShortMessage s = (ShortMessage)o;
                shorts++;
                check(s.getCommand() == ShortMessage.CONTROL_CHANGE, "a non-CC message reached MIDI");
                check(s.getData1() != 0 && s.getData1() != 32 && s.getData1() != 122, "CC " + s.getData1() + " reached MIDI");
                check(!(s.getData1() == 99 && (s.getData2() == 63 || s.getData2() == 64)), "NRPN " + s.getData2() + ":x reached MIDI");
                }
            }
        check(patches == 2 && requests == 2 && shorts > 1000, "outgoing: " + patches + " patches, " + requests + " requests, " + shorts + " CCs");
        synth.captureOutgoing = null;
        synth.pendingVerify = null;
        }

    // ------------------------------------------------------------------------------------
    /** After an S1, the R1 reply is compared and never loaded; a refusal shows the Memory Protect
        dialog and leaves the editor's patch alone; no reply shows the ClkSourc dialog. */
    static void verify(NovationMiniNova synth, Path repo) throws Exception
        {
        byte[] a000 = Files.readAllBytes(repo.resolve("captures/20261202-145425294-A000-dmpcrpch/001_526b.syx"));
        byte[] init = Files.readAllBytes(repo.resolve("captures/20261129-160853502-C127-init-dmpcrpch/001_526b.syx"));
        List<Object> sent = new ArrayList<>();
        synth.captureOutgoing = sent;
        NovationMiniNova.testDialogs.clear();
        synth.warnedProtect = false;
        synth.warnedNoReply = false;
        synth.parse(a000, true);
        byte[] before = synth.emit(synth.getModel(), false, true);

        synth.tryToSendMIDI(synth.emitAll(synth.getModel(), true, false));
        check(synth.pendingVerify != null, "an S1 sets up the check");
        byte[] accepted = with(synth.pendingVerify, 8, 0x21);
        check(synth.parse(accepted, false) == Synth.PARSE_IGNORE, "the matching reply is ignored, not loaded");
        check(synth.pendingVerify == null && NovationMiniNova.testDialogs.isEmpty(), "a matching reply clears the check without a dialog");

        // A patch storing 00 00 00 at 324-326 comes back with the synth's defaults 32 2F 7F: loaded.
        byte[] stored = Files.readAllBytes(repo.resolve("backups/20261203-144609975-backup-before-m5/bank-A.syx"));
        byte[] a001 = Arrays.copyOfRange(stored, NovationMiniNova.PATCH_LENGTH, 2 * NovationMiniNova.PATCH_LENGTH);
        check(a001[324] == 0 && a001[325] == 0 && a001[326] == 0, "stored A001 has 00 00 00 at 324-326");
        synth.parse(a001, true);
        synth.tryToSendMIDI(synth.emitAll(synth.getModel(), true, false));
        byte[] sentA001 = synth.pendingVerify.clone();
        byte[] filled = with(with(with(with(sentA001, 8, 0x21), 324, 0x32), 325, 0x2F), 326, 0x7F);
        check(synth.parse(filled, false) == Synth.PARSE_IGNORE && NovationMiniNova.testDialogs.isEmpty(),
            "a reply with the Arp defaults filled in at 324-326 counts as loaded, no dialog");
        synth.tryToSendMIDI(synth.emitAll(synth.getModel(), true, false));
        synth.parse(with(filled, 100, filled[100] ^ 1), false);
        check(NovationMiniNova.testDialogs.contains(NovationMiniNova.PROTECT_TITLE), "with the defaults filled in, any other difference still shows the dialog");
        check(!NovationMiniNova.loadedAsSent(with(filled, 8, 0), with(sentA001, 8, 0x21)), "loadedAsSent: not the other way round");
        check(!NovationMiniNova.loadedAsSent(sentA001, with(filled, 325, 0x2D)), "loadedAsSent: only exactly 32 2F 7F");
        byte[] flagOff = with(with(with(sentA001, 324, 0x4D), 325, 0x04), 326, 0x42);
        check(NovationMiniNova.loadedAsSent(flagOff, filled), "loadedAsSent: arp flag clear, any 324-326 sent, defaults back (milestone 5)");
        check(!NovationMiniNova.loadedAsSent(with(flagOff, 325, 0x05), filled), "loadedAsSent: arp flag set, the values must come back");
        byte[] len6 = with(with(with(sentA001, 324, 0x32), 325, 0x2B), 326, 0x7F);
        check(!NovationMiniNova.loadedAsSent(len6, with(len6, 325, 0x2F)), "loadedAsSent: pattern 0, the length must come back");
        byte[] len6p14 = with(len6, 322, 14);
        check(NovationMiniNova.loadedAsSent(len6p14, with(with(len6p14, 325, 0x2F), 8, 0x21)), "loadedAsSent: pattern above 0, length 8 back (milestone 5)");
        check(!NovationMiniNova.loadedAsSent(len6p14, with(with(len6p14, 325, 0x2F), 326, 0x7E)), "loadedAsSent: pattern above 0, the steps must still come back");
        synth.parse(a001, true);
        synth.getModel().set("arpswing", 77);
        byte[] edited = synth.emit(synth.getModel(), true, false);
        check(edited[324] == 77 && (edited[325] & 1) == 1, "edited arp settings are sent with the arp flag set");
        synth.parse(a001, true);
        check(Arrays.equals(Arrays.copyOfRange(synth.emit(synth.getModel(), false, true), 324, 327), new byte[3]), "an unedited 00 00 00 patch keeps its flag clear");
        Model am = synth.getModel();
        boolean allSteps = true;
        for (int st = 1; st <= 8; st++) allSteps &= am.get("arpstep" + st, 0) == 1;
        check(am.get("arpswing", 0) == 50 && am.get("arplength", 0) == 7 && allSteps && am.get("arpflag", 1) == 0,
            "a patch with the arp flag clear shows the defaults it plays with (Swing 50, Length 8, all steps)");
        am.set("arpstep3", 0);
        byte[] stepOff = synth.emit(am, true, false);
        check(stepOff[324] == 0x32 && stepOff[325] == 0x2F && stepOff[326] == 0x7D, "one step changed from the defaults: the rest stay defaults, flag set");

        // Edisyn's send at the end of a batch download is skipped; other sends aren't.
        synth.parse(a001, true);
        synth.setSendMIDI(true);
        sent.clear();
        synth.batchSeen = true;
        SwingUtilities.invokeAndWait(() -> { synth.updateTitle(); synth.sendAllParametersInternal(); });
        check(sent.isEmpty(), "the send right after a batch download is skipped");
        SwingUtilities.invokeAndWait(() -> { });
        check(!synth.skipNextSendAll, "the skip lasts only for the send that follows at once");
        SwingUtilities.invokeAndWait(() -> { synth.updateTitle(); synth.sendAllParametersInternal(); });
        check(sent.size() == 1 && ((byte[])sent.get(0)).length == NovationMiniNova.PATCH_LENGTH, "without a batch download the send goes out");
        synth.setSendMIDI(false);
        synth.pendingVerify = null;
        sent.clear();
        NovationMiniNova.testDialogs.clear();
        synth.warnedProtect = false;
        synth.parse(a000, true);

        synth.tryToSendMIDI(synth.emitAll(synth.getModel(), true, false));
        byte[] refusedReply = with(init, 8, 0x21);
        check(synth.parse(refusedReply, false) == Synth.PARSE_IGNORE, "a different reply is ignored, not loaded");
        check(NovationMiniNova.testDialogs.contains(NovationMiniNova.PROTECT_TITLE), "a different reply shows the Memory Protect dialog");
        check(Arrays.equals(before, synth.emit(synth.getModel(), false, true)), "the editor's patch is unchanged after a refusal");
        synth.tryToSendMIDI(synth.emitAll(synth.getModel(), true, false));
        synth.parse(refusedReply, false);
        check(Collections.frequency(NovationMiniNova.testDialogs, NovationMiniNova.PROTECT_TITLE) == 1, "the Memory Protect dialog appears once, not per send");

        synth.tryToSendMIDI(synth.emitAll(synth.getModel(), true, false));
        synth.verifyTimedOut();
        check(NovationMiniNova.testDialogs.contains(NovationMiniNova.NO_REPLY_TITLE) && synth.pendingVerify == null, "no reply shows the ClkSourc dialog");

        check(synth.parse(refusedReply, false) == Synth.PARSE_SUCCEEDED && synth.getModel().get("name", "").startsWith("|nitial"),
            "with no check pending, an R1 reply loads as usual");
        synth.captureOutgoing = null;
        synth.pendingVerify = null;
        }

    // ------------------------------------------------------------------------------------
    static void feed(NovationMiniNova synth, int channel, int cc, int value)
        {
        synth.handleSynthCCOrNRPN(new Midi.CCData(Midi.CCDATA_TYPE_RAW_CC, cc, value, channel, false));
        }

    /** emitAll(key) gives exactly mnvpatch.live_controls' messages; fed back in as if from the
        panel, they set exactly that value. */
    static int liveVectors(NovationMiniNova synth, Path file) throws IOException
        {
        Object root = new Json(new String(Files.readAllBytes(file), "UTF-8")).value();
        @SuppressWarnings("unchecked") List<Object> params = (List<Object>)((Map<String, Object>)root).get("params");
        Map<String, NovationMiniNovaParams.P> byId = new HashMap<>();
        for (NovationMiniNovaParams.P p : NovationMiniNovaParams.PARAMS) byId.put(p.id, p);
        Model model = synth.getModel();
        int channel = synth.getChannelOut(), cases = 0;
        for (Object o : params)
            {
            @SuppressWarnings("unchecked") Map<String, Object> jp = (Map<String, Object>)o;
            NovationMiniNovaParams.P p = byId.get((String)jp.get("id"));
            check(p != null, jp.get("id") + " has live vectors but no parameter");
            if (p == null) continue;
            @SuppressWarnings("unchecked") List<Object> cs = (List<Object>)jp.get("cases");
            for (Object co : cs)
                {
                @SuppressWarnings("unchecked") Map<String, Object> c = (Map<String, Object>)co;
                int v = ((Number)c.get("value")).intValue();
                @SuppressWarnings("unchecked") List<Object> want = (List<Object>)c.get("messages");
                model.set(p.key, v);
                Object[] out = synth.emitAll(p.key);
                boolean same = out.length == want.size();
                for (int i = 0; same && i < out.length; i++)
                    {
                    ShortMessage s = (ShortMessage)out[i];
                    @SuppressWarnings("unchecked") List<Object> w = (List<Object>)want.get(i);
                    same = s.getCommand() == ShortMessage.CONTROL_CHANGE && s.getData1() == ((Number)w.get(0)).intValue()
                        && s.getData2() == ((Number)w.get(1)).intValue();
                    }
                check(same, p.id + "=" + v + ": emitAll differs from live_controls");

                model.set(p.key, v == p.chartMin ? p.chartMax : p.chartMin);       // something else first
                for (Object w : want)
                    {
                    @SuppressWarnings("unchecked") List<Object> m = (List<Object>)w;
                    feed(synth, channel, ((Number)m.get(0)).intValue(), ((Number)m.get(1)).intValue());
                    }
                check(model.get(p.key, -1) == v, p.id + "=" + v + ": following the panel set " + model.get(p.key, -1));
                cases++;
                }
            }
        // Messages on another channel are ignored.
        NovationMiniNovaParams.P f = byId.get("filter1_frequency");
        model.set(f.key, 10);
        feed(synth, (channel + 1) % 16, f.cc, 99);
        check(model.get(f.key, -1) == 10, "a CC on another channel is ignored");
        return cases;
        }

    // ------------------------------------------------------------------------------------
    static void collectChoosers(java.awt.Component c, List<NovationMiniNova.MiniNovaChooser> out)
        {
        if (c instanceof NovationMiniNova.MiniNovaChooser) out.add((NovationMiniNova.MiniNovaChooser)c);
        if (c instanceof java.awt.Container)
            for (java.awt.Component child : ((java.awt.Container)c).getComponents())
                collectChoosers(child, out);
        }

    /** Every chooser shows each of its values as that value's label, map() names it, and picking
        each entry stores its value (as for the Peak). */
    static int choosers(NovationMiniNova synth)
        {
        List<NovationMiniNova.MiniNovaChooser> found = new ArrayList<>();
        collectChoosers(synth.tabs, found);
        int expected = 0;
        for (NovationMiniNovaParams.P p : NovationMiniNovaParams.PARAMS)
            if (!p.hidden && p.widget == NovationMiniNovaParams.WIDGET_CHOOSER) expected++;
        check(found.size() == expected, "choosers: " + found.size() + " found, " + expected + " chooser parameters");
        int shown = 0;
        for (NovationMiniNova.MiniNovaChooser c : found)
            {
            String key = c.getKey();
            for (int i = 0; i < c.values.length; i++)
                {
                int v = c.values[i];
                synth.getModel().set(key, v);
                check(c.getIndex() == i, key + " = " + v + " shows entry " + c.getIndex() + ", not " + i);
                check(c.map(v).equals(c.getElement(i)), key + " = " + v + " maps to '" + c.map(v) + "', not '" + c.getElement(i) + "'");
                shown++;
                }
            for (int i = c.values.length - 1; i >= 0; i--)
                {
                c.getCombo().setSelectedIndex(i);
                check(synth.getModel().get(key, -1) == c.values[i], key + ": picking '" + c.getElement(i) + "' stored " + synth.getModel().get(key, -1) + ", not " + c.values[i]);
                }
            }
        return shown;
        }

    // ------------------------------------------------------------------------------------
    /** 1,000 rounds each of mutate, recombine, crossover, opposite and morph over backup patches
        (adapted from the Peak harness): keys that aren't mutation keys never change; changed values
        stay in the chart's range (choosers on listed values); pitch routings are never created,
        changed or removed; the name and hidden bytes never change. */
    static void policy(NovationMiniNova synth, Path repo) throws IOException
        {
        List<byte[]> msgs = patchMessages(repo.resolve("backups"));
        Random r = new Random(42);
        List<Model> pool = new ArrayList<>();
        for (int i = 0; i < 200; i++)
            {
            synth.parse(msgs.get(r.nextInt(msgs.size())), true);
            pool.add(synth.getModel().copy());
            }
        String[] mutationKeys = synth.getMutationKeys();
        Set<String> mutable = new HashSet<>(Arrays.asList(mutationKeys));
        for (NovationMiniNovaParams.P p : NovationMiniNovaParams.PARAMS)
            {
            if (p.hidden || p.immutable) check(!mutable.contains(p.key), p.key + " is hidden or immutable but mutable");
            if (p.excludedByDefault) check(!mutable.contains(p.key), p.key + " should be excluded from mutation by default");
            }
        check(!mutable.contains("name") && !mutable.contains("bank") && !mutable.contains("number"), "the name and location are not mutable");
        Set<String> paramKeys = new HashSet<>();
        for (NovationMiniNovaParams.P p : NovationMiniNovaParams.PARAMS) paramKeys.add(p.key);
        for (String k : mutationKeys) check(paramKeys.contains(k), k + " is mutable but isn't a patch parameter");
        for (String k : mutationKeys) check(!k.startsWith("namebyte"), k + " is a hidden key but mutable");
        check(pool.get(0) instanceof NovationMiniNova.MiniNovaModel, "model copies keep the MiniNova mutation hook");
        System.out.println("  " + mutationKeys.length + " mutation keys by default");

        // Each guard kind, directly.
        Model gm = pool.get(0).copy();
        for (String k : new String[] { "mixerosc1level", "mixerosc2level", "mixerosc3level", "mixerringmodlevel13", "mixerringmodlevel23", "mixernoiselevel" })
            gm.set(k, 0);
        check(gm.reviseMutatedValue("mixerosc2level", 0, 10) == 40, "any_at_least: with every source silent, a mutated level is raised to 40");
        gm.set("mixerosc3level", 90);
        check(gm.reviseMutatedValue("mixerosc2level", 0, 10) == 10, "any_at_least: with another source audible, the value stands");
        gm.set("envelope1decay", 5);
        check(gm.reviseMutatedValue("envelope1sustain", 100, 3) == 20, "any_at_least: amp sustain and decay can't both fall below 20");
        check(gm.reviseMutatedValue("delay1feedback", 60, 127) == 110 && gm.reviseMutatedValue("delay2feedback", 60, 100) == 100, "at_most: delay feedback capped at 110");
        check(gm.reviseMutatedValue("fxfeedback", 0, 90) == 40, "at_most: FX feedback capped at 40");
        check(gm.reviseMutatedValue("distortion1level", 64, 82) == 70, "at_most: distortion level capped at +6 dB");
        gm.set("filter1resonance", 120); gm.set("filter1drive", 100); gm.set("filter2resonance", 50);
        check(gm.reviseMutatedValue("filter2drive", 0, 100) == 30, "sum_at_most: filter resonance + drive kept to 300");
        gm.set("filter2resonance", 127);
        check(gm.reviseMutatedValue("filter2drive", 0, 100) == 0, "sum_at_most: already over the limit, the mutated value drops to its minimum");

        String[] ops = { "mutate", "recombine", "crossover", "opposite", "morph" };
        for (String op : ops)
            {
            int changed = 0, lockedSeen = 0;
            int[] guardHits = new int[NovationMiniNovaParams.GUARD_KINDS.length];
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
                for (NovationMiniNovaParams.P p : NovationMiniNovaParams.PARAMS)
                    {
                    int was = before.get(p.key, 0), now = m.get(p.key, 0);
                    if (!mutable.contains(p.key))
                        check(was == now, op + ": " + p.key + " is not mutable but changed " + was + " -> " + now);
                    else if (was != now)
                        {
                        changed++;
                        check(now >= p.chartMin && now <= p.chartMax, op + ": " + p.key + " = " + now + " outside " + p.chartMin + ".." + p.chartMax);
                        if (p.widget == NovationMiniNovaParams.WIDGET_CHOOSER)
                            check(NovationMiniNova.MiniNovaModel.contains(p.values, now), op + ": chooser " + p.key + " = " + now + " is not a listed value");
                        }
                    }
                for (int g = 0; g < NovationMiniNovaParams.GUARD_KINDS.length; g++)
                    {
                    String[] keys = NovationMiniNovaParams.GUARD_KEYS[g];
                    int limit = NovationMiniNovaParams.GUARD_LIMITS[g];
                    boolean touched = false;
                    int maxAfter = Integer.MIN_VALUE, sumBefore = 0, sumAfter = 0;
                    for (String k : keys)
                        {
                        if (before.get(k, 0) != m.get(k, 0)) touched = true;
                        maxAfter = Math.max(maxAfter, m.get(k, 0));
                        sumBefore += before.get(k, 0);
                        sumAfter += m.get(k, 0);
                        }
                    switch (NovationMiniNovaParams.GUARD_KINDS[g])
                        {
                        case NovationMiniNovaParams.GUARD_ANY_AT_LEAST:
                            // Whenever the operation changed one of the keys, one of them ends at or above the limit.
                            if (touched) { guardHits[g]++; check(maxAfter >= limit, op + ": " + Arrays.toString(keys) + " all below " + limit); }
                            continue;
                        case NovationMiniNovaParams.GUARD_AT_MOST:
                            for (String k : keys)
                                if (before.get(k, 0) != m.get(k, 0))
                                    {
                                    guardHits[g]++;
                                    check(m.get(k, 0) <= limit, op + ": " + k + " = " + m.get(k, 0) + " above its cap " + limit);
                                    }
                            continue;
                        case NovationMiniNovaParams.GUARD_SUM_AT_MOST:
                            // A sum already over the limit may stay there, but never grows.
                            if (touched) { guardHits[g]++; check(sumAfter <= Math.max(limit, sumBefore), op + ": " + Arrays.toString(keys) + " sum " + sumBefore + " -> " + sumAfter + " over " + limit); }
                            continue;
                        default:
                            break;
                        }
                    int[] locked = NovationMiniNovaParams.GUARD_VALUES[g];
                    int neutral = limit;
                    boolean liveBefore = NovationMiniNova.MiniNovaModel.contains(locked, before.get(keys[1], -1)) && before.get(keys[0], 0) != neutral;
                    boolean liveAfter = NovationMiniNova.MiniNovaModel.contains(locked, m.get(keys[1], -1)) && m.get(keys[0], 0) != neutral;
                    if (liveBefore) lockedSeen++;
                    if (liveBefore || liveAfter)
                        for (String k : keys)
                            check(before.get(k, 0) == m.get(k, 0), op + ": pitch routing " + keys[1] + " changed via " + k + " " + before.get(k, 0) + " -> " + m.get(k, 0));
                    }
                check(m.get("name", "").equals(before.get("name", "")), op + ": the name changed");
                for (int i = 0; i < NovationMiniNova.NAME_LENGTH; i++)
                    check(m.get(NovationMiniNova.nameByteKey(i), 0) == before.get(NovationMiniNova.nameByteKey(i), 0), op + ": a name byte changed");
                }
            System.out.println("  " + op + ": " + changed + " values changed in 1000 rounds; " + lockedSeen + " pitch routings met and kept; guards met "
                + Arrays.toString(Arrays.copyOf(guardHits, 6)));
            // Recombine, crossover and morph take values from factory patches, where FX feedback is
            // almost always 0; mutate and opposite change every key, so they must meet every guard.
            if (op.equals("mutate") || op.equals("opposite"))
            for (int g = 0; g < NovationMiniNovaParams.GUARD_KINDS.length; g++)
                if (NovationMiniNovaParams.GUARD_KINDS[g] != NovationMiniNovaParams.GUARD_ROUTE_LOCK)
                    check(guardHits[g] > 0, op + " never touched the keys of guard " + g + " " + Arrays.toString(NovationMiniNovaParams.GUARD_KEYS[g]));
            check(changed > 1000, op + " changed almost nothing");
            }
        }

    // ------------------------------------------------------------------------------------
    /** A minimal JSON reader (copied from the Peak editor's PeakHarness). */
    static final class Json
        {
        final String s;
        int i = 0;
        Json(String s) { this.s = s; }

        Object value()
            {
            ws();
            char c = s.charAt(i);
            if (c == '{')
                {
                Map<String, Object> m = new LinkedHashMap<>();
                i++; ws();
                if (s.charAt(i) == '}') { i++; return m; }
                while (true)
                    {
                    ws(); String k = (String)value(); ws(); expect(':');
                    m.put(k, value()); ws();
                    if (s.charAt(i) == ',') { i++; continue; }
                    expect('}'); return m;
                    }
                }
            if (c == '[')
                {
                List<Object> l = new ArrayList<>();
                i++; ws();
                if (s.charAt(i) == ']') { i++; return l; }
                while (true)
                    {
                    l.add(value()); ws();
                    if (s.charAt(i) == ',') { i++; continue; }
                    expect(']'); return l;
                    }
                }
            if (c == '"')
                {
                StringBuilder b = new StringBuilder();
                i++;
                while (s.charAt(i) != '"')
                    {
                    char ch = s.charAt(i++);
                    if (ch == '\\')
                        {
                        char e = s.charAt(i++);
                        if (e == 'u') { b.append((char)Integer.parseInt(s.substring(i, i + 4), 16)); i += 4; }
                        else b.append(e == 'n' ? '\n' : e == 't' ? '\t' : e);
                        }
                    else b.append(ch);
                    }
                i++;
                return b.toString();
                }
            if (s.startsWith("true", i)) { i += 4; return Boolean.TRUE; }
            if (s.startsWith("false", i)) { i += 5; return Boolean.FALSE; }
            if (s.startsWith("null", i)) { i += 4; return null; }
            int start = i;
            while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
            return Double.parseDouble(s.substring(start, i));
            }

        void ws() { while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; }
        void expect(char c) { if (s.charAt(i) != c) throw new IllegalStateException("JSON: expected " + c + " at " + i); i++; }
        }
    }
