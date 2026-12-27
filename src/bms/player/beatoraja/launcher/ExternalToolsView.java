package bms.player.beatoraja.launcher;

import bms.player.beatoraja.Config;
import bms.player.beatoraja.external.DesktopActions;
import bms.player.beatoraja.select.BrewerCache;
import bms.player.beatoraja.tool.ExternalToolManager;
import bms.player.beatoraja.tool.ExternalToolManager.PreviewSetting;
import bms.player.beatoraja.tool.ToolRegistry;
import bms.player.beatoraja.tool.ToolRegistry.*;
import bms.player.beatoraja.tool.ToolSettings;
import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.scene.control.*;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.VBox;
import javafx.stage.DirectoryChooser;
import javafx.util.StringConverter;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

public final class ExternalToolsView {
    @FXML private ComboBox<String> downloader, generator, quality;
    @FXML private ComboBox<PreviewSetting> policy;
    @FXML private CheckBox upgrade;
    @FXML private Spinner<Integer> seconds, cache;
    @FXML private Button clearPreview, openDownloader, openPreview, checkDownload, checkPreview;
    @FXML private Label downloadStatus, previewStatus, report;
    @FXML private VBox chickPkgBox;
    @FXML private TextField chickPkgEndpoint, chickPkgTokenEnv, chickPkgIpfsRootField, chickPkgSubName, chickPkgSubAddress;
    @FXML private ComboBox<String> chickPkgSeeding;
    @FXML private ListView<ChickPkgLauncherBridge.SubscriptionItem> chickPkgSubscriptions;
    @FXML private Button chickPkgCheckKubo, chickPkgIpfsRootBrowse, chickPkgAddSub, chickPkgRemoveSub, chickPkgSync, chickPkgUnpin;
    @FXML private CheckBox chickPkgIncludeBga, chickPkgPreserveOrig, chickPkgGatewayFallback;
    @FXML private TextField chickPkgPublishDir, chickPkgMetaId, chickPkgMetaName, chickPkgMetaVersion,
            chickPkgMetaAuthors, chickPkgMetaEvent, chickPkgPublishedCid;
    @FXML private CheckBox chickPkgMetaPreserveStage, chickPkgPublishIpns;
    @FXML private ComboBox<ChickPkgLauncherBridge.KeyItem> chickPkgPublishKey;
    @FXML private Button chickPkgPublishBrowse, chickPkgPublishScan, chickPkgMetaSave, chickPkgNewKey,
            chickPkgImportKey, chickPkgPublishBtn, chickPkgCopyCid, chickPkgAddPublishedSub;
    @FXML private Label chickPkgPublishStatus;
    @FXML private ResourceBundle resources;

    /** Serializes chick-pkg config-get/config-set/sync/unpin; non-daemon so a pending save finishes on exit. */
    private static final ThreadPoolExecutor CHICKPKG_IO = new ThreadPoolExecutor(1, 1, 5, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(), r -> new Thread(r, "chickpkg-launcher"));
    static { CHICKPKG_IO.allowCoreThreadTimeOut(true); }

    private final Map<String,Entry> entries = new LinkedHashMap<>();
    private Config config;
    private Path root = Path.of(".");
    private boolean scanning, busy;
    private boolean chickPkgLoaded;
    /** Plugin (or null = JSON fallback) the panel's chick-pkg settings were loaded from. */
    private Tool chickPkgLoadedTool;
    private String chickPkgIpfsRoot = "ipfs";
    /** Package id/name of the last successful publish, used to add it as a subscription. */
    private String chickPkgPublishedId = "", chickPkgPublishedName = "";

    @FXML private void initialize() {
        policy.getItems().setAll(PreviewSetting.values());
        quality.getItems().setAll("fast","standard","quality");
        seconds.setValueFactory(new SpinnerValueFactory.IntegerSpinnerValueFactory(5,30,30));
        cache.setValueFactory(new SpinnerValueFactory.IntegerSpinnerValueFactory(32,8192,512,32));
        generator.valueProperty().addListener((o,old,id) -> refresh());
        downloader.valueProperty().addListener((o,old,id) -> refresh());
        policy.valueProperty().addListener((o,old,value) -> refresh());
        if (chickPkgSeeding != null) {
            chickPkgSeeding.getItems().setAll(ChickPkgLauncherBridge.SEEDING_MODES);
            chickPkgSeeding.setConverter(new StringConverter<>() {
                public String fromString(String value) { return value; }
                public String toString(String value) {
                    if (value == null) return "";
                    String key = "CHICKPKG_SEEDING_" + value.toUpperCase(Locale.ROOT);
                    return resources.containsKey(key) ? resources.getString(key) : value;
                }
            });
            chickPkgSeeding.setValue("none");
        }
        if (chickPkgSubscriptions != null) {
            chickPkgSubscriptions.getSelectionModel().selectedItemProperty().addListener((o,old,v) -> refresh());
        }
        if (chickPkgPublishDir != null) chickPkgPublishDir.textProperty().addListener((o,old,v) -> refresh());
        if (chickPkgPublishKey != null) chickPkgPublishKey.valueProperty().addListener((o,old,v) -> refresh());
        if (chickPkgPublishedCid != null) chickPkgPublishedCid.textProperty().addListener((o,old,v) -> refresh());
    }

