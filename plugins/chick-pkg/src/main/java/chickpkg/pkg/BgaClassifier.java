package chickpkg.pkg;

import chickpkg.ipfs.PathSafety;
import chickpkg.json.MiniJson;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 3-layer BGA classifier & arbitrary folder-tree scanner:
 * - Package boundary: ./chick-pkg.toml forms the upper boundary; chart files (.bms/.bme/.bml/.pms/.bmson)
 *   form leaf song boundaries at any nesting depth (including non-standalone leaf chart folders).
 * - Nested chick-pkg.toml: separated into independent subpackages by default (or absorbed when absorb_nested = true).
 * - Default ignore (packaging time): runtime/OS artifacts (.beatoraja-*, .DS_Store, Thumbs.db, desktop.ini, ._*, dot-dirs)
 *   plus optional [ignore].patterns globs; author-bundled extras (e.g. .bms_, .xxx, readme.txt) are preserved as OTHER.
 * - Level 0 BGA: video extensions ONLY (.mp4, .m4v, .wmv, .webm, .mpg, .mpeg, .m1v, .m2v, .avi), including
 *   dual-format same-stem video groups scoped per leaf song folder. Static #BMPxx images (.bmp/.png/.jpg/etc.) and
 *   #STAGEFILE/#BANNER/#BACKBMP (including all #RANDOM branches) are kept by default unless [bga].include overrides.
 * - Level 1: Optional [bga].include / [bga].exclude and [preserve].paths globs from chick-pkg.toml.
 */
public final class BgaClassifier {
    /** Exact video extensions from beatoraja VideoFormat.java */
    public static final Set<String> VIDEO_EXTENSIONS = Set.of(
            "mp4", "m4v", "wmv", "webm", "mpg", "mpeg", "m1v", "m2v", "avi"
    );
    /** Exact picture extensions from beatoraja ResourceResolver.java (retained by default, not excluded as BGA) */
    public static final Set<String> PICTURE_EXTENSIONS = Set.of(
            "jpg", "jpeg", "gif", "bmp", "png", "tga"
    );
    /** Built-in OS/runtime junk filenames ignored at packaging/index time */
    private static final Set<String> DEFAULT_IGNORED_FILES = Set.of(
            ".ds_store", "thumbs.db", "desktop.ini"
    );

    private static final Charset CP932 = Charset.forName("MS932");
    private static final Pattern BMS_BMP = Pattern.compile("(?i)^#BMP[0-9A-Z]{2}\\s+(.+)$");
    private static final Pattern BMS_VIDEOFILE = Pattern.compile("(?i)^#VIDEOFILE\\s+(.+)$");
    private static final Pattern BMS_STAGE_KEEP = Pattern.compile("(?i)^#(STAGEFILE|BANNER|BACKBMP)\\s+(.+)$");

    public record ClassifiedPackage(
            ChickPkgToml metadata,
            Map<String, ChickPkgManifest.FileEntry> files,
            List<String> excludedNestedPackages,
            List<String> ignoredPaths,
            List<String> songDirs,
            List<String> cp932Warnings
    ) {
        public ClassifiedPackage(
                ChickPkgToml metadata,
                Map<String, ChickPkgManifest.FileEntry> files,
                List<String> excludedNestedPackages,
                List<String> cp932Warnings
        ) {
            this(metadata, files, excludedNestedPackages, List.of(), List.of(), cp932Warnings);
        }
    }

    private BgaClassifier() {}

