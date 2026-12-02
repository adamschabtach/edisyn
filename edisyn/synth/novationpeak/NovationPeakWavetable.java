/***
    Copyright 2026 by Adam Schabtach
    Licensed under the Apache License version 2.0
*/

package edisyn.synth.novationpeak;

import edisyn.*;
import edisyn.gui.*;
import java.awt.*;
import java.awt.event.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.List;
import javax.sound.midi.*;
import javax.swing.*;

/**
   An editor for the Novation Peak's user wavetables (firmware 2.1.0.8): ten tables of five
   waves, each wave a spectrum of harmonics 1-128. A companion to {@link NovationPeak}.

   <p><b>Parameters.</b> Each harmonic of each wave has a level (0-360: 0 is off, then 0.25 dB
   steps up to a magnitude of 8191·√2) and a phase (0-359 degrees); each wave has a DC value.
   Harmonic 128 is the Nyquist of the Peak's 256-sample cycle: only its cosine part plays, so it
   sounds as level·cos(phase), is read with phase 0 or 180, and mutation keeps its phase there.
   Every wave is normalised when it is sent, as Components and peak-editor do (see
   {@link PeakWave#fromSpectrum}), so levels are relative and no edit or mutation can make the
   Peak wrap. A table read from the Peak and sent back can therefore differ by rounding.

   <p><b>Where it writes.</b> Only to one <i>audition table</i> (default User 10, set in the
   Peak Wavetable menu), RAM only, like the patch editor's edit buffer. Before the first upload
   to it in a session the table is read and saved to
   <tt>&lt;peak-editor&gt;/backups/waves/pre-put/</tt> (the folder is a preference), and if it
   isn't the default sine you are asked before it is replaced: the same rules as peak-editor's
   ops::putTableWithBackup. Writing to other tables is refused; use peak-editor's Wavetables tab
   or <tt>peaktool wave-put</tt>. {@link #tryToSendSysex} and {@link #tryToSendMIDI(MidiMessage)}
   enforce this for every outgoing message.

   <p><b>Reading.</b> A table is six requests, one at a time: the name (0x47), then waves 1-5
   (0x46). Each reply sends the next request (see {@link RequestChain}).

   @author Adam Schabtach
*/
public class NovationPeakWavetable extends Synth
    {
    static final int HARMONICS = 128;                       // edited: 1..128 (all the Peak plays)
    static final int WAVES = PeakWave.WAVES;
    static final int UPLOAD_GAP_MS = 50;                    // between upload messages, as ops::putTableWithBackup
    static final int EDIT_DEBOUNCE_MS = 250;
    static final int REPLY_TIMEOUT_MS = 1000;
    static final String[] BANKS = { "User" };
    static final String[] TABLE_NUMBERS = { "1", "2", "3", "4", "5", "6", "7", "8", "9", "10" };

    static final String PREF_AUDITION = "PeakAuditionTable";
    static final String PREF_FOLDER = "PeakEditorFolder";
    static final String PREF_EXCLUSIONS = "PeakWavetableExclusionsApplied";
    static final String PREF_EXCLUSIONS_H128 = "PeakWavetableH128ExclusionApplied";   // harmonic 128 added 2026-12-02

    static final String WRITE_REFUSED_TITLE = "Writing tables is disabled here";
    static final String WRITE_REFUSED_TEXT =
        "This editor only plays your edits on the audition table.\n" +
        "To put a table into another user table, save it to disk and use\n" +
        "peak-editor's Wavetables tab or peaktool wave-put, which save the table first.";

    public static String levelKey(int w, int h) { return "w" + w + "h" + h + "level"; }
    public static String phaseKey(int w, int h) { return "w" + w + "h" + h + "phase"; }
    public static String dcKey(int w) { return "w" + w + "dc"; }

    // ---- test hooks (WavetableHarness) ----
    /** When true, dialogs are recorded in {@link #testDialogs} and answered with {@link #testConfirm}. */
    static boolean testMode = false;
    static final List<String> testDialogs = new ArrayList<>();
    static boolean testConfirm = true;
    /** In tests: the peak-editor folder (instead of the preference and a folder chooser). */
    static File testFolder = null;
    /** Every message refused by the outbound guard. */
    final List<String> refused = new ArrayList<>();
    /** When set, approved outgoing messages are recorded here instead of sent. */
    List<Object> captureOutgoing = null;

    // ---- audition table ----
    static final int AUDITION_UNCHECKED = 0, AUDITION_READING = 1, AUDITION_READY = 2, AUDITION_REFUSED = 3;
    int auditionTable = 9;
    int auditionState = AUDITION_UNCHECKED;
    /** The pre-put backup taken for the audition table in this session. */
    File auditionBackup = null;
    /** An upload was asked for before the audition table was ready: send one when it is. */
    boolean uploadWanted = false;

    // ---- sending ----
    final ArrayDeque<byte[]> sendQueue = new ArrayDeque<>();
    javax.swing.Timer sendTimer, editTimer;

    // ---- a table arriving one message at a time (not through a request chain) ----
    final byte[][] pending = new byte[WAVES + 1][];
    int pendingTable = -1;

    JLabel auditionLabel;

    public NovationPeakWavetable()
        {
        sendTimer = new javax.swing.Timer(UPLOAD_GAP_MS, e -> sendNextQueued());
        sendTimer.setRepeats(true);
        editTimer = new javax.swing.Timer(EDIT_DEBOUNCE_MS, e -> queueUpload());
        editTimer.setRepeats(false);

        try { auditionTable = Math.max(0, Math.min(9, Integer.parseInt(getLastX(PREF_AUDITION, getSynthClassName(), true)) - 1)); }
        catch (Exception e) { auditionTable = 9; }

        model.set("name", "Sine   ");
        model.set("bank", 0);
        model.set("number", 9);
        for (int w = 1; w <= WAVES; w++)
            {
            model.set(dcKey(w), 0);
            model.setMinMax(dcKey(w), PeakWave.VALUE_MIN, PeakWave.VALUE_MAX);
            for (int h = 1; h <= HARMONICS; h++)
                {
                model.set(levelKey(w, h), 0);
                model.setMinMax(levelKey(w, h), 0, PeakWave.LEVEL_MAX);
                model.set(phaseKey(w, h), 0);
                model.setMinMax(phaseKey(w, h), 0, 359);
                }
            }

        buildLayout();

        model.setStatus("name", Model.STATUS_IMMUTABLE);
        mutationMap.setFree("name", false, false);
        // Phases and DC are left out of mutation by default (once, so a later choice in the
        // mutation map sticks): exploring then changes timbre, not waveform shape alone.
        boolean apply = testMode || getLastX(PREF_EXCLUSIONS, getSynthClassName(), true) == null;
        if (apply)
            {
            for (int w = 1; w <= WAVES; w++)
                {
                mutationMap.setFree(dcKey(w), false, false);
                for (int h = 1; h <= HARMONICS; h++) mutationMap.setFree(phaseKey(w, h), false, false);
                }
            mutationMap.sync();
            if (!testMode) setLastX("1", PREF_EXCLUSIONS, getSynthClassName(), true);
            }
        // Harmonic 128's phase keys are newer than the first-time exclusions: leave them out of
        // mutation once too, where the exclusions were applied before they existed.
        if (!testMode && getLastX(PREF_EXCLUSIONS_H128, getSynthClassName(), true) == null)
            {
            if (!apply)
                {
                for (int w = 1; w <= WAVES; w++) mutationMap.setFree(phaseKey(w, HARMONICS), false, false);
                mutationMap.sync();
                }
            setLastX("1", PREF_EXCLUSIONS_H128, getSynthClassName(), true);
            }

        loadDefaults();
        }

    // ======================================================================================
    // Identity

    public static String getSynthName() { return "Novation Peak [Wavetable]"; }
    public String getDefaultResourceFileName() { return "NovationPeakWavetable.init"; }
    public String getHTMLResourceFileName() { return "NovationPeakWavetable.html"; }

    public String revisePatchName(String name)
        {
        name = super.revisePatchName(name);
        if (name == null) name = "";
        char[] chars = (name + "       ").substring(0, PeakWave.NAME_CHARS).toCharArray();
        for (int i = 0; i < chars.length; i++)
            if (chars[i] < 32 || chars[i] > 126) chars[i] = ' ';
        return new String(chars);
        }

    public String getPatchName(Model model) { return model.get("name", "Sine").trim(); }

    // ======================================================================================
    // Model <-> table

    /** The table the model describes, every wave normalised as it will be sent. */
    public PeakWave.Table tableOf(Model m, int table)
        {
        PeakWave.Table t = new PeakWave.Table();
        t.table = table;
        t.name = revisePatchName(m.get("name", "       "));
        for (int w = 1; w <= WAVES; w++) t.waves[w - 1] = PeakWave.encode(coefficientsOf(m, w));
        return t;
        }

    /** One wave of the model as the integer coefficients that will be sent. */
    public static PeakWave.Coefficients coefficientsOf(Model m, int w)
        {
        double[] re = new double[PeakWave.HARMONICS], im = new double[PeakWave.HARMONICS];
        for (int h = 1; h <= HARMONICS; h++)
            {
            double mag = PeakWave.magnitudeOf(m.get(levelKey(w, h), 0));
            if (mag == 0.0) continue;
            double phi = Math.toRadians(m.get(phaseKey(w, h), 0));
            re[h - 1] = mag * Math.cos(phi);
            im[h - 1] = mag * Math.sin(phi);
            }
        return PeakWave.fromSpectrum(m.get(dcKey(w), 0), re, im);
        }

    void apply(PeakWave.Table t)
        {
        model.set("name", revisePatchName(t.name));
        model.set("bank", 0);
        model.set("number", t.table);
        for (int w = 1; w <= WAVES; w++)
            {
            PeakWave.Coefficients c = PeakWave.decode(t.waves[w - 1]);
            model.set(dcKey(w), c.dc);
            for (int h = 1; h <= HARMONICS; h++)
                {
                int re = c.re[h - 1], im = c.im[h - 1];
                if (h == HARMONICS) im = 0;                     // im_128 is silent (sin πn = 0)
                model.set(levelKey(w, h), PeakWave.levelOf(Math.hypot(re, im)));
                model.set(phaseKey(w, h), PeakWave.phaseOf(re, im));
                }
            }
        }

    // ======================================================================================
    // Parse

    public int parse(byte[] data, boolean fromFile)
        {
        byte[][] messages = PeakWave.split(data);
        if (messages.length == 0) return PARSE_FAILED;
        if (messages.length == 1) return parseOne(messages[0]);

        // A file or the librarian: the first complete table in it.
        for (int i = 0; i + WAVES + 1 <= messages.length; i++)
            {
            PeakWave.Table t = PeakWave.tableFromMessages(Arrays.copyOfRange(messages, i, i + WAVES + 1), null);
            if (t != null) { apply(t); return PARSE_SUCCEEDED; }
            }
        return PARSE_FAILED;
        }

    int parseOne(byte[] m)
        {
        if (!PeakWave.isTableMessage(m)) return PARSE_FAILED;

        RequestChain chain = RequestChain.active;
        if (chain != null && chain.expects(m))
            {
            PeakWave.Table done = chain.accept(m);
            if (chain.purpose == RequestChain.BACKUP)
                {
                if (done != null) chain.owner.backupRead(done);
                return PARSE_IGNORE;            // a backup read never changes the editor
                }
            if (done == null) return PARSE_INCOMPLETE;
            apply(done);
            return PARSE_SUCCEEDED;
            }

        // Unrequested: collect until six messages of one table have arrived.
        int t = PeakWave.tableOf(m);
        if (t != pendingTable) { Arrays.fill(pending, null); pendingTable = t; }
        pending[PeakWave.isWaveMessage(m) ? m[PeakWave.WAVE_OFFSET] : WAVES] = m;
        for (byte[] p : pending) if (p == null) return PARSE_INCOMPLETE;
        PeakWave.Table table = PeakWave.tableFromMessages(pending.clone(), null);
        Arrays.fill(pending, null);
        pendingTable = -1;
        if (table == null) return PARSE_FAILED;
        apply(table);
        return PARSE_SUCCEEDED;
        }

    // ======================================================================================
    // Requests: six, one at a time

    /**
       Reads one table: the name request (0x47), then the five wave requests (0x46), each sent
       when the previous reply arrives (Synth.parse documents this pattern), with a timeout per
       step. Static because Edisyn may route the replies to another instance (a merge).
    */
    static final class RequestChain
        {
        static final int LOAD = 0, BACKUP = 1;
        static RequestChain active = null;

        final NovationPeakWavetable owner;
        final int purpose, table;
        int step = 0;                            // 0 = name, 1..5 = wave step-1
        final byte[][] got = new byte[WAVES + 1][];
        final javax.swing.Timer timeout;

        RequestChain(NovationPeakWavetable owner, int purpose, int table)
            {
            this.owner = owner;
            this.purpose = purpose;
            this.table = table;
            timeout = new javax.swing.Timer(REPLY_TIMEOUT_MS, e -> timedOut());
            timeout.setRepeats(false);
            }

        static void start(NovationPeakWavetable owner, int purpose, int table)
            {
            if (active != null) active.cancel("replaced by a new request");
            active = new RequestChain(owner, purpose, table);
            active.sendCurrent();
            }

        byte[] currentRequest()
            {
            return step == 0 ? PeakWave.nameRequest(table) : PeakWave.waveRequest(table, step - 1);
            }

        void sendCurrent()
            {
            boolean send = owner.getSendMIDI();
            owner.setSendMIDI(true);
            boolean ok = owner.tryToSendSysex(currentRequest());
            owner.setSendMIDI(send);
            if (!ok) { cancel("request not sent"); return; }
            timeout.restart();
            }

        boolean expects(byte[] m)
            {
            if (step == 0) return PeakWave.isNameMessage(m) && PeakWave.isNameReply(m) && PeakWave.nameTable(m) == table;
            return PeakWave.isWaveMessage(m) && m[PeakWave.TABLE_OFFSET] == table && m[PeakWave.WAVE_OFFSET] == step - 1;
            }

        /** Takes the expected reply; returns the table when it is complete, else sends the next request. */
        PeakWave.Table accept(byte[] m)
            {
            got[step == 0 ? WAVES : step - 1] = m;
            step++;
            if (step <= WAVES) { sendCurrent(); return null; }
            timeout.stop();
            if (active == this) active = null;
            String[] error = new String[1];
            PeakWave.Table t = PeakWave.tableFromMessages(got, error);
            if (t == null) owner.requestFailed(purpose, table, error[0]);
            return t;
            }

        void timedOut() { cancel("no reply to request " + (step + 1) + " of 6 within " + REPLY_TIMEOUT_MS + " ms"); }

        void cancel(String why)
            {
            timeout.stop();
            if (active == this) active = null;
            owner.requestFailed(purpose, table, why);
            }
        }

    public void performRequestDump(Model tempModel, boolean changePatch)
        {
        if (tempModel == null) tempModel = getModel();
        RequestChain.start(this, RequestChain.LOAD, Math.max(0, Math.min(9, tempModel.get("number", auditionTable))));
        }

    public void performRequestCurrentDump()
        {
        RequestChain.start(this, RequestChain.LOAD, auditionTable);
        }

    public byte[] requestDump(Model tempModel) { return new byte[0]; }        // performRequestDump does the work
    public byte[] requestCurrentDump() { return new byte[0]; }

    void requestFailed(int purpose, int table, String why)
        {
        System.err.println("NovationPeakWavetable: reading User " + (table + 1) + " failed: " + why);
        if (purpose == RequestChain.BACKUP && auditionState == AUDITION_READING && table == auditionTable)
            {
            auditionState = AUDITION_UNCHECKED;         // try again on the next upload
            uploadWanted = false;
            message("Audition table not read", "User " + (table + 1) + " could not be read (" + why + "),\nso nothing was sent. Edit again to retry.");
            }
        }

    // ======================================================================================
    // The audition table: backup first, then uploads (the Java counterpart of putTableWithBackup)

    /** True if something would actually go out: sending is on and a MIDI output is connected
        (or a test is capturing). Edisyn calls sendAllParameters even with sending off (mutate,
        for one), so nothing here may start a read or show a dialog unless this is true. */
    boolean canSend()
        {
        return captureOutgoing != null || (getSendMIDI() && tuple != null && tuple.outReceiver != null);
        }

    /** True if uploads to the audition table may go out now; otherwise starts the check. */
    boolean auditionReady()
        {
        if (auditionState == AUDITION_READY) return true;
        if (auditionState == AUDITION_UNCHECKED) startAuditionCheck();
        return false;
        }

    void startAuditionCheck()
        {
        File folder = peakEditorFolder();
        if (folder == null)
            {
            auditionState = AUDITION_UNCHECKED;
            uploadWanted = false;
            message("No peak-editor folder", "Choose the peak-editor folder (Peak Wavetable menu) so the audition\ntable can be saved before it is replaced. Nothing was sent.");
            return;
            }
        auditionState = AUDITION_READING;
        RequestChain.start(this, RequestChain.BACKUP, auditionTable);
        }

    /** The backup read of the audition table has arrived: save it, then decide. */
    void backupRead(PeakWave.Table t)
        {
        if (t.table != auditionTable || auditionState != AUDITION_READING) return;
        File folder = peakEditorFolder();
        File dir = folder == null ? null : new File(folder, "backups/waves/pre-put");
        File file = dir == null ? null : new File(dir, PeakWave.timestampTag(new Date()) + "_" + PeakWave.tableFileName(t.table));
        try
            {
            if (file == null) throw new IOException("no peak-editor folder");
            Files.createDirectories(dir.toPath());
            if (file.exists()) throw new IOException(file + " already exists");
            Files.write(file.toPath(), PeakWave.join(PeakWave.backupMessages(t)), StandardOpenOption.CREATE_NEW);
            }
        catch (IOException e)
            {
            auditionState = AUDITION_UNCHECKED;
            uploadWanted = false;
            message("Backup failed", "User " + (t.table + 1) + " could not be saved (" + e.getMessage() + "),\nso nothing was sent.");
            return;
            }
        auditionBackup = file;

        if (!PeakWave.isDefaultTable(t))
            {
            String name = t.name.trim();
            boolean replace = confirm("Replace User " + (t.table + 1) + "?",
                "User " + (t.table + 1) + " holds \"" + name + "\", not the default sine.\n" +
                "It was saved to " + file + ".\n\n" +
                "Replace it with your edits while you work? (RAM only; restore it with\n" +
                "peaktool wave-put " + file.getName() + " --table " + (t.table + 1) + " --allow-in-use)");
            if (!replace)
                {
                auditionState = AUDITION_REFUSED;
                uploadWanted = false;
                updateAuditionLabel();
                return;
                }
            }
        auditionState = AUDITION_READY;
        updateAuditionLabel();
        if (uploadWanted) { uploadWanted = false; queueUpload(); }
        }

    void setAuditionTable(int table)
        {
        if (table == auditionTable && auditionState != AUDITION_REFUSED) return;   // choosing it again after a no asks again
        auditionTable = table;
        auditionState = AUDITION_UNCHECKED;
        auditionBackup = null;
        sendQueue.clear();
        if (!testMode) setLastX("" + (table + 1), PREF_AUDITION, getSynthClassName(), true);
        updateAuditionLabel();
        }

    File peakEditorFolder()
        {
        if (testMode) return testFolder;
        String s = getLastX(PREF_FOLDER, getSynthClassName(), true);
        if (s != null && validPeakEditorFolder(new File(s))) return new File(s);
        return choosePeakEditorFolder() ? new File(getLastX(PREF_FOLDER, getSynthClassName(), true)) : null;
        }

    static boolean validPeakEditorFolder(File f)
        {
        return f != null && new File(f, "backups/waves").isDirectory() && new File(f, "core/Wave.h").isFile();
        }

    boolean choosePeakEditorFolder()
        {
        if (testMode || GraphicsEnvironment.isHeadless()) return false;
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("Choose the peak-editor folder (it holds backups/waves)");
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return false;
        File f = chooser.getSelectedFile();
        if (!validPeakEditorFolder(f))
            {
            showSimpleError("Not a peak-editor folder", f + " has no backups/waves and core/Wave.h.");
            return false;
            }
        setLastX(f.getPath(), PREF_FOLDER, getSynthClassName(), true);
        return true;
        }

    void message(String title, String text)
        {
        if (testMode) { testDialogs.add(title); return; }
        System.err.println("NovationPeakWavetable: " + title + ": " + text.replace('\n', ' '));
        if (SwingUtilities.isEventDispatchThread() && !GraphicsEnvironment.isHeadless()) showSimpleMessage(title, text);
        }

    boolean confirm(String title, String text)
        {
        if (testMode) { testDialogs.add(title); return testConfirm; }
        if (GraphicsEnvironment.isHeadless()) return false;
        return showSimpleConfirm(title, text);
        }

    void updateAuditionLabel()
        {
        if (auditionLabel == null) return;
        String state = auditionState == AUDITION_READY ? "ready" + (auditionBackup != null ? ", saved as " + auditionBackup.getName() : "")
            : auditionState == AUDITION_REFUSED ? "not replaced (you said no)"
            : auditionState == AUDITION_READING ? "reading..." : "checked on the first edit";
        auditionLabel.setText("Edits play on User " + (auditionTable + 1) + ": " + state);
        }

    // ======================================================================================
    // Shape: which Osc Shape value plays a wave (measured: wave k is alone at 32·(k−1); 127 is
    // 31/32 wave 5 and 1/32 wave 4, so wave 5 is never quite alone). The Init Patch's Shape of
    // 64 plays wave 3, so an edit to wave 1 is silent there.

    static int shapeAlone(int wave) { return Math.min(127, 32 * (wave - 1)); }

    static String shapeHint(int wave)
        {
        if (wave == WAVES) return "<html>Heard at Osc Shape 127<br>(31/32 wave 5, 1/32 wave 4)</html>";
        return "<html>Heard alone at<br>Osc Shape " + shapeAlone(wave) + "</html>";
        }

    // ======================================================================================
    // Sending

    public Object[] emitAll(Model tempModel, boolean toWorkingMemory, boolean toFile)
        {
        if (tempModel == null) tempModel = getModel();
        if (toFile)
            return PeakWave.uploadMessages(tableOf(getModel(), Math.max(0, Math.min(9, tempModel.get("number", 9)))));
        if (toWorkingMemory)
            {
            // Send to Current Patch, hill-climbing, morphing: the audition table, now.
            if (!canSend()) return new Object[0];
            if (!auditionReady()) { uploadWanted = true; return new Object[0]; }
            sendQueue.clear();                  // this replaces anything not yet sent
            byte[][] m = PeakWave.uploadMessages(tableOf(getModel(), auditionTable));
            List<Object> out = new ArrayList<>();
            for (int i = 0; i < m.length; i++)
                {
                if (i > 0) out.add(Integer.valueOf(UPLOAD_GAP_MS));
                out.add(m[i]);
                }
            return out.toArray();
            }
        refuseWrite();
        return new Object[0];
        }

    public byte[] emit(Model tempModel, boolean toWorkingMemory, boolean toFile) { return null; }

    void refuseWrite()
        {
        if (testMode) { testDialogs.add(WRITE_REFUSED_TITLE); return; }
        if (SwingUtilities.isEventDispatchThread() && !GraphicsEnvironment.isHeadless())
            showSimpleMessage(WRITE_REFUSED_TITLE, WRITE_REFUSED_TEXT);
        else
            System.err.println("NovationPeakWavetable: " + WRITE_REFUSED_TITLE);
        }

    /** A single edit: nothing now; the whole table goes to the audition table once edits pause. */
    public Object[] emitAll(String key)
        {
        if (key.equals("bank") || key.equals("number")) return new Object[0];
        if (canSend()) editTimer.restart();
        return new Object[0];
        }

    /** Queues one upload of the current model to the audition table (replacing any not yet sent). */
    void queueUpload()
        {
        editTimer.stop();
        if (!canSend()) return;
        if (!auditionReady()) { uploadWanted = true; return; }
        sendQueue.clear();
        sendQueue.addAll(Arrays.asList(PeakWave.uploadMessages(tableOf(getModel(), auditionTable))));
        if (captureOutgoing != null) return;             // tests drain the queue themselves
        if (!sendTimer.isRunning()) { sendNextQueued(); sendTimer.start(); }
        }

    void sendNextQueued()
        {
        byte[] m = sendQueue.poll();
        if (m == null) { sendTimer.stop(); return; }
        tryToSendSysex(m);
        }

    /** For tests: sends everything queued at once. */
    void drainQueue()
        {
        editTimer.stop();
        while (!sendQueue.isEmpty()) tryToSendSysex(sendQueue.poll());
        }

    public boolean getSendsAllParametersAsDump() { return true; }
    public int getPauseAfterSendAllParameters() { return 100; }   // the upload itself paces 5 × 50 ms
    public int getBatchDownloadWaitTime() { return 1500; }

    // ======================================================================================
    // Locations and the librarian (read only)

    public void changePatch(Model tempModel) { }
    public int getPauseAfterChangePatch() { return 0; }
    public boolean getAlwaysChangesPatchesOnRequestDump() { return false; }

    public boolean gatherPatchInfo(String title, Model change, boolean writing)
        {
        if (writing) { refuseWrite(); return false; }
        if (testMode) return true;
        JComboBox<String> table = new JComboBox<>(tableNames());
        table.setSelectedIndex(Math.max(0, Math.min(9, model.get("number", 9))));
        if (!showMultiOption(this, new String[] { "Table" }, new JComponent[] { table }, title, "Which user table?")) return false;
        change.set("bank", 0);
        change.set("number", table.getSelectedIndex());
        return true;
        }

    static String[] tableNames()
        {
        String[] s = new String[10];
        for (int i = 0; i < 10; i++) s[i] = "User " + (i + 1);
        return s;
        }

    public String getPatchLocationName(Model model)
        {
        if (!model.exists("number")) return null;
        return "User " + (Math.max(0, Math.min(9, model.get("number"))) + 1);
        }

    public Model getNextPatchLocation(Model model)
        {
        Model next = buildModel();
        next.set("bank", 0);
        next.set("number", (model.get("number", 0) + 1) % 10);
        return next;
        }

    public boolean patchLocationEquals(Model a, Model b) { return a.get("number", -1) == b.get("number", -2); }

    public String[] getBankNames() { return BANKS; }
    public String[] getPatchNumberNames() { return TABLE_NUMBERS; }
    public boolean[] getWriteableBanks() { return new boolean[BANKS.length]; }
    public boolean getSupportsPatchWrites() { return false; }
    public boolean getSupportsBankWrites() { return false; }
    public int getPatchNameLength() { return PeakWave.NAME_CHARS; }

    // ======================================================================================
    // Exploration

    public Model buildModel() { return new WavetableModel(); }

    /** Keeps mutated values in range; wrapping is impossible anyway (every wave is normalised). */
    public static class WavetableModel extends Model
        {
        public int reviseMutatedValue(String key, int old, int current)
            {
            if (key.equals("name")) return old;
            if (!exists(key) || isString(key)) return old;
            if (key.endsWith("h" + HARMONICS + "phase"))      // only cos(phase) plays: keep it 0 or 180
                return Math.cos(Math.toRadians(current)) >= 0.0 ? 0 : 180;
            return Math.max(getMin(key), Math.min(getMax(key), current));
            }
        }

    /** SanityCheck: levels, phases and DC may differ after a round trip (every wave is
        normalised and quantised); the tables must still sound the same. */
    public boolean testVerify(Synth synth2, String key, Object obj1, Object obj2)
        {
        if (!(synth2 instanceof NovationPeakWavetable) || key.equals("name")) return false;
        return sameSound(getModel(), synth2.getModel());
        }

    /** True if every wave of the two models renders the same (correlation ≥ 0.9999, same peak within 1%). */
    public static boolean sameSound(Model a, Model b)
        {
        for (int w = 1; w <= WAVES; w++)
            if (!PeakWave.similar(PeakWave.render(coefficientsOf(a, w)), PeakWave.render(coefficientsOf(b, w)))) return false;
        return true;
        }

    // ======================================================================================
    // Outbound guard: requests, and uploads to the audition table only after its backup.

    String sysexRefusal(byte[] d)
        {
        if (PeakWave.isRequest(d)) return null;
        if (PeakWave.isWaveMessage(d) || (PeakWave.isNameMessage(d) && !PeakWave.isNameReply(d)))
            {
            int t = PeakWave.tableOf(d);
            if (t != auditionTable) return "upload to User " + (t + 1) + " (only the audition table, User " + (auditionTable + 1) + ", is written)";
            if (auditionState != AUDITION_READY) return "upload before the audition table was saved and approved";
            return null;
            }
        if (PeakWave.isNameMessage(d)) return "a name in reply form is never sent";
        if (NovationPeak.hasPeakHeader(d) && (d[8] == 0x00 || d[8] == 0x01)) return "patch messages are the patch editor's, never sent from here";
        return "not a Peak wavetable request or upload";
        }

    static String shortRefusal(ShortMessage m)
        {
        switch (m.getCommand())
            {
            case ShortMessage.NOTE_ON: case ShortMessage.NOTE_OFF:
                return null;
            case ShortMessage.CONTROL_CHANGE:
                return m.getData1() == 120 || m.getData1() == 123 ? null : "CC " + m.getData1() + " not allowed";
            default:
                return String.format("status 0x%02X not allowed", m.getCommand());
            }
        }

    void noteRefused(String why, String what)
        {
        String line = "NovationPeakWavetable guard refused " + what + ": " + why;
        refused.add(line);
        System.err.println(line);
        }

    public boolean tryToSendSysex(byte[] data)
        {
        if (data == null || data.length == 0) return false;
        String why = sysexRefusal(data);
        if (why != null) { noteRefused(why, data.length + "-byte sysex"); return false; }
        if (captureOutgoing != null) { captureOutgoing.add(data.clone()); return true; }
        return super.tryToSendSysex(data);
        }

    public boolean tryToSendMIDI(MidiMessage message)
        {
        if (message == null) return false;
        String why;
        if (message instanceof SysexMessage) why = sysexRefusal(message.getMessage());
        else if (message instanceof ShortMessage) why = shortRefusal((ShortMessage)message);
        else why = "not a channel or sysex message";
        if (why != null) { noteRefused(why, "MIDI message"); return false; }
        if (captureOutgoing != null) { captureOutgoing.add(message); return true; }
        return super.tryToSendMIDI(message);
        }

    // ======================================================================================
    // Menu

    public JFrame sprout()
        {
        JFrame frame = super.sprout();
        JMenu menu = new JMenu("Peak Wavetable");
        menubar.add(menu);

        JMenuItem audition = new JMenuItem("Audition Table...");
        audition.addActionListener(e ->
            {
            JComboBox<String> box = new JComboBox<>(tableNames());
            box.setSelectedIndex(auditionTable);
            if (showMultiOption(this, new String[] { "Play edits on" }, new JComponent[] { box }, "Audition Table",
                    "Edits are sent to this table only (RAM). It is saved before the first upload."))
                setAuditionTable(box.getSelectedIndex());
            });
        menu.add(audition);

        JMenuItem folder = new JMenuItem("Peak Editor Folder...");
        folder.addActionListener(e -> choosePeakEditorFolder());
        menu.add(folder);

        JMenuItem copy = new JMenuItem("Copy Wave...");
        copy.addActionListener(e ->
            {
            String[] names = { "Wave 1", "Wave 2", "Wave 3", "Wave 4", "Wave 5" };
            JComboBox<String> from = new JComboBox<>(names), to = new JComboBox<>(names);
            to.setSelectedIndex(1);
            if (showMultiOption(this, new String[] { "From", "To" }, new JComponent[] { from, to }, "Copy Wave", "Copy one wave over another."))
                copyWave(from.getSelectedIndex() + 1, to.getSelectedIndex() + 1);
            });
        menu.add(copy);

        JMenuItem importWav = new JMenuItem("Import WAV...");
        importWav.addActionListener(e ->
            {
            FileDialog fd = new FileDialog((Frame)SwingUtilities.getRoot(this), "Import WAV (five single cycles)", FileDialog.LOAD);
            fd.setFilenameFilter((dir, name) -> name.toLowerCase().endsWith(".wav"));
            String last = getLastDirectory();
            if (last != null) fd.setDirectory(last);
            disableMenuBar();
            fd.setVisible(true);
            enableMenuBar();
            if (fd.getFile() == null) return;
            setLastDirectory(fd.getDirectory());
            File file = new File(fd.getDirectory(), fd.getFile());
            String error = importWav(file);
            if (error != null) message("Cannot import " + file.getName(), "Cannot import " + file.getName() + ":\n" + error + "\n\nThe table is unchanged.");
            });
        menu.add(importWav);
        return frame;
        }

    /** Loads a WAV holding five equal single cycles into the editor, one cycle per wave, as one
        undo step; the name comes from the file name. Returns null, or why nothing changed.
        Each wave is scaled to full level when it is sent (fromSpectrum), as Components does. */
    public String importWav(File file)
        {
        PeakWav.Data wav = PeakWav.read(file);
        if (wav.error != null) return wav.error;
        String stem = file.getName();
        int dot = stem.lastIndexOf('.');
        if (dot > 0) stem = stem.substring(0, dot);
        String[] error = new String[1];
        // The table number stays the editor's current one (apply sets it from the table).
        PeakWave.Table t = PeakWave.tableFromFiveCycles(wav.samples, stem, model.get("number", auditionTable), error);
        if (t == null) return error[0];
        getUndo().push(getModel());
        boolean push = getUndo().getWillPush();
        getUndo().setWillPush(false);
        apply(t);
        getUndo().setWillPush(push);
        updateTitle();
        return null;
        }

    void copyWave(int from, int to)
        {
        if (from == to) return;
        getUndo().push(getModel());
        boolean push = getUndo().getWillPush();
        getUndo().setWillPush(false);
        model.set(dcKey(to), model.get(dcKey(from), 0));
        for (int h = 1; h <= HARMONICS; h++)
            {
            model.set(levelKey(to, h), model.get(levelKey(from, h), 0));
            model.set(phaseKey(to, h), model.get(phaseKey(from, h), 0));
            }
        getUndo().setWillPush(push);
        }

    // ======================================================================================
    // Layout

    void buildLayout()
        {
        // Table tab
        SynthPanel panel = new SynthPanel(this);
        VBox tab = new VBox();
        Category table = new Category(this, "Table", Style.COLOR_GLOBAL());
        VBox column = new VBox();
        HBox header = new HBox();
        header.add(new PatchDisplay(this, 4));
        header.add(new StringComponent("Table Name", this, "name", PeakWave.NAME_CHARS, "Name must be up to 7 ASCII characters.")
            {
            public String replace(String val) { return revisePatchName(val); }
            public void update(String key, Model model) { super.update(key, model); updateTitle(); }
            });
        column.add(header);
        auditionLabel = new JLabel();
        auditionLabel.setFont(Style.SMALL_FONT());
        auditionLabel.setForeground(Style.TEXT_COLOR());
        updateAuditionLabel();
        column.add(auditionLabel);
        table.add(column, BorderLayout.CENTER);
        tab.add(table);

        Category waves = new Category(this, "Waves", Style.COLOR_A());
        VBox wavesColumn = new VBox();
        HBox thumbs = new HBox();
        for (int w = 1; w <= WAVES; w++) thumbs.add(new WaveViews.WaveView(this, w, 150, 90, "Wave " + w + " (Shape " + shapeAlone(w) + ")"));
        wavesColumn.add(thumbs);
        WaveViews.ShapeView shapeView = new WaveViews.ShapeView(this, 760, 160);
        JSlider shape = new JSlider(0, 127, 0);
        shape.setOpaque(false);
        JLabel shapeLabel = new JLabel("Shape preview 0 (not sent)");
        shapeLabel.setFont(Style.SMALL_FONT());
        shapeLabel.setForeground(Style.TEXT_COLOR());
        shape.addChangeListener(e -> { shapeView.setShape(shape.getValue()); shapeLabel.setText("Shape preview " + shape.getValue() + " (not sent)"); });
        wavesColumn.add(shapeView);
        HBox shapeRow = new HBox();
        shapeRow.add(shapeLabel);
        shapeRow.add(shape);
        wavesColumn.add(shapeRow);
        waves.add(wavesColumn, BorderLayout.CENTER);
        tab.add(waves);
        panel.add(tab, BorderLayout.CENTER);
        addTab("Table", panel);

        // One tab per wave
        for (int w = 1; w <= WAVES; w++)
            {
            panel = new SynthPanel(this);
            tab = new VBox();
            Category cat = new Category(this, "Wave " + w, w % 2 == 1 ? Style.COLOR_A() : Style.COLOR_B());
            VBox col = new VBox();
            HBox top = new HBox();
            top.add(new WaveViews.WaveView(this, w, 300, 150, null));
            LabelledDial dc = new LabelledDial("DC", this, dcKey(w), Style.COLOR_B(), PeakWave.VALUE_MIN, PeakWave.VALUE_MAX, 0)
                {
                public boolean isSymmetric() { return true; }
                };
            top.add(dc);
            JLabel hint = new JLabel(shapeHint(w));
            hint.setFont(Style.SMALL_FONT());
            hint.setForeground(Style.TEXT_COLOR());
            top.add(hint);
            col.add(top);
            String[] levels = new String[HARMONICS], phases = new String[HARMONICS];
            for (int h = 1; h <= HARMONICS; h++) { levels[h - 1] = levelKey(w, h); phases[h - 1] = phaseKey(w, h); }
            col.add(new WaveViews.HarmonicBars(this, levels, 0, PeakWave.LEVEL_MAX, "Level (drag to draw; 0.25 dB per step)", 760, 150));
            col.add(new WaveViews.HarmonicBars(this, phases, 0, 359, "Phase (degrees; harmonic 128 plays as level × cos phase: use 0 or 180)", 760, 90));
            HBox dials = new HBox();
            for (int h = 1; h <= 16; h++)
                dials.add(new LabelledDial("H" + h, this, levelKey(w, h), Style.COLOR_A(), 0, PeakWave.LEVEL_MAX, 0));
            col.add(dials);
            cat.add(col, BorderLayout.CENTER);
            tab.add(cat);
            panel.add(tab, BorderLayout.CENTER);
            addTab("Wave " + w, panel);
            }
        }
    }