    void update(Config config) {
        update(config,Path.of("."));
    }

    void update(Config config, Path root) {
        this.root = root;
        this.config = config;
        policy.setValue(config.getPreviewMode());
        quality.setValue(config.getBrewerQuality());
        upgrade.setSelected(config.isBrewerUpgrade());
        seconds.getValueFactory().setValue(config.getBrewerSeconds());
        cache.getValueFactory().setValue(config.getBrewerCacheMiB());
        if (!scan(config.getDownloader(),config.getPreviewProvider())) loadChickPkgSettings();
    }

    void commit(Config config) {
        String id = downloader.getValue();
        if (id==null) return;
        config.setDownloader(id);
        config.selectPreview(generator.getValue(),policy.getValue());
        config.setBrewerOptions(seconds.getValue(),cache.getValue(),quality.getValue(),upgrade.isSelected());
        if (ChickPkgLauncherBridge.PLUGIN_ID.equals(id) && chickPkgLoaded) {
            saveChickPkgSettingsQuietly();
        }
    }

    @FXML void rescan() { scan(downloader.getValue(),generator.getValue()); }

    /** Returns true when the chick-pkg source changed and its settings are being reloaded. */
    private boolean scan(String id, String provider) {
        scanning = true;
        entries.clear();
        report.setText("");
        try {
            var issues = new StringJoiner("\n");
            for (Entry entry : new ToolRegistry().discover(root)) {
                entries.put(entry.id(),entry);
                if (entry.tool()==null) issues.add(entry.id()+" · "+entry.error());
                else if (!ToolSettings.compatible(entry.tool(),true) && !ToolSettings.compatible(entry.tool(),false))
                    issues.add(entry.id()+" · "+text("INVALID"));
            }
            report.setText(issues.toString());
        } catch (IOException | DirectoryIteratorException ex) {
            report.setText(ex.getMessage());
        }
        populate(downloader,id,false);
        populate(generator,provider,true);
        scanning = false;
        refresh();
        // A plugin (re)discovered on rescan owns config.toml: reload so fallback settings never overwrite it.
        boolean reload = chickPkgBox != null && !sameTool(chickPkgLoadedTool, chickPkgTool());
        if (reload) loadChickPkgSettings();
        return reload;
    }

    private void populate(ComboBox<String> selector, String id, boolean preview) {
        var ids = new LinkedHashSet<String>();
        ids.add("");
        for (Entry entry : entries.values()) {
            if (ToolSettings.compatible(entry.tool(),preview)) ids.add(entry.id());
        }
        // Keep the configured ID visible when a plugin is missing or incompatible.
        if (id!=null) ids.add(id);
        selector.setConverter(new StringConverter<>() {
            public String fromString(String value) { return value; }
            public String toString(String value) {
                if (value==null || value.isEmpty()) return "-";
                var entry = entries.get(value);
                if (entry==null) return value+" ("+text("MISSING")+")";
                return entry.tool()==null ? value : entry.tool().name()+" "+entry.tool().version()+" ("+value+")";
            }
        });
        selector.getItems().setAll(ids);
        selector.setValue(id==null ? "" : id);
    }

    private String text(String key) { return resources.getString("TOOL_"+key); }

    private Entry entry(boolean preview) {
        return entries.get(preview ? generator.getValue() : downloader.getValue());
    }

    private Tool selected(boolean preview) {
        Entry entry = entry(preview);
        return entry!=null && ToolSettings.compatible(entry.tool(),preview) ? entry.tool() : null;
    }

    private String status(boolean preview) {
        Entry e = entry(preview);
        if ("".equals(preview ? generator.getValue() : downloader.getValue())) return text("DISABLED");
        if (e==null) return text("MISSING");
        if (e.tool()==null) return e.id()+" · "+e.error();
        Tool tool = e.tool();
        String prefix = ToolSettings.registration(tool)+" · "+tool.name()+" "+tool.version()+" · ";
        if (selected(preview)==null) return prefix+text("INVALID");
        if (preview && policy.getValue()==PreviewSetting.OFF) return prefix+text("DISABLED");
        return prefix+text("READY");
    }

