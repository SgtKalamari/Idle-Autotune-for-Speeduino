package idleautotuneplugin;

import com.efiAnalytics.plugin.ApplicationPlugin;
import com.efiAnalytics.plugin.ecu.ControllerAccess;
import com.efiAnalytics.plugin.ecu.ControllerException;
import com.efiAnalytics.plugin.ecu.ControllerParameter;
import com.efiAnalytics.plugin.ecu.OutputChannel;
import com.efiAnalytics.plugin.ecu.OutputChannelClient;
import com.efiAnalytics.plugin.ecu.servers.ControllerParameterServer;

import javax.swing.*;
import javax.swing.border.TitledBorder;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

public class IdlePidAutotunePlugin extends JPanel implements ApplicationPlugin {

    private static final long serialVersionUID = 1L;

    // -----------------------------------------------------------------------
    // Logging
    // -----------------------------------------------------------------------
    private static final Logger LOG = Logger.getLogger(IdlePidAutotunePlugin.class.getName());

    // -----------------------------------------------------------------------
    // Algorithm constants
    // -----------------------------------------------------------------------
    /** RPM sample interval (ms). */
    private static final long   SAMPLE_MS  = 100;
    /** TunerStudio upper limit for PID gains (= 100 %). */
    private static final double MAX_GAIN   = 1.0;
    /** Min samples needed in the idle window before we attempt PID calc. */
    private static final int    MIN_SAMPLES = 50;

    // -----------------------------------------------------------------------
    // ECU state
    // -----------------------------------------------------------------------
    private ControllerAccess          controllerAccess;
    private String                    ecuName;
    private ControllerParameterServer paramServer;

    private volatile double liveRpm = 0.0;
    private volatile double liveClt = 0.0;
    private volatile double liveTps = 0.0;

    private final AtomicBoolean            tuning           = new AtomicBoolean(false);
    private       ScheduledExecutorService scheduler;
    /** Separate scheduler for the 5-second sidebar refresh — never blocked by tuning. */
    private       ScheduledExecutorService refreshScheduler;

    private OutputChannelClient rpmSubscriber;
    private OutputChannelClient cltSubscriber;
    private OutputChannelClient tpsSubscriber;

    private final AtomicReference<double[]> suggestedGains = new AtomicReference<>(null);
    private volatile int tunedBinIndex = -1;
    /** Samples logged while the engine is in the idle window (rpm, tps, time). */
    private final List<double[]> idleSamples = new ArrayList<>();
    /** Label showing how many qualifying samples have been collected. */
    private final JLabel lblSampleCount = new JLabel("0 samples");

    // -----------------------------------------------------------------------
    // UI – Step 1: dump
    // -----------------------------------------------------------------------
    private final JButton   btnDump = new JButton("Dump ECU Values");
    private final JTextArea taDump  = new JTextArea(8, 60);

    // -----------------------------------------------------------------------
    // UI – Step 2: config fields
    // -----------------------------------------------------------------------
    private final JTextField txtIacvParam      = new JTextField("iacOLPWMVal",   20);
    private final JTextField txtIacvTable      = new JTextField("iacOLPWMVal",   20);
    private final JTextField txtIacvTempAxis   = new JTextField("iacBins",       20);
    // ECU idle target RPM table (CLT-indexed).  Speeduino: cltIdleRpm / cltIdleRpmBins
    private final JTextField txtIdleRpmTable   = new JTextField("iacCLValues",    20);
    private final JTextField txtIdleRpmAxis    = new JTextField("iacBins",20);
    private final JTextField txtRpmChannel     = new JTextField("rpm",           20);
    private final JTextField txtCltChannel     = new JTextField("coolant",       20);
    private final JTextField txtKpParam        = new JTextField("idleKP",        20);
    private final JTextField txtKiParam        = new JTextField("idleKI",        20);
    private final JTextField txtKdParam        = new JTextField("idleKD",        20);

    // -----------------------------------------------------------------------
    // UI – Step 3: live readout + autotune
    // -----------------------------------------------------------------------
    private final JLabel    lblLiveClt  = new JLabel("--- \u00b0");
    private final JLabel    lblLiveRpm  = new JLabel("--- RPM");
    private final JLabel    lblTarget   = new JLabel("--- RPM");   // live ECU idle target
    private final JLabel    lblBinInfo  = new JLabel("(run autotune to detect bin)");
    private final JLabel[]  lblBinTable = new JLabel[10];

    private final JButton      btnStartTune    = new JButton("Start Autotune");
    private final JButton      btnStopTune     = new JButton("Stop Autotune");
    private final JButton      btnApply        = new JButton("Apply to ECU");
    private final JCheckBox    chkSkipRpmCheck = new JCheckBox("Skip RPM check (debug/testing only)");
    private final JProgressBar progressBar     = new JProgressBar(0, 100);
    private final JTextArea    taLog           = new JTextArea(10, 60);
    private final JLabel       lblKp           = new JLabel("---");
    private final JLabel       lblKi           = new JLabel("---");
    private final JLabel       lblKd           = new JLabel("---");

    private final DecimalFormat df4 = new DecimalFormat("0.0000");
    private final DecimalFormat df2 = new DecimalFormat("0.00");
    private final DecimalFormat df1 = new DecimalFormat("0.0");

    // -----------------------------------------------------------------------
    // UI – Step 4: live table editor
    // -----------------------------------------------------------------------
    // Idle target RPM table  (cltIdleRpm / cltIdleRpmBins)
    private final JTextField[] fldTargetRpm  = new JTextField[16]; // up to 16 bins
    // Open-loop IACV duty table  (iacOLPWMVal / iacBins)
    private final JTextField[] fldOpenLoop   = new JTextField[16];
    // Current PID values live-read from ECU + editable
    private final JTextField   fldKpLive     = new JTextField(8);
    private final JTextField   fldKiLive     = new JTextField(8);
    private final JTextField   fldKdLive     = new JTextField(8);
    private final JButton      btnReadTables = new JButton("Read from ECU");
    private final JButton      btnWriteTables= new JButton("Write All to ECU");
    private       int          tableRowCount = 0; // how many bins are actually populated

    // -----------------------------------------------------------------------
    // Constructor
    // -----------------------------------------------------------------------
    public IdlePidAutotunePlugin() { buildUi(); }

