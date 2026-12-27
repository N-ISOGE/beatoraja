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
import javafx.scene.layout.VBox;
import javafx.util.StringConverter;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

public final class ExternalToolsView {
    @FXML private ComboBox<String> downloader, generator, quality;
    @FXML private ComboBox<PreviewSetting> policy;
    @FXML private CheckBox upgrade;
    @FXML private Spinner<Integer> seconds, cache;
    @FXML private Button clearPreview, openDownloader, openPreview, checkDownload, checkPreview;
    @FXML private Label downloadStatus, previewStatus, report;
    @FXML private VBox chickPkgBox;
    @FXML private TextField chickPkgEndpoint, chickPkgTokenEnv, chickPkgSubName, chickPkgSubAddress;
    @FXML private ComboBox<String> chickPkgSeeding;
    @FXML private ListView<ChickPkgLauncherBridge.SubscriptionItem> chickPkgSubscriptions;
    @FXML private Button chickPkgCheckKubo, chickPkgAddSub, chickPkgRemoveSub, chickPkgSync, chickPkgUnpin;
    @FXML private CheckBox chickPkgIncludeBga, chickPkgPreserveOrig, chickPkgGatewayFallback;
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
            chickPkgAddSub.setDisable(busy);
            chickPkgRemoveSub.setDisable(busy || !hasSel);
            chickPkgSync.setDisable(busy || download == null || !hasSel);
            chickPkgUnpin.setDisable(busy || download == null || !hasSel);
        }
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
            try { return ChickPkgLauncherBridge.load(tool, gameRoot, ChickPkgLauncherBridge.defaultDataDir()); }
            catch (IOException ex) { throw new CompletionException(ex); }
        }, CHICKPKG_IO).whenComplete((s, err) -> Platform.runLater(() -> {
            if (err != null) {
                Throwable cause = err instanceof CompletionException && err.getCause() != null ? err.getCause() : err;
                report.setText(text("FAILED") + " · " + cause.getMessage());
                return;
            }
            chickPkgIpfsRoot = s.ipfsRoot;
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

    /** Captures JavaFX controls strictly on the FX Application Thread while retaining ipfsRoot. */
    private ChickPkgLauncherBridge.Settings snapshotChickPkgSettings() {
        var s = new ChickPkgLauncherBridge.Settings();
        s.rpcUrl = chickPkgEndpoint.getText();
        s.authTokenEnv = chickPkgTokenEnv.getText();
        s.ipfsRoot = chickPkgIpfsRoot;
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