    private void refresh() {
        if (scanning) return;
        Tool download = selected(false);
        Tool preview = selected(true);
        clearPreview.setDisable(busy || !ToolRegistry.validId(generator.getValue()));
        openDownloader.setDisable(download==null || download.gui().isEmpty() || busy);
        checkDownload.setDisable(download==null || busy);
        checkPreview.setDisable(preview==null || busy || policy.getValue()==PreviewSetting.OFF);
        openPreview.setDisable(checkPreview.isDisable() || preview.gui().isEmpty());
        downloadStatus.setText(status(false));
        boolean warn = policy.getValue()==PreviewSetting.ON && preview==null;
        previewStatus.setText((warn ? text("WARNING")+" · " : "")+status(true));
        if (chickPkgBox != null) {
            boolean showChickPkg = ChickPkgLauncherBridge.PLUGIN_ID.equals(downloader.getValue());
            chickPkgBox.setVisible(showChickPkg);
            chickPkgBox.setManaged(showChickPkg);
            boolean hasSel = chickPkgSubscriptions.getSelectionModel().getSelectedItem() != null;
            chickPkgCheckKubo.setDisable(busy);
            disable(chickPkgIpfsRootBrowse, busy);
            chickPkgAddSub.setDisable(busy);
            chickPkgRemoveSub.setDisable(busy || !hasSel);
            chickPkgSync.setDisable(busy || download == null || !hasSel);
            chickPkgUnpin.setDisable(busy || download == null || !hasSel);
            boolean noPlugin = busy || download == null;
            boolean noDir = chickPkgPublishDir == null || blank(chickPkgPublishDir.getText());
            boolean noKey = chickPkgPublishKey == null || chickPkgPublishKey.getValue() == null;
            boolean noCid = chickPkgPublishedCid == null || blank(chickPkgPublishedCid.getText());
            disable(chickPkgPublishBrowse, busy);
            disable(chickPkgPublishScan, noPlugin || noDir);
            disable(chickPkgMetaSave, noPlugin || noDir);
            disable(chickPkgNewKey, noPlugin);
            disable(chickPkgImportKey, noPlugin || noKey);
            disable(chickPkgPublishBtn, noPlugin || noDir || noKey);
            disable(chickPkgCopyCid, noCid);
            disable(chickPkgAddPublishedSub, busy || noCid);
        }
    }

