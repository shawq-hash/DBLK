package org.example;

import javafx.animation.FadeTransition;
import javafx.animation.ParallelTransition;
import javafx.animation.ScaleTransition;
import javafx.application.Platform;
import javafx.concurrent.Task;
import javafx.event.ActionEvent;
import javafx.fxml.FXML;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.*;
import javafx.stage.*;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.time.LocalTime;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.prefs.Preferences;
import java.util.stream.Stream;


public class DblkController {

    // ===== SETTINGS =====
    private static final String DEFAULT_EXECUTE_FOLDER = "C:\\print";

    private static final String PREF_KEY_EXECUTE_FOLDER = "selected_folder";
    private static final String PREF_KEY_ANSWER_FOLDER = "answer_folder";

    private static final long ANSWER_TIMEOUT_FAST_MS = 3000; // 3s: čekam da se pojavi odgovor
    private static final long ANSWER_TIMEOUT_MAX_MS = 8000;  // ukupno (ako se pojavi, da se napuni)
    private static final long ANSWER_POLL_MS = 50;           // polling
    private static final String ANSWER_SAME_AS_EXECUTE = "(ISTI KAO EXECUTE FOLDER)";

    /// ===== APP POLICY (LIMITED VALIDITY WINDOW) =====
    private static final String APP_VERSION = "1.0.2";
    private static final java.time.LocalDate RELEASE_DATE = java.time.LocalDate.of(2026, 1, 11);
    private static final java.time.LocalDate EXPIRY_DATE = java.time.LocalDate.of(2026, 12, 31);
    private static final String COPYRIGHT = "© 2026 shawq (Mirzet Hukanović)";
    private boolean appLocked = false; // when true, keep UI disabled even if busy=false

    private final Preferences prefs = Preferences.userNodeForPackage(DblkController.class);

    private volatile AnswerInfo lastAnswer;
    private static final int FIRST_REPORT_YEAR = 2024;


    // ===== FXML =====
    @FXML
    private Label selectedFolderLabel;
    @FXML
    private Label statusLabel;
    @FXML
    private org.fxmisc.richtext.InlineCssTextArea logArea;
    @FXML
    private ProgressIndicator busyIndicator;
    @FXML
    private VBox card;
    @FXML
    private Label lblFooter;


    private Dialog<?> periodicDlg;   // keep reference so we don't open twice


    // ===== DEVICE SAFETY COMMANDS =====
    private static final String CMD_CLOSE_FISCAL =
            "39,1,______,_,__;\r\n";

    private static final String CMD_CLOSE_NON_FISCAL =
            "56,1,______,_,__;\r\n";


    private static byte[] buildReadLastZCmdBytes() {
        byte[] left = "350,1,______,_,__;".getBytes(StandardCharsets.US_ASCII);
        byte[] right = "nZreport\t\t\t\r\n".getBytes(StandardCharsets.US_ASCII);

        byte[] out = new byte[left.length + 1 + right.length];
        System.arraycopy(left, 0, out, 0, left.length);
        out[left.length] = (byte) 0xFF; // <-- REQUIRED
        System.arraycopy(right, 0, out, left.length + 1, right.length);

        return out;
    }


    private static int parseLastZFromAnswerFile(Path answerFile) throws IOException {
        byte[] b = Files.readAllBytes(answerFile);

        // Nađi segment između prvog ';' i sljedećeg ';'
        int firstSemi = -1, secondSemi = -1;
        for (int i = 0; i < b.length; i++) {
            if (b[i] == ';') {
                firstSemi = i;
                break;
            }
        }
        if (firstSemi < 0) throw new IOException("Answer nema ';'");

        for (int i = firstSemi + 1; i < b.length; i++) {
            if (b[i] == ';') {
                secondSemi = i;
                break;
            }
        }
        if (secondSemi < 0) throw new IOException("Answer nema drugi ';'");

        // U tom segmentu su brojevi: "0\t237\t"
        String segment = new String(b, firstSemi + 1, secondSemi - (firstSemi + 1), StandardCharsets.ISO_8859_1).trim();
        String[] toks = segment.split("\\s+"); // radi i za tabove

        // Uzmi zadnji broj koji nađeš
        for (int i = toks.length - 1; i >= 0; i--) {
            String digits = toks[i].replaceAll("[^0-9]", "");
            if (!digits.isEmpty()) return Integer.parseInt(digits);
        }

        throw new IOException("Ne mogu izvući last Z iz segmenta: [" + segment + "]");
    }


    private boolean isDeblokadaNotNeeded(AnswerInfo info) {
        return info != null
                && info.cmd == 53
                && info.status == 12;
    }


    // ===== READ LAST Z REPORT =====
// ⚠️ VAŽNO: 3 TABULATORA poslije nZreport
    private static final String CMD_READ_LAST_Z =
            "350,1,______,_,__;\u02D9nZreport\t\t\t\r\n";


    private Path ensureAnswerFolderOrAskUser(Path execFolder) {
        if (answerFolder != null && Files.isDirectory(answerFolder)) return answerFolder;

        detectAndSelectAnswerFolder(execFolder);

        return (answerFolder != null && Files.isDirectory(answerFolder)) ? answerFolder : null;
    }

    private static java.time.LocalTime nowMinuteFloor() {
        return java.time.LocalTime.now().withSecond(0).withNano(0);
    }

    private static String toHHmm00(java.time.LocalTime t) {
        return t.withSecond(0).withNano(0)
                .format(java.time.format.DateTimeFormatter.ofPattern("HHmm")) + "00";
    }


    // ===== RUNTIME =====
    private Stage stage;
    private Path executeFolder; // selectedFolder
    private Path answerFolder;
    private ComboBox<Integer> cbYear;

    private int readLastZNumber() throws Exception {

        Path exec = ensureExecuteFolderOrAskUser();
        if (exec == null) {
            throw new Exception("Execute folder nije dostupan.");
        }

        Path ans = ensureAnswerFolderOrAskUser(exec);
        if (ans == null) {
            throw new Exception("Answer folder nije dostupan.");
        }

        long t0 = System.currentTimeMillis();

        // 1) pošalji komandu (RAW bytes: 0xFF + nZreport + 3 TAB)
        writeRawScriptToFile(exec, "last_z.txt", buildReadLastZCmdBytes());

        // 2) čekaj odgovor
        Path answerFile = waitForNewestAnswerTxt(
                ans,
                t0,
                5000,   // fast
                15000,  // max
                50
        );

        if (answerFile == null) {
            throw new Exception("Nema odgovora od kase (last Z).");
        }

        // 3) izvuci last Z broj iz answer fajla (byte-level, bez UTF-8)
        int lastZ = parseLastZFromAnswerFile(answerFile);

        if (lastZ <= 0) {
            throw new Exception("Neispravan broj posljednjeg Z izvještaja: " + lastZ);
        }

        return lastZ;
    }


    public void setStage(Stage stage) {
        this.stage = stage;
    }


    // ===== UI BUSY =====
    private void setBusy(boolean busy) {
        if (!javafx.application.Platform.isFxApplicationThread()) {
            javafx.application.Platform.runLater(() -> setBusy(busy));
            return;
        }

        if (busyIndicator != null) {
            busyIndicator.setVisible(busy);
            busyIndicator.setManaged(busy);
        }

        if (card != null) card.setDisable(busy || appLocked);
    }


    private void fetchLastZAsync(Label lblEcr, Label lblLastZ,
                                 Button btnRefreshZ, Button btnLifetime, int[] lastZHolder) {

        btnRefreshZ.setDisable(true);

        lblEcr.getStyleClass().setAll("status", "info");
        lblEcr.setText("ECR: provjera...");
        lblLastZ.setText("Posljednji Z: —");

        lastZHolder[0] = -1;
        btnLifetime.setText("Lifetime (1 → —)");
        btnLifetime.setDisable(true);

        Task<Integer> task = new Task<>() {
            @Override
            protected Integer call() throws Exception {
                return readLastZNumber(); // šalje 350 komandu i parsira odgovor
            }
        };

        task.setOnSucceeded(ev -> {
            btnRefreshZ.setDisable(false);

            int z = task.getValue();
            lblEcr.getStyleClass().setAll("status", "success");
            lblEcr.setText("ECR: spreman");
            lblLastZ.setText("Posljednji Z: " + z);

            lastZHolder[0] = z;
            btnLifetime.setText("Lifetime (1 → " + z + ")");
            btnLifetime.setDisable(false);


        });

        task.setOnFailed(ev -> {
            btnRefreshZ.setDisable(false);

            String msg = (task.getException() != null) ? task.getException().getMessage() : "Greška";
            lblEcr.getStyleClass().setAll("status", "error");
            lblEcr.setText("ECR: nema odgovora");
            lblLastZ.setText("Posljednji Z: —");

            logError("Last Z refresh failed: " + msg);
        });

        Thread th = new Thread(task, "last-z-refresh");
        th.setDaemon(true);
        th.start();
    }


    // ===== LOGGING =====
    private void appendLogStyled(String text, String css) {
        if (logArea == null) return;

        javafx.application.Platform.runLater(() -> {
            int start = logArea.getLength();
            logArea.appendText(text + System.lineSeparator());
            int end = logArea.getLength();

            // style only the new text
            logArea.setStyle(start, end, css);

            // auto-scroll to bottom
            logArea.moveTo(end);
            logArea.requestFollowCaret();
        });
    }