    /** Returns true when a relative path matches built-in runtime/OS ignore rules. */
    public static boolean isDefaultIgnoredPath(String normalizedRelPath) {
        if (normalizedRelPath == null || normalizedRelPath.isBlank()) return true;
        String[] parts = normalizedRelPath.replace('\\', '/').split("/");
        for (int i = 0; i < parts.length; i++) {
            String seg = parts[i];
            String lower = seg.toLowerCase(Locale.ROOT);
            boolean isLast = (i == parts.length - 1);
            if (!isLast) {
                if (seg.startsWith(".") || lower.startsWith(".beatoraja-")) return true;
            } else {
                if (DEFAULT_IGNORED_FILES.contains(lower) || lower.startsWith("._") || lower.startsWith(".beatoraja-")) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Scans a local package root containing chick-pkg.toml, applies nested boundaries and default/custom
     * ignore filters, reverse-traces all leaf song directories from chart files, and classifies Level 0 + Level 1 BGA.
     */
    public static ClassifiedPackage scanLocalPackage(Path packageRoot) throws IOException {
        Path root = packageRoot.toAbsolutePath().normalize();
        PathSafety.rejectSymlinkOrReparsePoint(root);
        Path tomlPath = root.resolve(ChickPkgToml.FILE_NAME);
        if (!Files.isRegularFile(tomlPath, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Missing " + ChickPkgToml.FILE_NAME + " in " + root);
        }
        ChickPkgToml meta = ChickPkgToml.parse(Files.readString(tomlPath, StandardCharsets.UTF_8));

        List<String> rawRelPaths = new ArrayList<>();
        List<String> excludedSubPackages = new ArrayList<>();
        List<String> ignoredPaths = new ArrayList<>();
        Set<String> declaredSubPaths = new HashSet<>();
        for (ChickPkgToml.SubpackageRef ref : meta.subpackages) {
            declaredSubPaths.add(ref.path().toLowerCase(Locale.ROOT));
        }
        walkRespectingNestedPackages(root, root, meta.absorbNested, declaredSubPaths,
                rawRelPaths, excludedSubPackages, ignoredPaths);

        List<PathMatcher> ignoreMatchers = compileGlobs(meta.ignorePatterns);
        List<String> activeRelPaths = new ArrayList<>();
        for (String rel : rawRelPaths) {
            if (isDefaultIgnoredPath(rel) || (!rel.equals(ChickPkgToml.FILE_NAME) && matchesAny(Path.of(rel), ignoreMatchers))) {
                ignoredPaths.add(rel);
                continue;
            }
            activeRelPaths.add(rel);
        }
        PathSafety.checkCaseCollisions(activeRelPaths);

        return classify(meta, activeRelPaths, excludedSubPackages, ignoredPaths, root,
                rel -> Files.readAllBytes(PathSafety.resolveContained(root, rel)));
    }

    @FunctionalInterface
    interface ChartReader {
        byte[] read(String path) throws IOException;
    }

    static ClassifiedPackage classify(ChickPkgToml meta, List<String> allRelPaths,
            List<String> excludedSubPackages, Path root, ChartReader charts) throws IOException {
        return classify(meta, allRelPaths, excludedSubPackages, List.of(), root, charts);
    }

    static ClassifiedPackage classify(ChickPkgToml meta, List<String> allRelPaths,
            List<String> excludedSubPackages, List<String> preIgnored, Path root, ChartReader charts) throws IOException {
        List<PathMatcher> ignoreMatchers = compileGlobs(meta.ignorePatterns);
        List<String> ignoredPaths = new ArrayList<>(preIgnored);
        List<String> filteredPaths = new ArrayList<>(allRelPaths.size());
        for (String rel : allRelPaths) {
            if (isDefaultIgnoredPath(rel) || (!rel.equals(ChickPkgToml.FILE_NAME) && matchesAny(Path.of(rel), ignoreMatchers))) {
                ignoredPaths.add(rel);
            } else {
                filteredPaths.add(rel);
            }
        }

        // 2. Reverse-trace all leaf song directories from chart files (.bms/.bme/.bml/.pms/.bmson)
        Map<String, List<String>> dirToFiles = new LinkedHashMap<>();
        Set<String> songDirs = new LinkedHashSet<>();
        for (String rel : filteredPaths) {
            String dir = parentRel(rel);
            dirToFiles.computeIfAbsent(dir, k -> new ArrayList<>()).add(rel);
            if (PathSafety.isChartPath(rel)) {
                songDirs.add(dir);
            }
        }

        // 3. Precompute closest owning songDir per file in O(N * depth) instead of O(S * N)
        Map<String, List<String>> songDirToScopedFiles = new LinkedHashMap<>();
        for (String rel : filteredPaths) {
            String owner = findClosestSongDir(parentRel(rel), songDirs);
            if (owner != null) {
                songDirToScopedFiles.computeIfAbsent(owner, k -> new ArrayList<>()).add(rel);
            }
        }

        // 4. Level 0: Song-folder-scoped video-only BGA detection
        Set<String> bgaPaths = new HashSet<>();
        for (String songDir : songDirs) {
            List<String> directFiles = dirToFiles.getOrDefault(songDir, List.of());
            List<String> scopedFiles = songDirToScopedFiles.getOrDefault(songDir, List.of());
            classifySongDirBga(charts, songDir, directFiles, scopedFiles, meta.preserveStagefile, bgaPaths);
        }

        // 5. Level 1: Author [bga].include / [bga].exclude glob overrides + [preserve].paths
        List<PathMatcher> incMatchers = compileGlobs(meta.bgaIncludeGlobs);
        List<PathMatcher> excMatchers = compileGlobs(meta.bgaExcludeGlobs);
        List<PathMatcher> presMatchers = compileGlobs(meta.preserveGlobs);

        Map<String, ChickPkgManifest.FileEntry> entries = new LinkedHashMap<>();
        List<String> cp932Warnings = new ArrayList<>();
        for (String rel : filteredPaths) {
            Path relP = Path.of(rel);
            boolean isBga = bgaPaths.contains(rel);
            if (matchesAny(relP, incMatchers)) isBga = true;
            if (matchesAny(relP, excMatchers)) isBga = false;
            boolean preserve = matchesAny(relP, presMatchers);

            ChickPkgManifest.Category cat;
            if (PathSafety.isChartPath(rel)) cat = ChickPkgManifest.Category.CHART;
            else if (isBga) cat = ChickPkgManifest.Category.BGA;
            else if (isAudioExt(rel)) cat = ChickPkgManifest.Category.AUDIO;
            else cat = ChickPkgManifest.Category.OTHER;

            Path full = root == null ? null : PathSafety.resolveContained(root, rel);
            long size = full == null ? -1 : Files.size(full);
            String sha = full == null ? "" : ThreeWayDiff.sha256OfFile(full);
            entries.put(rel, new ChickPkgManifest.FileEntry(rel, size, sha, cat, preserve));
            if (!PathSafety.isCp932Encodable(rel)) cp932Warnings.add(rel);
        }

        return new ClassifiedPackage(meta, entries, excludedSubPackages, ignoredPaths,
                new ArrayList<>(songDirs), cp932Warnings);
    }

    private static String findClosestSongDir(String fileDir, Set<String> allSongDirs) {
        String cur = fileDir;
        while (true) {
            if (allSongDirs.contains(cur)) return cur;
            if (cur.isEmpty()) return null;
            cur = parentRel(cur);
        }
    }

    private static boolean hasNestedMetadataFile(Path dir) throws IOException {
        try (var s = Files.list(dir)) {
            return s.anyMatch(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)
                    && p.getFileName().toString().equalsIgnoreCase(ChickPkgToml.FILE_NAME));
        }
    }

    private static void walkRespectingNestedPackages(
            Path root,
            Path dir,
            boolean absorbNested,
            Set<String> declaredSubPathsLower,
            List<String> outFiles,
            List<String> excludedNested,
            List<String> outIgnored
    ) throws IOException {
        PathSafety.rejectSymlinkOrReparsePoint(dir);
        List<Path> children;
        try (var stream = Files.list(dir)) {
            children = stream.sorted().toList();
        }
        for (Path child : children) {
            PathSafety.rejectSymlinkOrReparsePoint(child);
            if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                String dirName = child.getFileName().toString();
                String relDir = root.relativize(child).toString().replace('\\', '/');
                if (dirName.startsWith(".") || dirName.toLowerCase(Locale.ROOT).startsWith(".beatoraja-")) {
                    outIgnored.add(relDir + "/");
                    continue;
                }
                boolean isDeclaredSub = declaredSubPathsLower.contains(relDir.toLowerCase(Locale.ROOT));
                boolean hasNestedToml = hasNestedMetadataFile(child);
                if (isDeclaredSub || (hasNestedToml && !absorbNested)) {
                    excludedNested.add(relDir);
                    continue;
                }
                walkRespectingNestedPackages(root, child, absorbNested, declaredSubPathsLower,
                        outFiles, excludedNested, outIgnored);
            } else if (Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS)) {
                String fileName = child.getFileName().toString();
                String rawRel = root.relativize(child).toString().replace('\\', '/');
                if (fileName.equalsIgnoreCase("chick-pkg.sig.json") || isDefaultIgnoredPath(rawRel)) {
                    outIgnored.add(rawRel);
                    continue;
                }
                if (absorbNested && !dir.equals(root) && fileName.equalsIgnoreCase(ChickPkgToml.FILE_NAME)) {
                    outIgnored.add(rawRel);
                    continue;
                }
                outFiles.add(PathSafety.normalizeRelativePath(rawRel));
            }
        }
    }

    /**
     * Level 0 video-only BGA classifier:
     * - Only video extensions (VIDEO_EXTENSIONS) are classified as BGA.
     * - Static #BMPxx images (.bmp/.png/.jpg/.gif/.tga) and #STAGEFILE/#BANNER/#BACKBMP
     *   (including declarations inside #RANDOM branches) are retained as non-BGA by default.
     * - Dual-format videos sharing a stem (e.g. BGA.mp4 + BGA.mpg) are grouped together as BGA
     *   even when charts reference only one format or an older extension (.avi/.mpg).
     */
    private static void classifySongDirBga(
            ChartReader charts,
            String songDir,
            List<String> directFiles,
            List<String> scopedFiles,
            boolean preserveStagefile,
            Set<String> outBga
    ) throws IOException {
        Set<String> referencedBgaStemsLower = new HashSet<>();
        Set<String> referencedBgaExactLower = new HashSet<>();
        Set<String> stageKeepLower = new HashSet<>();

        for (String rel : directFiles) {
            if (!PathSafety.isChartPath(rel)) continue;
            byte[] chartFile = charts.read(rel);
            if (rel.toLowerCase(Locale.ROOT).endsWith(".bmson")) {
                parseBmsonBgaHeaders(chartFile, referencedBgaExactLower, referencedBgaStemsLower, stageKeepLower);
            } else {
                parseBmsBgaHeaders(chartFile, referencedBgaExactLower, referencedBgaStemsLower, stageKeepLower);
            }
        }

        String prefix = songDir.isEmpty() ? "" : songDir + "/";
        for (String rel : scopedFiles) {
            if (PathSafety.isChartPath(rel)) continue;
            String localRel = songDir.isEmpty() ? rel : rel.substring(prefix.length());
            String lowerRel = localRel.toLowerCase(Locale.ROOT);
            String ext = extensionOf(lowerRel);
            if (!VIDEO_EXTENSIONS.contains(ext)) {
                // Static #BMPxx images and non-video files are kept by default
                continue;
            }
            if (preserveStagefile && stageKeepLower.contains(lowerRel)) {
                continue;
            }
            String stemRelLower = stemOfPath(lowerRel);
            boolean isDirectChild = !localRel.contains("/");
            // 1. Any video file directly inside a song folder (covers dual-format BGA.mp4 + BGA.mpg)
            // 2. Or any video file in a relative subfolder matched by exact ref or same-stem replacement
            if (isDirectChild || referencedBgaExactLower.contains(lowerRel) || referencedBgaStemsLower.contains(stemRelLower)) {
                outBga.add(rel);
            }
        }
    }

    private static void parseBmsBgaHeaders(
            byte[] chartFile,
            Set<String> exactLower,
            Set<String> stemsLower,
            Set<String> stageKeepLower
    ) throws IOException {
        String text = decodeUtf8OrCp932(chartFile);
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        for (String rawLine : text.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (!line.startsWith("#")) continue;
            // Parse all lines regardless of #RANDOM/#IF nesting so multi-branch stagefiles are preserved
            Matcher mStage = BMS_STAGE_KEEP.matcher(line);
            if (mStage.matches()) {
                String ref = normalizeLocalRef(mStage.group(2));
                if (ref != null) stageKeepLower.add(ref.toLowerCase(Locale.ROOT));
                continue;
            }
            Matcher mBmp = BMS_BMP.matcher(line);
            if (mBmp.matches()) {
                addBgaRef(mBmp.group(1), exactLower, stemsLower);
                continue;
            }
            Matcher mVid = BMS_VIDEOFILE.matcher(line);
            if (mVid.matches()) {
                addBgaRef(mVid.group(1), exactLower, stemsLower);
            }
        }
    }

    private static void parseBmsonBgaHeaders(
            byte[] chartFile,
            Set<String> exactLower,
            Set<String> stemsLower,
            Set<String> stageKeepLower
    ) {
        try {
            String text = decodeUtf8OrCp932(chartFile);
            if (text.startsWith("\uFEFF")) text = text.substring(1);
            Map<String, Object> root = MiniJson.parseObject(text);
            Map<String, Object> info = MiniJson.asObject(root, "info");
            if (info != null) {
                for (String key : List.of("eyecatch_image", "title_image", "banner_image", "back_image")) {
                    String ref = normalizeLocalRef(MiniJson.asString(info, key));
                    if (ref != null) stageKeepLower.add(ref.toLowerCase(Locale.ROOT));
                }
            }
            Map<String, Object> bga = MiniJson.asObject(root, "bga");
            if (bga != null) {
                List<Object> headers = MiniJson.asList(bga, "bga_header");
                if (headers != null) {
                    for (Object h : headers) {
                        if (h instanceof Map<?, ?> m) {
                            Object nameObj = m.get("name");
                            if (nameObj instanceof String s) {
                                addBgaRef(s, exactLower, stemsLower);
                            }
                        }
                    }
                }
            }
        } catch (IOException ignored) {
            // Best-effort header scan; malformed BMSON still gets video-extension Level 0 classification
        }
    }

    private static void addBgaRef(String rawRef, Set<String> exactLower, Set<String> stemsLower) {
        String norm = normalizeLocalRef(rawRef);
        if (norm == null) return;
        String lower = norm.toLowerCase(Locale.ROOT);
        exactLower.add(lower);
        stemsLower.add(stemOfPath(lower));
    }

    private static String normalizeLocalRef(String raw) {
        if (raw == null) return null;
        String s = raw.trim().replace('\\', '/');
        while (s.startsWith("./")) s = s.substring(2);
        if (s.isEmpty() || s.startsWith("/")) return null;
        String[] parts = s.split("/", -1);
        for (String seg : parts) {
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) return null;
        }
        return s;
    }

