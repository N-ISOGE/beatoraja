package chickpkg.pkg;

import chickpkg.crypto.ChickPkgKeyStore;
import chickpkg.crypto.PackageSigner;
import chickpkg.ipfs.KuboClient;
import chickpkg.ipfs.PathSafety;
import chickpkg.toml.MiniToml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;

public final class PackagePublisher {
    public static final String DEFAULT_MFS_DIR = "/chick-pkg";

    private PackagePublisher() {}

    public record PublishResult(String id, String name, String version, String cid, String ipnsId,
            boolean ipnsPublished, int fileCount, long totalBytes, String keyName, String mfsPath) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("name", name);
            m.put("version", version);
            m.put("cid", cid);
            m.put("ipnsId", ipnsId);
            m.put("ipnsPublished", ipnsPublished);
            m.put("fileCount", fileCount);
            m.put("totalBytes", totalBytes);
            m.put("keyName", keyName);
            m.put("mfsPath", mfsPath == null ? "" : mfsPath);
            return m;
        }
    }

    public static Path writeMetadataToml(Path packageDir, String id, String name, String version,
            List<String> authors, String event, boolean preserveStagefile) throws IOException {
        if (!Files.isDirectory(packageDir)) throw new IOException("Select an existing package folder");
        if (id == null || id.isBlank() || name == null || name.isBlank() || version == null || version.isBlank())
            throw new IOException("Package ID, name and version are required");
        Path target = PathSafety.resolveContained(packageDir, ChickPkgToml.FILE_NAME);
        Map<String, Object> fields = Files.exists(target)
                ? MiniToml.parse(Files.readString(target)) : new LinkedHashMap<>();
        if (fields.containsKey("schema") && !Long.valueOf(ChickPkgToml.SCHEMA_VERSION).equals(fields.get("schema")))
            throw new IOException("Unsupported package schema");
        fields.put("schema", ChickPkgToml.SCHEMA_VERSION);
        fields.put("id", id);
        fields.put("name", name.trim());
        fields.put("version", version.trim());
        if (fields.get("meta") instanceof Map<?, ?> meta) {
            meta.remove("authors");
            meta.remove("event");
        }
        fields.put("authors", authors == null ? List.of() : authors);
        fields.put("event", Objects.requireNonNullElse(event, ""));
        fields.put("preserve_stagefile", preserveStagefile);
        String text = MiniToml.stringify(fields);
        ChickPkgToml.parse(text);
        ChickPkgConfig.writeAtomicDurable(target, text);
        ChickPkgToml.parse(Files.readString(target));
        return target;
    }

    public static PublishResult publish(Path dataDir, Path gameDir, Path packageDir, String keyName,
            boolean publishIpns, String ipnsLifetime, KuboClient.CancellationToken cancel,
            Consumer<String> log) throws IOException {
        var token = cancel == null ? new KuboClient.CancellationToken() : cancel;
        Consumer<String> report = log == null ? ignored -> {} : log;
        token.throwIfCancelled();
        var key = ChickPkgKeyStore.loadKey(dataDir, keyName);
        if (dataDir.toRealPath().startsWith(packageDir.toRealPath()))
            throw new IOException("Keep the signing keystore outside the package folder");
        report.accept("Signing " + packageDir.getFileName());
        var signature = PackageSigner.signLocalPackage(packageDir, key);
        token.throwIfCancelled();
        var scan = BgaClassifier.scanLocalPackage(packageDir);
        if (!signature.filesDigest().equals(PackageSigner.computeFilesDigest(scan.files())))
            throw new IOException("Package changed while signing");
        var paths = new ArrayList<>(scan.files().keySet());
        paths.add(PackageSigner.SIG_FILE_NAME);
        Collections.sort(paths);
        long totalBytes = 0;
        for (String path : paths) {
            token.throwIfCancelled();
            totalBytes += Files.size(PathSafety.resolveContained(packageDir, path));
        }
        report.accept("Uploading " + paths.size() + " files (" + totalBytes + " bytes)");
        try (var kubo = new PackageService(dataDir, gameDir).openKubo()) {
            String cid = kubo.addDirectory(packageDir, paths, true, token,
                    (index, path) -> report.accept(index + " " + path));
            report.accept("CID " + cid);
            var meta = scan.metadata();
            String mfsPath = "";
            try {
                mfsPath = kubo.mfsLink(DEFAULT_MFS_DIR, meta.name, cid);
                report.accept("MFS " + mfsPath);
            } catch (IOException mfsErr) {
                // Best-effort: MFS exposure makes the package visible in IPFS Desktop Files tab without blocking publish.
                report.accept("MFS skipped: " + mfsErr.getMessage());
            }
            String ipnsId = key.ipnsId();
            if (publishIpns) {
                token.throwIfCancelled();
                String existing = kubo.keyList().get(key.name());
                if (existing != null && !ipnsId.equals(existing)) {
                    throw new IOException("Kubo already has a different key named '" + key.name() + "'");
                }
                if (existing == null) {
                    token.throwIfCancelled();
                    String imported = kubo.keyImportPkcs8Pem(key.name(), ChickPkgKeyStore.toPkcs8Pem(key));
                    if (!ipnsId.equals(imported)) throw new IOException("Imported Kubo key ID mismatch");
                }
                token.throwIfCancelled();
                String lifetime = ipnsLifetime == null || ipnsLifetime.isBlank() ? "8760h" : ipnsLifetime;
                try {
                    ipnsId = kubo.namePublish(cid, key.name(), lifetime);
                } catch (IOException e) {
                    throw new IOException("IPNS publish failed (CID already uploaded & pinned: " + cid + "): " + e.getMessage(), e);
                }
                report.accept("IPNS " + ipnsId);
            }
            return new PublishResult(meta.id, meta.name, meta.version, cid, ipnsId, publishIpns,
                    paths.size(), totalBytes, key.name(), mfsPath);
        }
    }

    public static void addCidSubscription(Path dataDir, String id, String name, String address) throws IOException {
        if (!"cid".equals(KuboClient.parseAddress(address).kind())) throw new IOException("Expected a CID");
        if (id == null || id.isBlank()) throw new IOException("Missing subscription ID");
        try (var lock = ChickPkgConfig.acquireDataLock(dataDir)) {
            var cfg = ChickPkgConfig.load(dataDir);
            var sub = new ChickPkgConfig.Subscription(id.trim(), PathSafety.validatePackageName(name),
                    address.trim(), true);
            cfg.subscriptions.removeIf(old -> old.id().equals(sub.id()));
            cfg.subscriptions.add(sub);
            ChickPkgConfig.fromMap(cfg.toMap(null));
            cfg.saveLocked(dataDir);
        }
    }
}
