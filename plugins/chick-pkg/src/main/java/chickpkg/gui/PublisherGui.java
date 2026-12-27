package chickpkg.gui;

import chickpkg.crypto.ChickPkgKeyStore;
import chickpkg.crypto.PackageSigner;
import chickpkg.ipfs.KuboClient;
import chickpkg.ipfs.PathSafety;
import chickpkg.pkg.*;

import javax.swing.*;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;

public final class PublisherGui {
    private final Path data, game;
    private final JFrame frame = new JFrame("chick-pkg Publisher");
    private final JPanel controls = new JPanel();
    private final JTextArea log = new JTextArea();
    private final JTextField endpoint = output(), cid = output(), ipns = output();
    private final JTextField folder = new JTextField(), id = new JTextField(), name = new JTextField();
    private final JTextField version = new JTextField(), authors = new JTextField(), event = new JTextField();
    private final JLabel status = new JLabel("—");
    private final JCheckBox preserve = new JCheckBox(t("Preserve stagefile", "스테이지 파일 보존", "ステージファイルを保持"), true);
    private final JCheckBox publishIpns = new JCheckBox(t("Publish to IPNS", "IPNS에 게시", "IPNS に公開") + " (8760h)");
    private final JComboBox<KeyChoice> keys = new JComboBox<>();
    private final JButton cancel = new JButton(t("Cancel", "취소", "キャンセル"));
    private KuboClient.CancellationToken active;
    private PackagePublisher.PublishResult result;
    private boolean edited;

    private record KeyChoice(String name, String label) {
        @Override public String toString() { return label; }
    }

    private static String t(String en, String ko, String ja) {
        return switch (Locale.getDefault().getLanguage()) {
            case "ko" -> ko;
            case "ja" -> ja;
            default -> en;
        };
    }