    private static void disable(Control control, boolean value) {
        if (control != null) control.setDisable(value);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    @FXML private void folder() {
        try {
            if (!DesktopActions.openPath(Files.createDirectories(root.resolve("tools")).toAbsolutePath()))
                report.setText(text("FAILED"));
        } catch (IOException ex) { report.setText(ex.getMessage()); }
    }

    @FXML private void openEditor() { launch(true,true); }
    @FXML private void openGui() { launch(false,true); }
    @FXML private void testDownload() { launch(false,false); }
    @FXML private void testPreview() { launch(true,false); }

    @FXML private void checkChickPkgKubo() {
        if (busy) return;
        var snapshot = snapshotChickPkgSettings();
        Tool tool = chickPkgTool();
        Path gameRoot = root;
        boolean loaded = chickPkgSaveAllowed(tool); // never overwrite settings that failed to load or came from another source
        runWithMessage(() -> {
            if (loaded) ChickPkgLauncherBridge.save(tool, gameRoot, ChickPkgLauncherBridge.defaultDataDir(), snapshot);
return ChickPkgLauncherBridge.checkKuboHealth(snapshot.rpcUrl, snapshot.authTokenEnv, snapshot.gatewayFallback);
        }, CHICKPKG_IO);
    }

    @FXML private void addChickPkgSubscription() {
        String addr = chickPkgSubAddress.getText() == null ? "" : chickPkgSubAddress.getText().trim();
        if (addr.isEmpty()) return;
        String name = chickPkgSubName.getText() == null ? "" : chickPkgSubName.getText().trim();
        if (name.isEmpty()) name = addr.replaceAll("[^A-Za-z0-9._-]", "_");
        if (name.length() > 48) name = name.substring(0, 48);
        String id = ChickPkgLauncherBridge.uniqueSubscriptionId(name, addr, chickPkgSubscriptions.getItems());
        chickPkgSubscriptions.getItems().add(new ChickPkgLauncherBridge.SubscriptionItem(id, name, addr));
        chickPkgSubName.clear();
        chickPkgSubAddress.clear();
        saveChickPkgSettingsQuietly();
        refresh();
    }

    @FXML private void removeChickPkgSubscription() {
        var sel = chickPkgSubscriptions.getSelectionModel().getSelectedItem();
        if (sel == null) return;
        chickPkgSubscriptions.getItems().remove(sel);
        saveChickPkgSettingsQuietly();
        refresh();
    }

    @FXML private void syncChickPkg() {
        var sel = chickPkgSubscriptions.getSelectionModel().getSelectedItem();
        Tool tool = selected(false);
        if (busy || sel == null || tool == null) return;
        Path gameRoot = root;
        var snapshot = snapshotChickPkgSettings();
        boolean loaded = chickPkgSaveAllowed(tool); // never overwrite settings that failed to load or came from another source
        runWithMessage(() -> {
            if (loaded) ChickPkgLauncherBridge.save(tool, gameRoot, ChickPkgLauncherBridge.defaultDataDir(), snapshot);
String res = ChickPkgLauncherBridge.runPluginCli(tool, gameRoot, ChickPkgLauncherBridge.defaultDataDir(), "sync", sel.id());
            Platform.runLater(this::loadChickPkgSettings);
            return text("OK") + " · " + res;
        }, CHICKPKG_IO);
    }

    @FXML private void unpinChickPkg() {
        var sel = chickPkgSubscriptions.getSelectionModel().getSelectedItem();
        Tool tool = selected(false);
        if (busy || sel == null || tool == null) return;
        Path gameRoot = root;
        var snapshot = snapshotChickPkgSettings();
        boolean loaded = chickPkgSaveAllowed(tool); // never overwrite settings that failed to load or came from another source
        runWithMessage(() -> {
            if (loaded) ChickPkgLauncherBridge.save(tool, gameRoot, ChickPkgLauncherBridge.defaultDataDir(), snapshot);
ChickPkgLauncherBridge.runPluginCli(tool, gameRoot, ChickPkgLauncherBridge.defaultDataDir(), "unpin", sel.id());
            Platform.runLater(this::loadChickPkgSettings);
            return text("OK");
        }, CHICKPKG_IO);
    }

    /** Installed chick-pkg plugin, or null to use the JSON fallback. Call on the FX thread. */
    private Tool chickPkgTool() {
        Entry e = entries.get(ChickPkgLauncherBridge.PLUGIN_ID);
        return e == null ? null : e.tool();
    }

    /** Same plugin installation (id and directory), or both null (JSON fallback). */
    private static boolean sameTool(Tool a, Tool b) {
        if (a == null || b == null) return a == b;
        return a.id().equals(b.id()) && a.directory().equals(b.directory());
    }

    /**
     * True only when the panel holds settings loaded from {@code tool}'s source. When the source changed
     * (e.g. plugin discovered on rescan) it reloads instead, so stale settings never overwrite the new source.
     */
    private boolean chickPkgSaveAllowed(Tool tool) {
        if (!sameTool(chickPkgLoadedTool, tool)) {
            loadChickPkgSettings();
            return false;
        }
        return chickPkgLoaded;
    }

    /** Runs config-get off the FX thread (it may start the plugin process) and applies the result on it. */
    private void loadChickPkgSettings() {
        if (chickPkgBox == null) return;
        Tool tool = chickPkgTool();
        Path gameRoot = root;
        CompletableFuture.supplyAsync(() -> {
            Path dataDir = ChickPkgLauncherBridge.defaultDataDir();
            ChickPkgLauncherBridge.Settings settings;
            try { settings = ChickPkgLauncherBridge.load(tool, gameRoot, dataDir); }
            catch (IOException ex) { throw new CompletionException(ex); }
            List<ChickPkgLauncherBridge.KeyItem> keys = null;
            if (tool != null) {
                // A key-list failure (e.g. older plugin) must not block the subscription settings.
                try { keys = ChickPkgLauncherBridge.listKeys(tool, gameRoot, dataDir); }
                catch (IOException ignored) { keys = null; }
            }
            return new ChickPkgLoad(settings, keys);
        }, CHICKPKG_IO).whenComplete((loaded, err) -> Platform.runLater(() -> {
            if (err != null) {
                Throwable cause = err instanceof CompletionException && err.getCause() != null ? err.getCause() : err;
                report.setText(text("FAILED") + " · " + cause.getMessage());
                return;
            }
            var s = loaded.settings();
            if (loaded.keys() != null) setChickPkgKeys(loaded.keys(), null);
            chickPkgIpfsRoot = s.ipfsRoot;
            setText(chickPkgIpfsRootField, s.ipfsRoot);
            chickPkgEndpoint.setText(s.rpcUrl);
            chickPkgTokenEnv.setText(s.authTokenEnv);
            chickPkgIncludeBga.setSelected(s.includeBga);
            chickPkgPreserveOrig.setSelected(s.preserveOrig);
            chickPkgGatewayFallback.setSelected(s.gatewayFallback);
            chickPkgSeeding.setValue(s.seeding);
            chickPkgSubscriptions.getItems().setAll(s.subscriptions);
            chickPkgLoadedTool = tool;
            chickPkgLoaded = true;
            refresh();
        }));
    }

    private record ChickPkgLoad(ChickPkgLauncherBridge.Settings settings, List<ChickPkgLauncherBridge.KeyItem> keys) {}

    /** Replaces the key list, selecting {@code preferName}, else the previous selection, else the first key. */
    private void setChickPkgKeys(List<ChickPkgLauncherBridge.KeyItem> keys, String preferName) {
        if (chickPkgPublishKey == null) return;
        var prev = chickPkgPublishKey.getValue();
        String want = preferName != null ? preferName : prev == null ? null : prev.name();
        chickPkgPublishKey.getItems().setAll(keys);
        chickPkgPublishKey.setValue(keys.stream().filter(k -> k.name().equals(want)).findFirst()
                .orElse(keys.isEmpty() ? null : keys.get(0)));
    }

    // ---- publish package -------------------------------------------------------------------

    private String chick(String key) { return resources.getString("CHICKPKG_" + key); }

    private void setPublishStatus(String message) {
        if (chickPkgPublishStatus != null) chickPkgPublishStatus.setText(message);
    }

    /** Publish folder from the text field, or null (with a status message) when blank or invalid. */
    private Path chickPkgPublishPath() {
        if (chickPkgPublishDir == null || blank(chickPkgPublishDir.getText())) return null;
        try {
            return Path.of(chickPkgPublishDir.getText().trim()).toAbsolutePath().normalize();
        } catch (InvalidPathException ex) {
            setPublishStatus(text("FAILED") + " · " + ex.getMessage());
            return null;
        }
    }

    private interface ChickPkgWork<T> { T execute() throws Exception; }

    /** Runs {@code work} on the serialized chick-pkg worker; failures go to both status labels. */
    private <T> void runChickPkgTask(ChickPkgWork<T> work, Consumer<T> onSuccess) {
        busy = true;
        refresh();
        report.setText(text("BUSY"));
        setPublishStatus(text("BUSY"));
        CompletableFuture.supplyAsync(() -> {
            try { return work.execute(); }
            catch (Exception ex) { throw new CompletionException(ex); }
        }, CHICKPKG_IO).whenComplete((result, err) -> Platform.runLater(() -> {
            busy = false;
            if (err != null) {
                Throwable cause = err instanceof CompletionException && err.getCause() != null ? err.getCause() : err;
                String message = text("FAILED") + " · " + cause.getMessage();
                report.setText(message);
                setPublishStatus(message);
            } else {
                report.setText(text("OK"));
                onSuccess.accept(result);
            }
            refresh();
        }));
    }

    private record PublishScan(ChickPkgLauncherBridge.PackageMeta meta, ChickPkgLauncherBridge.ScanSummary summary) {}

    private static PublishScan scanPublishDir(Tool tool, Path gameRoot, Path dir) throws IOException {
        Path dataDir = ChickPkgLauncherBridge.defaultDataDir();
        var meta = ChickPkgLauncherBridge.loadPackageMeta(tool, gameRoot, dataDir, dir);
        return new PublishScan(meta, meta.exists() ? ChickPkgLauncherBridge.scanLocalPackage(tool, gameRoot, dataDir, dir) : null);
    }

    private void applyPublishScan(PublishScan scan, Path dir) {
        var m = scan.meta();
        setText(chickPkgMetaId, m.id());
        setText(chickPkgMetaName, blank(m.name()) && !m.exists() && dir.getFileName() != null
                ? dir.getFileName().toString() : m.name());
        setText(chickPkgMetaVersion, m.version());
        setText(chickPkgMetaAuthors, String.join(", ", m.authors()));
        setText(chickPkgMetaEvent, m.event());
        if (chickPkgMetaPreserveStage != null) chickPkgMetaPreserveStage.setSelected(m.preserveStagefile());
        var s = scan.summary();
        if (s == null) {
            setPublishStatus(chick("PUBLISH_NO_META"));
            return;
        }
        int files = s.chartCount() + s.audioCount() + s.bgaCount() + s.otherCount();
        String msg = chick("PUBLISH_SCAN_RESULT").formatted(s.name(), s.version(), s.songCount(), files,
                s.chartCount(), s.audioCount(), s.bgaCount(), s.otherCount(), s.ignoredCount(), s.authoringState());
        if (!s.warnings().isEmpty()) msg += "\n" + chick("PUBLISH_WARNINGS").formatted(s.warnings().size())
                + " · " + String.join(" / ", s.warnings().subList(0, Math.min(3, s.warnings().size())));
        setPublishStatus(msg);
    }

    private static void setText(TextField field, String value) {
        if (field != null) field.setText(value == null ? "" : value);
    }

    private static String fieldText(TextField field) {
        return field == null || field.getText() == null ? "" : field.getText().trim();
    }

    private boolean chickPkgMetaFilled() {
        return !fieldText(chickPkgMetaId).isEmpty() && !fieldText(chickPkgMetaName).isEmpty()
                && !fieldText(chickPkgMetaVersion).isEmpty();
    }

    /** Captures the metadata fields on the FX thread. */
    private ChickPkgLauncherBridge.PackageMeta snapshotChickPkgMeta() {
        List<String> authors = Arrays.stream(fieldText(chickPkgMetaAuthors).split(","))
                .map(String::trim).filter(a -> !a.isEmpty()).toList();
        return new ChickPkgLauncherBridge.PackageMeta(true, fieldText(chickPkgMetaId), fieldText(chickPkgMetaName),
                fieldText(chickPkgMetaVersion), authors, fieldText(chickPkgMetaEvent),
                chickPkgMetaPreserveStage != null && chickPkgMetaPreserveStage.isSelected());
    }

    @FXML private void browseChickPkgIpfsRoot() {
        if (busy || chickPkgIpfsRootField == null) return;
        var chooser = new DirectoryChooser();
        Path initial = resolveChickPkgIpfsRoot();
        if (initial != null && Files.isDirectory(initial)) chooser.setInitialDirectory(initial.toFile());
        else if (Files.isDirectory(root)) chooser.setInitialDirectory(root.toAbsolutePath().normalize().toFile());
        var window = chickPkgIpfsRootField.getScene() == null ? null : chickPkgIpfsRootField.getScene().getWindow();
        var picked = chooser.showDialog(window);
        if (picked == null) return;
        String chosen = picked.toPath().toAbsolutePath().normalize().toString();
        chickPkgIpfsRootField.setText(chosen);
        chickPkgIpfsRoot = chosen;
        saveChickPkgSettingsQuietly();
    }

    private Path resolveChickPkgIpfsRoot() {
        String raw = fieldText(chickPkgIpfsRootField);
        if (raw.isEmpty()) raw = chickPkgIpfsRoot;
        if (raw == null || raw.isBlank()) raw = "ipfs";
        try {
            Path p = Path.of(raw);
            return p.isAbsolute() ? p.normalize() : root.toAbsolutePath().normalize().resolve(p).normalize();
        } catch (InvalidPathException ex) {
            return null;
        }
    }

    @FXML private void browseChickPkgPublishDir() {
        if (busy || chickPkgPublishDir == null) return;
        var chooser = new DirectoryChooser();
        Path current = chickPkgPublishPath();
        if (current != null && Files.isDirectory(current)) chooser.setInitialDirectory(current.toFile());
        var window = chickPkgPublishDir.getScene() == null ? null : chickPkgPublishDir.getScene().getWindow();
        var picked = chooser.showDialog(window);
        if (picked == null) return;
        chickPkgPublishDir.setText(picked.getAbsolutePath());
        scanChickPkgPublishDir();
    }

    @FXML private void scanChickPkgPublishDir() {
        Tool tool = selected(false);
        Path dir = chickPkgPublishPath();
        if (busy || tool == null || dir == null) return;
        Path gameRoot = root;
        runChickPkgTask(() -> scanPublishDir(tool, gameRoot, dir), scan -> applyPublishScan(scan, dir));
    }

    @FXML private void saveChickPkgMeta() {
        Tool tool = selected(false);
        Path dir = chickPkgPublishPath();
        if (busy || tool == null || dir == null) return;
        var meta = snapshotChickPkgMeta();
        Path gameRoot = root;
        runChickPkgTask(() -> {
            String path = ChickPkgLauncherBridge.savePackageMeta(tool, gameRoot, ChickPkgLauncherBridge.defaultDataDir(), dir, meta);
            return Map.entry(path, scanPublishDir(tool, gameRoot, dir));
        }, r -> {
            applyPublishScan(r.getValue(), dir);
            report.setText(chick("META_SAVED").formatted(r.getKey()));
        });
    }

    @FXML private void createChickPkgKey() {
        Tool tool = selected(false);
        if (busy || tool == null) return;
        var dialog = new Dialog<String[]>();
        dialog.setTitle(chick("KEY_DIALOG_TITLE"));
        dialog.getDialogPane().getButtonTypes().setAll(ButtonType.OK, ButtonType.CANCEL);
        var name = new TextField();
        var scope = new ComboBox<String>();
        scope.getItems().setAll("publisher", "package");
        scope.setValue("publisher");
        var grid = new GridPane();
        grid.setHgap(8);
        grid.setVgap(8);
        grid.addRow(0, new Label(chick("KEY_NAME")), name);
        grid.addRow(1, new Label(chick("KEY_SCOPE")), scope);
        dialog.getDialogPane().setContent(grid);
        var okButton = dialog.getDialogPane().lookupButton(ButtonType.OK);
        okButton.setDisable(true);
        name.textProperty().addListener((o, old, v) -> okButton.setDisable(blank(v)));
        Platform.runLater(name::requestFocus);
        dialog.setResultConverter(b -> b == ButtonType.OK ? new String[] { name.getText().trim(), scope.getValue() } : null);
        var input = dialog.showAndWait().orElse(null);
        if (input == null || busy) return;
        Path gameRoot = root;
        runChickPkgTask(() -> {
            Path dataDir = ChickPkgLauncherBridge.defaultDataDir();
            var key = ChickPkgLauncherBridge.generateKey(tool, gameRoot, dataDir, input[0], input[1]);
            return Map.entry(key, ChickPkgLauncherBridge.listKeys(tool, gameRoot, dataDir));
        }, r -> {
            setChickPkgKeys(r.getValue(), r.getKey().name());
            String msg = chick("KEY_CREATED").formatted(r.getKey().name(), r.getKey().ipnsId());
            setPublishStatus(msg);
            report.setText(msg);
        });
    }

    @FXML private void importChickPkgKey() {
        Tool tool = selected(false);
        var key = chickPkgPublishKey == null ? null : chickPkgPublishKey.getValue();
        if (busy || tool == null || key == null) return;
        var snapshot = snapshotChickPkgSettings();
        boolean loaded = chickPkgSaveAllowed(tool); // the plugin reads the Kubo endpoint from its saved settings
        Path gameRoot = root;
        runChickPkgTask(() -> {
            Path dataDir = ChickPkgLauncherBridge.defaultDataDir();
            if (loaded) ChickPkgLauncherBridge.save(tool, gameRoot, dataDir, snapshot);
            return ChickPkgLauncherBridge.importKeyToKubo(tool, gameRoot, dataDir, key.name());
        }, k -> {
            String msg = chick("KEY_IMPORTED").formatted(k.name(), k.ipnsId());
            setPublishStatus(msg);
            report.setText(msg);
        });
    }

    @FXML private void publishChickPkg() {
        Tool tool = selected(false);
        Path dir = chickPkgPublishPath();
        var key = chickPkgPublishKey == null ? null : chickPkgPublishKey.getValue();
        if (busy || tool == null || dir == null || key == null) return;
        var snapshot = snapshotChickPkgSettings();
        boolean loaded = chickPkgSaveAllowed(tool); // the plugin reads the Kubo endpoint from its saved settings
        var meta = chickPkgMetaFilled() ? snapshotChickPkgMeta() : null;
        boolean ipns = chickPkgPublishIpns != null && chickPkgPublishIpns.isSelected();
        String noMeta = chick("PUBLISH_NO_META");
        Path gameRoot = root;
        runChickPkgTask(() -> {
            Path dataDir = ChickPkgLauncherBridge.defaultDataDir();
            if (loaded) ChickPkgLauncherBridge.save(tool, gameRoot, dataDir, snapshot);
            if (meta != null) ChickPkgLauncherBridge.savePackageMeta(tool, gameRoot, dataDir, dir, meta);
            else if (!ChickPkgLauncherBridge.loadPackageMeta(tool, gameRoot, dataDir, dir).exists())
                throw new IOException(noMeta);
            return ChickPkgLauncherBridge.publishPackage(tool, gameRoot, dataDir, dir, key.name(), ipns);
        }, r -> {
            chickPkgPublishedId = r.id();
            chickPkgPublishedName = blank(r.name()) ? r.id() : r.name();
            setText(chickPkgPublishedCid, r.cid());
            String msg = chick("PUBLISH_DONE").formatted(chickPkgPublishedName, r.version(), r.cid(), r.fileCount(),
                    formatBytes(r.totalBytes()), r.keyName());
            if (r.ipnsPublished()) msg += " · " + chick("PUBLISH_IPNS_DONE").formatted(r.ipnsId());
            setPublishStatus(msg);
            report.setText(msg);
        });
    }

    @FXML private void copyChickPkgCid() {
        String cid = fieldText(chickPkgPublishedCid);
        if (cid.isEmpty()) return;
        var content = new ClipboardContent();
        content.putString(cid);
        Clipboard.getSystemClipboard().setContent(content);
        setPublishStatus(chick("PUBLISH_COPIED"));
    }

    /** Adds the last published package as a subscription, updating an entry with the same id. */
    @FXML private void addPublishedChickPkgSubscription() {
        String cid = fieldText(chickPkgPublishedCid);
        if (busy || cid.isEmpty() || chickPkgSubscriptions == null) return;
        var items = chickPkgSubscriptions.getItems();
        String name = blank(chickPkgPublishedName) ? cid : chickPkgPublishedName;
        String id = blank(chickPkgPublishedId) ? null : chickPkgPublishedId;
        int index = -1;
        for (int i = 0; i < items.size(); i++) {
            var item = items.get(i);
            if ((id != null && item.id().equals(id)) || item.source().equals(cid)) { index = i; break; }
        }
        if (index >= 0) {
            var old = items.get(index);
            items.set(index, new ChickPkgLauncherBridge.SubscriptionItem(old.id(), name, cid, old.enabled(),
                    old.lastCid(), old.pinnedCid()));
        } else {
            if (id == null) id = ChickPkgLauncherBridge.uniqueSubscriptionId(name, cid, items);
            items.add(new ChickPkgLauncherBridge.SubscriptionItem(id, name, cid));
        }
        saveChickPkgSettingsQuietly();
        refresh();
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        String[] units = { "KiB", "MiB", "GiB", "TiB" };
        double v = bytes;
        int u = -1;
        do { v /= 1024; u++; } while (v >= 1024 && u < units.length - 1);
        return String.format(Locale.ROOT, "%.1f %s", v, units[u]);
    }

    /** Captures JavaFX controls strictly on the FX Application Thread while retaining ipfsRoot. */
    private ChickPkgLauncherBridge.Settings snapshotChickPkgSettings() {
        var s = new ChickPkgLauncherBridge.Settings();
        s.rpcUrl = chickPkgEndpoint.getText();
        s.authTokenEnv = chickPkgTokenEnv.getText();
        String rootText = chickPkgIpfsRootField != null ? fieldText(chickPkgIpfsRootField) : chickPkgIpfsRoot;
        s.ipfsRoot = rootText == null || rootText.isBlank() ? "ipfs" : rootText;
        chickPkgIpfsRoot = s.ipfsRoot;
        s.includeBga = chickPkgIncludeBga.isSelected();
        s.preserveOrig = chickPkgPreserveOrig.isSelected();
        s.gatewayFallback = chickPkgGatewayFallback.isSelected();
        s.seeding = ChickPkgLauncherBridge.normalizeSeeding(chickPkgSeeding.getValue());
        s.subscriptions.addAll(chickPkgSubscriptions.getItems());
        return s;
    }

    /** Snapshots on the FX thread, saves on the serialized chick-pkg worker, reports errors back on the FX thread. */
    private void saveChickPkgSettingsQuietly() {
        if (chickPkgBox == null || !chickPkgLoaded) return;
        Tool tool = chickPkgTool();
        if (!chickPkgSaveAllowed(tool)) return;
        var snapshot = snapshotChickPkgSettings();
        Path gameRoot = root;
        CHICKPKG_IO.execute(() -> {
            try { ChickPkgLauncherBridge.save(tool, gameRoot, ChickPkgLauncherBridge.defaultDataDir(), snapshot); }
            catch (IOException ex) { Platform.runLater(() -> report.setText(text("FAILED") + " · " + ex.getMessage())); }
        });
    }

    private void launch(boolean preview, boolean gui) {
        Tool tool = selected(preview);
        if (tool==null || busy || (preview ? checkPreview.isDisabled() : checkDownload.isDisabled())) return;
        if (gui && tool.gui().isEmpty()) return;
        String mode = quality.getValue();
        String[] roots = config.getBmsroot();
        Path base = root;
        run(() -> {
            if (new ToolRegistry().discover(base).stream().noneMatch(e -> tool.equals(e.tool())))
                throw new IOException(text("CHANGED"));
            if (gui) ExternalToolManager.launchGui(tool);
            else ToolSettings.check(tool,preview,roots,mode);
        });
    }

    @FXML private void clearCache() {
        String id = generator.getValue();
        if (busy || !ToolRegistry.validId(id)) return;
        Path directory = root.resolve("cache").resolve(id);
        if (new Alert(Alert.AlertType.CONFIRMATION,text("CONFIRM").formatted(id),ButtonType.OK,ButtonType.CANCEL)
                .showAndWait().orElse(ButtonType.CANCEL)==ButtonType.OK)
            run(() -> BrewerCache.clear(directory));
    }

    private interface Action { void execute() throws Exception; }
    private interface MessageAction { String execute() throws Exception; }

    private void run(Action action) {
        runWithMessage(() -> { action.execute(); return text("OK"); });
    }

    private void runWithMessage(MessageAction action) {
        runWithMessage(action, ForkJoinPool.commonPool());
    }

    private void runWithMessage(MessageAction action, Executor executor) {
        busy = true;
        refresh();
        report.setText(text("BUSY"));
        CompletableFuture.supplyAsync(() -> {
            try { return action.execute(); }
            catch (Exception ex) { return text("FAILED")+" · "+ex.getMessage(); }
        }, executor).thenAccept(message -> Platform.runLater(() -> {
            busy = false;
            report.setText(message);
            refresh();
        }));
    }
}