    private static String hhmmNow() {
        java.time.LocalTime now = java.time.LocalTime.now()
                .withSecond(0)
                .withNano(0);
        return now.format(java.time.format.DateTimeFormatter.ofPattern("HHmm"));
    }

    private void applyMonthAvailability(java.util.List<ToggleButton> monthButtons,
                                        java.util.Set<Integer> selectedMonths,
                                        int selectedYear) {

        java.time.LocalDate today = java.time.LocalDate.now();
        int curYear = today.getYear();
        int curMonth = today.getMonthValue();

        for (int i = 0; i < monthButtons.size(); i++) {
            int monthIndex = i + 1;
            ToggleButton b = monthButtons.get(i);

            boolean enabled;
            if (selectedYear > curYear) enabled = false;
            else if (selectedYear == curYear) enabled = (monthIndex <= curMonth);
            else enabled = true;

            // disable/enable
            b.setDisable(!enabled);

            // ako postane disabled, makni selekciju iz UI i seta
            if (!enabled) {
                if (b.isSelected()) b.setSelected(false);
                selectedMonths.remove(monthIndex);
            }
        }
    }


    private static boolean isMonthRangeIncludesCurrent(java.util.SortedSet<Integer> months, int year) {
        java.time.LocalDate today = java.time.LocalDate.now();
        int currentYear = today.getYear();
        int currentMonth = today.getMonthValue();

        if (year != currentYear) return false;
        int minM = months.first();
        int maxM = months.last();
        return currentMonth >= minM && currentMonth <= maxM;
    }


    private static String ddMMyy(java.time.LocalDate d) {
        return d.format(java.time.format.DateTimeFormatter.ofPattern("ddMMyy"));
    }


    @FXML
    private void handleClearLog(ActionEvent e) {
        if (logArea != null) logArea.clear();
    }

    @FXML
    private void handleCopyLog(ActionEvent e) {
        if (logArea == null) return;

        String text = logArea.getText();
        if (text == null) text = "";

        ClipboardContent cc = new ClipboardContent();
        cc.putString(text);

        Clipboard.getSystemClipboard().setContent(cc);
        showInfo("Log", "Log je kopiran u clipboard.");
    }

    @FXML
    private void handleSaveLog(ActionEvent e) {
        if (stage == null) {
            showError("Greška", "Stage nije postavljen.");
            return;
        }
        if (logArea == null) return;

        FileChooser fc = new FileChooser();
        fc.setTitle("Spremi log");
        fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("Text file", "*.txt"));

        fc.setInitialFileName("DBLK_log_" +
                java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")) +
                ".txt");

        File f = fc.showSaveDialog(stage);
        if (f == null) return;