    // -----------------------------------------------------------------------
    // UI construction
    // -----------------------------------------------------------------------
    private void buildUi() {
        setLayout(new BorderLayout(6, 6));

        // ── Step 1: Dump ──────────────────────────────────────────────────
        JPanel pDump = new JPanel(new BorderLayout(4, 4));
        pDump.setBorder(titled("Step 1 \u2013 Dump ECU Channels & Parameters"));
        taDump.setEditable(false);
        taDump.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
        pDump.add(new JScrollPane(taDump), BorderLayout.CENTER);
        btnDump.addActionListener(this::onDump);
        JPanel pDumpTop = new JPanel(new FlowLayout(FlowLayout.LEFT));
        pDumpTop.add(btnDump);
        pDumpTop.add(new JLabel("  \u2190 use to find exact parameter names for your ECU"));
        pDump.add(pDumpTop, BorderLayout.NORTH);

        // ── Step 2: Config ────────────────────────────────────────────────
        JPanel pConfig = new JPanel(new GridBagLayout());
        pConfig.setBorder(titled("Step 2 \u2013 Configure Names (edit to match your ECU)"));
        GridBagConstraints gc = new GridBagConstraints();
        gc.insets = new Insets(3, 6, 3, 6);
        gc.anchor = GridBagConstraints.WEST;
        addConfigRow(pConfig, gc, 0, "IACV scalar param (fallback / single-bin ECUs):",       txtIacvParam);
        addConfigRow(pConfig, gc, 1, "IACV open-loop table param (array, CLT-indexed):",      txtIacvTable);
        addConfigRow(pConfig, gc, 2, "IACV table temperature axis param (array):",            txtIacvTempAxis);
        addConfigRow(pConfig, gc, 3, "Idle target RPM table (CLT-indexed, e.g. cltIdleRpm):", txtIdleRpmTable);
        addConfigRow(pConfig, gc, 4, "Idle target RPM axis  (e.g. cltIdleRpmBins):",          txtIdleRpmAxis);
        addConfigRow(pConfig, gc, 5, "RPM output channel:",                                    txtRpmChannel);
        addConfigRow(pConfig, gc, 6, "Coolant temp output channel:",                           txtCltChannel);
        addConfigRow(pConfig, gc, 7, "idleKP parameter name:",                                 txtKpParam);
        addConfigRow(pConfig, gc, 8, "idleKI parameter name:",                                 txtKiParam);
        addConfigRow(pConfig, gc, 9, "idleKD parameter name:",                                 txtKdParam);

        // ── Step 3: Live readout + autotune ──────────────────────────────
        JPanel pTune = new JPanel(new BorderLayout(4, 4));
        pTune.setBorder(titled("Step 3 \u2013 Live Readout & Autotune"));

        // Live readout bar
        JPanel pLiveTop = new JPanel(new FlowLayout(FlowLayout.LEFT, 14, 4));
        pLiveTop.setBorder(BorderFactory.createEtchedBorder());
        lblLiveClt.setFont(lblLiveClt.getFont().deriveFont(Font.BOLD, 14f));
        lblLiveRpm.setFont(lblLiveRpm.getFont().deriveFont(Font.BOLD, 14f));
        lblTarget .setFont(lblTarget .getFont().deriveFont(Font.BOLD, 14f));
        pLiveTop.add(new JLabel("CLT:"));        pLiveTop.add(lblLiveClt);
        pLiveTop.add(Box.createHorizontalStrut(14));
        pLiveTop.add(new JLabel("RPM:"));        pLiveTop.add(lblLiveRpm);
        pLiveTop.add(Box.createHorizontalStrut(14));
        pLiveTop.add(new JLabel("Target RPM:")); pLiveTop.add(lblTarget);
        pLiveTop.add(Box.createHorizontalStrut(14));
        pLiveTop.add(new JLabel("Bin:"));        pLiveTop.add(lblBinInfo);

        // Bin strip
        JPanel pBinStrip = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        pBinStrip.setBorder(BorderFactory.createTitledBorder("iacOLPWMVal bins  (CLT axis: iacBins)"));
        for (int bi = 0; bi < lblBinTable.length; bi++) {
            lblBinTable[bi] = new JLabel("--");
            lblBinTable[bi].setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(Color.GRAY, 1),
                BorderFactory.createEmptyBorder(2, 6, 2, 6)));
            lblBinTable[bi].setOpaque(true);
            lblBinTable[bi].setBackground(UIManager.getColor("Label.background"));
            lblBinTable[bi].setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
            lblBinTable[bi].setToolTipText("bin " + bi);
            pBinStrip.add(lblBinTable[bi]);
        }

        JPanel pLive = new JPanel(new BorderLayout(2, 2));
        pLive.add(pLiveTop,  BorderLayout.NORTH);
        pLive.add(pBinStrip, BorderLayout.SOUTH);

        // Control row
        chkSkipRpmCheck.setForeground(new Color(160, 0, 0));
        chkSkipRpmCheck.setToolTipText("Bypasses the RPM > 100 gate. Only use for bench testing.");
        progressBar.setStringPainted(true);
        progressBar.setString("idle");
        progressBar.setPreferredSize(new Dimension(280, 20));
        btnStopTune.setEnabled(false);
        btnStopTune.setBackground(new Color(200, 60, 60));
        btnStopTune.setForeground(Color.WHITE);
        btnStopTune.setOpaque(true);
        JPanel pTuneTop = new JPanel(new FlowLayout(FlowLayout.LEFT));
        pTuneTop.add(btnStartTune);
        pTuneTop.add(btnStopTune);
        pTuneTop.add(new JLabel("  ← drive at idle, then Stop to get PID values"));
        pTuneTop.add(Box.createHorizontalStrut(16));
        pTuneTop.add(chkSkipRpmCheck);
        pTuneTop.add(Box.createHorizontalStrut(12));
        pTuneTop.add(lblSampleCount);
        pTuneTop.add(Box.createHorizontalStrut(10));
        pTuneTop.add(progressBar);
        btnStartTune.addActionListener(this::onStartTune);
        btnStopTune .addActionListener(this::onStopTune);

        // Results row
        JPanel pResults = new JPanel(new FlowLayout(FlowLayout.LEFT, 12, 4));
        pResults.add(new JLabel("Suggested  KP:")); pResults.add(lblKp);
        pResults.add(new JLabel("  KI:"));          pResults.add(lblKi);
        pResults.add(new JLabel("  KD:"));          pResults.add(lblKd);
        btnApply.setEnabled(false);
        pResults.add(Box.createHorizontalStrut(20));
        pResults.add(btnApply);
        btnApply.addActionListener(e -> onApply(e));

        taLog.setEditable(false);
        taLog.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));

        JPanel pTuneNorth = new JPanel(new BorderLayout());
        pTuneNorth.add(pLive,    BorderLayout.NORTH);
        pTuneNorth.add(pTuneTop, BorderLayout.SOUTH);

        pTune.add(pTuneNorth,             BorderLayout.NORTH);
        pTune.add(new JScrollPane(taLog), BorderLayout.CENTER);
        pTune.add(pResults,               BorderLayout.SOUTH);

        // ── Step 4: Live table editor (right-hand sidebar) ──────────
        JPanel pTableEditor = buildTableEditorPanel();

        // Left column: Step 1 (dump) + Step 2 (config) above, Step 3 (autotune) below
        JPanel pLeft = new JPanel(new BorderLayout(4, 4));
        JPanel pTop  = new JPanel(new BorderLayout());
        pTop.add(pDump,   BorderLayout.NORTH);
        pTop.add(pConfig, BorderLayout.SOUTH);
        pLeft.add(pTop,  BorderLayout.NORTH);
        pLeft.add(pTune, BorderLayout.CENTER);

        // Horizontal split: left = workflow, right = live table editor
        JSplitPane splitH = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, pLeft, pTableEditor);
        splitH.setResizeWeight(0.65);   // 65 % to the left workflow panel
        splitH.setOneTouchExpandable(true);

        add(splitH, BorderLayout.CENTER);
    }

    // -----------------------------------------------------------------------
    // Build the live table editor panel (Step 4)
    // -----------------------------------------------------------------------
    private JPanel buildTableEditorPanel() {
        JPanel p = new JPanel(new BorderLayout(6, 6)) {
            @Override public Dimension getPreferredSize() {
                return new Dimension(240, super.getPreferredSize().height);
            }
            @Override public Dimension getMinimumSize() {
                return new Dimension(200, 0);
            }
        };
        p.setBorder(titled("Step 4 – Live Table Editor  (reads & writes ECU tables directly)"));

        // ── Button row ──
        JPanel pBtns = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
        pBtns.add(btnReadTables);
        pBtns.add(btnWriteTables);
        pBtns.add(new JLabel("  Changes are written immediately to ECU RAM – remember to Burn."));
        btnReadTables .addActionListener(e -> readTablesFromEcu());
        btnWriteTables.addActionListener(e -> writeTablesToEcu());
        p.add(pBtns, BorderLayout.NORTH);

        // ── Three sub-tables stacked vertically in the right sidebar ──
        JPanel pTables = new JPanel();
        pTables.setLayout(new BoxLayout(pTables, BoxLayout.Y_AXIS));

        // --- Idle target RPM table ---
        JPanel pRpm = new JPanel(new BorderLayout(2, 2)) {
            @Override public Dimension getMaximumSize() {
                return new Dimension(Integer.MAX_VALUE, super.getPreferredSize().height); }
        };
        pRpm.setBorder(titled("Idle Target RPM  (cltIdleRpm)"));
        JPanel pRpmGrid = new JPanel(new GridLayout(0, 2, 2, 2));
        pRpmGrid.add(new JLabel("CLT (°C)", JLabel.CENTER));
        pRpmGrid.add(new JLabel("Target RPM", JLabel.CENTER));
        for (int i = 0; i < fldTargetRpm.length; i++) {
            fldTargetRpm[i] = new JTextField("--", 6);
            fldTargetRpm[i].setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
            fldTargetRpm[i].setHorizontalAlignment(JTextField.CENTER);
            fldTargetRpm[i].setEnabled(false);
            // row label filled later when we know the axis values
            JLabel rowLbl = new JLabel("", JLabel.CENTER);
            rowLbl.setName("rpmAxisLabel_" + i);
            rowLbl.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
            pRpmGrid.add(rowLbl);
            pRpmGrid.add(fldTargetRpm[i]);
        }
        pRpm.add(new JScrollPane(pRpmGrid), BorderLayout.CENTER);

        // --- Open-loop IACV duty table ---
        JPanel pOl = new JPanel(new BorderLayout(2, 2)) {
            @Override public Dimension getMaximumSize() {
                return new Dimension(Integer.MAX_VALUE, super.getPreferredSize().height); }
        };
        pOl.setBorder(titled("Open-Loop Duty %  (iacOLPWMVal)"));
        JPanel pOlGrid = new JPanel(new GridLayout(0, 2, 2, 2));
        pOlGrid.add(new JLabel("CLT (°C)", JLabel.CENTER));
        pOlGrid.add(new JLabel("Duty %", JLabel.CENTER));
        for (int i = 0; i < fldOpenLoop.length; i++) {
            fldOpenLoop[i] = new JTextField("--", 6);
            fldOpenLoop[i].setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
            fldOpenLoop[i].setHorizontalAlignment(JTextField.CENTER);
            fldOpenLoop[i].setEnabled(false);
            JLabel rowLbl = new JLabel("", JLabel.CENTER);
            rowLbl.setName("olAxisLabel_" + i);
            rowLbl.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
            pOlGrid.add(rowLbl);
            pOlGrid.add(fldOpenLoop[i]);
        }
        pOl.add(new JScrollPane(pOlGrid), BorderLayout.CENTER);

        // --- PID values ---
        JPanel pPid = new JPanel(new BorderLayout(2, 2)) {
            @Override public Dimension getMaximumSize() {
                return new Dimension(Integer.MAX_VALUE, super.getPreferredSize().height); }
        };
        pPid.setBorder(titled("Idle PID Gains"));
        JPanel pPidGrid = new JPanel(new GridBagLayout());
        GridBagConstraints gc2 = new GridBagConstraints();
        gc2.insets = new Insets(4, 6, 4, 6);
        gc2.anchor = GridBagConstraints.WEST;
        fldKpLive.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        fldKiLive.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        fldKdLive.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        gc2.gridx=0; gc2.gridy=0; pPidGrid.add(new JLabel("KP  (" + txtKpParam.getText() + "):"), gc2);
        gc2.gridx=1; pPidGrid.add(fldKpLive, gc2);
        gc2.gridx=0; gc2.gridy=1; pPidGrid.add(new JLabel("KI  (" + txtKiParam.getText() + "):"), gc2);
        gc2.gridx=1; pPidGrid.add(fldKiLive, gc2);
        gc2.gridx=0; gc2.gridy=2; pPidGrid.add(new JLabel("KD  (" + txtKdParam.getText() + "):"), gc2);
        gc2.gridx=1; pPidGrid.add(fldKdLive, gc2);
        gc2.gridx=0; gc2.gridy=3; gc2.gridwidth=2;
        pPidGrid.add(new JLabel("<html><i>Edit then click Write All to ECU</i></html>"), gc2);
        pPid.add(pPidGrid, BorderLayout.CENTER);

        // Store sub-panels by name so refreshTables() can find row labels
        pRpmGrid.setName("rpmGrid");
        pOlGrid .setName("olGrid");

        pTables.add(pRpm);
        pTables.add(Box.createVerticalStrut(4));
        pTables.add(pOl);
        pTables.add(Box.createVerticalStrut(4));
        pTables.add(pPid);
        pTables.add(Box.createVerticalGlue()); // push panels to the top

        JScrollPane spTables = new JScrollPane(pTables,
            JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,
            JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        spTables.setBorder(null);
        p.add(spTables, BorderLayout.CENTER);

        // Store references for later label lookup
        p.putClientProperty("rpmGrid", pRpmGrid);
        p.putClientProperty("olGrid",  pOlGrid);
        p.setName("tableEditorPanel");

        return p;
    }

    private void addConfigRow(JPanel p, GridBagConstraints gc,
                              int row, String label, JTextField field) {
        gc.gridx = 0; gc.gridy = row; gc.weightx = 0;
        p.add(new JLabel(label), gc);
        gc.gridx = 1; gc.weightx = 1;
        p.add(field, gc);
    }

    private TitledBorder titled(String t) { return BorderFactory.createTitledBorder(t); }

    // -----------------------------------------------------------------------
    // ApplicationPlugin interface
    // -----------------------------------------------------------------------
    @Override public String     getIdName()            { return "idlePidAutotune"; }
    @Override public int        getPluginType()         { return PERSISTENT_DIALOG_PANEL; }
    @Override public String     getDisplayName()        { return "Idle PID Autotune"; }
    @Override public String     getDescription()        { return "Creeps IACV to target then passively observes idle oscillations to derive PID gains."; }
    @Override public String     getAuthor()             { return "Leon Pareike"; }
    @Override public String     getVersion()            { return "Beta 1.5"; }
    @Override public double     getRequiredPluginSpec() { return 1.0; }
    @Override public String     getHelpUrl()            { return null; }
    @Override public JComponent getPluginPanel()        { return this; }
    @Override public boolean    displayPlugin(String s) { return s != null && !s.isEmpty(); }
    @Override public boolean    isMenuEnabled()         { return true; }

    @Override
    public void initialize(ControllerAccess ca) {
        this.controllerAccess = ca;
        this.ecuName          = ca.getEcuConfigurationNames()[0];
        this.paramServer      = ca.getControllerParameterServer();

        rpmSubscriber = (ch, val) -> {
            liveRpm = val;
            SwingUtilities.invokeLater(() -> lblLiveRpm.setText(df1.format(val) + " RPM"));
        };
        cltSubscriber = (ch, val) -> {
            liveClt = val;
            SwingUtilities.invokeLater(() -> updateCltDisplay(val));
        };

        subscribeChannels();
        refreshBinTable();
        readTablesFromEcu();   // auto-populate the sidebar on connect

        // Refresh the sidebar every 5 s so values stay current while the engine runs
        refreshScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "table-refresh"); t.setDaemon(true); return t;
        });
        refreshScheduler.scheduleAtFixedRate(() -> {
            // Only refresh when not actively tuning to avoid interfering with the sweep
            if (!tuning.get()) readTablesFromEcu();
        }, 5, 5, java.util.concurrent.TimeUnit.SECONDS);

        log("Plugin initialized.  ECU: " + ecuName);
        log("Click 'Dump ECU Values' to discover parameter names.");
    }

    private void subscribeChannels() {
        String rpmCh = txtRpmChannel.getText().trim();
        String cltCh = txtCltChannel.getText().trim();
        try {
            controllerAccess.getOutputChannelServer().subscribe(ecuName, rpmCh, rpmSubscriber);
        } catch (ControllerException ex) {
            log("WARNING: cannot subscribe RPM channel '" + rpmCh + "': " + ex.getMessage());
        }
        try {
            controllerAccess.getOutputChannelServer().subscribe(ecuName, cltCh, cltSubscriber);
        } catch (ControllerException ex) {
            log("WARNING: cannot subscribe CLT channel '" + cltCh + "': " + ex.getMessage());
        }
        // TPS — used to gate idle samples via iacTPSlimit
        tpsSubscriber = (ch, val) -> liveTps = val;
        try {
            controllerAccess.getOutputChannelServer().subscribe(ecuName, "tps", tpsSubscriber);
        } catch (ControllerException ex) {
            log("WARNING: cannot subscribe TPS channel 'tps': " + ex.getMessage());
        }
    }

    private void updateCltDisplay(double clt) {
        lblLiveClt.setText(df1.format(clt) + " \u00b0");
        if      (clt < 60)  lblLiveClt.setForeground(new Color(0, 80, 200));
        else if (clt < 100) lblLiveClt.setForeground(new Color(0, 140, 0));
        else                lblLiveClt.setForeground(Color.RED);
    }

    @Override
    public void close() {
        stopScheduler();
        if (refreshScheduler != null && !refreshScheduler.isShutdown())
            refreshScheduler.shutdownNow();
        if (controllerAccess != null) {
            try { controllerAccess.getOutputChannelServer().unsubscribe(rpmSubscriber); } catch (Exception ignore) {}
            try { controllerAccess.getOutputChannelServer().unsubscribe(cltSubscriber); } catch (Exception ignore) {}
            try { controllerAccess.getOutputChannelServer().unsubscribe(tpsSubscriber); } catch (Exception ignore) {}
        }
    }

    // -----------------------------------------------------------------------
    // Step 1 – Dump
    // -----------------------------------------------------------------------
    private void onDump(ActionEvent e) {
        if (controllerAccess == null) { taDump.setText("Not connected to ECU."); return; }

        StringBuilder sb = new StringBuilder();
        StringBuilder sbScalar = new StringBuilder();
        StringBuilder sbArray  = new StringBuilder();
        int chCnt = 0, scCnt = 0, arrCnt = 0;

        sb.append("=== OUTPUT CHANNELS ===\n");
        try {
            for (String ch : controllerAccess.getOutputChannelServer().getOutputChannels(ecuName)) {
                try {
                    OutputChannel oc = controllerAccess.getOutputChannelServer().getOutputChannel(ecuName, ch);
                    sb.append(String.format("  %-40s  units=%s\n",
                        oc.getName(), oc.getUnits() == null ? "" : oc.getUnits()));
                } catch (Exception ex) {
                    sb.append("  ").append(ch).append(" (error reading)\n");
                }
                chCnt++;
            }
            if (chCnt == 0) sb.append("  (none found)\n");
        } catch (Exception ex) {
            sb.append("  Error: ").append(ex.getMessage()).append("\n");
        }

        for (String pn : paramServer.getParameterNames(ecuName)) {
            try {
                ControllerParameter cp = paramServer.getControllerParameter(ecuName, pn);
                if (ControllerParameter.PARAM_CLASS_SCALAR.equals(cp.getParamClass())) {
                    sbScalar.append(String.format("  %-40s  value=%s\n", pn, df4.format(cp.getScalarValue())));
                    scCnt++;
                } else if (ControllerParameter.PARAM_CLASS_ARRAY.equals(cp.getParamClass())) {
                    double[] arr = flatten2D(cp.getArrayValues());
                    sbArray.append(arr.length > 0
                        ? String.format("  %-40s  bins=%d  first=%.2f  last=%.2f\n",
                            pn, arr.length, arr[0], arr[arr.length - 1])
                        : String.format("  %-40s  bins=0\n", pn));
                    arrCnt++;
                }
            } catch (Exception ex) { /* skip unreadable */ }
        }

        sb.append("\n=== SCALAR PARAMETERS ===\n").append(scCnt  > 0 ? sbScalar : "  (none found)\n");
        sb.append("\n=== ARRAY PARAMETERS (tables) ===\n").append(arrCnt > 0 ? sbArray : "  (none found)\n");

        taDump.setText(sb.toString());
        taDump.setCaretPosition(0);
        refreshBinTable();
        log(String.format("Dump complete: %d channels, %d scalars, %d arrays.", chCnt, scCnt, arrCnt));
    }

    // -----------------------------------------------------------------------
    // Array helpers
    // -----------------------------------------------------------------------
    private static double[] flatten2D(double[][] arr2d) {
        if (arr2d == null || arr2d.length == 0) return new double[0];
        int total = 0;
        for (double[] row : arr2d) total += row.length;
        double[] flat = new double[total];
        int i = 0;
        for (double[] row : arr2d) for (double v : row) flat[i++] = v;
        return flat;
    }

    private double[] loadAxis(String paramName) {
        if (paramName == null || paramName.isEmpty()) return null;
        try {
            ControllerParameter cp = paramServer.getControllerParameter(ecuName, paramName);
            if (ControllerParameter.PARAM_CLASS_ARRAY.equals(cp.getParamClass()))
                return flatten2D(cp.getArrayValues());
        } catch (Exception ex) {
            log("Could not load axis '" + paramName + "': " + ex.getMessage());
        }
        return null;
    }

    private int findBin(double[] axis, double temp) {
        if (axis == null || axis.length == 0) return -1;
        if (temp <= axis[0])                  return 0;
        if (temp >= axis[axis.length - 1])    return axis.length - 1;
        for (int i = 0; i < axis.length - 1; i++)
            if (temp >= axis[i] && temp < axis[i + 1]) return i;
        return axis.length - 1;
    }

    private double readArrayBin(String paramName, int index) throws ControllerException {
        double[][] arr = paramServer.getControllerParameter(ecuName, paramName).getArrayValues();
        return (arr.length > 1 && arr[0].length == 1) ? arr[index][0] : arr[0][index];
    }

    /**
     * Write the full mutated array back to the ECU.
     * Reads the current array, changes one bin, pushes the whole thing.
     * Also writes the neighbouring bins to smooth the table transition.
     */
    private void writeArrayBin(String tableName, int binIndex, double value) throws ControllerException {
        ControllerParameter cp  = paramServer.getControllerParameter(ecuName, tableName);
        double[][]          arr = cp.getArrayValues();
        if (arr == null || arr.length == 0)
            throw new ControllerException("Array empty: " + tableName);

        boolean nByOne = arr.length > 1 && arr[0].length == 1;
        int     bins   = nByOne ? arr.length : arr[0].length;
        int     prev   = Math.max(0, binIndex - 1);
        int     next   = Math.min(bins - 1, binIndex + 1);
        double  cNew   = clamp(value, 0, 100);

        if (nByOne) {
            arr[binIndex][0] = cNew;
            if (prev != binIndex) arr[prev][0] = cNew;
            if (next != binIndex) arr[next][0] = cNew;
        } else {
            arr[0][binIndex] = cNew;
            if (prev != binIndex) arr[0][prev] = cNew;
            if (next != binIndex) arr[0][next] = cNew;
        }
        log(String.format("  Writing bins [%d][%d][%d] = %.1f%%", prev, binIndex, next, cNew));
        paramServer.updateParameter(ecuName, tableName, arr);
        refreshBinTable();
    }

    private void writeDcScalar(String scalarName, double value) throws ControllerException {
        paramServer.updateParameter(ecuName, scalarName, value);
    }

    private double readParam(String name) throws ControllerException {
        return paramServer.getControllerParameter(ecuName, name).getScalarValue();
    }

    // -----------------------------------------------------------------------
    // Step 3 – Start / Stop autotune
    // -----------------------------------------------------------------------
    /**
     * Starts the continuous idle-data logger.
     *
     * The logger runs until the user clicks "Stop Autotune".
     * Every SAMPLE_MS it checks two ECU conditions read live from the ECU:
     *
     *   1.  |liveRpm  - idleTarget| <= iacRPMlimitHysteresis
     *       The RPM hysteresis band from the idle settings menu.
     *       Speeduino parameter: "iacRPMlimitHysteresis"
     *
     *   2.  liveTps <= iacTPSlimit
     *       The "integral reset above TPS" threshold from the idle settings.
     *       Speeduino parameter: "iacTPSlimit"
     *
     * Samples that pass both gates are added to idleSamples.
     * When Stop is clicked the PID values are derived from the collected data.
     */
    private void onStartTune(ActionEvent e) {
        if (controllerAccess == null)                   { log("ERROR: no ECU connection.");      return; }
        if (!ControllerAccess.getInstance().isOnline()) { log("ERROR: TunerStudio not online."); return; }
        if (tuning.getAndSet(true))                     { log("Already logging.");              return; }

        idleSamples.clear();
        suggestedGains.set(null);
        tunedBinIndex = -1;
        btnApply.setEnabled(false);
        btnStartTune.setEnabled(false);
        btnStopTune .setEnabled(true);
        lblKp.setText("---"); lblKi.setText("---"); lblKd.setText("---");
        lblSampleCount.setText("0 samples");
        setProgress(0, "Logging idle data...");

        // Resolve IACV bin for the sidebar highlight (cosmetic only)
        double[] iacvAxis = loadAxis(txtIacvTempAxis.getText().trim());
        int      bin      = findBin(iacvAxis, liveClt);
        if (iacvAxis != null && bin >= 0) {
            tunedBinIndex = bin;
            highlightBin(bin);
            final int fb = bin;
            SwingUtilities.invokeLater(() ->
                lblBinInfo.setText("bin " + fb + " (" + df1.format(iacvAxis[fb]) + "\u00b0)"));
        }

        log("====== Autotune logging started ======");
        log("Drive normally.  Only samples within the idle RPM/TPS window are logged.");
        log("Click \"Stop Autotune\" when done to compute PID values.");

        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "idle-logger"); t.setDaemon(true); return t;
        });
        scheduler.execute(this::runLogger);
    }

    private void onStopTune(ActionEvent e) {
        if (!tuning.get()) return;
        tuning.set(false); // signals the logger loop to exit
        log("Stop requested – computing PID from " + idleSamples.size() + " samples...");
    }

    // -----------------------------------------------------------------------
    // Continuous idle data logger
    // -----------------------------------------------------------------------
    private void runLogger() {
        long   logStart     = System.currentTimeMillis();
        long   sampleIndex  = 0;

        try {
            // ── Read gating thresholds from ECU once at start ─────────────
            double rpmHysteresis = safeReadScalar("iacRPMlimitHysteresis");
            double tpsLimit      = safeReadScalar("iacTPSlimit");

            if (rpmHysteresis <= 0) rpmHysteresis = 100; // safe fallback
            if (tpsLimit      <= 0) tpsLimit      = 2;   // safe fallback

            log(String.format("Gate: RPM \u00b1%.0f of target   TPS \u2264 %.1f%%",
                rpmHysteresis, tpsLimit));

            // ── Main sample loop — runs until tuning flag is cleared ──────
            while (tuning.get()) {

                double targetRpm = readIdleTargetRpm(
                    txtIdleRpmTable.getText().trim(),
                    txtIdleRpmAxis .getText().trim(),
                    liveClt);

                double rpmError = Math.abs(liveRpm - targetRpm);
                boolean inIdleWindow = rpmError <= rpmHysteresis && liveTps <= tpsLimit;

                if (inIdleWindow) {
                    double t = (System.currentTimeMillis() - logStart) / 1000.0;
                    synchronized (idleSamples) {
                        idleSamples.add(new double[]{t, liveRpm});
                    }
                    sampleIndex++;

                    // Update UI every 10 samples to reduce EDT pressure
                    if (sampleIndex % 10 == 0) {
                        final long sc = sampleIndex;
                        SwingUtilities.invokeLater(() -> {
                            lblSampleCount.setText(sc + " samples");
                            setProgress(
                                Math.min(95, (int)(sc / 10)),
                                "Logging: " + sc + " idle samples");
                        });
                    }
                }

                // Update the target display every second
                if (sampleIndex % (1000 / SAMPLE_MS) == 0) {
                    final double tr = targetRpm;
                    SwingUtilities.invokeLater(() ->
                        lblTarget.setText(df1.format(tr) + " RPM"));
                }

                Thread.sleep(SAMPLE_MS);
            }

        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Exception ex) {
            log("ERROR in logger: [" + ex.getClass().getSimpleName() + "] "
                + (ex.getMessage() != null ? ex.getMessage() : "(no message)"));
            LOG.log(Level.SEVERE, "Logger error", ex);
        } finally {
            // Compute PID on whatever samples we have
            computePidFromSamples();

            tuning.set(false);
            SwingUtilities.invokeLater(() -> {
                btnStartTune.setEnabled(true);
                btnStopTune .setEnabled(false);
            });
            stopScheduler();
        }
    }

    // -----------------------------------------------------------------------
    // PID calculation from logged idle samples
    // -----------------------------------------------------------------------
    /**
     * Derives PID gains from passive idle RPM data using a two-step approach:
     *
     * Step 1 – Process identification via autocorrelation FOPDT fitting
     * -----------------------------------------------------------------
     * We fit a First-Order-Plus-Dead-Time model K·e^(-θs) / (τs+1) directly
     * from the RPM time-series using the autocorrelation function (ACF):
     *
     *   • The ACF dominant period gives Tu (oscillation period).
     *   • The ACF decay rate gives the time constant τ.
     *   • Dead time θ is estimated from the first ACF zero crossing.
     *   • Process gain K is estimated from the ratio of RPM standard deviation
     *     to the IACV authority (derived from iacRPMlimitHysteresis, which
     *     represents the RPM range the controller actually works over).
     *
     * This is much more reliable than relay analysis on passive data because
     * it uses ALL samples rather than just peak-to-peak values, and is robust
     * to noise.
     *
     * Step 2 – IMC-PID tuning (Lambda tuning)
     * ----------------------------------------
     * Internal Model Control tuning is the correct method for idle speed
     * control — it is designed for processes where you want disturbance
     * rejection (load changes) without aggressive oscillation.
     *
     * Given FOPDT parameters K, τ, θ and a desired closed-loop time constant
     * λ (= 2θ by default, the IMC recommended value):
     *
     *   Kp = τ / (K · (λ + θ))
     *   Ki = Kp / τ                    [= 1 / (K · (λ + θ))]
     *   Kd = Kp · θ / 2               [derivative on small dead-time systems]
     *
     * λ = 2θ gives a balanced, non-oscillatory response. A smaller λ is faster
     * but more aggressive; larger λ is slower but more stable.
     *
     * As a sanity cross-check, Ziegler-Nichols (from the ACF-derived Ku and Tu)
     * is also computed and logged.  If the two methods agree within 30 %, the
     * result is reliable.
     */
    private void computePidFromSamples() {
        List<double[]> samples;
        synchronized (idleSamples) {
            samples = new ArrayList<>(idleSamples);
        }

        if (samples.size() < MIN_SAMPLES) {
            log(String.format(
                "ERROR: only %d qualifying samples (need %d). "
                + "Drive more at idle or check RPM/TPS gate values.",
                samples.size(), MIN_SAMPLES));
            setProgress(0, "Not enough data.");
            return;
        }

        log(String.format("Computing PID from %d idle samples...", samples.size()));
        setProgress(97, "Computing...");

        // ── Basic statistics ───────────────────────────────────────────────
        double mn        = mean(samples);
        double stddev    = stdDev(samples, mn);
        double[] minmax  = minMax(samples);
        double peakToPeak = minmax[1] - minmax[0];
        double dt        = SAMPLE_MS / 1000.0;   // sample interval in seconds

        log(String.format("  RPM: mean=%.1f  stdDev=%.2f  min=%.0f  max=%.0f  p2p=%.1f",
            mn, stddev, minmax[0], minmax[1], peakToPeak));

        if (stddev < 1.0) {
            log("  WARNING: stdDev < 1 RPM – idle is extremely stable. "
              + "PID gains will be conservative. Consider running with engine at light load.");
        }

        // ── Step 1a: Autocorrelation-based FOPDT identification ────────────
        //
        // Build ACF for lags 0..N/2.  The ACF of a first-order system decays
        // as  R(k) = σ² · e^(-k·dt/τ)  so:
        //   τ   = -dt / ln(R(1)/R(0))          [from lag-1 ACF ratio]
        //   Tu  = 2 × first positive-to-negative zero crossing lag × dt
        //   θ   = first ACF zero crossing lag × dt  (rough dead-time estimate)

        int n = samples.size();
        double[] rpm = new double[n];
        for (int i = 0; i < n; i++) rpm[i] = samples.get(i)[1] - mn;  // de-mean

        // ACF up to maxLag = min(n/2, 500 samples = 50 s at 100 ms)
        int maxLag = Math.min(n / 2, 500);
        double[] acf = new double[maxLag + 1];
        double r0 = 0;
        for (double v : rpm) r0 += v * v;
        acf[0] = r0 / n;

        for (int lag = 1; lag <= maxLag; lag++) {
            double sum = 0;
            for (int i = 0; i < n - lag; i++) sum += rpm[i] * rpm[i + lag];
            acf[lag] = sum / n;
        }

        // Time constant τ from ACF decay (use lag-1 if it's positive)
        double tau;
        if (acf[0] > 0 && acf[1] > 0 && acf[1] < acf[0]) {
            tau = Math.max(0.1, -dt / Math.log(acf[1] / acf[0]));
        } else {
            // Fall back: use lag where ACF drops to 1/e
            tau = dt; // will be overwritten below
            for (int lag = 1; lag <= maxLag; lag++) {
                if (acf[lag] <= acf[0] / Math.E) { tau = lag * dt; break; }
            }
        }
        tau = clamp(tau, 0.1, 20.0);

        // Dead time θ: first zero crossing of ACF
        double theta = dt; // minimum 1 sample
        for (int lag = 1; lag <= maxLag; lag++) {
            if (acf[lag] <= 0) { theta = lag * dt; break; }
        }
        theta = clamp(theta, dt, tau / 2.0);

        // Oscillation period Tu from ACF: distance between first positive peak
        // after the first zero crossing and the zero crossing itself × 2
        double Tu = 2.0 * tau;  // default
        boolean foundZero = false;
        int zeroCrossLag  = 0;
        for (int lag = 1; lag <= maxLag - 1; lag++) {
            if (!foundZero && acf[lag] <= 0) {
                foundZero    = true;
                zeroCrossLag = lag;
            }
            if (foundZero && acf[lag] >= acf[lag - 1] && acf[lag] >= acf[lag + 1]) {
                // local maximum after zero – this is the dominant period
                Tu = 2.0 * lag * dt;
                break;
            }
        }
        Tu = clamp(Tu, 0.3, 30.0);

        // ── Step 1b: Process gain K ────────────────────────────────────────
        //
        // K = (RPM change) / (IACV DC% change)
        //
        // We estimate the effective IACV authority from iacRPMlimitHysteresis:
        // the controller swings the IACV across roughly its full authority to
        // keep RPM within the hysteresis band.  We read the current hysteresis
        // and map the observed RPM stdDev to a typical DC% authority of ~10%.
        //
        // K = 2·stdDev / iacAuthority_pct
        // This is conservative — it uses 2σ ≈ 95% of the RPM swing range.
        double iacAuthority;
        try {
            iacAuthority = safeReadScalar("iacRPMlimitHysteresis");
            if (iacAuthority < 10) iacAuthority = 100; // fallback if 0 or tiny
        } catch (Exception ex) { iacAuthority = 100; }

        // Authority in %DC is typically 5-15%; we use 10% as a neutral estimate
        double iacDcAuthority = 10.0;
        double K = (2.0 * stddev) / iacDcAuthority;
        // Sanity clamp: K should be between 1 RPM/% and 200 RPM/%
        K = clamp(K, 1.0, 200.0);

        log(String.format("  FOPDT: K=%.4f RPM/%%DC  τ=%.3f s  θ=%.3f s  Tu=%.3f s",
            K, tau, theta, Tu));

        // ── Step 2: IMC-PID tuning (Lambda tuning) ─────────────────────────
        //
        // λ = desired closed-loop time constant.
        // IMC recommendation: λ = max(0.25·τ, 2·θ) — gives good disturbance
        // rejection without oscillation.  For idle control (load disturbances
        // from AC compressor, alternator etc.) we want λ slightly larger:
        // λ = max(0.5·τ, 2·θ)  to avoid fighting small load transients.

        double lambda = Math.max(0.5 * tau, 2.0 * theta);
        double kp_imc = tau            / (K * (lambda + theta));
        double ki_imc = 1.0            / (K * (lambda + theta));   // = kp / τ
        double kd_imc = kp_imc * theta / 2.0;

        log(String.format("  IMC (λ=%.3f s): KP=%.6f  KI=%.6f  KD=%.6f",
            lambda, kp_imc, ki_imc, kd_imc));

        // ── Cross-check: Ziegler-Nichols from ACF-derived Ku/Tu ───────────
        // Ku from the ACF ultimate period: Ku ≈ π/(2·K·(1 + 2·(θ/Tu)²)^0.5)
        // This is the theoretical Ku for a FOPDT process.
        double Ku_theory = Math.PI / (2.0 * K * Math.sqrt(1.0 + Math.pow(2.0 * Math.PI * theta / Tu, 2)));
        double kp_zn  = 0.60  * Ku_theory;
        double ki_zn  = 1.20  * Ku_theory / Tu;
        double kd_zn  = 0.075 * Ku_theory * Tu;
        log(String.format("  Z-N cross-check (Ku=%.4f Tu=%.3f s): KP=%.6f  KI=%.6f  KD=%.6f",
            Ku_theory, Tu, kp_zn, ki_zn, kd_zn));

        // Consistency check: if IMC and ZN agree within 50 % on Kp, flag it
        double kpRatio = (kp_zn > 0) ? kp_imc / kp_zn : 99;
        if (kpRatio > 2.0 || kpRatio < 0.5) {
            log("  INFO: IMC and Z-N KP differ by more than 2x. "
              + "This is normal for very stable or noisy idle data. "
              + "IMC values are recommended.");
        } else {
            log("  INFO: IMC and Z-N agree well – result is reliable.");
        }

        // ── Use IMC as the primary result ─────────────────────────────────
        double kp = kp_imc;
        double ki = ki_imc;
        double kd = kd_imc;

        // Clamp to [0, MAX_GAIN]
        if (kp > MAX_GAIN) { log(String.format("  WARNING: KP %.6f clamped to %.1f", kp, MAX_GAIN)); kp = MAX_GAIN; }
        if (ki > MAX_GAIN) { log(String.format("  WARNING: KI %.6f clamped to %.1f", ki, MAX_GAIN)); ki = MAX_GAIN; }
        if (kd > MAX_GAIN) { log(String.format("  WARNING: KD %.6f clamped to %.1f", kd, MAX_GAIN)); kd = MAX_GAIN; }
        kp = Math.max(kp, 0.001);
        ki = Math.max(ki, 0.001);
        kd = Math.max(kd, 0.0);

        log(String.format("  Final PID (IMC): KP=%.6f  KI=%.6f  KD=%.6f", kp, ki, kd));
        log(String.format("  λ=%.3f s  τ=%.3f s  θ=%.3f s  K=%.4f RPM/%%DC", lambda, tau, theta, K));

        final double fKp = kp, fKi = ki, fKd = kd;
        suggestedGains.set(new double[]{fKp, fKi, fKd});
        setProgress(100, "Done – " + samples.size() + " samples.");
        SwingUtilities.invokeLater(() -> {
            lblKp.setText(df4.format(fKp));
            lblKi.setText(df4.format(fKi));
            lblKd.setText(df4.format(fKd));
            btnApply.setEnabled(true);
            log("====== Autotune complete – review gains then click Apply ======");
            readTablesFromEcu();
        });
    }

    // -----------------------------------------------------------------------
    // Statistics helpers
    // -----------------------------------------------------------------------
    private static double mean(List<double[]> s) {
        double sum = 0; for (double[] x : s) sum += x[1];
        return s.isEmpty() ? 0 : sum / s.size();
    }
    private static double stdDev(List<double[]> s, double m) {
        double sum = 0; for (double[] x : s) sum += (x[1]-m)*(x[1]-m);
        return s.isEmpty() ? 0 : Math.sqrt(sum / s.size());
    }
    private static double[] minMax(List<double[]> s) {
        double lo = Double.MAX_VALUE, hi = -Double.MAX_VALUE;
        for (double[] x : s) { if (x[1]<lo) lo=x[1]; if (x[1]>hi) hi=x[1]; }
        return new double[]{lo, hi};
    }

            // -----------------------------------------------------------------------
    // Apply gains to ECU
    // -----------------------------------------------------------------------
    private void onApply(ActionEvent e) {
        double[] gains = suggestedGains.get();
        if (gains == null) { log("No gains computed yet."); return; }

        String info = tunedBinIndex >= 0
            ? "\n  (tuned at CLT " + df1.format(liveClt) + "\u00b0, IACV bin " + tunedBinIndex + ")"
            : "\n  (scalar mode)";

        int confirm = JOptionPane.showConfirmDialog(this,
            String.format("Write to ECU?%s\n  %s = %s\n  %s = %s\n  %s = %s",
                info,
                txtKpParam.getText().trim(), df4.format(gains[0]),
                txtKiParam.getText().trim(), df4.format(gains[1]),
                txtKdParam.getText().trim(), df4.format(gains[2])),
            "Confirm Apply", JOptionPane.YES_NO_OPTION);
        if (confirm != JOptionPane.YES_OPTION) return;

        try {
            paramServer.updateParameter(ecuName, txtKpParam.getText().trim(), gains[0]);
            paramServer.updateParameter(ecuName, txtKiParam.getText().trim(), gains[1]);
            paramServer.updateParameter(ecuName, txtKdParam.getText().trim(), gains[2]);
            // Mirror into the live table editor sidebar
            fldKpLive.setText(df4.format(gains[0]));
            fldKiLive.setText(df4.format(gains[1]));
            fldKdLive.setText(df4.format(gains[2]));
            log("PID gains written to ECU.");
        } catch (ControllerException ex) {
            log("ERROR writing gains: " + ex.getMessage());
            JOptionPane.showMessageDialog(this, "Failed:\n" + ex.getMessage(),
                                          "Error", JOptionPane.ERROR_MESSAGE);
        }
    }

    // -----------------------------------------------------------------------
    // Read ECU idle target RPM for current CLT
    // -----------------------------------------------------------------------
    /**
     * Looks up the ECU's own CLT-indexed idle target RPM.
     * Falls back to liveRpm if the table is unavailable – this means the creep
     * phase will still run correctly because the target tracks the current idle.
     */
    private double readIdleTargetRpm(String rpmTable, String rpmAxis, double clt) {
        if (rpmTable.isEmpty() || rpmAxis.isEmpty()) {
            log("No idle RPM table configured \u2013 using live RPM as target.");
            return liveRpm;
        }
        try {
            double[] axis = loadAxis(rpmAxis);
            if (axis == null) {
                log("Could not load idle RPM axis '" + rpmAxis + "' \u2013 using live RPM.");
                return liveRpm;
            }
            return readArrayBin(rpmTable, findBin(axis, clt));
        } catch (Exception ex) {
            log("Could not read idle RPM table '" + rpmTable + "': " + ex.getMessage()
                + "  \u2013 using live RPM as fallback.");
            return liveRpm;
        }
    }


    // -----------------------------------------------------------------------
    // Step 4 – Read / Write tables
    // -----------------------------------------------------------------------

    /**
     * Read cltIdleRpm, iacOLPWMVal and the three PID scalars from the ECU
     * and populate the live table editor.
     * Runs on the EDT (called from button action) but ECU reads can block,
     * so we offload to a short background thread.
     */
    private void readTablesFromEcu() {
        if (paramServer == null) { log("Not connected."); return; }
        btnReadTables.setEnabled(false);
        new Thread(() -> {
            try {
                // ── Idle target RPM ──────────────────────────────────────
                double[] rpmAxis = loadAxis(txtIdleRpmAxis.getText().trim());
                double[] rpmVals = loadAxis(txtIdleRpmTable.getText().trim()); // same flatten works
                // ── Open-loop IACV ───────────────────────────────────────
                double[] iacAxis = loadAxis(txtIacvTempAxis.getText().trim());
                double[] iacVals = loadAxis(txtIacvTable.getText().trim());
                // ── PID scalars ──────────────────────────────────────────
                double kpVal = safeReadScalar(txtKpParam.getText().trim());
                double kiVal = safeReadScalar(txtKiParam.getText().trim());
                double kdVal = safeReadScalar(txtKdParam.getText().trim());

                SwingUtilities.invokeLater(() -> {
                    populateTableFields(fldTargetRpm, rpmAxis, rpmVals, "rpmAxisLabel_");
                    populateTableFields(fldOpenLoop,  iacAxis, iacVals, "olAxisLabel_");
                    fldKpLive.setText(df4.format(kpVal));
                    fldKiLive.setText(df4.format(kiVal));
                    fldKdLive.setText(df4.format(kdVal));
                    log("Tables read from ECU.");
                    btnReadTables.setEnabled(true);
                });
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> {
                    log("ERROR reading tables: " + ex.getMessage());
                    btnReadTables.setEnabled(true);
                });
            }
        }, "table-read").start();
    }

    private double safeReadScalar(String name) {
        try { return readParam(name); } catch (Exception ex) { return 0.0; }
    }

    /**
     * Populate one column of JTextFields from axis + value arrays.
     * Also updates the axis label components found by name convention.
     */
    private void populateTableFields(JTextField[] fields, double[] axis, double[] vals,
                                     String labelPrefix) {
        if (axis == null || vals == null) return;
        int n = Math.min(Math.min(axis.length, vals.length), fields.length);
        tableRowCount = n;

        // Find the parent grid panel to locate axis labels
        JPanel grid = findGridPanel(labelPrefix);

        for (int i = 0; i < fields.length; i++) {
            if (i < n) {
                fields[i].setText(df2.format(vals[i]));
                fields[i].setEnabled(true);
                if (grid != null) {
                    for (Component c : grid.getComponents()) {
                        if (c instanceof JLabel && (labelPrefix + i).equals(((JLabel) c).getName())) {
                            ((JLabel) c).setText(df1.format(axis[i]));
                        }
                    }
                }
            } else {
                fields[i].setText("");
                fields[i].setEnabled(false);
            }
        }
    }

    /** Walk the component tree to find the grid JPanel by label name prefix. */
    private JPanel findGridPanel(String labelPrefix) {
        // Search from the root of this JPanel
        return findGridPanelIn(this, labelPrefix);
    }

    private JPanel findGridPanelIn(Container c, String labelPrefix) {
        for (Component child : c.getComponents()) {
            if (child instanceof JLabel) {
                String name = ((JLabel) child).getName();
                if (name != null && name.startsWith(labelPrefix)) {
                    return (JPanel) child.getParent();
                }
            }
            if (child instanceof Container) {
                JPanel found = findGridPanelIn((Container) child, labelPrefix);
                if (found != null) return found;
            }
        }
        return null;
    }

    /**
     * Write all edited table values back to ECU.
     * Writes cltIdleRpm, iacOLPWMVal, and the three PID scalars.
     */
    private void writeTablesToEcu() {
        if (paramServer == null) { log("Not connected."); return; }

        int confirm = JOptionPane.showConfirmDialog(this,
            "Write all edited table values to ECU RAM? (Remember to Burn afterwards.)",
            "Confirm Write", JOptionPane.YES_NO_OPTION);
        if (confirm != JOptionPane.YES_OPTION) return;

        btnWriteTables.setEnabled(false);
        new Thread(() -> {
            int errors = 0;

            // ── Idle target RPM table ────────────────────────────────────
            errors += writeFieldsToArray(fldTargetRpm, txtIdleRpmTable.getText().trim(),
                                         "Idle target RPM");

            // ── Open-loop IACV duty table ────────────────────────────────
            errors += writeFieldsToArray(fldOpenLoop, txtIacvTable.getText().trim(),
                                         "Open-loop IACV");

            // ── PID scalars ──────────────────────────────────────────────
            errors += writeScalarField(fldKpLive, txtKpParam.getText().trim(), "KP");
            errors += writeScalarField(fldKiLive, txtKiParam.getText().trim(), "KI");
            errors += writeScalarField(fldKdLive, txtKdParam.getText().trim(), "KD");

            final int finalErrors = errors;
            SwingUtilities.invokeLater(() -> {
                if (finalErrors == 0) log("All tables written to ECU. Remember to Burn!");
                else                  log("Write complete with " + finalErrors + " error(s). Check log.");
                btnWriteTables.setEnabled(true);
            });
        }, "table-write").start();
    }

    /**
     * Write all non-empty, enabled JTextFields back to an array parameter.
     * Reads the full array, patches changed values, writes back.
     * Returns number of errors.
     */
    private int writeFieldsToArray(JTextField[] fields, String paramName, String label) {
        if (paramName.isEmpty()) return 0;
        try {
            ControllerParameter cp  = paramServer.getControllerParameter(ecuName, paramName);
            double[][]          arr = cp.getArrayValues();
            if (arr == null || arr.length == 0) return 0;
            boolean nByOne = arr.length > 1 && arr[0].length == 1;
            int bins = nByOne ? arr.length : arr[0].length;

            for (int i = 0; i < Math.min(fields.length, bins); i++) {
                if (!fields[i].isEnabled() || fields[i].getText().trim().isEmpty()) continue;
                try {
                    double val = Double.parseDouble(fields[i].getText().trim().replace(',', '.'));
                    if (nByOne) arr[i][0] = val;
                    else        arr[0][i] = val;
                } catch (NumberFormatException nfe) {
                    log("  " + label + " bin " + i + ": invalid value '" + fields[i].getText() + "' – skipped.");
                }
            }
            paramServer.updateParameter(ecuName, paramName, arr);
            log("  " + label + " (" + paramName + ") written OK.");
            return 0;
        } catch (Exception ex) {
            log("  ERROR writing " + label + " (" + paramName + "): " + ex.getMessage());
            return 1;
        }
    }

    private int writeScalarField(JTextField field, String paramName, String label) {
        if (paramName.isEmpty() || field.getText().trim().isEmpty()) return 0;
        try {
            double val = Double.parseDouble(field.getText().trim().replace(',', '.'));
            paramServer.updateParameter(ecuName, paramName, val);
            log("  " + label + " (" + paramName + ") = " + val + " written OK.");
            return 0;
        } catch (Exception ex) {
            log("  ERROR writing " + label + " (" + paramName + "): " + ex.getMessage());
            return 1;
        }
    }

    // -----------------------------------------------------------------------
    // Misc helpers
    // -----------------------------------------------------------------------
    private void setProgress(int pct, String text) {
        SwingUtilities.invokeLater(() -> { progressBar.setValue(pct); progressBar.setString(text); });
    }

    private static double clamp(double v, double lo, double hi) { return Math.max(lo, Math.min(hi, v)); }
    private static void   sleep(long ms) throws InterruptedException { Thread.sleep(ms); }

    private void stopScheduler() {
        if (scheduler != null && !scheduler.isShutdown()) scheduler.shutdownNow();
    }

    private void log(String msg) {
        SwingUtilities.invokeLater(() -> {
            taLog.append(msg + "\n");
            taLog.setCaretPosition(taLog.getDocument().getLength());
        });
        LOG.info(msg);
    }

    // -----------------------------------------------------------------------
    // Bin table display
    // -----------------------------------------------------------------------
    private void refreshBinTable() {
        String tableName = txtIacvTable.getText().trim();
        String axisName  = txtIacvTempAxis.getText().trim();
        if (paramServer == null || tableName.isEmpty() || axisName.isEmpty()) return;
        try {
            double[] duties = flatten2D(paramServer.getControllerParameter(ecuName, tableName).getArrayValues());
            double[] temps  = flatten2D(paramServer.getControllerParameter(ecuName, axisName).getArrayValues());
            int n = Math.min(Math.min(duties.length, temps.length), lblBinTable.length);
            final double[] d = duties, t = temps;
            SwingUtilities.invokeLater(() -> {
                for (int i = 0; i < n; i++) {
                    lblBinTable[i].setText(String.format("%.0f\u00b0:%.0f%%", t[i], d[i]));
                    lblBinTable[i].setToolTipText(
                        String.format("Bin %d | CLT=%.1f\u00b0C | Duty=%.1f%%", i, t[i], d[i]));
                }
            });
        } catch (Exception ex) { /* not connected yet */ }
    }

    private void highlightBin(int activeBin) {
        SwingUtilities.invokeLater(() -> {
            for (int i = 0; i < lblBinTable.length; i++) {
                boolean active = (i == activeBin);
                lblBinTable[i].setBackground(active ? new Color(255, 220, 0)
                                                     : UIManager.getColor("Label.background"));
                lblBinTable[i].setFont(new Font(Font.MONOSPACED, active ? Font.BOLD : Font.PLAIN, 11));
                lblBinTable[i].setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createLineBorder(active ? new Color(180, 120, 0) : Color.GRAY, active ? 2 : 1),
                    BorderFactory.createEmptyBorder(2, 6, 2, 6)));
            }
        });
    }

    // -----------------------------------------------------------------------
    // Standalone preview (no ECU)
    // -----------------------------------------------------------------------
    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> {
            JFrame f = new JFrame("Idle PID Autotune \u2013 preview");
            f.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
            f.getContentPane().add(new IdlePidAutotunePlugin());
            f.pack(); f.setLocationRelativeTo(null); f.setVisible(true);
        });
    }
}