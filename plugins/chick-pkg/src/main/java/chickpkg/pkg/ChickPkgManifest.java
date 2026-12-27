package chickpkg.pkg;

import chickpkg.ipfs.PathSafety;
import chickpkg.json.MiniJson;

import java.io.IOException;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Parser and validator for chick-pkg.json (schemaVersion 1) with bmz-player resource guardrails.
 */
public final class ChickPkgManifest {
    public static final int SCHEMA_VERSION = 1;
    public static final long DEFAULT_MAX_PACKAGE_DOWNLOAD_BYTES = 8L << 30; // 8 GiB
    public static final long DEFAULT_MAX_TOTAL_EXTRACT_BYTES = 16L << 30;   // 16 GiB
    public static final long DEFAULT_MAX_SINGLE_FILE_BYTES = 4L << 30;      // 4 GiB
    public static final int DEFAULT_MAX_ENTRIES = 100_000;

    private static final Pattern HEX_MD5 = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern HEX_SHA256 = Pattern.compile("[0-9a-f]{64}");

    public enum Category {
        CHART, AUDIO, BGA, OTHER;

        public static Category parse(String s) {
            if (s == null) return OTHER;
            return switch (s.trim().toLowerCase(Locale.ROOT)) {
                case "chart" -> CHART;
                case "audio" -> AUDIO;
                case "bga" -> BGA;
                default -> OTHER;
            };
        }

        public String wireValue() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public record Limits(long maxPackageDownloadBytes, long maxTotalExtractBytes, long maxSingleFileBytes, int maxEntries) {
        public static final Limits DEFAULT = new Limits(
                DEFAULT_MAX_PACKAGE_DOWNLOAD_BYTES,
                DEFAULT_MAX_TOTAL_EXTRACT_BYTES,
                DEFAULT_MAX_SINGLE_FILE_BYTES,
                DEFAULT_MAX_ENTRIES
        );
    }

    public record ChartEntry(String path, String md5, String sha256, List<String> orgMd5, String orgSha256) {
        public boolean isDiffChart() {
            return !orgMd5.isEmpty() || (orgSha256 != null && !orgSha256.isEmpty());
        }
    }

    public record FileEntry(String path, long fileSize, String sha256, Category category, boolean preserve) {}

    public final int schemaVersion;
    public final String id;
    public final String name;
    public final String version;
    public final String subscription;
    public final List<ChartEntry> charts;
    public final Map<String, FileEntry> files; // keyed by normalized relative path
    public final List<String> cp932Warnings;

    public ChickPkgManifest(
            int schemaVersion,
            String id,
            String name,
            String version,
            String subscription,
            List<ChartEntry> charts,
            Map<String, FileEntry> files,
            List<String> cp932Warnings
    ) {
        this.schemaVersion = schemaVersion;
        this.id = id;
        this.name = name;
        this.version = version;
        this.subscription = subscription;
        this.charts = List.copyOf(charts);
        this.files = Collections.unmodifiableMap(new LinkedHashMap<>(files));
        this.cp932Warnings = List.copyOf(cp932Warnings);
    }

    public static ChickPkgManifest parse(String jsonText) throws IOException {
        return parse(jsonText, Limits.DEFAULT);
    }

