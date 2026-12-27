package chickpkg.pkg;

import chickpkg.crypto.PackageSigner;
import chickpkg.ipfs.KuboClient;
import chickpkg.ipfs.PathSafety;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * High-level orchestration for subscriptions (sync / unpin / status) and on-demand song downloads.
 */
public final class PackageService {
    public static final long MAX_CHART_BYTES = 64L << 20; // Matches host DownloadedChartValidator.MAX_CHART_BYTES

    public record SyncSummary(
            String id,
            String name,
            String resolvedCid,
            boolean upToDate,
            int downloadedFiles,
            int deletedFiles,
            int origBackups,
            List<Path> addedCharts,
            List<String> warnings
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("name", name);
            m.put("resolvedCid", resolvedCid);
            m.put("upToDate", upToDate);
            m.put("downloadedFiles", downloadedFiles);
            m.put("deletedFiles", deletedFiles);
            m.put("origBackups", origBackups);
            m.put("addedCharts", addedCharts.stream().map(Path::toString).toList());
            m.put("warnings", warnings);
            return m;
        }
    }

    public record DownloadOutcome(List<Path> matchedCharts, List<Path> allCharts) {}

    private final Path dataDir;
    private final Path gameBaseDir;
    private final ChickPkgManifest.Limits limits;

    public PackageService(Path dataDir, Path gameBaseDir) {
        this(dataDir, gameBaseDir, ChickPkgManifest.Limits.DEFAULT);
    }

    public PackageService(Path dataDir, Path gameBaseDir, ChickPkgManifest.Limits limits) {
        this.dataDir = dataDir.toAbsolutePath().normalize();
        this.gameBaseDir = gameBaseDir.toAbsolutePath().normalize();
        this.limits = limits;
    }

    private record ConfigStamp(Path file, java.nio.file.attribute.FileTime modified, long size, Object key) {}
    private ConfigStamp stamp;
    private ChickPkgConfig cached;

    private synchronized ChickPkgConfig config() throws IOException {
        Path file = dataDir.resolve("config.toml");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) file = dataDir.resolve("config.json");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            stamp = null;
            return ChickPkgConfig.load(dataDir);
        }
        var attr = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class);
        var current = new ConfigStamp(file, attr.lastModifiedTime(), attr.size(), attr.fileKey());
        if (!current.equals(stamp)) {
            cached = ChickPkgConfig.load(dataDir);
            stamp = current;
        }
        return cached;
    }

    public KuboClient openKubo() throws IOException {
        return openKubo(config());
    }

    public KuboClient openKubo(ChickPkgConfig cfg) throws IOException {
        String token = cfg.kuboBearerToken;
        if (!cfg.authTokenEnv.isEmpty() && (token == null || token.isBlank())) {
            String envVal = System.getenv(cfg.authTokenEnv);
            if (envVal == null || envVal.isBlank()) {
                throw new IOException("Environment variable " + cfg.authTokenEnv + " is not set");
            }
            token = envVal.trim();
        }
        return new KuboClient(
                URI.create(cfg.kuboEndpoint),
                token,
                cfg.localNodeOnly,
                KuboClient.DEFAULT_CONTROL_TIMEOUT,
                KuboClient.DEFAULT_STREAM_IDLE_TIMEOUT
        );
    }

    public KuboClient.VersionInfo checkVersion() throws IOException {
        ChickPkgConfig cfg = config();
        try (KuboClient kubo = openKubo(cfg)) {
            return kubo.version();
        }
    }

    public List<SyncSummary> syncSubscriptions(
            String targetIdOrNull,
            KuboClient.CancellationToken cancel,
            KuboClient.ProgressCallback progress
    ) throws IOException {
        try (AutoCloseable ignored = ChickPkgConfig.acquireDataLock(dataDir)) {
            ChickPkgConfig cfg = config();
            Path ipfsRoot = cfg.resolveIpfsRoot(gameBaseDir);
            List<SyncSummary> results = new ArrayList<>();
            List<Path> allAddedCharts = new ArrayList<>();
            try (KuboClient kubo = openKubo(cfg)) {
                WalUpdater updater = new WalUpdater(dataDir, ipfsRoot, kubo, limits, WalUpdater.FaultInjector.NONE);
                updater.recoverIfNeeded();
                ChickPkgConfig.State state = ChickPkgConfig.State.load(dataDir);
                cfg.updateSubscriptions(state, dataDir);
                for (ChickPkgConfig.Subscription sub : cfg.subscriptions) {
                    if (!sub.enabled()) continue;
                    if (targetIdOrNull != null && !targetIdOrNull.isBlank() && !sub.id().equals(targetIdOrNull)) {
                        continue;
                    }
                    SyncSummary s = syncOne(sub, cfg, state, ipfsRoot, kubo, updater, cancel, progress);
                    results.add(s);
                    allAddedCharts.addAll(s.addedCharts());
                }
            }
            if (!allAddedCharts.isEmpty()) {
                ChickPkgConfig.appendPendingAddedChartsLocked(dataDir, allAddedCharts);
            }
            return results;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    private SyncSummary syncOne(
            ChickPkgConfig.Subscription sub,
            ChickPkgConfig cfg,
            ChickPkgConfig.State state,
            Path ipfsRoot,
            KuboClient kubo,
            WalUpdater updater,
            KuboClient.CancellationToken cancel,
            KuboClient.ProgressCallback progress
    ) throws IOException {
        ChickPkgConfig.State.PackageRecord rec = state.packages.get(sub.id());
        if (rec == null) {
            rec = new ChickPkgConfig.State.PackageRecord();
            rec.id = sub.id();
            rec.name = PathSafety.validatePackageName(sub.name());
        } else {
            // Keep the WAL rollback snapshot independent of the candidate signer and CID.
            rec = ChickPkgConfig.State.PackageRecord.fromMap(sub.id(), rec.toMap());
        }
        rec.address = sub.source();
        KuboClient.ParsedAddress parsed = KuboClient.parseAddress(sub.source());
        String resolvedCid;
        List<String> extraWarnings = new ArrayList<>();
        if ("cid".equals(parsed.kind())) {
            resolvedCid = parsed.target();
        } else {
            try {
                resolvedCid = kubo.resolveName(parsed.target());
            } catch (IOException e) {
                if (rec.lastCid != null && !rec.lastCid.isBlank()) {
                    extraWarnings.add("Name resolution failed; keeping cached CID " + rec.lastCid + ": " + e.getMessage());
                    return new SyncSummary(sub.id(), rec.name, rec.lastCid, true, 0, 0, 0, List.of(), extraWarnings);
                }
                throw e;
            }
        }

        rec.lifecycle = ChickPkgConfig.PackageLifecycle.SYNCING;
        // Older state omitted excluded files, so refresh the manifest when that information is absent.
        boolean same = resolvedCid.equals(rec.lastCid) && !rec.files.isEmpty();
        ChickPkgManifest manifest;
        if (!same && rec.lastCid != null && !rec.lastCid.isBlank())
            rec.lifecycle = ChickPkgConfig.PackageLifecycle.UPDATE_AVAILABLE;
        String trusted = "ipns".equals(parsed.kind()) && parsed.target().startsWith("k51")
                ? parsed.target() : rec.trustedIpnsId;
        var links = kubo.listDir(resolvedCid, false);
        boolean signed = links.stream().anyMatch(l -> PackageSigner.SIG_FILE_NAME.equals(l.name()));
        if (!signed && !trusted.isBlank()) throw new IOException("Missing signature for trusted package");
        if (!signed && same && (rec.includeBga || rec.tracksExclusions)) {
            Map<String, ChickPkgManifest.FileEntry> files = new LinkedHashMap<>();
            rec.files.forEach((path, f) -> files.put(path, new ChickPkgManifest.FileEntry(
                    path, f.fileSize(), f.sha256(), f.category(), f.preserve())));
            manifest = new ChickPkgManifest(ChickPkgManifest.SCHEMA_VERSION, rec.id, rec.name, "",
                    "", List.of(), files, List.of());
        } else {
            manifest = readManifest(kubo, resolvedCid, rec.id, rec.name, cancel, links, signed ? rec : null, trusted);
        }
        extraWarnings.addAll(manifest.cp932Warnings.stream().map(p -> "Non-CP932 path (LR2 compatibility warning): " + p).toList());

        Path packageDir = PathSafety.validateContainedChildDir(ipfsRoot, PathSafety.validatePackageName(rec.name));
        ThreeWayDiff.DiffPlan plan = ThreeWayDiff.compute(rec.files, manifest.files, packageDir, cfg.includeBga, cfg.preserveOrig);
        rec.lifecycle = ChickPkgConfig.PackageLifecycle.APPLYING;
        WalUpdater.ApplyResult applied;
        try {
            applied = updater.apply(state, rec, resolvedCid, manifest, plan, cfg.seeding, cfg.includeBga, cancel, progress);
        } catch (IOException | RuntimeException failure) {
            // Roll back incomplete moves before the failed job becomes visible to the caller.
            try {
                updater.recoverIfNeeded();
            } catch (IOException | RuntimeException recovery) {
                failure.addSuppressed(recovery);
            }
            throw failure;
        }
        List<String> allWarnings = new ArrayList<>(extraWarnings);
        allWarnings.addAll(applied.warnings());
        return new SyncSummary(
                sub.id(),
                rec.name,
                resolvedCid,
                same && applied.downloadedFiles() == 0 && applied.deletedFiles() == 0,
                applied.downloadedFiles(),
                applied.deletedFiles(),
                applied.origBackups(),
                applied.addedOrUpdatedCharts(),
                allWarnings
        );
    }

    /**
     * Release pins owned by this subscription without changing the global seeding policy.
     */
    public void unpinSubscription(String id) throws IOException {
        try (AutoCloseable ignored = ChickPkgConfig.acquireDataLock(dataDir)) {
            ChickPkgConfig cfg = config();
            ChickPkgConfig.State state = ChickPkgConfig.State.load(dataDir);
            ChickPkgConfig.State.PackageRecord rec = state.packages.get(id);

            if (rec == null || ((rec.pinnedCid == null || rec.pinnedCid.isBlank()) && rec.directPins.isEmpty())) return;
            try (KuboClient kubo = openKubo(cfg)) {
                WalUpdater.reconcilePins(kubo, state, rec, "", Set.of(), null);
            }
            state.save(dataDir);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    /**
     * Handles an on-demand protocol v1 download request safely:
     * - On-demand CID downloads own their own cid-<prefix> folder (prevents remote manifest hijacking existing folders)
     * - appendIpfs stages all files, verifies requested chart hash first, and never overwrites existing files without backup
     */
    public DownloadOutcome downloadByRequest(
            String sha256,
            String md5,
            String ipfsHint,
            String appendIpfsHint,
            List<String> parentMd5,
            KuboClient.CancellationToken cancel,
            KuboClient.ProgressCallback progress
    ) throws IOException {
        try (AutoCloseable ignored = ChickPkgConfig.acquireDataLock(dataDir)) {
            ChickPkgConfig cfg = config();
            Path ipfsRoot = cfg.resolveIpfsRoot(gameBaseDir);
            PathSafety.rejectSymlinkOrReparsePoint(ipfsRoot);
            Files.createDirectories(ipfsRoot);

            new WalUpdater(dataDir, ipfsRoot, null).recoverIfNeeded();
            ChickPkgConfig.State state = ChickPkgConfig.State.load(dataDir);
            Path existing = findExistingChart(state, ipfsRoot, sha256, md5);
            if (existing != null) {
                return new DownloadOutcome(List.of(existing), List.of(existing));
            }

            if ((ipfsHint == null || ipfsHint.isBlank()) && (appendIpfsHint == null || appendIpfsHint.isBlank())) {
                throw new NotFoundException("No IPFS hint or subscribed package match for requested chart");
            }

            try (KuboClient kubo = openKubo(cfg)) {
                WalUpdater updater = new WalUpdater(dataDir, ipfsRoot, kubo, limits, WalUpdater.FaultInjector.NONE);
                updater.recoverIfNeeded();

                Path baseDir = null;
                List<Path> allCharts = new ArrayList<>();

                if (ipfsHint != null && !ipfsHint.isBlank()) {
                    KuboClient.ParsedAddress parsed = KuboClient.parseAddress(ipfsHint);
                    String cid = "cid".equals(parsed.kind()) ? parsed.target() : kubo.resolveName(parsed.target());
                    // Derive folder strictly from cid-<prefix>, NOT remote manifest.name
                    String pkgId = "cid-" + cid.substring(0, Math.min(16, cid.length()));
                    ChickPkgManifest manifest = fetchOrSynthesizeManifest(kubo, cid, pkgId, pkgId, cancel);
                    ChickPkgConfig.State.PackageRecord rec = state.packages.getOrDefault(pkgId, new ChickPkgConfig.State.PackageRecord());
                    rec.id = pkgId;
                    rec.name = pkgId;
                    rec.address = ipfsHint;
                    baseDir = PathSafety.validateContainedChildDir(ipfsRoot, pkgId);
                    ThreeWayDiff.DiffPlan plan = ThreeWayDiff.compute(rec.files, manifest.files, baseDir, cfg.includeBga, cfg.preserveOrig);
                    WalUpdater.ApplyResult applied = updater.apply(state, rec, cid, manifest, plan, cfg.seeding, cfg.includeBga, cancel, progress);
                    allCharts.addAll(applied.addedOrUpdatedCharts());
                    collectChartsUnder(baseDir, allCharts);
                }

                if (appendIpfsHint != null && !appendIpfsHint.isBlank()) {
                    if (baseDir == null) {
                        baseDir = findBaseFolderByParentMd5(state, ipfsRoot, parentMd5);
                    }
                    if (baseDir == null) {
                        throw new PolicyRefusedException("Diff package requires base song folder (org_md5 not found locally)");
                    }
                    List<Path> diffCharts = stageAndCommitAppendIpfs(
                            kubo, ipfsRoot, baseDir, appendIpfsHint, sha256, md5, cfg.preserveOrig, cancel, progress);
                    allCharts.addAll(diffCharts);
                }

                LinkedHashSet<Path> uniqueAll = new LinkedHashSet<>(allCharts);
                List<Path> matched = new ArrayList<>();
                for (Path p : uniqueAll) {
                    if (matchesChartHash(p, sha256, md5)) {
                        matched.add(p);
                    }
                }
                if (matched.isEmpty()) {
                    throw new NotFoundException("Downloaded IPFS content did not contain requested chart hash");
                }
                return new DownloadOutcome(List.copyOf(matched), new ArrayList<>(uniqueAll));
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    /**
     * Stages an entire appendIpfs diff (single file or nested directory) in an isolated staging dir,
     * verifies the requested chart hash BEFORE touching baseDir, backs up colliding files to .orig if enabled,
     * and rolls back earlier moves if the commit fails.
     */
    private List<Path> stageAndCommitAppendIpfs(
            KuboClient kubo,
            Path ipfsRoot,
            Path baseDir,
            String appendIpfsHint,
            String sha256,
            String md5,
            boolean preserveOrig,
            KuboClient.CancellationToken cancel,
            KuboClient.ProgressCallback progress
    ) throws IOException {
        PathSafety.rejectSymlinkOrReparsePoint(baseDir);
        KuboClient.ParsedAddress diffAddr = KuboClient.parseAddress(appendIpfsHint);
        String diffCid = "cid".equals(diffAddr.kind()) ? diffAddr.target() : kubo.resolveName(diffAddr.target());
        String stageName = ".staging-diff-" + diffCid.substring(0, Math.min(16, diffCid.length()));
        Path stagingDir = PathSafety.validateContainedChildDir(ipfsRoot, stageName);
        WalUpdater.deleteTree(stagingDir);
        Files.createDirectories(stagingDir);

        Map<String, Path> stagedRelToFile = new LinkedHashMap<>();
        try {
            List<KuboClient.LsLink> links = kubo.listDir(diffCid, true);
            long cumulative = 0;
            if (links.isEmpty()) {
                Path tmp = stagingDir.resolve("single-payload");
                KuboClient.CatResult res = kubo.catToFile(diffCid, tmp, MAX_CHART_BYTES, null, null, cancel, progress);
                cumulative += res.bytes();
                String ext = looksLikeJson(tmp) ? ".bmson" : ".bms";
                String rel = PathSafety.normalizeRelativePath(diffCid.substring(0, Math.min(20, diffCid.length())) + ext);
                Path finalStaged = PathSafety.resolveContained(stagingDir, rel);
                ChickPkgConfig.moveWithBackoff(tmp, finalStaged);
                stagedRelToFile.put(rel, finalStaged);
            } else {
                Map<String, ChickPkgManifest.FileEntry> tree = new LinkedHashMap<>();
                walkLsTree(kubo, diffCid, "", tree, new ArrayList<>());
                PathSafety.checkCaseCollisions(tree.keySet());
                for (String rel : tree.keySet()) {
                    if (cancel != null) cancel.throwIfCancelled();
                    long remaining = limits.maxPackageDownloadBytes() - cumulative;
                    Path staged = PathSafety.resolveContained(stagingDir, rel);
                    long statSize = kubo.statFileSize(diffCid + "/" + rel);
                    KuboClient.CatResult res = kubo.catToFile(
                            diffCid + "/" + rel, staged, Math.min(limits.maxSingleFileBytes(), remaining),
                            statSize >= 0 ? statSize : null, null, cancel, progress);
                    cumulative += res.bytes();
                    stagedRelToFile.put(rel, staged);
                }
            }

            // Verify requested chart hash inside staging BEFORE modifying baseDir!
            boolean hasMatch = false;
            for (var e : stagedRelToFile.entrySet()) {
                if (PathSafety.isChartPath(e.getKey()) && matchesChartHash(e.getValue(), sha256, md5)) {
                    hasMatch = true;
                    break;
                }
            }
            if (!hasMatch) {
                throw new NotFoundException("appendIpfs payload did not contain requested chart hash");
            }

            return commitAppend(baseDir, stagedRelToFile, preserveOrig);
        } finally {
            WalUpdater.deleteTree(stagingDir);
        }
    }

    private record AppendMove(Path staged, Path target, Path backup) {}

    @FunctionalInterface
    private interface UndoAppend {
        void run() throws IOException;
    }

    private static List<Path> commitAppend(Path baseDir, Map<String, Path> staged, boolean preserveOrig)
            throws IOException {
        List<AppendMove> moves = new ArrayList<>();
        List<Path> charts = new ArrayList<>();
        Set<Path> backups = new HashSet<>();
        Set<Path> directories = new LinkedHashSet<>();
        for (var entry : staged.entrySet()) {
            Path target = PathSafety.resolveContained(baseDir, entry.getKey());
            collectMissingParents(target.getParent(), directories);
            Path backup = null;
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                if (!preserveOrig || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new PolicyRefusedException("Refusing to overwrite existing file in base folder: " + entry.getKey());
                }
                backup = WalUpdater.nextOrigPath(target);
                backups.add(backup);
            }
            moves.add(new AppendMove(entry.getValue(), target, backup));
            if (PathSafety.isChartPath(entry.getKey())) charts.add(target.toAbsolutePath().normalize());
        }

        for (AppendMove move : moves) {
            if (backups.contains(move.target()) || (move.backup() != null && directories.contains(move.backup()))) {
                throw new IOException("Append conflicts with backup: " + move.target());
            }
        }
        applyAppend(moves, directories);
        return charts;
    }

    private static void collectMissingParents(Path parent, Set<Path> directories) throws IOException {
        Deque<Path> missing = new ArrayDeque<>();
        while (!directories.contains(parent) && Files.notExists(parent, LinkOption.NOFOLLOW_LINKS)) {
            missing.push(parent);
            parent = parent.getParent();
        }
        if (!directories.contains(parent) && !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
            throw new NotDirectoryException(parent.toString());
        }
        directories.addAll(missing);
    }

    private static void applyAppend(List<AppendMove> moves, Set<Path> directories) throws IOException {
        Deque<UndoAppend> undo = new ArrayDeque<>();
        try {
            for (Path dir : directories) {
                Files.createDirectory(dir);
                undo.push(() -> ChickPkgConfig.deleteWithBackoff(dir));
            }
            for (AppendMove move : moves) {
                Path target = move.target();
                if (move.backup() != null) {
                    Files.move(target, move.backup());
                    undo.push(() -> ChickPkgConfig.moveWithBackoff(move.backup(), target));
                }
                Files.move(move.staged(), target);
                if (move.backup() == null) undo.push(() -> ChickPkgConfig.deleteWithBackoff(target));
            }
        } catch (IOException | RuntimeException failure) {
            for (UndoAppend action : undo) {
                try {
                    action.run();
                } catch (IOException | RuntimeException rollback) {
                    failure.addSuppressed(rollback);
                }
            }
            throw failure;
        }
    }

    private ChickPkgManifest fetchOrSynthesizeManifest(
            KuboClient kubo,
            String rootCid,
            String fallbackId,
            String fallbackName,
            KuboClient.CancellationToken cancel
    ) throws IOException {
        return readManifest(kubo, rootCid, fallbackId, fallbackName, cancel, kubo.listDir(rootCid, false), null, "");
    }

    private ChickPkgManifest readManifest(KuboClient kubo, String rootCid, String fallbackId, String fallbackName,
            KuboClient.CancellationToken cancel, List<KuboClient.LsLink> topLinks,
            ChickPkgConfig.State.PackageRecord signedRecord, String trusted) throws IOException {
        if (topLinks.stream().anyMatch(l -> ChickPkgToml.FILE_NAME.equals(l.name()) && !l.isDirectory())) {
            var meta = ChickPkgToml.parse(kubo.catString(rootCid + "/" + ChickPkgToml.FILE_NAME,
                    KuboClient.MAX_MANIFEST_BYTES, cancel));
            Map<String, ChickPkgManifest.FileEntry> tree = new LinkedHashMap<>();
            walkLsTree(kubo, rootCid, "", tree, new ArrayList<>(), meta);
            PathSafety.checkCaseCollisions(tree.keySet());
            long[] remaining = { limits.maxPackageDownloadBytes() };
            var result = BgaClassifier.classify(meta, List.copyOf(tree.keySet()), List.of(), null, rel -> {
                byte[] bytes = kubo.catBytes(rootCid + "/" + rel,
                        Math.min(remaining[0], Math.min(MAX_CHART_BYTES, limits.maxSingleFileBytes())), cancel);
                remaining[0] -= bytes.length;
                return bytes;
            });
            var files = new LinkedHashMap<>(result.files());
            if (signedRecord != null) {
                // Remote classification has no local file sizes or hashes. Stream even policy-excluded files.
                long budget = Math.min(limits.maxTotalExtractBytes(), limits.maxPackageDownloadBytes());
                for (var entry : files.entrySet()) {
                    var f = entry.getValue();
                    var hash = kubo.hashFile(rootCid + "/" + f.path(), Math.min(budget, limits.maxSingleFileBytes()), cancel);
                    budget -= hash.bytes();
                    entry.setValue(new ChickPkgManifest.FileEntry(f.path(), hash.bytes(), hash.sha256(), f.category(), f.preserve()));
                }
            }
            var manifest = new ChickPkgManifest(ChickPkgManifest.SCHEMA_VERSION, meta.id, meta.name, meta.version,
                    "", List.of(), files, result.cp932Warnings());
            if (signedRecord != null) verifyRemote(kubo, rootCid, manifest, meta.subpackages, signedRecord, trusted, cancel);
            return manifest;
        }
        boolean hasManifest = topLinks.stream().anyMatch(l -> "chick-pkg.json".equals(l.name()) && !l.isDirectory());
        if (hasManifest) {
            String raw = kubo.catString(rootCid + "/chick-pkg.json", KuboClient.MAX_MANIFEST_BYTES, cancel);
            var manifest = ChickPkgManifest.parse(raw, limits);
            if (signedRecord != null) {
                if (manifest.files.containsKey(PackageSigner.SIG_FILE_NAME))
                    throw new IOException("Manifest must not install its own signature as payload");
                verifyRemote(kubo, rootCid, manifest, List.of(), signedRecord, trusted, cancel);
            }
            return manifest;
        }

        if (signedRecord != null) throw new IOException("Signed package requires a manifest");
        // Legacy CID without chick-pkg.json: traverse with resolve-type=true
        Map<String, ChickPkgManifest.FileEntry> files = new LinkedHashMap<>();
        List<String> cp932Warnings = new ArrayList<>();
        walkLsTree(kubo, rootCid, "", files, cp932Warnings);
        if (files.isEmpty()) {
            throw new IOException("No files found in IPFS CID: " + rootCid);
        }
        PathSafety.checkCaseCollisions(files.keySet());
        return new ChickPkgManifest(
                ChickPkgManifest.SCHEMA_VERSION,
                PathSafety.validatePackageName(fallbackId),
                PathSafety.validatePackageName(fallbackName),
                "legacy",
                "",
                List.of(),
                files,
                cp932Warnings
        );
    }

    private static void verifyRemote(KuboClient kubo, String cid, ChickPkgManifest manifest,
            List<ChickPkgToml.SubpackageRef> children, ChickPkgConfig.State.PackageRecord candidate,
            String trusted, KuboClient.CancellationToken cancel) throws IOException {
        if (!candidate.trustedIpnsId.isBlank() && trusted.startsWith("k51") && !candidate.trustedIpnsId.equals(trusted))
            throw new IOException("Signer key changed from previously trusted IPNS ID");
        var json = kubo.catString(cid + "/" + PackageSigner.SIG_FILE_NAME, KuboClient.MAX_MANIFEST_BYTES, cancel);
        try {
            var envelope = PackageSigner.parseEnvelope(json);
            var result = PackageSigner.verifyEnvelope(envelope, manifest.id,
                    PackageSigner.computeFilesDigest(manifest.files), children, trusted);
            if (!result.valid()) throw new IOException("Signature verification failed: " + result.reason());
            if (!envelope.version().equals(manifest.version)) throw new IOException("Signed version mismatch");
            if (!candidate.authenticatedPackageId.isBlank() && !candidate.authenticatedPackageId.equals(envelope.id()))
                throw new IOException("Signed package ID differs from previously authenticated package ID");
            if (candidate.signedAtEpochMs > 0 && envelope.signedAtEpochMs() < candidate.signedAtEpochMs)
                throw new IOException("Signed package rollback rejected: signed_at older than installed version");
            candidate.trustedIpnsId = result.ipnsId();
            candidate.keyScope = result.keyScope().wireValue();
            candidate.signedAtEpochMs = envelope.signedAtEpochMs();
            candidate.authenticatedPackageId = envelope.id();
        } catch (IllegalArgumentException e) {
            throw new IOException("Malformed signature", e);
        }
    }

    private void walkLsTree(
            KuboClient kubo,
            String cid,
            String prefix,
            Map<String, ChickPkgManifest.FileEntry> out,
            List<String> cp932Warnings
    ) throws IOException {
        walkLsTree(kubo, cid, prefix, out, cp932Warnings, null);
    }

    private void walkLsTree(KuboClient kubo, String cid, String prefix,
            Map<String, ChickPkgManifest.FileEntry> out, List<String> cp932Warnings, ChickPkgToml meta) throws IOException {
        List<KuboClient.LsLink> links = kubo.listDir(cid, true);
        if (meta != null && !meta.absorbNested && !prefix.isEmpty() && links.stream().anyMatch(l ->
                ChickPkgToml.FILE_NAME.equalsIgnoreCase(l.name()) && !l.isDirectory())) return;
        for (KuboClient.LsLink link : links) {
            String rawRel = prefix.isEmpty() ? link.name() : prefix + "/" + link.name();
            String rel = PathSafety.normalizeRelativePath(rawRel);
            boolean isDir = link.isDirectory();
            if (link.isUnknownType()) {
                // Defensive fallback if an endpoint ignores resolve-type=true
                isDir = !kubo.listDir(link.hash(), true).isEmpty();
            }
            if (isDir) {
                if (meta != null && meta.subpackages.stream().anyMatch(s -> s.path().equalsIgnoreCase(rel))) continue;
                walkLsTree(kubo, link.hash(), rel, out, cp932Warnings, meta);
            } else {
                if (meta != null && (PackageSigner.SIG_FILE_NAME.equals(link.name())
                        || (!prefix.isEmpty() && ChickPkgToml.FILE_NAME.equals(link.name())))) continue;
                if (out.size() >= limits.maxEntries()) {
                    throw new IOException("Entry count exceeds limit (" + limits.maxEntries() + ")");
                }
                ChickPkgManifest.Category cat = PathSafety.isChartPath(rel)
                        ? ChickPkgManifest.Category.CHART
                        : ChickPkgManifest.Category.OTHER;
                out.put(rel, new ChickPkgManifest.FileEntry(rel, -1L, "", cat, false));
                if (!PathSafety.isCp932Encodable(rel)) cp932Warnings.add(rel);
            }
        }
    }

    private static Path findExistingChart(ChickPkgConfig.State state, Path ipfsRoot, String sha256, String md5) {
        for (ChickPkgConfig.State.PackageRecord rec : state.packages.values()) {
            String rel = null;
            if (sha256 != null) rel = rec.chartHashIndex.get("sha256:" + sha256.toLowerCase(Locale.ROOT));
            if (rel == null && md5 != null) rel = rec.chartHashIndex.get("md5:" + md5.toLowerCase(Locale.ROOT));
            if (rel != null) {
                try {
                    Path p = PathSafety.resolveContained(ipfsRoot.resolve(rec.name), rel);
                    if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) && matchesChartHash(p, sha256, md5)) {
                        return p.toAbsolutePath().normalize();
                    }
                } catch (IOException ignored) {}
            }
        }
        return null;
    }

    private static Path findBaseFolderByParentMd5(ChickPkgConfig.State state, Path ipfsRoot, List<String> parentMd5) {
        if (parentMd5 == null || parentMd5.isEmpty()) return null;
        for (String h : parentMd5) {
            Path p = findExistingChart(state, ipfsRoot, null, h);
            if (p != null) return p.getParent();
        }
        return null;
    }

    private static void collectChartsUnder(Path dir, List<Path> out) throws IOException {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return;
        try (var walk = Files.walk(dir)) {
            walk.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .filter(p -> PathSafety.isChartPath(p.getFileName().toString()))
                    .map(p -> p.toAbsolutePath().normalize())
                    .forEach(out::add);
        }
    }

    /** Skips optional UTF-8 BOM (EF BB BF) and leading whitespace before checking for JSON '{'. */
    private static boolean looksLikeJson(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] head = in.readNBytes(64);
            int idx = 0;
            if (head.length >= 3 && (head[0] & 0xFF) == 0xEF && (head[1] & 0xFF) == 0xBB && (head[2] & 0xFF) == 0xBF) {
                idx = 3;
            }
            while (idx < head.length) {
                int b = head[idx++] & 0xFF;
                if (b == ' ' || b == '\t' || b == '\r' || b == '\n') continue;
                return b == '{';
            }
        }
        return false;
    }

    /** MD5 is strictly a legacy non-cryptographic BMS chart-table lookup key, never used for package integrity or signing. */
    @SuppressWarnings("java:S4790")
    public static String md5OfFile(Path file) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] buf = new byte[64 * 1024];
            try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                int n;
                while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (IOException | NoSuchAlgorithmException e) {
            return null;
        }
    }

    private static boolean matchesChartHash(Path file, String sha256, String md5) {
        try {
            if (Files.size(file) > MAX_CHART_BYTES) return false;
            if (sha256 == null || sha256.isBlank()) {
                return md5 != null && md5.equalsIgnoreCase(md5OfFile(file));
            }
            MessageDigest s256 = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                int n;
                while ((n = in.read(buf)) > 0) s256.update(buf, 0, n);
            }
            return sha256.equalsIgnoreCase(HexFormat.of().formatHex(s256.digest()));
        } catch (IOException | NoSuchAlgorithmException e) {
            return false;
        }
    }

    public static final class NotFoundException extends IOException {
        public NotFoundException(String msg) { super(msg); }
    }

    public static final class PolicyRefusedException extends IOException {
        public PolicyRefusedException(String msg) { super(msg); }
    }
}
