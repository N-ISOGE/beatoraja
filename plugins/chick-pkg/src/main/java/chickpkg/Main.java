package chickpkg;

import chickpkg.crypto.ChickPkgKeyStore;
import chickpkg.crypto.PackageSigner;
import chickpkg.pkg.ChickPkgToml;
import chickpkg.ipfs.KuboClient;
import chickpkg.pkg.BgaClassifier;
import chickpkg.json.MiniJson;
import chickpkg.pkg.ChickPkgConfig;
import chickpkg.pkg.PackageService;
import chickpkg.pkg.PackagePublisher;
import chickpkg.ipfs.PathSafety;
import chickpkg.rpc.StdioDaemon;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Entrypoint for chick-pkg:
 * - --stdio : protocol v1 persistent JSON-RPC 2.0 daemon
 * - --cli : one-shot commands
 */
public final class Main {

    public static void main(String[] args) {
        PrintStream rawOut = System.out;
        // Redirect System.out to stderr immediately so nothing can pollute NDJSON stdout.
        System.setOut(System.err);

        Path dataDir = ChickPkgConfig.defaultDataDir();
        Path gameBaseDir = inferGameBaseDir();
        boolean stdio = false;
        String cliCommand = null;
        String targetId = null;
        Path scanDir = null;
        Map<String, String> options = new HashMap<>();

        for (int i = 0; i < args.length; i++) {
            String option = args[i];
            switch (option) {
                case "--stdio" -> stdio = true;
                case "--ipns" -> options.put(option, "true");
                case "--data-dir", "--game-dir", "--cli", "--name", "--key", "--scope", "--trusted", "--dir", "--id", "--lifetime" -> {
                    if (i + 1 >= args.length || args[i + 1].startsWith("--")) {
                        rawOut.println(MiniJson.stringify(Map.of("ok", false, "error", "Missing option value: " + option)));
                        System.exit(2);
                    }
                    String value = args[++i];
                    switch (option) {
                        case "--data-dir" -> dataDir = Path.of(value).toAbsolutePath().normalize();
                        case "--game-dir" -> gameBaseDir = Path.of(value).toAbsolutePath().normalize();
                        case "--cli" -> cliCommand = value;
                        case "--dir" -> scanDir = Path.of(value);
                        case "--id" -> targetId = value;
                        default -> options.put(option, value);
                    }
                }
                default -> {
                    rawOut.println(MiniJson.stringify(Map.of("ok", false, "error", "Unknown option: " + option)));
                    System.exit(2);
                }
            }
        }

        try {
            if (stdio) {
                new StdioDaemon(dataDir, gameBaseDir, System.in, rawOut, System.err).run();
                return;
            }
            if (cliCommand != null) {
                runCli(cliCommand, targetId, scanDir, dataDir, gameBaseDir, rawOut, options);
                return;
            }
            System.err.println("Usage: chickpkg.Main --stdio | --cli <version-check|status|sync|unpin|config-get|config-set|scan-local|meta-get|meta-save|key-gen|key-list|key-import-kubo|sign|verify-sig|publish> [--id <id>] [--data-dir <dir>] [--game-dir <dir>]");
            System.err.println("  --cli publish --dir <path> --key <name> [--ipns] [--lifetime 8760h]");
            System.exit(2);
        } catch (Exception e) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("ok", false);
            err.put("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            rawOut.println(MiniJson.stringify(err));
            rawOut.flush();
            System.exit(1);
        }
    }

    private static Map<String, Object> readMetadata(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) throw new IOException("Select an existing package folder");
        Path file = PathSafety.resolveContained(dir, ChickPkgToml.FILE_NAME);
        if (!Files.notExists(file)) {
            var meta = ChickPkgToml.parse(Files.readString(file));
            return Map.of("ok", true, "exists", true, "id", meta.id, "name", meta.name,
                    "version", meta.version, "authors", meta.authors, "event", meta.event,
                    "preserve_stagefile", meta.preserveStagefile);
        }