    static String decodeUtf8OrCp932(byte[] raw) throws IOException {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw))
                    .toString();
        } catch (CharacterCodingException e) {
            return new String(raw, CP932);
        }
    }

    private static List<PathMatcher> compileGlobs(List<String> globs) {
        if (globs == null || globs.isEmpty()) return List.of();
        FileSystem fs = FileSystems.getDefault();
        List<PathMatcher> out = new ArrayList<>(globs.size());
        for (String g : globs) {
            if (g != null && !g.isBlank()) {
                out.add(fs.getPathMatcher("glob:" + g.trim().replace('\\', '/')));
            }
        }
        return out;
    }

    private static boolean matchesAny(Path relPath, List<PathMatcher> matchers) {
        for (PathMatcher m : matchers) {
            if (m.matches(relPath)) return true;
        }
        return false;
    }

    private static String parentRel(String rel) {
        int slash = rel.lastIndexOf('/');
        return slash < 0 ? "" : rel.substring(0, slash);
    }

    private static String extensionOf(String lowerRel) {
        int slash = lowerRel.lastIndexOf('/');
        int dot = lowerRel.lastIndexOf('.');
        return dot > slash ? lowerRel.substring(dot + 1) : "";
    }

    private static String stemOfPath(String lowerRel) {
        int slash = lowerRel.lastIndexOf('/');
        int dot = lowerRel.lastIndexOf('.');
        return dot > slash ? lowerRel.substring(0, dot) : lowerRel;
    }

    private static boolean isAudioExt(String rel) {
        String ext = extensionOf(rel.toLowerCase(Locale.ROOT));
        return ext.equals("wav") || ext.equals("ogg") || ext.equals("flac") || ext.equals("mp3") || ext.equals("opus");
    }
}
