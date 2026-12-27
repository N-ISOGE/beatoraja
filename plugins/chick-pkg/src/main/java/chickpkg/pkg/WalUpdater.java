package chickpkg.pkg;

import chickpkg.ipfs.KuboClient;
import chickpkg.ipfs.PathSafety;
import chickpkg.json.MiniJson;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;

/**
 * 4-stage WAL updater (STAGING -> BACKUP_OLD -> MOVED_NEW -> COMMITTED) with:
 * - Relative targets in tx.journal reconstructed from validated ipfsRoot/packageName
 * - Symlink & NTFS junction rejection on roots and all paths
 * - Separate staging/payload and staging/rollback directories
 * - Pre-journaled createdTargets + previous PackageRecord snapshot before moves
 * - NTFS backoff retries on backup, move, delete; journal retained if recovery fails
 * - Actual legacy SHA-256 & byte-size persistence and BGA exclusion tracking
 */
public final class WalUpdater {
    public enum Stage { STAGING, BACKUP_OLD, MOVED_NEW, COMMITTED }

    @FunctionalInterface
    public interface FaultInjector {
        void beforeStageTransition(Stage nextStage) throws IOException;
        FaultInjector NONE = next -> {};
    }

    public record ApplyResult(
            List<Path> addedOrUpdatedCharts,
            int downloadedFiles,
            int deletedFiles,
            int origBackups,
            List<String> warnings
    ) {}

    private final Path dataDir;
    private final Path ipfsRoot;
    private final KuboClient kubo;
    private final ChickPkgManifest.Limits limits;
    private final FaultInjector faultInjector;

    public WalUpdater(Path dataDir, Path ipfsRoot, KuboClient kubo) {
        this(dataDir, ipfsRoot, kubo, ChickPkgManifest.Limits.DEFAULT, FaultInjector.NONE);
    }

    public WalUpdater(
            Path dataDir,
            Path ipfsRoot,
            KuboClient kubo,
            ChickPkgManifest.Limits limits,
            FaultInjector faultInjector
    ) {
        this.dataDir = dataDir.toAbsolutePath().normalize();
        this.ipfsRoot = ipfsRoot.toAbsolutePath().normalize();
        this.kubo = kubo;
        this.limits = limits;
        this.faultInjector = faultInjector == null ? FaultInjector.NONE : faultInjector;
    }

    public Path journalFile() {
        return dataDir.resolve("tx.journal");
    }