        try {
            Files.writeString(f.toPath(), logArea.getText(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            showInfo("Log", "Log je spremljen:\n" + f.getAbsolutePath());
        } catch (Exception ex) {
            showError("Greška", "Ne mogu spremiti log:\n" + ex.getMessage());
        }
    }


    private void logInfo(String msg) {
        String t = LocalTime.now().withNano(0).toString();
        appendLogStyled("[" + t + "] [INFO] " + msg, "-fx-fill: #93c5fd;");
    }

    private void logOk(String msg) {
        String t = java.time.LocalTime.now().withNano(0).toString();
        appendLogStyled("[" + t + "] ✅  " + msg, "-fx-fill: #86efac;");
    }

    private void logError(String msg) {
        String t = java.time.LocalTime.now().withNano(0).toString();
        appendLogStyled("[" + t + "] ❌  " + msg, "-fx-fill: #fca5a5;");
    }

    // ===== ANSWER PARSING =====
    private static class AnswerInfo {
        final int cmd;
        final String serial;
        final int status;          // 0 OK, 2 FAIL (u tvojim primjerima)
        final Integer errorCode;   // npr -112101
        final String errorMessage;
        final String rawLine;

        AnswerInfo(int cmd, String serial, int status, Integer errorCode, String errorMessage, String rawLine) {
            this.cmd = cmd;
            this.serial = serial;
            this.status = status;
            this.errorCode = errorCode;
            this.errorMessage = errorMessage;
            this.rawLine = rawLine;
        }

        boolean isOk() {
            return status == 0 && errorCode == null;
        }
    }

    private AnswerInfo parseAnswerFirstLine(String line) {
        String raw = (line == null) ? "" : line.trim();

        int cmd = -1;
        String serial = "";
        int status = -1;
        Integer errCode = null;
        String errMsg = null;

        // split by ';' : [header] ; [maybeError] ; ...
        String[] parts = raw.split(";", -1);
        String header = parts.length > 0 ? parts[0] : raw;

        // header CSV: cmd,1,serial,1,status
        String[] h = header.split(",", -1);
        if (h.length >= 5) {
            cmd = safeParseInt(h[0], -1);
            serial = h[2];
            status = safeParseInt(h[4], -1);
        }

        // error part is usually parts[1] like "-112101 : Invalid syntax ..."
        if (parts.length >= 2) {
            String p = parts[1].trim();
            if (p.startsWith("-")) {
                int colon = p.indexOf(':');
                String codeStr = (colon > 0) ? p.substring(0, colon).trim() : p.trim();
                errCode = safeParseIntObj(codeStr);
                errMsg = (colon > 0) ? p.substring(colon + 1).trim() : p;
            }
        }

        return new AnswerInfo(cmd, serial, status, errCode, errMsg, raw);
    }

    private static java.time.LocalTime parseHHmm(String s) {
        if (s == null) return null;
        s = s.trim();
        if (!s.matches("^\\d{1,2}:\\d{2}$")) return null;

        try {
            if (s.length() == 4) s = "0" + s; // 8:30 -> 08:30
            return java.time.LocalTime.parse(s,
                            java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
                    .withSecond(0).withNano(0);
        } catch (Exception ex) {
            return null;
        }
    }

    private static String toHHmm(java.time.LocalTime t) {
        return t.format(java.time.format.DateTimeFormatter.ofPattern("HHmm"));
    }

    private static java.time.LocalTime nowMinute() {
        return java.time.LocalTime.now().withSecond(0).withNano(0);
    }


    private int safeParseInt(String s, int fallback) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    private Integer safeParseIntObj(String s) {
        try {
            return Integer.valueOf(s.trim());
        } catch (Exception e) {
            return null;
        }
    }

    private String readFirstNonEmptyLine(Path file) throws Exception {
        List<String> lines;

        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (java.nio.charset.MalformedInputException ex) {
            // Datecs answers may contain raw 0xFF (ÿ), invalid in UTF-8
            lines = Files.readAllLines(file, StandardCharsets.ISO_8859_1);
        }

        for (String l : lines) {
            if (l != null && !l.trim().isEmpty()) {
                return l.trim();
            }
        }
        return "";
    }


    private boolean isNoDataForPeriod(AnswerInfo a) {
        // Tvoj realni slučaj: cmd 79 + -112101
        return a != null && a.cmd == 79 && a.errorCode != null && a.errorCode == -112101;
    }

    private String toUserMessage(String actionName, AnswerInfo a) {
        if (a == null) return "Nepoznat odgovor uređaja.";

        if (a.isOk()) {
            return actionName + " – uspješno.";
        }

        if (isNoDataForPeriod(a)) {
            return "Nema izvještaja za odabrani period.\n" +
                    "Početni datum je izvan raspoloživog perioda fiskalne memorije (lifetime kase).";
        }

        if (a.errorCode != null) {
            return "Greška " + a.errorCode + (a.errorMessage != null ? (": " + a.errorMessage) : "");
        }

        return "Greška (status=" + a.status + ").";
    }

    private String timeoutMessageFor(String actionName) {
        String base =
                "Kasa se nije odazvala.\n" +
                        "Provjerite da li je kasa uključena i dostupna\n" +
                        "pa pokušajte ponovo.";

        if (actionName.toLowerCase().contains("deblokada")) {
            return
                    "Nema odgovora od kase (timeout).\n\n" +
                            "Pokušana je automatska deblokada\n" +
                            "(zatvaranje započetog računa).\n\n" +
                            base;
        }

        if (actionName.toLowerCase().contains("x izv") ||
                actionName.toLowerCase().contains("z izv")) {

            return
                    "Nije stigao odgovor od kase u predviđenom roku.\n\n" +
                            "Kasa možda još štampa izvještaj ili je izvještaj\n" +
                            "već uspješno odštampan.\n\n" +
                            "Provjerite ispis na kasi prije ponovnog pokušaja.";
        }


        return
                "Nema odgovora od kase (timeout).\n\n" +
                        base;
    }

    private static class YearSelectionUI {
        final HBox root = new HBox(8);
        final ToggleGroup group = new ToggleGroup();

        int getSelectedYear(int fallback) {
            Toggle t = group.getSelectedToggle();
            if (t == null) return fallback;
            return Integer.parseInt(((ToggleButton) t).getText());
        }

        void setSelectedYear(int year) {
            for (Toggle t : group.getToggles()) {
                ToggleButton b = (ToggleButton) t;
                if (Integer.parseInt(b.getText()) == year) {
                    b.setSelected(true);
                    return;
                }
            }
        }
    }

    private void addSelectAnimation(ToggleButton b) {

        b.selectedProperty().addListener((obs, wasSelected, isSelected) -> {

            if (isSelected) {
                // fade in + slight scale up
                FadeTransition fade = new FadeTransition(
                        javafx.util.Duration.millis(150), b);
                fade.setFromValue(0.85);
                fade.setToValue(1.0);

                ScaleTransition scale = new ScaleTransition(
                        javafx.util.Duration.millis(150), b);
                scale.setFromX(0.97);
                scale.setFromY(0.97);
                scale.setToX(1.0);
                scale.setToY(1.0);

                new ParallelTransition(fade, scale).play();
            }
        });
    }


    private YearSelectionUI buildYearSingleSelect(int minYear, int maxYear) {
        YearSelectionUI ui = new YearSelectionUI();
        ui.root.setAlignment(javafx.geometry.Pos.CENTER_LEFT);

        for (int y = minYear; y <= maxYear; y++) {
            ToggleButton b = new ToggleButton(String.valueOf(y));
            b.setToggleGroup(ui.group);
            b.getStyleClass().add("year-btn");
            addSelectAnimation(b);
            if (y == maxYear) b.setSelected(true); // default to current year
            ui.root.getChildren().add(b);
        }
        return ui;
    }


    // ===== INIT =====
    @FXML
    private void initialize() {
        // Footer text (auto)
        if (lblFooter != null) {
            lblFooter.setText("DBLK v" + APP_VERSION + " | Licenca: 2026 | " + COPYRIGHT);
        }

        // Load execute folder
        executeFolder = loadFolderFromPrefs(PREF_KEY_EXECUTE_FOLDER);

        if (executeFolder == null) {
            Path def = Paths.get(DEFAULT_EXECUTE_FOLDER);
            if (Files.isDirectory(def)) executeFolder = def;
        }

        // Load answer folder (if saved)
        answerFolder = loadFolderFromPrefs(PREF_KEY_ANSWER_FOLDER);

        // Update UI
        if (selectedFolderLabel != null) {
            selectedFolderLabel.setText(executeFolder != null ? executeFolder.toString() : "Nije odabran folder");
        }
        setStatus("Ready");
        logInfo("App started.");
        if (executeFolder != null) logInfo("Execute: " + executeFolder);
        if (answerFolder != null) logInfo("Answer: " + answerFolder);

        // Enforce expiry policy (6 months)
        enforceExpiryPolicy();
    }

    // ===== EXPIRY POLICY =====
    private void enforceExpiryPolicy() {
        java.time.LocalDate today = java.time.LocalDate.now();

        // valid through EXPIRY_DATE, block starting next day
        if (today.isAfter(EXPIRY_DATE)) {
            alert(
                    "DBLK update required",
                    "Ova verzija DBLK aplikacije je istekla.\n\n" +
                            "Verzija: " + APP_VERSION + "\n" +
                            "Važila do: " + formatDate(EXPIRY_DATE) + "\n\n" +
                            "Molimo preuzmite najnoviju verziju."
            );
            disableApp();
            return;
        }

        // optional warning last 14 days
        long daysLeft = java.time.temporal.ChronoUnit.DAYS.between(today, EXPIRY_DATE);
        if (daysLeft <= 14) {
            info(
                    "DBLK",
                    "Ova verzija važi još " + daysLeft + " dana (do " + formatDate(EXPIRY_DATE) + ").\n" +
                            "Preporuka: ažurirajte aplikaciju uskoro."
            );
        }
    }

    private void disableApp() {
        appLocked = true;
        if (card != null) {
            card.setDisable(true);
            card.setOpacity(0.6);
        }
    }

    private String formatDate(java.time.LocalDate d) {
        return d.format(java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy"));
    }

    private void info(String title, String message) {
        Alert a = new Alert(Alert.AlertType.INFORMATION);
        a.setTitle(title);
        a.setHeaderText(null);
        a.setContentText(message);
        a.showAndWait();
    }

    // ===== PREFS =====
    private Path loadFolderFromPrefs(String key) {
        String saved = prefs.get(key, null);
        if (saved == null || saved.isBlank()) return null;
        try {
            Path p = Paths.get(saved);
            return Files.isDirectory(p) ? p : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    // ===== BUTTONS =====
    @FXML
    private void handleClose(ActionEvent e) {
        Stage s = (Stage) selectedFolderLabel.getScene().getWindow();
        s.close();


    }


    private String toHHmmFromField(String hhmm, boolean isStart, java.time.LocalDate relatedDate) {

        if (hhmm == null || hhmm.isBlank()) {
            throw new IllegalArgumentException("Vrijeme nije uneseno.");
        }

        hhmm = hhmm.trim();

        // očekujemo HH:mm
        if (!hhmm.matches("^\\d{1,2}:\\d{2}$")) {
            throw new IllegalArgumentException("Vrijeme mora biti u formatu HH:mm");
        }

        if (hhmm.length() == 4) {
            hhmm = "0" + hhmm; // npr. 8:30 -> 08:30
        }

        java.time.LocalTime t;
        try {
            t = java.time.LocalTime.parse(
                    hhmm,
                    java.time.format.DateTimeFormatter.ofPattern("HH:mm")
            ).withSecond(0).withNano(0);
        } catch (Exception ex) {
            throw new IllegalArgumentException("Neispravno vrijeme: " + hhmm);
        }

        java.time.LocalDate today = java.time.LocalDate.now();
        java.time.LocalTime nowT = java.time.LocalTime.now().withSecond(0).withNano(0);

        // 🔒 Anti-future zaštita (ključna stvar)
        if (relatedDate != null && relatedDate.equals(today) && t.isAfter(nowT)) {
            t = nowT;
        }

        // dodatna sigurnost:
        // start time ne smije biti 00:00 ako želiš sigurnije ponašanje
        if (isStart && t.equals(java.time.LocalTime.MIDNIGHT)) {
            t = java.time.LocalTime.of(0, 1); // 00:01
        }

        return t.format(java.time.format.DateTimeFormatter.ofPattern("HHmm"));
    }


    @FXML
    private void handleBrowseFolder(ActionEvent e) {
        chooseExecuteFolderAndAutoAnswer();
    }

    @FXML
    private void handleXIzvjestaj(ActionEvent e) {
        if (!potvrda("Da li ste sigurni da želite X izvještaj?")) return;
        runFPrintAction("X izvještaj", "racun.txt", "69,1,______,_,__;2;\n");
    }

    @FXML
    private void handleZIzvjestaj(ActionEvent e) {
        if (!potvrda("Da li ste sigurni da želite Z izvještaj?")) return;
        runFPrintAction("Z izvještaj", "racun.txt", "69,1,______,_,__;0;\n");
    }

    private void positionPeriodicDialog(Dialog<?> dlg, Stage owner) {
        dlg.setOnShown(ev -> {
            Window w = dlg.getDialogPane().getScene().getWindow();

            // Screen where owner is
            var screen = javafx.stage.Screen.getScreensForRectangle(
                    owner.getX(), owner.getY(), owner.getWidth(), owner.getHeight()
            ).stream().findFirst().orElse(javafx.stage.Screen.getPrimary());

            var vb = screen.getVisualBounds(); // excludes taskbar

            double gap = 12;
            double desiredY = clamp(owner.getY() + 40, vb.getMinY(), vb.getMaxY() - w.getHeight());

            // Try RIGHT of owner
            double rightX = owner.getX() + owner.getWidth() + gap;

            // If dialog would go off-screen to the right, try LEFT
            double leftX = owner.getX() - w.getWidth() - gap;

            // Optional: if there's no space on right, nudge owner left (if possible)
            boolean fitsRightIfOwnerMoves =
                    (vb.getMaxX() - (owner.getWidth() + w.getWidth() + gap)) >= vb.getMinX();

            if (rightX + w.getWidth() > vb.getMaxX() && fitsRightIfOwnerMoves) {
                double newOwnerX = vb.getMaxX() - (owner.getWidth() + w.getWidth() + gap);
                owner.setX(clamp(newOwnerX, vb.getMinX(), vb.getMaxX() - owner.getWidth()));
                rightX = owner.getX() + owner.getWidth() + gap;
            }

            double finalX;
            if (rightX + w.getWidth() <= vb.getMaxX()) {
                finalX = rightX;
            } else if (leftX >= vb.getMinX()) {
                finalX = leftX;
            } else {
                // Clamp into visible area
                finalX = clamp(vb.getMinX() + 10, vb.getMinX(), vb.getMaxX() - w.getWidth());
            }

            w.setX(finalX);
            w.setY(desiredY);
        });
    }

    private static double clamp(double v, double min, double max) {
        return Math.max(min, Math.min(max, v));
    }


    private void animateDialogOpen(Dialog<?> dlg) {

        dlg.getDialogPane().addEventHandler(
                javafx.scene.control.DialogEvent.DIALOG_SHOWN,
                ev -> {
                    var root = dlg.getDialogPane().getScene().getRoot();

                    // Fade in
                    javafx.animation.FadeTransition fade =
                            new javafx.animation.FadeTransition(
                                    javafx.util.Duration.millis(170), root);
                    fade.setFromValue(0.0);
                    fade.setToValue(1.0);

                    // Slide up slightly
                    javafx.animation.TranslateTransition slide =
                            new javafx.animation.TranslateTransition(
                                    javafx.util.Duration.millis(170), root);
                    slide.setFromY(10);
                    slide.setToY(0);

                    new javafx.animation.ParallelTransition(fade, slide).play();
                }
        );
    }

    @FXML
    private void handlePeriodicniIzvjestaj(ActionEvent e) {


        if (periodicDlg != null && periodicDlg.isShowing()) {
            periodicDlg.getDialogPane().getScene().getWindow().requestFocus();
            return;
        }

        // --- Radio izbor ---
        ToggleGroup tg = new ToggleGroup();
        RadioButton rbMonth = new RadioButton("Mjesec (brzi izbor)");
        RadioButton rbDate = new RadioButton("Po datumu/vremenu");
        RadioButton rbNum = new RadioButton("Po broju Z izvještaja");

        rbMonth.setToggleGroup(tg);
        rbDate.setToggleGroup(tg);
        rbNum.setToggleGroup(tg);
        rbMonth.setSelected(true);

        // --- Godina (za mjesec izbor) ---
        int currentYear = java.time.LocalDate.now().getYear();
        YearSelectionUI yearUI = buildYearSingleSelect(FIRST_REPORT_YEAR, currentYear);

        // --- 12 mjeseci grid ---
        MonthSelectionUI monthUI = buildMonthMultiSelect(() -> yearUI.getSelectedYear(currentYear));

        // ===== ECR Last Z UI =====
        Label lblEcr = new Label("ECR: (nije provjeren)");
        lblEcr.getStyleClass().addAll("status", "info");

        Label lblLastZ = new Label("Posljednji Z: —");
        lblLastZ.getStyleClass().add("muted");

        Button btnRefreshZ = new Button("⟳ Osvježi");
        btnRefreshZ.getStyleClass().add("btn-secondary-small");

        Button btnLifetime = new Button("Lifetime (1 → —)");
        btnLifetime.getStyleClass().add("btn-lifetime");
        btnLifetime.setDisable(true);

        final int[] lastZHolder = {-1};

        HBox ecrRow = new HBox(10, lblEcr, lblLastZ, btnRefreshZ, btnLifetime);
        ecrRow.setAlignment(javafx.geometry.Pos.CENTER_LEFT);


        VBox monthPane = new VBox(10,
                new HBox(10, new Label("Godina:"), yearUI.root),
                ecrRow,
                monthUI.checkAll,
                monthUI.rangeLabel,
                monthUI.unavailableLabel,
                monthUI.grid
        );


// klik Refresh
        btnRefreshZ.setOnAction(ev -> {
            ev.consume();
            fetchLastZAsync(lblEcr, lblLastZ, btnRefreshZ, btnLifetime, lastZHolder);
        });

// klik Lifetime


        // Update range label when year changes
        yearUI.group.selectedToggleProperty().addListener((obs, o, n) -> {
            javafx.application.Platform.runLater(() -> {
                if (monthUI.clearSelection != null) monthUI.clearSelection.run();
                else if (monthUI.refresh != null) monthUI.refresh.run();
            });
        });


        // --- Sekcija: po datumu/vremenu ---
        DatePicker dpFrom = new DatePicker();
        DatePicker dpTo = new DatePicker();
        TextField tfStartTime = new TextField("00:00");
        TextField tfEndTime = new TextField("23:59");

        GridPane datePane = new GridPane();
        datePane.setHgap(10);
        datePane.setVgap(10);
        datePane.addRow(0, new Label("Od datuma:"), dpFrom);
        datePane.addRow(1, new Label("Do datuma:"), dpTo);
        datePane.addRow(2, new Label("Od vremena (HH:mm):"), tfStartTime);
        datePane.addRow(3, new Label("Do vremena (HH:mm):"), tfEndTime);

        // --- Sekcija: po broju Z ---
        TextField tfStartZ = new TextField();
        TextField tfEndZ = new TextField();

        // klik Refresh
        btnRefreshZ.setOnAction(ev -> {
            ev.consume();
            fetchLastZAsync(lblEcr, lblLastZ, btnRefreshZ, btnLifetime, lastZHolder);
        });

// klik Lifetime
        btnLifetime.setOnAction(ev -> {
            ev.consume();
            int lastZ = lastZHolder[0];
            if (lastZ <= 0) {
                alert("Greška", "Posljednji Z nije učitan.");
                return;
            }

            rbNum.setSelected(true);
            tfStartZ.setText("1");
            tfEndZ.setText(String.valueOf(lastZ));

            String cmd = "73,1,______,_,__;" + 1 + ";" + lastZ + ";\n";
            runFPrintAction("Periodični (Lifetime) 1-" + lastZ, "racun.txt", cmd);
        });

        tfStartZ.setPromptText("npr. 1");
        tfEndZ.setPromptText("npr. 50");

        GridPane numPane = new GridPane();
        numPane.setHgap(10);
        numPane.setVgap(10);
        numPane.addRow(0, new Label("Start Z:"), tfStartZ);
        numPane.addRow(1, new Label("End Z:"), tfEndZ);

        btnLifetime.setOnAction(ev -> {
            ev.consume();

            int lastZ = lastZHolder[0];
            if (lastZ <= 0) {
                alert("Greška", "Posljednji Z nije učitan.");
                return;
            }

            rbNum.setSelected(true);
            tfStartZ.setText("1");
            tfEndZ.setText(String.valueOf(lastZ));

            String cmd = "73,1,______,_,__;" + 1 + ";" + lastZ + ";\n";
            runFPrintAction("Periodični (Lifetime) 1-" + lastZ, "racun.txt", cmd);
        });


        // --- Enable/disable prema izboru ---
        datePane.setDisable(true);
        numPane.setDisable(true);

        tg.selectedToggleProperty().addListener((obs, oldT, newT) -> {
            boolean isMonth = (newT == rbMonth);
            boolean isDate = (newT == rbDate);
            boolean isNum = (newT == rbNum);

            monthPane.setDisable(!isMonth);
            datePane.setDisable(!isDate);
            numPane.setDisable(!isNum);
        });

        // --- Dialog content ---
        VBox root = new VBox(12);
        root.getChildren().addAll(
                new Label("Odaberite tip periodičnog izvještaja:"),
                rbMonth, rbDate, rbNum,
                new Separator(),
                monthPane,
                datePane,
                numPane
        );

        Dialog<ButtonType> dlg = new Dialog<>();
        periodicDlg = dlg;
        dlg.setOnHidden(ev -> periodicDlg = null);

        dlg.setTitle("Periodični izvještaj");
        dlg.getDialogPane().setContent(root);

        // stylesheet
        dlg.getDialogPane().getStylesheets().add(
                getClass().getResource("/dblk.css").toExternalForm()
        );
        dlg.getDialogPane().getStyleClass().add("app-root");

        // === NON-MODAL, OWNED BY MAIN WINDOW ===
        Stage owner = (Stage) ((Node) e.getSource()).getScene().getWindow();
        dlg.initOwner(owner);
        dlg.initModality(Modality.NONE);
        positionPeriodicDialog(dlg, owner);


        animateDialogOpen(dlg);

        // ✅ Only Cancel as real dialog button (dialog closes only on Cancel/X)
        dlg.getDialogPane().getButtonTypes().add(ButtonType.CANCEL);

        // ✅ Custom Print button that does NOT close dialog
        Button btnPrint = new Button("Printaj");

        btnPrint.getStyleClass().add("btn-primary");

        Runnable enablePrint = () -> {
            btnPrint.setDisable(false);
            btnPrint.setText("Printaj");
        };


        // Put Print button into dialog's button bar
        ButtonBar bar = (ButtonBar) dlg.getDialogPane().lookup(".button-bar");
        bar.getButtons().add(0, btnPrint);

        // ---- Print logic (same as your current code) ----
        Runnable doPrint = () -> {

            // --- MONTH MODE ---
            if (rbMonth.isSelected()) {
                if (monthUI.selectedMonths == null || monthUI.selectedMonths.isEmpty()) {
                    alert("Greška", "Odaberite barem jedan mjesec.");
                    enablePrint.run();
                    return;
                }


                int year = yearUI.getSelectedYear(java.time.LocalDate.now().getYear());

                java.util.TreeSet<Integer> set = (monthUI.selectedMonths instanceof java.util.TreeSet)
                        ? (java.util.TreeSet<Integer>) monthUI.selectedMonths
                        : new java.util.TreeSet<>(monthUI.selectedMonths);

                int minM = set.first();
                int maxM = set.last();

                java.time.LocalDate first = java.time.LocalDate.of(year, minM, 1);
                java.time.LocalDate last = java.time.LocalDate.of(year, maxM, 1).plusMonths(1).minusDays(1);

                java.time.LocalDate today = java.time.LocalDate.now();

                // Ako opseg uključuje trenutni mjesec u tekućoj godini -> "do danas", a ne do kraja mjeseca
                boolean includesCurrentMonth = (year == today.getYear()
                        && today.getMonthValue() >= minM
                        && today.getMonthValue() <= maxM);

                if (includesCurrentMonth) {
                    last = today; // kraj je danas (ne "jučer", ne kraj mjeseca)
                }

                // zaštita: nikad ne dozvoli last u budućnosti (npr. ako je odabran budući mjesec)
                if (last.isAfter(today)) {
                    last = today;
                    includesCurrentMonth = true; // tretiraj kao "do sada"
                }

                if (first.isAfter(last)) {
                    alert("Greška", "Neispravan period (Od datuma je nakon Do datuma).");
                    enablePrint.run();
                    return;
                }

                var fmtDate = java.time.format.DateTimeFormatter.ofPattern("ddMMyy");
                String from = first.format(fmtDate);
                String to = last.format(fmtDate);

                // vrijeme: šaljemo HHmm (bez sekundi)
                // start uvijek "0001" (sigurno), end je ili "2359" ili trenutni minut ako je do danas
                String startTime = "000001";

                String endTime;

                if (includesCurrentMonth) {
                    java.time.LocalTime nowTime = java.time.LocalTime.now().withSecond(0).withNano(0);
                    endTime = nowMinuteFloor().format(java.time.format.DateTimeFormatter.ofPattern("HHmm")) + "00";

                } else {
                    endTime = "235900";

                }

                String cmd = "79,1,______,_,__;" + from + ";" + to + ";" + startTime + ";" + endTime + ";\n";
                runFPrintAction("Periodični (mjeseci) " + year, "racun.txt", cmd,
                        null,
                        enablePrint);

                return;
            }


            // --- DATE MODE ---
            if (rbDate.isSelected()) {

                if (dpFrom.getValue() == null || dpTo.getValue() == null) {
                    alert("Greška", "Morate izabrati oba datuma.");
                    enablePrint.run();
                    return;
                }

                java.time.LocalDate from = dpFrom.getValue();
                java.time.LocalDate to = dpTo.getValue();

                java.time.LocalDate today = java.time.LocalDate.now();

                // Nikad ne dozvoli budući datum (ali dozvoli danas)
                if (to.isAfter(today)) {
                    to = today;
                    dpTo.setValue(to);
                }

                if (to.isBefore(from)) {
                    alert("Greška", "Datum 'Do' ne može biti prije datuma 'Od'.");
                    enablePrint.run();
                    return;
                }

                // --- Vrijeme: unos HH:mm, slanje HHmm ---
                java.time.LocalTime startT = parseHHmm(tfStartTime.getText());
                java.time.LocalTime endT = parseHHmm(tfEndTime.getText());

                if (startT == null || endT == null) {
                    alert("Greška", "Vrijeme mora biti u formatu HH:mm (npr. 08:30).");
                    enablePrint.run();
                    return;
                }

                java.time.LocalTime nowT = nowMinute();

                // Ako je do-datum danas, endTime ne smije biti u budućnosti
                if (to.equals(today) && endT.isAfter(nowT)) {
                    endT = nowT;
                    tfEndTime.setText(endT.format(java.time.format.DateTimeFormatter.ofPattern("HH:mm")));
                }

                // Preporučeno: ako je od-datum danas, ni startTime ne smije biti u budućnosti
                if (from.equals(today) && startT.isAfter(nowT)) {
                    startT = nowT;
                    tfStartTime.setText(startT.format(java.time.format.DateTimeFormatter.ofPattern("HH:mm")));
                }

                // Ako je isti dan, start ne smije biti nakon end
                if (from.equals(to) && startT.isAfter(endT)) {
                    alert("Greška", "Vrijeme 'Od' ne može biti nakon vremena 'Do' za isti datum.");
                    enablePrint.run();
                    return;
                }

                var fmt = java.time.format.DateTimeFormatter.ofPattern("ddMMyy");
                String fromDate = from.format(fmt);
                String toDate = to.format(fmt);

                String startTime = toHHmm00(startT);
                String endTime = toHHmm00(endT);


                String cmd = "79,1,______,_,__;" +
                        fromDate + ";" + toDate + ";" +
                        startTime + ";" + endTime + ";\n";

                runFPrintAction("Periodični (datum/vrijeme)", "racun.txt", cmd,
                        null,
                        enablePrint);

                return;
            }


            // --- Z RANGE MODE ---
            if (rbNum.isSelected()) {
                int start, end;
                try {
                    start = Integer.parseInt(tfStartZ.getText().trim());
                    end = Integer.parseInt(tfEndZ.getText().trim());
                } catch (Exception ex) {
                    alert("Greška", "Unesite ispravne brojeve (Start Z i End Z).");
                    enablePrint.run();
                    return;
                }

                if (start <= 0 || end <= 0) {
                    alert("Greška", "Z brojevi moraju biti > 0.");
                    enablePrint.run();
                    return;
                }
                if (end < start) {
                    alert("Greška", "End Z ne može biti manji od Start Z.");
                    enablePrint.run();
                    return;
                }

                String cmd = "73,1,______,_,__;" + start + ";" + end + ";\n";
                runFPrintAction("Periodični (Z brojevi) " + start + "-" + end, "racun.txt", cmd,
                        null,
                        enablePrint);

            }
        };

        // ✅ Print does NOT close dialog
        btnPrint.setOnAction(ev -> {
            ev.consume();

            // ✅ DISABLE odmah (anti-spam)
            btnPrint.setDisable(true);
            btnPrint.setText("⏳ Printam…\n");
            btnPrint.setMinWidth(170);

            doPrint.run();
        });


        dlg.show();

        javafx.application.Platform.runLater(() ->
                fetchLastZAsync(lblEcr, lblLastZ, btnRefreshZ, btnLifetime, lastZHolder)
        );

    }


    private boolean isValidHms(String s) {
        if (s == null) return false;
        if (!s.matches("\\d{2}:\\d{2}:\\d{2}")) return false;
        String[] p = s.split(":");
        int hh = Integer.parseInt(p[0]);
        int mm = Integer.parseInt(p[1]);
        int ss = Integer.parseInt(p[2]);
        return hh >= 0 && hh <= 23 && mm >= 0 && mm <= 59 && ss >= 0 && ss <= 59;
    }

    @FXML
    private void handleTestStampanja(ActionEvent e) {
        if (!potvrda("Štampati test ne-fiskalnu poruku?")) return;

        String dt = java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm"));

        String msg =
                "38,1,______,_,__;\r\n" +
                        "42,1,______,_,__;*** DBLK TEST STAMPE ***;\r\n" +
                        "42,1,______,_,__;Kasa reaguje i stampa ne-fiskalno;\r\n" +
                        "42,1,______,_,__;Status kase: OK;\r\n" +
                        "42,1,______,_,__;Datum/Vrijeme: " + dt + ";\r\n" +
                        "42,1,______,_,__;DBLK v" + APP_VERSION + "Powered by Shawq;\r\n" +
                        "39,1,______,_,__;\r\n";

        runFPrintAction("Test štampe", "test_print.txt", msg);
    }


    @FXML
    private void handleDeblokadaKase(ActionEvent e) {
        if (!potvrda("Da li ste sigurni da želite deblokirati kasu?")) return;

        String unblock =
                "53,1,______,_,__;\r\n" +
                        "56,1,______,_,__;\r\n";

        runFPrintAction("Deblokada kase", "deblokada.txt", unblock, () -> {

            if (lastAnswer == null) {
                // safety net (realno ne bi trebalo doći ovdje kad je onSuccess)
                logError("DEBLOKADA: lastAnswer == null");
                setStatus("❌ Deblokada – nema odgovora");
                showError("Greška", "Kasa nije odgovorila na komandu deblokade.");
                return;
            }

            logInfo("DEBLOKADA ANSWER RAW: " + lastAnswer.rawLine);

            // ✅ Nije bilo potrebno → ne štampaj
            if (isDeblokadaNotNeeded(lastAnswer)) {
                logInfo("DEBLOKADA: kasa nije bila blokirana (nema potrebe za deblokadom).");
                setStatus("ℹ️ Deblokada – kasa nije bila blokirana.");
                return;
            }

            // ✅ Stvarna deblokada OK
            logOk("DEBLOKADA OK: kasa uspješno deblokirana");
            setStatus("✅ Deblokada – uspješna");

            String dt = java.time.LocalDateTime.now()
                    .format(java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm"));

            String msg =
                    "38,1,______,_,__;\r\n" +
                            "42,1,______,_,__;\r\n" +
                            "42,1,______,_,__;******************************************;\r\n" +
                            "42,1,______,_,__;*** DEBLOKADA KASE ***;\r\n" +
                            "42,1,______,_,__;Kasa je uspjesno deblokirana;\r\n" +
                            "42,1,______,_,__;Datum/Vrijeme: " + dt + ";\r\n" +
                            "42,1,______,_,__;************************* powered by shawq;\r\n" +
                            "42,1,______,_,__;\r\n" +
                            "39,1,______,_,__;\r\n";

            // ✅ Kratka pauza nakon deblokade (kasa zna biti "busy"),
            // pa tek onda štampaj potvrdu.
            javafx.animation.PauseTransition pause =
                    new javafx.animation.PauseTransition(javafx.util.Duration.seconds(5));
            pause.setOnFinished(ev2 ->
                    runFPrintAction("Potvrda deblokade", "racun.txt", msg)
            );
            pause.play();
        });
    }



    private static class TimeoutProfile {

        final long fastMs; // time to wait for "any answer file to appear"
        final long maxMs;  // total time to allow for file to be written fully

        TimeoutProfile(long fastMs, long maxMs) {
            this.fastMs = fastMs;
            this.maxMs = maxMs;
        }
    }

    private TimeoutProfile timeoutFor(String actionName, int round) {
        String a = actionName.toLowerCase();

        // Periodični can take much longer
        if (a.contains("period")) {
            if (round <= 1) return new TimeoutProfile(15_000, 30_000);
            if (round == 2) return new TimeoutProfile(30_000, 60_000);
            if (round == 3) return new TimeoutProfile(60_000, 120_000);
            return new TimeoutProfile(120_000, 240_000); // 2–4 minutes
        }

        // ✅ Z report: give more time (printing + EJ)
        if (a.contains("z izv")) {   // matches "Z izvještaj"
            return new TimeoutProfile(10_000, 60_000);
        }

        // ✅ X report: medium increase
        if (a.contains("x izv")) {   // matches "X izvještaj"
            return new TimeoutProfile(8_000, 25_000);
        }

        // default for Deblokada and others
        return new TimeoutProfile(ANSWER_TIMEOUT_FAST_MS, ANSWER_TIMEOUT_MAX_MS);
    }


    /**
     * Ask user if they want to wait more (runs on FX thread).
     */
    private boolean askWaitMore(String actionName, int round, int moreSeconds) {
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION);
        alert.setTitle("Čekanje odgovora");
        alert.setHeaderText(null);
        alert.setContentText(
                "Kasa još uvijek obrađuje: " + actionName + "\n\n" +
                        "Želite čekati još " + moreSeconds + " sekundi?"
        );

        ButtonType btnDa = new ButtonType("DA");
        ButtonType btnNe = new ButtonType("NE", ButtonBar.ButtonData.CANCEL_CLOSE);
        alert.getButtonTypes().setAll(btnDa, btnNe);

        Optional<ButtonType> rez = alert.showAndWait();
        return rez.isPresent() && rez.get() == btnDa;
    }

    private void runFPrintAction(String actionName, String cmdFileName, String script) {
        runFPrintAction(actionName, cmdFileName, script, null, null);
    }


    private static class WaitCanceledException extends RuntimeException {
        WaitCanceledException(String msg) {
            super(msg);
        }
    }


    private void runFPrintAction(String actionName, String cmdFileName, String script, Runnable onSuccess) {
        runFPrintAction(actionName, cmdFileName, script, onSuccess, null);
    }


    private void runFPrintAction(String actionName, String cmdFileName, String script,
                                 Runnable onSuccess, Runnable onDone) {

        // wrapper: da se onDone pozove tačno jednom
        final java.util.concurrent.atomic.AtomicBoolean doneCalled = new java.util.concurrent.atomic.AtomicBoolean(false);
        Runnable doneOnce = () -> {
            if (onDone != null && doneCalled.compareAndSet(false, true)) {
                onDone.run();
            }
        };

        Path exec = ensureExecuteFolderOrAskUser();
        if (exec == null) {
            doneOnce.run();
            return;
        }

        Path ans = ensureAnswerFolderOrAskUser(exec);
        if (ans == null) {
            doneOnce.run();
            return;
        }

        setBusy(true);
        setStatus("⏳ " + actionName + " – u toku...");
        logInfo("START: " + actionName);
        final long t0 = System.currentTimeMillis();


        Task<AnswerInfo> task = new Task<>() {
            @Override
            protected AnswerInfo call() throws Exception {

                writeRawScriptToFile(exec, cmdFileName, script);

                boolean allowExtend = actionName.toLowerCase().contains("period");

                Path answerFile = null;
                int round = 0;

                while (true) {
                    round++;

                    TimeoutProfile tp = timeoutFor(actionName, round);

                    answerFile = waitForNewestAnswerTxt(ans, t0, tp.fastMs, tp.maxMs, ANSWER_POLL_MS);

                    if (answerFile != null) break;

                    if (!allowExtend) {
                        throw new RuntimeException(timeoutMessageFor(actionName));
                    }

                    int moreSeconds = (int) Math.max(10, (tp.maxMs / 1000));
                    final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
                    final boolean[] waitMore = {false};

                    final int roundCopy = round;
                    final int moreSecondsCopy = moreSeconds;

                    Platform.runLater(() -> {
                        try {
                            waitMore[0] = askWaitMore(actionName, roundCopy, moreSecondsCopy);
                        } finally {
                            latch.countDown();
                        }
                    });

                    latch.await();

                    if (!waitMore[0]) {
                        throw new WaitCanceledException("Prekinuto čekanje. Kasa možda i dalje štampa izvještaj.");

                    }

                    logInfo("User accepted to wait more (round " + round + ") for: " + actionName);

                    if (round >= 6) {
                        throw new RuntimeException(
                                "Kasa predugo obrađuje izvještaj.\n" +
                                        "Pokušajte manji period ili provjerite stanje kase."
                        );
                    }
                }

                String firstLine = readFirstNonEmptyLine(answerFile);
                if (firstLine == null || firstLine.trim().isEmpty()) {
                    throw new RuntimeException("Nema odgovora iz kase");
                }

                AnswerInfo info = parseAnswerFirstLine(firstLine);

                boolean allowNoData = actionName.toLowerCase().contains("period");
                boolean isDeblok = actionName.toLowerCase().contains("deblok");

// ✅ Deblokada: status 12 na cmd 53 znači "nije bila blokirana"
                if (isDeblok && isDeblokadaNotNeeded(info)) {
                    return info; // tretiraj kao uspjeh
                }

                if (!info.isOk() && !(allowNoData && isNoDataForPeriod(info))) {
                    throw new RuntimeException(toUserMessage(actionName, info));
                }

                return info;

            }
        };


        task.setOnSucceeded(ev -> {
            setBusy(false);

            AnswerInfo info = task.getValue();
            lastAnswer = info;

            if (info != null) logInfo("ANSWER: " + info.rawLine);

            if (actionName.toLowerCase().contains("deblok") && isDeblokadaNotNeeded(info)) {
                setStatus("ℹ️ " + actionName + " – kasa nije bila blokirana.");
                logInfo(actionName + " – kasa nije bila blokirana (nema potrebe za deblokadom).");
                doneOnce.run();
                return;
            }


            if (info != null && isNoDataForPeriod(info)) {
                setStatus("ℹ️ " + actionName + " – nema podataka.");
                logInfo(actionName + " – nema izvještaja za period (NO DATA).");
                showInfo("Informacija", toUserMessage(actionName, info));
                doneOnce.run();
                return;
            }

            setStatus("✅ " + actionName + " – uspješno.");
            logOk(actionName + " – uspješno izvršen.");

            if (onSuccess != null) onSuccess.run();

            doneOnce.run();
        });


        task.setOnFailed(ev -> {
            setBusy(false);

            Throwable ex = task.getException();
            String msg = (ex != null) ? ex.getMessage() : "Nema odgovora iz kase";

            if (ex instanceof WaitCanceledException) {
                setStatus("⏹ " + actionName + " – prekinuto čekanje (provjeravam odgovor)...");
                logInfo(actionName + " – " + msg);

                Task<AnswerInfo> late = new Task<>() {
                    @Override
                    protected AnswerInfo call() throws Exception {
                        // Grace period: čekaj još malo da answer stigne (podesi po želji)
                        Path f = waitForNewestAnswerTxt(ans, t0, 3000, 30000, ANSWER_POLL_MS);
                        if (f == null) return null;

                        String firstLine = readFirstNonEmptyLine(f);
                        if (firstLine == null || firstLine.trim().isEmpty()) return null;

                        return parseAnswerFirstLine(firstLine);
                    }
                };

                late.setOnSucceeded(e2 -> {
                    AnswerInfo info = late.getValue();
                    if (info == null) {
                        setStatus("⏹ " + actionName + " – prekinuto čekanje (odgovor nije potvrđen).");
                        logInfo(actionName + " – late-check: nije pronađen answer u grace periodu.");
                        return;
                    }

                    lastAnswer = info;
                    logInfo("ANSWER (late): " + info.rawLine);

                    if (isNoDataForPeriod(info)) {
                        setStatus("ℹ️ " + actionName + " – nema podataka (odgovor stigao nakon prekida).");
                        logInfo(actionName + " – NO DATA (late).");
                        return;
                    }

                    if (info.isOk()) {
                        setStatus("✅ " + actionName + " – uspješno (odgovor stigao nakon prekida).");
                        logOk(actionName + " – uspješno (late).");
                    } else {
                        setStatus("❌ " + actionName + " – neuspješno (FAIL odgovor stigao nakon prekida).");
                        logError(actionName + " – " + toUserMessage(actionName, info));
                    }
                });

                Thread tLate = new Thread(late, "late-check-" + actionName.replace(' ', '_'));
                tLate.setDaemon(true);
                tLate.start();

                doneOnce.run();
                return;
            }


            setStatus("❌ " + actionName + " – neuspješno.");
            logError(actionName + " – " + msg);
            showError("Greška", msg);

            doneOnce.run();
        });


        Thread th = new Thread(task, "fprint-" + actionName.replace(' ', '_'));
        th.setDaemon(true);
        Platform.runLater(th::start);
    }


    // ===== OPTIONAL WATCHER (NOT USED CURRENTLY) =====
    private Path waitForAnswerTxtEvent(Path answerDir, long timeoutMs) throws Exception {
        try (WatchService ws = FileSystems.getDefault().newWatchService()) {
            answerDir.register(ws,
                    StandardWatchEventKinds.ENTRY_CREATE,
                    StandardWatchEventKinds.ENTRY_MODIFY);

            long deadline = System.currentTimeMillis() + timeoutMs;

            while (System.currentTimeMillis() < deadline) {
                long remaining = deadline - System.currentTimeMillis();
                WatchKey key = ws.poll(Math.max(1, remaining), java.util.concurrent.TimeUnit.MILLISECONDS);
                if (key == null) continue;

                for (WatchEvent<?> ev : key.pollEvents()) {
                    if (!(ev.context() instanceof Path rel)) continue;

                    Path p = answerDir.resolve(rel);
                    String name = rel.getFileName().toString().toLowerCase();

                    if (!name.endsWith(".txt")) continue;

                    for (int i = 0; i < 10; i++) {
                        try {
                            if (Files.exists(p) && Files.size(p) > 0) {
                                return p;
                            }
                        } catch (IOException ignored) {
                        }
                        Thread.sleep(30);
                    }
                }

                key.reset();
            }
            return null;
        }
    }

    // ===== EXECUTE / ANSWER FOLDERS =====
    private Path ensureExecuteFolderOrAskUser() {
        if (executeFolder != null && Files.isDirectory(executeFolder)) return executeFolder;

        Path def = Paths.get(DEFAULT_EXECUTE_FOLDER);
        if (Files.isDirectory(def)) {
            executeFolder = def;
            if (selectedFolderLabel != null) selectedFolderLabel.setText(executeFolder.toString());
            prefs.put(PREF_KEY_EXECUTE_FOLDER, executeFolder.toString());
            return executeFolder;
        }

        Alert a = new Alert(Alert.AlertType.CONFIRMATION);
        a.setTitle("Folder ne postoji");
        a.setHeaderText(null);
        a.setContentText("Execute folder nije odabran.\n\nOdabrati postojeći execute folder?");
        var res = a.showAndWait();
        if (res.isPresent() && res.get() == ButtonType.OK) {
            return chooseExecuteFolderAndAutoAnswer();
        }
        return null;
    }

    private Path chooseExecuteFolderAndAutoAnswer() {
        if (stage == null) {
            showError("Greška", "Stage nije postavljen. U App.java pozovi controller.setStage(stage).");
            return null;
        }

        DirectoryChooser dc = new DirectoryChooser();
        dc.setTitle("Odaberi execute folder (gdje se pišu .txt fajlovi)");

        if (executeFolder != null && Files.isDirectory(executeFolder)) {
            dc.setInitialDirectory(executeFolder.toFile());
        } else {
            Path def = Paths.get(DEFAULT_EXECUTE_FOLDER);
            if (Files.isDirectory(def)) dc.setInitialDirectory(def.toFile());
        }

        File selected = dc.showDialog(stage);
        if (selected == null) return null;

        Path chosen = selected.toPath();
        if (!Files.isDirectory(chosen)) {
            showError("Nevažeći folder", "Odabrani folder nije validan.");
            return null;
        }

        executeFolder = chosen;
        prefs.put(PREF_KEY_EXECUTE_FOLDER, executeFolder.toString());
        if (selectedFolderLabel != null) selectedFolderLabel.setText(executeFolder.toString());

        logInfo("Execute folder set: " + executeFolder);

        // Auto-detect answer folder as subfolder
        detectAndSelectAnswerFolder(executeFolder);

        return executeFolder;
    }


    private void detectAndSelectAnswerFolder(Path execFolder) {
        try (Stream<Path> s = Files.list(execFolder)) {
            var subfolders = s.filter(Files::isDirectory).toList();

            var choices = new java.util.ArrayList<String>();
            choices.add(ANSWER_SAME_AS_EXECUTE);

            subfolders.stream()
                    .map(p -> p.getFileName().toString())
                    .sorted()
                    .forEach(choices::add);

            if (choices.size() == 1) {
                answerFolder = execFolder;
                prefs.put(PREF_KEY_ANSWER_FOLDER, answerFolder.toString());
                logInfo("Answer folder set to EXECUTE folder (no subfolders found): " + answerFolder);
                return;
            }

            if (subfolders.size() == 1) {
                answerFolder = subfolders.get(0);
                prefs.put(PREF_KEY_ANSWER_FOLDER, answerFolder.toString());
                logInfo("Answer folder auto-selected: " + answerFolder);
                return;
            }

            ChoiceDialog<String> dialog = new ChoiceDialog<>(choices.get(0), choices);
            dialog.setTitle("Odabir answer foldera");
            dialog.setHeaderText("Pronađeno je više opcija za answer folder");
            dialog.setContentText("Odaberite answer folder:");

            Optional<String> result = dialog.showAndWait();
            if (result.isEmpty()) {
                answerFolder = null;
                logInfo("Answer folder selection canceled.");
                return;
            }

            String chosen = result.get();

            if (ANSWER_SAME_AS_EXECUTE.equals(chosen)) {
                answerFolder = execFolder;
            } else {
                answerFolder = execFolder.resolve(chosen);
            }

            prefs.put(PREF_KEY_ANSWER_FOLDER, answerFolder.toString());
            logInfo("Answer folder selected: " + answerFolder);

        } catch (IOException ex) {
            answerFolder = null;
            showError("Greška", "Ne mogu pročitati podfoldere:\n" + ex.getMessage());
            logInfo("ERROR listing subfolders: " + ex.getMessage());
        }
    }

    // ===== WRITE COMMAND FILE =====
    private void writeRawScriptToFile(Path folder, String fileName, byte[] bytes) throws IOException {
        Path file = folder.resolve(fileName);
        Path tmp = folder.resolve(fileName + ".tmp");

        Files.write(
                tmp,
                bytes,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING
        );

        try {
            Files.move(tmp, file,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }

        logInfo("Command file written (RAW BYTES): " + file.getFileName());
    }

    private void writeRawScriptToFile(Path folder, String fileName, String content) throws IOException {
        Path file = folder.resolve(fileName);
        Path tmp = folder.resolve(fileName + ".tmp");

        // Ensure CRLF without duplicating \r
        if (!content.contains("\r\n")) {
            content = content.replace("\n", "\r\n");
        }

        Files.write(
                tmp,
                content.getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING
        );

        try {
            Files.move(tmp, file,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }

        logInfo("Command file written (UTF-8): " + file.getFileName());
    }


    // ===== ANSWER DETECTION =====
    private Path waitForNewestAnswerTxt(Path answerDir,
                                        long t0Millis,
                                        long fastTimeoutMs,
                                        long maxTimeoutMs,
                                        long pollMs)
            throws InterruptedException, IOException {

        long start = System.currentTimeMillis();
        long fastDeadline = start + fastTimeoutMs;
        long maxDeadline = start + maxTimeoutMs;

        Path candidate = null;

        // 1) FAST: čekaj da se pojavi novi .txt nakon t0
        while (System.currentTimeMillis() < fastDeadline) {
            Optional<Path> newest = findNewestTxtModifiedAfter(answerDir, t0Millis);
            if (newest.isPresent()) {
                candidate = newest.get();
                break;
            }
            Thread.sleep(pollMs);
        }

        if (candidate == null) return null;

        // 2) MAX: ako se pojavio fajl, daj mu još malo da se "napuni"
        while (System.currentTimeMillis() < maxDeadline) {
            try {
                if (Files.exists(candidate) && Files.size(candidate) > 0) {
                    return candidate;
                }
            } catch (IOException ignored) {
            }

            Optional<Path> newestNow = findNewestTxtModifiedAfter(answerDir, t0Millis);
            if (newestNow.isPresent()) candidate = newestNow.get();

            Thread.sleep(pollMs);
        }

        return null;
    }

    private Optional<Path> findNewestTxtModifiedAfter(Path dir, long t0Millis) throws IOException {
        if (dir == null || !Files.isDirectory(dir)) return Optional.empty();

        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".txt"))
                    .filter(p -> {
                        try {
                            FileTime ft = Files.getLastModifiedTime(p);
                            return ft.toMillis() >= t0Millis;
                        } catch (IOException e) {
                            return false;
                        }
                    })
                    .max(Comparator.comparingLong(p -> {
                        try {
                            return Files.getLastModifiedTime(p).toMillis();
                        } catch (IOException e) {
                            return 0L;
                        }
                    }));
        }
    }

    // ===== UI HELPERS =====
    private void setStatus(String s) {
        if (statusLabel != null) statusLabel.setText(s);
    }

    private void showInfo(String title, String msg) {
        Alert a = new Alert(Alert.AlertType.INFORMATION);
        a.setTitle(title);
        a.setHeaderText(null);
        a.setContentText(msg);
        a.showAndWait();
    }

    private void showError(String title, String msg) {
        Alert a = new Alert(Alert.AlertType.ERROR);
        a.setTitle(title);
        a.setHeaderText(null);
        a.setContentText(msg);
        a.showAndWait();
    }

    private void alert(String title, String message) {
        Alert a = new Alert(Alert.AlertType.ERROR);
        a.setTitle(title);
        a.setHeaderText(null);
        a.setContentText(message);
        a.showAndWait();
    }

    private boolean potvrda(String poruka) {
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION);
        alert.setTitle("Potvrda");
        alert.setHeaderText(null);
        alert.setContentText(poruka);

        ButtonType btnDa = new ButtonType("DA");
        ButtonType btnNe = new ButtonType("NE", ButtonBar.ButtonData.CANCEL_CLOSE);

        alert.getButtonTypes().setAll(btnDa, btnNe);

        Optional<ButtonType> rezultat = alert.showAndWait();
        return rezultat.isPresent() && rezultat.get() == btnDa;
    }

    // ===== MONTH UI =====
    static class MonthSelectionUI {
        GridPane grid;
        java.util.Set<Integer> selectedMonths;
        Label rangeLabel;
        Label unavailableLabel;
        CheckBox checkAll;
        Runnable refresh;
        Runnable clearSelection; // ✅ NEW

        MonthSelectionUI(GridPane grid,
                         java.util.Set<Integer> selectedMonths,
                         Label rangeLabel,
                         Label unavailableLabel,
                         CheckBox checkAll,
                         Runnable refresh,
                         Runnable clearSelection) {
            this.grid = grid;
            this.selectedMonths = selectedMonths;
            this.rangeLabel = rangeLabel;
            this.unavailableLabel = unavailableLabel;
            this.checkAll = checkAll;
            this.refresh = refresh;
            this.clearSelection = clearSelection;
        }
    }


    private MonthSelectionUI buildMonthMultiSelect(java.util.function.Supplier<Integer> yearSupplier) {
        String[] months = {
                "Januar", "Februar", "Mart", "April",
                "Maj", "Juni", "Juli", "August",
                "Septembar", "Oktobar", "Novembar", "Decembar"
        };

        java.util.Set<Integer> selected = new java.util.TreeSet<>();

        Label lblRange = new Label("Raspon: (nije odabrano)");
        lblRange.getStyleClass().add("muted");

        Label lblUnavailableInfo = new Label(
                "Sivi mjeseci nisu dostupni (još nisu nastupili)."
        );
        lblUnavailableInfo.getStyleClass().add("month-info");


        CheckBox chkAll = new CheckBox("Sve (12 mjeseci)");
        chkAll.setAllowIndeterminate(false);

        GridPane gp = new GridPane();
        gp.setHgap(10);
        gp.setVgap(10);

        int colCount = 4;
        java.util.List<ToggleButton> monthButtons = new java.util.ArrayList<>(12);

        final boolean[] updating = {false};

        // ✅ helper to safely read year
        java.util.function.Supplier<Integer> safeYear = () -> {
            try {
                Integer y = (yearSupplier != null) ? yearSupplier.get() : null;
                return (y != null) ? y : java.time.LocalDate.now().getYear();
            } catch (Exception ex) {
                return java.time.LocalDate.now().getYear();
            }
        };

        // count how many months are AVAILABLE (enabled) for this year
        java.util.function.IntSupplier availableCount = () -> {
            int c = 0;
            for (ToggleButton b : monthButtons) if (!b.isDisable()) c++;
            return c;
        };

        Runnable refreshAllState = () -> {
            if (updating[0]) return;
            int avail = availableCount.getAsInt();
            chkAll.setSelected(avail > 0 && selected.size() == avail);
        };

        // ✅ Apply availability safely
        Runnable applyAvailability = () -> {
            int y = safeYear.get();
            java.time.LocalDate today = java.time.LocalDate.now();
            int curY = today.getYear();
            int curM = today.getMonthValue();

            updating[0] = true;
            try {
                for (int i = 0; i < monthButtons.size(); i++) {
                    int m = i + 1;
                    ToggleButton b = monthButtons.get(i);

                    boolean enabled;
                    if (y > curY) enabled = false;
                    else if (y == curY) enabled = (m <= curM);
                    else enabled = true;

                    b.setDisable(!enabled);

                    // if disabled, force unselect + remove from selected set
                    if (!enabled) {
                        b.setSelected(false);
                        selected.remove(m);
                    }
                }
            } finally {
                updating[0] = false;
            }
        };

        Runnable refreshUI = () -> {
            int y = safeYear.get();
            applyAvailability.run();
            updateMonthRangeLabel(lblRange, y, selected);
            refreshAllState.run();

            // UX: sakrij objašnjenje kad su svi mjeseci dostupni (prošle godine)
            int avail = availableCount.getAsInt();
            boolean showHint = avail < 12; // tekuća godina ili buduća
            lblUnavailableInfo.setManaged(showHint);
            lblUnavailableInfo.setVisible(showHint);
        };

        // ✅ SAFE clear selection (no listener recursion)
        Runnable clearSelectionSafe = () -> {
            updating[0] = true;
            try {
                selected.clear();
                for (ToggleButton tb : monthButtons) tb.setSelected(false);
                chkAll.setSelected(false);
            } finally {
                updating[0] = false;
            }
            refreshUI.run();
        };

        for (int i = 0; i < 12; i++) {
            int monthIndex = i + 1;
            String monthName = months[i];

            ToggleButton b = new ToggleButton(monthName);
            b.getStyleClass().add("month-btn");
            b.setMaxWidth(Double.MAX_VALUE);
            addSelectAnimation(b);

            monthButtons.add(b);

            b.selectedProperty().addListener((obs, was, isNow) -> {
                if (updating[0]) return;

                // ignore clicks on disabled months
                if (b.isDisable()) {
                    updating[0] = true;
                    try {
                        b.setSelected(false);
                    } finally {
                        updating[0] = false;
                    }
                    return;
                }

                if (isNow) selected.add(monthIndex);
                else selected.remove(monthIndex);

                // keep range behavior, but only across AVAILABLE months
                if (!selected.isEmpty()) {
                    int min = ((java.util.TreeSet<Integer>) new java.util.TreeSet<>(selected)).first();
                    int max = ((java.util.TreeSet<Integer>) new java.util.TreeSet<>(selected)).last();

                    updating[0] = true;
                    try {
                        selected.clear();

                        for (int m = min; m <= max; m++) {
                            ToggleButton mb = monthButtons.get(m - 1);
                            if (!mb.isDisable()) {
                                selected.add(m);
                                mb.setSelected(true);
                            } else {
                                mb.setSelected(false);
                            }
                        }

                        for (int m = 1; m <= 12; m++) {
                            if (m < min || m > max) monthButtons.get(m - 1).setSelected(false);
                        }
                    } finally {
                        updating[0] = false;
                    }
                } else {
                    updating[0] = true;
                    try {
                        for (ToggleButton mb : monthButtons) mb.setSelected(false);
                    } finally {
                        updating[0] = false;
                    }
                }

                refreshUI.run();
            });

            int row = i / colCount;
            int col = i % colCount;
            gp.add(b, col, row);
            GridPane.setHgrow(b, Priority.ALWAYS);
        }

        for (int c = 0; c < colCount; c++) {
            ColumnConstraints cc = new ColumnConstraints();
            cc.setHgrow(Priority.ALWAYS);
            gp.getColumnConstraints().add(cc);
        }

        chkAll.selectedProperty().addListener((obs, was, isNow) -> {
            if (updating[0]) return;

            updating[0] = true;
            try {
                if (isNow) {
                    selected.clear();
                    for (int i = 0; i < monthButtons.size(); i++) {
                        ToggleButton b = monthButtons.get(i);
                        int m = i + 1;
                        if (!b.isDisable()) {
                            selected.add(m);
                            b.setSelected(true);
                        } else {
                            b.setSelected(false);
                        }
                    }
                } else {
                    selected.clear();
                    for (ToggleButton b : monthButtons) b.setSelected(false);
                }
            } finally {
                updating[0] = false;
            }

            refreshUI.run();
        });

        // init
        refreshUI.run();

        return new MonthSelectionUI(
                gp,
                selected,
                lblRange,
                lblUnavailableInfo,
                chkAll,
                refreshUI,
                clearSelectionSafe
        );
    }


    private void updateMonthRangeLabel(Label lbl, Integer year, java.util.Set<Integer> selectedMonths) {
        if (selectedMonths == null || selectedMonths.isEmpty()) {
            lbl.setText("Raspon: (nije odabrano)");
            return;
        }
        int y = (year != null) ? year : java.time.LocalDate.now().getYear();

        int minM = selectedMonths.iterator().next();
        int maxM = ((java.util.TreeSet<Integer>) selectedMonths).last();

        java.time.LocalDate from = java.time.LocalDate.of(y, minM, 1);
        java.time.LocalDate to = java.time.LocalDate.of(y, maxM, 1).plusMonths(1).minusDays(1);

        var showFmt = java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy");
        lbl.setText("Raspon: " + from.format(showFmt) + " – " + to.format(showFmt));
    }
}