    public static void launch(Path dataDir, Path gameBaseDir) {
        SwingUtilities.invokeLater(() -> {
            try { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()); }
            catch (Exception ignored) {}
            var gui = new PublisherGui(dataDir, gameBaseDir);
            gui.frame.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
            gui.frame.setVisible(true);
            gui.refresh(null);
        });
    }

    private PublisherGui(Path data, Path game) {
        this.data = data;
        this.game = game;
        frame.setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
        controls.setLayout(new BoxLayout(controls, BoxLayout.Y_AXIS));
        JPanel kubo = section("Kubo");
        row(kubo, new JLabel("RPC"), endpoint, button(t("Check Kubo", "Kubo 확인", "Kubo を確認"), this::check), status);

        JPanel meta = section(t("Package folder & metadata", "패키지 폴더 및 메타데이터", "パッケージフォルダとメタデータ") + " (chick-pkg.toml)");
        row(meta, folder, button(t("Browse...", "찾아보기...", "参照..."), this::browse),
                button(t("Scan", "스캔", "スキャン"), () -> scan(false)));
        folder.addActionListener(e -> scan(false));
        row(meta, new JLabel("ID"), id, new JLabel(t("Name", "이름", "名前")), name,
                new JLabel(t("Version", "버전", "バージョン")), version);
        row(meta, new JLabel(t("Authors (,)", "제작자 (,)", "作者 (,)")), authors,
                new JLabel(t("Event", "이벤트", "イベント")), event);
        row(meta, preserve, Box.createHorizontalGlue(),
                button(t("Save chick-pkg.toml", "chick-pkg.toml 저장", "chick-pkg.toml を保存"), () -> scan(true)));
        DocumentListener changes = new DocumentListener() {
            public void insertUpdate(DocumentEvent e) { edited = true; }
            public void removeUpdate(DocumentEvent e) { edited = true; }
            public void changedUpdate(DocumentEvent e) { edited = true; }
        };
        for (var field : List.of(folder, id, name, version, authors, event))
            field.getDocument().addDocumentListener(changes);
        preserve.addActionListener(e -> edited = true);

        JPanel signing = section(t("Signing key", "서명 키", "署名鍵"));
        keys.setPrototypeDisplayValue(new KeyChoice("", "publisher [publisher] — k51…"));
        row(signing, keys, button(t("New Key...", "새 키...", "鍵を作成..."), this::newKey),
                button(t("Import to Kubo", "Kubo로 가져오기", "Kubo にインポート"), this::importKey));

        JPanel publish = section(t("Publish", "게시", "公開"));
        row(publish, publishIpns, Box.createHorizontalGlue(),
                button(t("Sign Only", "서명만", "署名のみ"), () -> sign(false)),
                button(t("Sign & Upload to Kubo", "서명 후 Kubo에 업로드", "署名して Kubo にアップロード"), () -> sign(true)));
        row(publish, new JLabel("CID"), cid, copyButton(cid, "CID"),
                button(t("Add to Subscriptions", "구독에 추가", "購読に追加"), this::subscribe));
        row(publish, new JLabel("IPNS"), ipns, copyButton(ipns, "IPNS"));

        log.setEditable(false);
        log.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        cancel.setEnabled(false);
        cancel.addActionListener(e -> {
            if (active != null) active.cancel();
            cancel.setEnabled(false);
        });
        JPanel content = new JPanel(new BorderLayout(6, 6));
        content.setBorder(BorderFactory.createEmptyBorder(8, 10, 8, 10));
        content.add(controls, BorderLayout.NORTH);
        content.add(new JScrollPane(log), BorderLayout.CENTER);
        content.add(cancel, BorderLayout.SOUTH);
        frame.setContentPane(content);
        frame.setSize(780, 680);
        frame.setLocationRelativeTo(null);
    }

    private JPanel section(String title) {
        JPanel panel = new JPanel(new GridLayout(0, 1, 0, 4));
        panel.setBorder(BorderFactory.createTitledBorder(title));
        controls.add(panel);
        return panel;
    }

    private static void row(JPanel panel, Component... items) {
        JPanel line = new JPanel();
        line.setLayout(new BoxLayout(line, BoxLayout.X_AXIS));
        for (Component item : items) {
            if (line.getComponentCount() != 0) line.add(Box.createHorizontalStrut(6));
            line.add(item);
        }
        panel.add(line);
    }

    private static JTextField output() {
        JTextField field = new JTextField();
        field.setEditable(false);
        return field;
    }

    private static JButton button(String label, Runnable action) {
        JButton button = new JButton(label);
        button.addActionListener(e -> action.run());
        return button;
    }

    private JButton copyButton(JTextField field, String type) {
        return button(t("Copy " + type, type + " 복사", type + " をコピー"), () -> {
            if (!field.getText().isEmpty())
                frame.getToolkit().getSystemClipboard().setContents(new StringSelection(field.getText()), null);
        });
    }

    private void append(String text) {
        log.append(text + "\n");
        if (log.getDocument().getLength() > 200_000)
            log.replaceRange("", 0, log.getDocument().getLength() - 150_000);
        log.setCaretPosition(log.getDocument().getLength());
    }

    @FunctionalInterface
    private interface Job {
        Runnable run(KuboClient.CancellationToken token, java.util.function.Consumer<String> report) throws IOException;
    }

    private static void enable(Component component, boolean value) {
        component.setEnabled(value);
        if (component instanceof Container parent)
            for (Component child : parent.getComponents()) enable(child, value);
    }

    private void work(Job job) {
        if (active != null) return;
        var token = new KuboClient.CancellationToken();
        active = token;
        enable(controls, false);
        cancel.setEnabled(true);
        new SwingWorker<Runnable, String>() {
            @Override protected Runnable doInBackground() throws IOException {
                token.throwIfCancelled();
                return job.run(token, this::publish);
            }
            @Override protected void process(List<String> lines) {
                append(String.join("\n", lines));
            }
            @Override protected void done() {
                active = null;
                enable(controls, true);
                cancel.setEnabled(false);
                try {
                    get().run();
                } catch (ExecutionException e) {
                    if (token.isCancelled()) append(t("Cancelled", "취소됨", "キャンセルしました"));
                    else append(t("Error", "오류", "エラー") + " — " + e.getCause().getMessage());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }.execute();
    }

    private void check() {
        status.setText("…");
        work((token, report) -> {
            var cfg = ChickPkgConfig.load(data);
            SwingUtilities.invokeLater(() -> endpoint.setText(cfg.kuboEndpoint));
            try (var client = new PackageService(data, game).openKubo(cfg)) {
                var info = client.version();
                return () -> status.setText("✓ " + info.version());
            } catch (IOException e) {
                report.accept(e.getMessage());
                return () -> status.setText(t("Offline", "연결 실패", "接続失敗"));
            }
        });
    }

    private void browse() {
        JFileChooser chooser = new JFileChooser();
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        if (chooser.showOpenDialog(frame) == JFileChooser.APPROVE_OPTION) {
            folder.setText(chooser.getSelectedFile().getAbsolutePath());
            scan(false);
        }
    }

    private static Path directory(String path) throws IOException {
        if (path.isBlank() || !Files.isDirectory(Path.of(path))) throw new IOException(
                t("Select a package folder", "패키지 폴더를 선택하세요", "フォルダを選択してください"));
        return Path.of(path).toAbsolutePath().normalize();
    }

    private void scan(boolean save) {
        String path = folder.getText(), packageId = id.getText().trim(), title = name.getText();
        String revision = version.getText(), authorText = authors.getText(), occasion = event.getText();
        boolean keep = preserve.isSelected();
        edited = true;
        clearResult();
        work((token, report) -> {
            Path dir = directory(path);
            Path file = PathSafety.resolveContained(dir, ChickPkgToml.FILE_NAME);
            if (save) {
                var list = Arrays.stream(authorText.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
                PackagePublisher.writeMetadataToml(dir, packageId, title, revision, list, occasion, keep);
                report.accept(t("Saved", "저장됨", "保存しました") + " " + file);
            }
            if (Files.notExists(file)) {
                String base = dir.getFileName() == null ? "package" : dir.getFileName().toString();
                String slug = base.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-")
                        .replaceAll("^-|-$", "");
                String suggested = slug.isEmpty() ? "pack-" + Integer.toHexString(base.hashCode())
                        : slug.substring(0, Math.min(64, slug.length()));
                String label;
                try { label = PathSafety.validatePackageName(base); }
                catch (IOException invalid) { label = suggested; }
                String display = label;
                return () -> {
                    fill(suggested, display, LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE) + "-r1", "", "", true);
                    append("DRAFT — " + t("Save metadata to scan", "저장하면 스캔합니다", "保存するとスキャンします"));
                };
            }
            token.throwIfCancelled();
            var scan = BgaClassifier.scanLocalPackage(dir);
            var m = scan.metadata();
            StringBuilder summary = new StringBuilder();
            for (var category : ChickPkgManifest.Category.values()) {
                long count = scan.files().values().stream().filter(f -> f.category() == category).count();
                summary.append(category.name().toLowerCase(Locale.ROOT)).append('=').append(count).append("  ");
            }
            token.throwIfCancelled();
            report.accept(PackageSigner.evaluateAuthoringState(dir) + "  " + summary + "ignored=" + scan.ignoredPaths().size());
            report.accept(t("Song folders", "곡 폴더", "曲フォルダ") + " (" + scan.songDirs().size() + ") " + scan.songDirs());
            scan.cp932Warnings().forEach(w -> report.accept("⚠ " + w));
            scan.excludedNestedPackages().forEach(w -> report.accept("⚠ " + w));
            return () -> {
                fill(m.id, m.name, m.version, String.join(", ", m.authors), m.event, m.preserveStagefile);
                edited = false;
            };
        });
    }

    private void fill(String packageId, String title, String revision, String people, String occasion, boolean keep) {
        id.setText(packageId);
        name.setText(title);
        version.setText(revision);
        authors.setText(people);
        event.setText(occasion);
        preserve.setSelected(keep);
    }

    private void newKey() {
        JTextField keyName = new JTextField(20);
        var scope = new JComboBox<>(new String[]{"publisher", "package"});
        Object[] fields = {t("Name", "이름", "名前"), keyName, t("Scope", "범위", "範囲"), scope};
        if (JOptionPane.showConfirmDialog(frame, fields, t("New Key", "새 키", "鍵を作成"),
                JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION) {
            String value = keyName.getText().trim(), type = (String) scope.getSelectedItem();
            work((token, report) -> {
                ChickPkgKeyStore.generateKey(data, value, ChickPkgToml.KeyScope.parse(type));
                return () -> refresh(value);
            });
        }
    }

    private void refresh(String selected) {
        work((token, report) -> {
            String url = ChickPkgConfig.load(data).kuboEndpoint;
            var choices = ChickPkgKeyStore.listKeys(data).stream().map(k -> new KeyChoice(k.name(),
                    k.name() + " [" + k.keyScope().wireValue() + "] — " + k.ipnsId())).toList();
            return () -> {
                endpoint.setText(url);
                keys.removeAllItems();
                for (var choice : choices) {
                    keys.addItem(choice);
                    if (choice.name().equals(selected)) keys.setSelectedItem(choice);
                }
            };
        });
    }

    private String selectedKey() {
        var key = (KeyChoice) keys.getSelectedItem();
        if (key == null) append(t("Create a key first", "먼저 키를 생성하세요", "先に鍵を作成してください"));
        return key == null ? null : key.name();
    }

    private void importKey() {
        String selected = selectedKey();
        if (selected == null) return;
        work((token, report) -> {
            var key = ChickPkgKeyStore.loadKey(data, selected);
            try (var client = new PackageService(data, game).openKubo()) {
                token.throwIfCancelled();
                String imported = client.keyImportPkcs8Pem(selected, ChickPkgKeyStore.toPkcs8Pem(key));
                if (!key.ipnsId().equals(imported)) throw new IOException("Imported Kubo key ID mismatch");
                return () -> append("Kubo ✓ " + imported);
            }
        });
    }

    private void clearResult() {
        result = null;
        cid.setText("");
        ipns.setText("");
    }

    private void sign(boolean upload) {
        if (edited) {
            append(t("Save metadata or scan before signing", "서명 전에 저장하거나 다시 스캔하세요",
                    "署名の前に保存または再スキャンしてください"));
            return;
        }
        String selected = selectedKey(), path = folder.getText();
        if (selected == null) return;
        boolean publish = publishIpns.isSelected();
        clearResult();
        work((token, report) -> {
            Path dir = directory(path);
            if (!upload) {
                PackageSigner.signLocalPackage(dir, ChickPkgKeyStore.loadKey(data, selected));
                return () -> append("✓ " + PackageSigner.SIG_FILE_NAME);
            }
            var published = PackagePublisher.publish(data, game, dir, selected, publish, "8760h", token, report);
            return () -> {
                result = published;
                cid.setText(result.cid());
                if (result.ipnsPublished()) ipns.setText(result.ipnsId());
            };
        });
    }

    private void subscribe() {
        var item = result;
        if (item == null || edited) {
            append(t("Upload first", "먼저 업로드하세요", "先にアップロードしてください"));
            return;
        }
        work((token, report) -> {
            PackagePublisher.addCidSubscription(data, item.id(), item.name(), item.cid());
            return () -> append(t("Subscribed", "구독 추가됨", "購読しました") + " — " + item.id());
        });
    }
}