    /**
     * Recovers any incomplete transaction using strictly validated relative paths under ipfsRoot.
     * Refuses invalid journals without performing filesystem deletions.
     * Retains tx.journal if any restore/delete fails.
     */
    public boolean recoverIfNeeded() throws IOException {
        Path jf = journalFile();
        if (!Files.isRegularFile(jf, LinkOption.NOFOLLOW_LINKS)) return false;

        Map<String, Object> j;
        try {
            j = MiniJson.parseObject(Files.readString(jf, StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            throw new IOException("Corrupt tx.journal refused: " + e.getMessage(), e);
        }

        if (j.containsKey("ipfsRoot") && !ipfsRoot.toString().equals(j.get("ipfsRoot")))
            throw new IOException("Restore previous ipfs_root before journal recovery");
        String stageStr = MiniJson.asString(j, "stage");
        String rawPkgName = MiniJson.asString(j, "packageName");
        String pkgId = MiniJson.asString(j, "packageId");
        if (stageStr == null || rawPkgName == null) {
            throw new IOException("Invalid tx.journal missing stage or packageName");
        }
        Stage stage;
        try {
            stage = Stage.valueOf(stageStr);
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid tx.journal stage: " + stageStr);
        }

        // Reconstruct and validate roots strictly from trusted ipfsRoot + validated packageName
        String safePkgName = PathSafety.validatePackageName(rawPkgName);
        Path packageDir = PathSafety.validateContainedChildDir(ipfsRoot, safePkgName);
        Path stagingDir = PathSafety.validateContainedChildDir(ipfsRoot, ".staging-" + safePkgName);
        Path rollbackDir = stagingDir.resolve("rollback");

        if (stage == Stage.COMMITTED) {
            deleteTree(stagingDir);
            var state = ChickPkgConfig.State.load(dataDir);
            var rec = state.packages.get(pkgId);
            if (rec != null) {
                rec.lifecycle = ChickPkgConfig.PackageLifecycle.INSTALLED;
                state.save(dataDir);
            }
            ChickPkgConfig.deleteWithBackoff(jf);
            return true;
        }

        // Validate all rollback sources before removing any installed files.
        Map<Path, Path> restores = new LinkedHashMap<>();
        List<Object> backupRels = MiniJson.asList(j, "backups");
        if (backupRels != null) {
            for (Object item : backupRels) {
                if (!(item instanceof String rel)) throw new IOException("Invalid backups entry in tx.journal");
                Path target = PathSafety.resolveContained(packageDir, rel);
                Path backup = PathSafety.resolveContained(rollbackDir, rel);
                if (!Files.isRegularFile(backup, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Missing or invalid rollback backup: " + backup);
                }
                restores.put(target, backup);
            }
        }
        List<Object> createdRels = MiniJson.asList(j, "createdTargets");
        if (createdRels != null) {
            for (Object item : createdRels) {
                if (!(item instanceof String rel)) throw new IOException("Invalid createdTargets entry in tx.journal");
                Path target = PathSafety.resolveContained(packageDir, rel);
                ChickPkgConfig.deleteWithBackoff(target);
            }
        }
        for (var restore : restores.entrySet()) {
            Path target = restore.getKey();
            Files.createDirectories(target.getParent());
            // Retain the source in case a later restore fails and recovery is retried.
            ChickPkgConfig.copyWithBackoff(restore.getValue(), target);
        }

        // Restore previous state.json entry if it had been mutated
        if (pkgId != null && !pkgId.isBlank() && j.containsKey("prevRecord")) {
            ChickPkgConfig.State st = ChickPkgConfig.State.load(dataDir);
            Map<String, Object> prevRecMap = MiniJson.asObject(j, "prevRecord");
            if (prevRecMap == null) {
                st.packages.remove(pkgId);
            } else {
                st.packages.put(pkgId, ChickPkgConfig.State.PackageRecord.fromMap(pkgId, prevRecMap));
            }
            st.save(dataDir);
        }

        deleteTree(stagingDir);
        ChickPkgConfig.deleteWithBackoff(jf);
        return true;
    }

    public ApplyResult apply(
            ChickPkgConfig.State state,
            ChickPkgConfig.State.PackageRecord record,
            String targetCid,
            ChickPkgManifest manifest,
            ThreeWayDiff.DiffPlan plan,
            boolean shouldPin,
            boolean includeBga,
            KuboClient.CancellationToken cancel,
            KuboClient.ProgressCallback progress
    ) throws IOException {
        return apply(state, record, targetCid, manifest, plan,
                shouldPin ? ChickPkgConfig.Seeding.full_pack : ChickPkgConfig.Seeding.none, includeBga, cancel, progress);
    }

    public ApplyResult apply(ChickPkgConfig.State state, ChickPkgConfig.State.PackageRecord record,
            String targetCid, ChickPkgManifest manifest, ThreeWayDiff.DiffPlan plan,
            ChickPkgConfig.Seeding seeding, boolean includeBga, KuboClient.CancellationToken cancel,
            KuboClient.ProgressCallback progress) throws IOException {
        recoverIfNeeded();
        checkCancelled(cancel);

        String safePkgName = PathSafety.validatePackageName(record.name);
        PathSafety.rejectSymlinkOrReparsePoint(ipfsRoot);
        Files.createDirectories(ipfsRoot);
        Path packageDir = PathSafety.validateContainedChildDir(ipfsRoot, safePkgName);
        Path stagingDir = PathSafety.validateContainedChildDir(ipfsRoot, ".staging-" + safePkgName);
        Path payloadDir = stagingDir.resolve("payload");
        Path rollbackDir = stagingDir.resolve("rollback");

        if (plan.estimatedDownloadBytes() > limits.maxPackageDownloadBytes()) {
            throw new IOException("Planned download exceeds limit (" + limits.maxPackageDownloadBytes()
                    + " bytes): " + plan.estimatedDownloadBytes());
        }

        Files.createDirectories(packageDir);


        // Snapshot previous PackageRecord for exact state rollback on crash
        ChickPkgConfig.State.PackageRecord existingInState = state.packages.get(record.id);
        Map<String, Object> prevRecordSnapshot = existingInState == null ? null : existingInState.toMap();

        List<String> backupRels = new ArrayList<>();
        List<String> plannedCreatedRels = new ArrayList<>();
        List<Path> addedCharts = new ArrayList<>();
        List<String> warnings = new ArrayList<>(plan.warnings());
        Map<String, KuboClient.CatResult> downloadedResults = new LinkedHashMap<>();
        int downloaded = 0;
        int deleted = 0;
        int origBackups = 0;

        // Stage 1: STAGING (fetch into isolated payloadDir; verify size/hash/limits + force)
        writeJournal(Stage.STAGING, record.id, safePkgName, targetCid, backupRels, plannedCreatedRels, prevRecordSnapshot);
        deleteTree(stagingDir);
        Files.createDirectories(payloadDir);
        Files.createDirectories(rollbackDir);
        long cumulative = 0;
        for (ThreeWayDiff.PlannedAction act : plan.downloads()) {
            checkCancelled(cancel);
            ChickPkgManifest.FileEntry f = act.targetFile();
            Path stagedPath = PathSafety.resolveContained(payloadDir, f.path());
            String cidPath = targetCid + "/" + f.path();
            long remaining = limits.maxPackageDownloadBytes() - cumulative;
            long singleCap = Math.min(limits.maxSingleFileBytes(), remaining);
            Long expectedSize = f.fileSize() >= 0 ? f.fileSize() : null;
            if (expectedSize == null && (f.sha256() == null || f.sha256().isBlank())) {
                long statSize = kubo.statFileSize(cidPath);
                if (statSize >= 0) expectedSize = statSize;
            }
            KuboClient.CatResult res = kubo.catToFile(
                    cidPath,
                    stagedPath,
                    singleCap,
                    expectedSize,
                    f.sha256(),
                    cancel,
                    progress
            );
            downloadedResults.put(f.path(), res);
            cumulative += res.bytes();
            downloaded++;
        }

        // Pre-compute plannedCreatedRels BEFORE any move
        for (ThreeWayDiff.PlannedAction act : plan.downloads()) {
            Path targetPath = PathSafety.resolveContained(packageDir, act.path());
            if (!Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)) {
                plannedCreatedRels.add(act.path());
            }
        }

        // Stage 2: BACKUP_OLD (copy existing overwritten/deleted targets to rollbackDir + .orig copies)
        checkCancelled(cancel);
        faultInjector.beforeStageTransition(Stage.BACKUP_OLD);
        for (ThreeWayDiff.PlannedAction act : plan.actions()) {
            checkCancelled(cancel);
            if (act.kind() == ThreeWayDiff.ActionKind.DOWNLOAD_UPDATE
                    || act.kind() == ThreeWayDiff.ActionKind.BACKUP_ORIG_AND_UPDATE
                    || act.kind() == ThreeWayDiff.ActionKind.DELETE_MANAGED) {
                Path target = PathSafety.resolveContained(packageDir, act.path());
                if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                    if (act.kind() == ThreeWayDiff.ActionKind.DELETE_MANAGED) {
                        var previous = record.files.get(act.path());
                        if (previous == null) {
                            previous = record.files.entrySet().stream()
                                    .filter(e -> e.getKey().equalsIgnoreCase(act.path()))
                                    .map(Map.Entry::getValue).findFirst().orElse(null);
                        }
                        if (previous == null || !ThreeWayDiff.sha256OfFile(target).equalsIgnoreCase(previous.sha256()))
                            throw new IOException("Local file changed during staging: " + act.path());
                    }
                    Path rb = PathSafety.resolveContained(rollbackDir, act.path());
                    Files.createDirectories(rb.getParent());
                    ChickPkgConfig.copyWithBackoff(target, rb);
                    backupRels.add(act.path());

                    if (act.kind() == ThreeWayDiff.ActionKind.BACKUP_ORIG_AND_UPDATE) {
                        Path orig = nextOrigPath(target);
                        ChickPkgConfig.copyWithBackoff(target, orig);
                        origBackups++;
                    }
                }
            }
        }
        writeJournal(Stage.BACKUP_OLD, record.id, safePkgName, targetCid, backupRels, plannedCreatedRels, prevRecordSnapshot);

        // Stage 3: MOVED_NEW (move from payloadDir -> packageDir; delete obsolete managed files)
        checkCancelled(cancel);
        faultInjector.beforeStageTransition(Stage.MOVED_NEW);
        writeJournal(Stage.MOVED_NEW, record.id, safePkgName, targetCid, backupRels, plannedCreatedRels, prevRecordSnapshot);

        for (ThreeWayDiff.PlannedAction act : plan.downloads()) {
            checkCancelled(cancel);
            ChickPkgManifest.FileEntry f = act.targetFile();
            Path stagedPath = PathSafety.resolveContained(payloadDir, f.path());
            Path targetPath = PathSafety.resolveContained(packageDir, f.path());
            Files.createDirectories(targetPath.getParent());
            ChickPkgConfig.moveWithBackoff(stagedPath, targetPath);
            if (PathSafety.isChartPath(f.path())) {
                addedCharts.add(targetPath.toAbsolutePath().normalize());
            }
        }

        for (ThreeWayDiff.PlannedAction act : plan.deletions()) {
            checkCancelled(cancel);
            Path targetPath = PathSafety.resolveContained(packageDir, act.path());
            if (ChickPkgConfig.deleteWithBackoff(targetPath)) {
                deleted++;
            }
        }

        // Record why a file is absent independently of the current policy.
        checkCancelled(cancel);
        Set<String> userDeleted = new HashSet<>();
        Set<String> preserved = new HashSet<>();
        for (var action : plan.actions()) {
            if (action.kind() == ThreeWayDiff.ActionKind.SKIP_DELETED_BGA) userDeleted.add(action.path());
            if (action.kind() == ThreeWayDiff.ActionKind.SKIP_PRESERVED_CONFLICT
                    || action.kind() == ThreeWayDiff.ActionKind.KEEP_UNCHANGED_UPSTREAM_LOCAL_EDIT)
                preserved.add(action.path());
        }
        Set<String> excludedBga = plan.excludedBgaPaths();
        Map<String, ChickPkgConfig.State.ManagedFile> prevFilesCopy = new LinkedHashMap<>(record.files);
        boolean sameCid = targetCid.equals(record.lastCid);
        record.lifecycle = ChickPkgConfig.PackageLifecycle.RECOVERY_PENDING;
        record.lastCid = targetCid;
        record.includeBga = includeBga;
        record.tracksExclusions = true;
        record.lastSyncEpochMs = System.currentTimeMillis();
        record.files.clear();
        for (ChickPkgManifest.FileEntry f : manifest.files.values()) {
            var status = excludedBga.contains(f.path()) ? ChickPkgConfig.FileState.EXCLUDED_BY_POLICY
                    : userDeleted.contains(f.path()) ? ChickPkgConfig.FileState.USER_DELETED
                    : preserved.contains(f.path()) ? ChickPkgConfig.FileState.MODIFIED_BY_USER
                    : ChickPkgConfig.FileState.MANAGED;
            String finalSha = f.sha256();
            long finalSize = f.fileSize();
            KuboClient.CatResult catRes = downloadedResults.get(f.path());
            if (catRes != null) {
                finalSha = catRes.sha256();
                finalSize = catRes.bytes();
            } else if (finalSha == null || finalSha.isBlank()) {
                ChickPkgConfig.State.ManagedFile oldMf = prevFilesCopy.get(f.path());
                if (sameCid && oldMf != null && !oldMf.sha256().isBlank()) {
                    finalSha = oldMf.sha256();
                    finalSize = oldMf.fileSize();
                }
            }
            record.files.put(f.path(), new ChickPkgConfig.State.ManagedFile(
                    finalSha == null ? "" : finalSha, finalSize, f.category(), f.preserve(), status));
        }

        record.chartHashIndex.clear();
        for (ChickPkgManifest.ChartEntry c : manifest.charts) {
            if (c.sha256() != null) record.chartHashIndex.put("sha256:" + c.sha256(), c.path());
            if (c.md5() != null) record.chartHashIndex.put("md5:" + c.md5(), c.path());
        }
        // For legacy packages without manifest charts[], index downloaded chart hashes directly
        if (manifest.charts.isEmpty()) {
            for (var e : record.files.entrySet()) {
                if (PathSafety.isChartPath(e.getKey()) && !e.getValue().sha256().isBlank()) {
                    record.chartHashIndex.put("sha256:" + e.getValue().sha256(), e.getKey());
                    Path chartPath = PathSafety.resolveContained(packageDir, e.getKey());
                    if (Files.isRegularFile(chartPath, LinkOption.NOFOLLOW_LINKS)) {
                        String md5 = PackageService.md5OfFile(chartPath);
                        if (md5 != null) record.chartHashIndex.put("md5:" + md5, e.getKey());
                    }
                }
            }
        }

        Set<String> desired = new LinkedHashSet<>();
        if (seeding == ChickPkgConfig.Seeding.installed_only) {
            desired.add(targetCid);
            for (var entry : record.files.entrySet()) {
                if (entry.getValue().state() == ChickPkgConfig.FileState.MANAGED && !preserved.contains(entry.getKey()))
                    desired.add(targetCid + "/" + entry.getKey());
            }
        }
        if (seeding == ChickPkgConfig.Seeding.full_pack && !includeBga)
            warnings.add("full_pack pins all content including excluded BGA.");
        reconcilePins(kubo, state, record, seeding == ChickPkgConfig.Seeding.none ? "" : targetCid, desired, cancel);
        state.packages.put(record.id, record);
        state.save(dataDir);

        // Stage 4: COMMITTED
        faultInjector.beforeStageTransition(Stage.COMMITTED);
        writeJournal(Stage.COMMITTED, record.id, safePkgName, targetCid, backupRels, plannedCreatedRels, prevRecordSnapshot);
        record.lifecycle = ChickPkgConfig.PackageLifecycle.CLEANUP_PENDING;
        state.save(dataDir);
        deleteTree(stagingDir);
        record.lifecycle = ChickPkgConfig.PackageLifecycle.INSTALLED;
        state.save(dataDir);
        ChickPkgConfig.deleteWithBackoff(journalFile());

        return new ApplyResult(List.copyOf(addedCharts), downloaded, deleted, origBackups, List.copyOf(warnings));
    }

    static void reconcilePins(KuboClient kubo, ChickPkgConfig.State state,
            ChickPkgConfig.State.PackageRecord record, String root, Set<String> direct,
            KuboClient.CancellationToken cancel) throws IOException {
        String old = record.pinnedCid;
        Set<String> obsolete = new LinkedHashSet<>(record.directPins);
        if (old != null && !old.isBlank()) obsolete.add(old);
        if (!root.isBlank() && root.equals(old) && obsolete.equals(direct)) return;
        boolean downgrade = !direct.isEmpty() && root.equals(old) && record.directPins.isEmpty();
        if (downgrade && !state.isCidPinnedByOther(record.id, old)) kubo.pinRemove(old);
        if (!root.isBlank() && direct.isEmpty()) kubo.pinAdd(root);
        for (String path : direct) {
            checkCancelled(cancel);
            kubo.pinAddFile(path);
        }
        obsolete.remove(root);
        obsolete.removeAll(direct);
        for (String path : obsolete) {
            checkCancelled(cancel);
            if (!state.isCidPinnedByOther(record.id, path)) kubo.pinRemove(path);
        }
        record.pinnedCid = root;
        record.directPins = new ArrayList<>(direct);
    }

    private void writeJournal(
            Stage stage,
            String pkgId,
            String pkgName,
            String targetCid,
            List<String> backupRels,
            List<String> createdRels,
            Map<String, Object> prevRecordSnapshot
    ) throws IOException {
        Map<String, Object> j = new LinkedHashMap<>();
        j.put("schemaVersion", 2);
        j.put("stage", stage.name());
        // Persist the remaining obligation before any retry can fail, even on a locked journal.
        j.put("pending", stage == Stage.COMMITTED ? "CLEANUP_PENDING" : "RECOVERY_PENDING");
        j.put("ipfsRoot", ipfsRoot.toString());
        j.put("packageId", pkgId);
        j.put("packageName", pkgName);
        j.put("targetCid", targetCid);
        j.put("backups", backupRels);
        j.put("createdTargets", createdRels);
        j.put("prevRecord", prevRecordSnapshot);
        ChickPkgConfig.writeAtomicDurable(journalFile(), MiniJson.stringifyPretty(j));
    }

    private static void checkCancelled(KuboClient.CancellationToken cancel) throws KuboClient.CancelledException {
        if (cancel != null) cancel.throwIfCancelled();
    }

    static Path nextOrigPath(Path target) throws IOException {
        Path direct = target.resolveSibling(target.getFileName() + ".orig");
        if (!Files.exists(direct, LinkOption.NOFOLLOW_LINKS)) return direct;
        for (int i = 1; i <= 999; i++) {
            Path candidate = target.resolveSibling(target.getFileName() + ".orig." + i);
            if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) return candidate;
        }
        throw new IOException("No available backup path for " + target);
    }

    public static void deleteTree(Path dir) throws IOException {
        if (dir == null || !Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return;
        PathSafety.rejectSymlinkOrReparsePoint(dir);
        try (Stream<Path> walk = Files.walk(dir)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path p : paths) {
                ChickPkgConfig.deleteWithBackoff(p);
            }
        }
    }
}