    public static ChickPkgManifest parse(String jsonText, Limits limits) throws IOException {
        Map<String, Object> root;
        try {
            root = MiniJson.parseObject(jsonText);
        } catch (IllegalArgumentException e) {
            throw new IOException("Malformed chick-pkg.json: " + e.getMessage(), e);
        }
        Long sv = MiniJson.asLong(root, "schemaVersion");
        if (sv == null || sv.intValue() != SCHEMA_VERSION) {
            throw new IOException("Unsupported chick-pkg.json schemaVersion: " + sv);
        }
        String rawName = MiniJson.asString(root, "name");
        String rawId = MiniJson.asString(root, "id");
        String resolvedName = PathSafety.validatePackageName(rawName != null && !rawName.isBlank() ? rawName : rawId);
        String resolvedId = rawId != null && !rawId.isBlank() ? PathSafety.validatePackageName(rawId) : resolvedName;
        String version = Optional.ofNullable(MiniJson.asString(root, "version")).orElse("0.0.0");
        String subscription = Optional.ofNullable(MiniJson.asString(root, "subscription")).orElse("");

        List<Object> rawFiles = MiniJson.asList(root, "files");
        if (rawFiles == null) {
            throw new IOException("Missing 'files' array in chick-pkg.json");
        }
        if (rawFiles.size() > limits.maxEntries()) {
            throw new IOException("Manifest entry count exceeds limit (" + limits.maxEntries() + "): " + rawFiles.size());
        }

        Map<String, FileEntry> files = new LinkedHashMap<>();
        List<String> cp932Warnings = new ArrayList<>();
        long totalBytes = 0;

        for (Object item : rawFiles) {
            if (!(item instanceof Map<?, ?> m)) {
                throw new IOException("Invalid file entry in chick-pkg.json");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> fm = (Map<String, Object>) m;
            String relPath = PathSafety.normalizeRelativePath(MiniJson.asString(fm, "path"));
            Long fileSizeObj = MiniJson.asLong(fm, "fileSize");
            long fileSize = fileSizeObj == null ? -1L : fileSizeObj;
            if (fileSize < 0) {
                throw new IOException("Invalid or missing fileSize for " + relPath);
            }
            if (fileSize > limits.maxSingleFileBytes()) {
                throw new IOException("Single file exceeds limit (" + limits.maxSingleFileBytes() + "): " + relPath);
            }
            totalBytes = Math.addExact(totalBytes, fileSize);
            if (totalBytes > limits.maxTotalExtractBytes()) {
                throw new IOException("Total package size exceeds extraction limit (" + limits.maxTotalExtractBytes() + ")");
            }
            String sha256 = normalizeHash(MiniJson.asString(fm, "sha256"), HEX_SHA256, "sha256 for " + relPath);
            if (sha256 == null) {
                throw new IOException("Missing required sha256 for file: " + relPath);
            }
            Category category = Category.parse(MiniJson.asString(fm, "category"));
            boolean preserve = Boolean.TRUE.equals(MiniJson.asBoolean(fm, "preserve"));
            if (files.put(relPath, new FileEntry(relPath, fileSize, sha256, category, preserve)) != null) {
                throw new IOException("Duplicate file path in chick-pkg.json: " + relPath);
            }
            if (!PathSafety.isCp932Encodable(relPath)) {
                cp932Warnings.add(relPath);
            }
        }

        PathSafety.checkCaseCollisions(files.keySet());

        List<ChartEntry> charts = new ArrayList<>();
        List<Object> rawCharts = MiniJson.asList(root, "charts");
        if (rawCharts != null) {
            for (Object item : rawCharts) {
                if (!(item instanceof Map<?, ?> m)) {
                    throw new IOException("Invalid chart entry in chick-pkg.json");
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> cm = (Map<String, Object>) m;
                String relPath = PathSafety.normalizeRelativePath(MiniJson.asString(cm, "path"));
                String md5 = normalizeHash(MiniJson.asString(cm, "md5"), HEX_MD5, "md5 for " + relPath);
                String sha256 = normalizeHash(MiniJson.asString(cm, "sha256"), HEX_SHA256, "sha256 for " + relPath);
                if (md5 == null && sha256 == null) {
                    throw new IOException("Chart entry must provide md5 or sha256: " + relPath);
                }
                List<String> orgMd5 = parseOrgMd5(cm.get("org_md5"));
                String orgSha256 = normalizeHash(MiniJson.asString(cm, "org_sha256"), HEX_SHA256, "org_sha256");
                charts.add(new ChartEntry(relPath, md5, sha256, orgMd5, orgSha256));
            }
        }

        return new ChickPkgManifest(SCHEMA_VERSION, resolvedId, resolvedName, version, subscription, charts, files, cp932Warnings);
    }

    private static List<String> parseOrgMd5(Object raw) throws IOException {
        if (raw == null) return List.of();
        List<String> out = new ArrayList<>();
        if (raw instanceof String s) {
            String h = normalizeHash(s, HEX_MD5, "org_md5");
            if (h != null) out.add(h);
        } else if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof String s) {
                    String h = normalizeHash(s, HEX_MD5, "org_md5[]");
                    if (h != null) out.add(h);
                }
            }
        } else {
            throw new IOException("org_md5 must be a string or string array");
        }
        return List.copyOf(out);
    }

    private static String normalizeHash(String raw, Pattern pat, String label) throws IOException {
        if (raw == null) return null;
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        if (clean.isEmpty()) return null;
        if (!pat.matcher(clean).matches()) {
            throw new IOException("Invalid hash format for " + label + ": " + raw);
        }
        return clean;
    }

    public boolean isDiffOnlyPackage() {
        return !charts.isEmpty() && charts.stream().allMatch(ChartEntry::isDiffChart);
    }
}