        String base = Objects.toString(dir.toAbsolutePath().normalize().getFileName(), "pack");
        String slug = base.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        String id = slug.isEmpty() ? "pack-" + Integer.toHexString(base.hashCode())
                : slug.substring(0, Math.min(64, slug.length())).replaceFirst("-$", "");
        String name;
        try {
            name = PathSafety.validatePackageName(base);
        } catch (IOException invalid) {
            name = id;
        }
        return Map.of("ok", true, "exists", false, "id", id, "name", name,
                "version", LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE) + "-r1",
                "authors", List.of(), "event", "", "preserve_stagefile", true);
    }

    private static void runCli(String cmd, String targetId, Path scanDir, Path dataDir, Path gameBaseDir, PrintStream out,
            Map<String, String> options) throws IOException {
        PackageService svc = new PackageService(dataDir, gameBaseDir);
        Map<String, Object> resp = new LinkedHashMap<>();
        switch (cmd) {
            case "config-get" -> {
                resp.put("ok", true);
                resp.putAll(ChickPkgConfig.load(dataDir).toMap(ChickPkgConfig.State.load(dataDir)));
            }
            case "config-set" -> {
                var json = MiniJson.parseObject(new String(System.in.readAllBytes(), StandardCharsets.UTF_8));
                if (!json.keySet().containsAll(List.of("kubo", "policy", "subscriptions")))
                    throw new IOException("Missing configuration sections");
                ChickPkgConfig.fromMap(json).save(dataDir);
                resp.put("ok", true);
            }
            case "key-gen" -> {
                resp.put("ok", true);
                resp.putAll(ChickPkgKeyStore.generateKey(dataDir, options.get("--name"),
                        ChickPkgToml.KeyScope.parse(options.get("--scope"))).toPublicMap());
            }
            case "key-list" -> {
                resp.put("ok", true);
                resp.put("keys", ChickPkgKeyStore.listKeys(dataDir).stream()
                        .map(ChickPkgKeyStore.KeyRecord::toPublicMap).toList());
            }
            case "key-import-kubo" -> {
                var key = ChickPkgKeyStore.loadKey(dataDir, options.get("--name"));
                boolean alreadyPresent = false;
                try (var kubo = svc.openKubo()) {
                    String existing = kubo.keyList().get(key.name());
                    if (key.ipnsId().equals(existing)) {
                        alreadyPresent = true;
                    } else if (existing != null) {
                        throw new IOException("Kubo already has a different key named '" + key.name() + "'");
                    } else {
                        String id = kubo.keyImportPkcs8Pem(key.name(), ChickPkgKeyStore.toPkcs8Pem(key));
                        if (!key.ipnsId().equals(id)) throw new IOException("Imported Kubo key ID mismatch");
                    }
                }
                resp.put("ok", true);
                resp.put("already_present", alreadyPresent);
                resp.putAll(key.toPublicMap());
            }
            case "meta-get" -> {
                if (scanDir == null) throw new IOException("--dir is required");
                resp.putAll(readMetadata(scanDir));
            }
            case "meta-save" -> {
                if (scanDir == null) throw new IOException("--dir is required");
                var json = MiniJson.parseObject(new String(System.in.readAllBytes(), StandardCharsets.UTF_8));
                var authors = MiniJson.asList(json, "authors");
                if (authors == null || !authors.stream().allMatch(String.class::isInstance))
                    throw new IOException("authors must be an array of strings");
                String event = MiniJson.asString(json, "event");
                Boolean preserve = MiniJson.asBoolean(json, "preserve_stagefile");
                if (event == null || preserve == null)
                    throw new IOException("Expected a string event and boolean preserve_stagefile");
                Path path = PackagePublisher.writeMetadataToml(scanDir, MiniJson.asString(json, "id"),
                        MiniJson.asString(json, "name"), MiniJson.asString(json, "version"),
                        authors.stream().map(String.class::cast).toList(), event, preserve);
                resp.put("ok", true);
                resp.put("path", path.toString());
            }
            case "publish" -> {
                if (scanDir == null || options.getOrDefault("--key", "").isBlank())
                    throw new IOException("--dir and --key are required for publish");
                var result = PackagePublisher.publish(dataDir, gameBaseDir, scanDir, options.get("--key"),
                        options.containsKey("--ipns"), options.get("--lifetime"),
                        new KuboClient.CancellationToken(), System.err::println);
                resp.put("ok", true);
                resp.putAll(result.toMap());
            }
            case "sign" -> {
                if (scanDir == null) throw new IOException("--dir is required");
                var envelope = PackageSigner.signLocalPackage(scanDir,
                        ChickPkgKeyStore.loadKey(dataDir, options.get("--key")));
                resp.put("ok", true);
                resp.putAll(envelope.toMap());
                resp.put("authoring_state", PackageSigner.AuthoringState.PUBLISHED.name());
            }
            case "verify-sig" -> {
                if (scanDir == null) throw new IOException("--dir is required");
                try {
                    var result = PackageSigner.verifyLocalPackage(scanDir, options.get("--trusted"));
                    resp.put("ok", result.valid());
                    resp.put("valid", result.valid());
                    resp.put("reason", result.reason());
                    resp.put("ipns_id", result.ipnsId());
                    resp.put("key_scope", result.keyScope().wireValue());
                    resp.put("authoring_state", result.authoringState().name());
                } catch (IOException | IllegalArgumentException e) {
                    resp.put("ok", false);
                    resp.put("valid", false);
                    resp.put("reason", Objects.toString(e.getMessage(), "Invalid signature"));
                    resp.put("ipns_id", "");
                    resp.put("key_scope", "");
                    resp.put("authoring_state", PackageSigner.AuthoringState.DIRTY.name());
                }
            }
            case "scan-local" -> {
                if (scanDir == null) throw new IOException("--dir is required");
                var scan = BgaClassifier.scanLocalPackage(scanDir);
                resp.put("ok", true);
                resp.put("id", scan.metadata().id);
                resp.put("name", scan.metadata().name);
                resp.put("version", scan.metadata().version);
                resp.put("ignored_count", scan.ignoredPaths().size());
                resp.put("song_dirs", scan.songDirs());
                resp.put("excluded_nested", scan.excludedNestedPackages());
                resp.put("authoring_state", PackageSigner.evaluateAuthoringState(scanDir).name());
                resp.put("excludedNestedPackages", scan.excludedNestedPackages());
                resp.put("warnings", scan.cp932Warnings());
                resp.put("files", scan.files().values().stream().map(f -> Map.of("path", f.path(),
                        "category", f.category().wireValue(), "sha256", f.sha256(), "fileSize", f.fileSize(),
                        "preserve", f.preserve())).toList());
            }
            case "version-check" -> {
                KuboClient.VersionInfo ver = svc.checkVersion();
                resp.put("ok", true);
                resp.put("version", ver.version());
                resp.put("commit", ver.commit());
                resp.put("endpoint", ver.endpoint().toString());
            }
            case "status" -> {
                ChickPkgConfig cfg = ChickPkgConfig.load(dataDir);
                ChickPkgConfig.State st = ChickPkgConfig.State.load(dataDir);
                List<Map<String, Object>> items = new ArrayList<>();
                for (ChickPkgConfig.Subscription sub : cfg.subscriptions) {
                    ChickPkgConfig.State.PackageRecord rec = st.packages.get(sub.id());
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", sub.id());
                    item.put("name", sub.name());
                    item.put("address", sub.source());
                    item.put("lifecycle", ChickPkgConfig.lifecycleOf(sub, rec).name());
                    item.put("seedingState", rec == null ? "UNPINNED" : rec.seedingState().name());
                    item.put("trustedIpnsId", rec == null ? "" : rec.trustedIpnsId);
                    item.put("keyScope", rec == null ? "" : rec.keyScope);
                    item.put("lastCid", rec == null ? "" : rec.lastCid);
                    item.put("pinnedCid", rec == null ? "" : rec.pinnedCid);
                    item.put("lastSyncEpochMs", rec == null ? 0L : rec.lastSyncEpochMs);
                    items.add(item);
                }
                resp.put("ok", true);
                resp.put("subscriptions", items);
            }
            case "sync" -> {
                List<PackageService.SyncSummary> summaries = svc.syncSubscriptions(
                        targetId, new KuboClient.CancellationToken(), null);
                resp.put("ok", true);
                resp.put("results", summaries.stream().map(PackageService.SyncSummary::toMap).toList());
            }
            case "unpin" -> {
                if (targetId == null || targetId.isBlank()) {
                    throw new IOException("--id is required for unpin");
                }
                svc.unpinSubscription(targetId);
                resp.put("ok", true);
                resp.put("id", targetId);
            }
            default -> throw new IOException("Unknown --cli command: " + cmd);
        }
        out.write((MiniJson.stringify(resp) + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
        if (Boolean.FALSE.equals(resp.get("valid"))) System.exit(1);
    }

    /**
     * When started from tools/chick-pkg/, the beatoraja root is two directories up;
     * otherwise falls back to current working directory.
     */
    private static Path inferGameBaseDir() {
        Path cwd = Path.of("").toAbsolutePath().normalize();
        if (cwd.getFileName() != null && "chick-pkg".equals(cwd.getFileName().toString())
                && cwd.getParent() != null && "tools".equals(cwd.getParent().getFileName().toString())
                && cwd.getParent().getParent() != null) {
            return cwd.getParent().getParent();
        }
        return cwd;
    }
}
