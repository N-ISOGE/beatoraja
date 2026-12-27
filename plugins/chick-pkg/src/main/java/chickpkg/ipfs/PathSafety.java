package chickpkg.ipfs;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetEncoder;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Cross-platform path validation enforcing UTF-8 normalized relative paths,
 * Windows NTFS safety (symlinks + NTFS reparse points/junctions), real-path containment,
 * and case-insensitive collision checks.
 */
public final class PathSafety {
    private static final Pattern WINDOWS_RESERVED =
            Pattern.compile("(?i)(con|prn|aux|nul|com[0-9]|lpt[0-9])(\\..*)?");
    private static final Pattern DRIVE_PREFIX = Pattern.compile("^[A-Za-z]:.*");
    private static final Pattern PACKAGE_NAME_INVALID = Pattern.compile("[<>:\"/\\\\|?*\\p{Cntrl}]");

    private PathSafety() {}

    /**
     * Validates and normalizes a manifest or IPFS relative path to forward-slash form.
     */
    public static String normalizeRelativePath(String raw) throws IOException {
        if (raw == null || raw.isBlank()) {
            throw new IOException("Empty relative path");
        }
        String unified = raw.replace('\\', '/');
        if (unified.startsWith("/") || unified.startsWith("//") || DRIVE_PREFIX.matcher(unified).matches()) {
            throw new IOException("Absolute or drive path rejected: " + raw);
        }
        String[] rawParts = unified.split("/", -1);
        List<String> parts = new ArrayList<>(rawParts.length);
        for (String part : rawParts) {
            if (part.isEmpty() || part.equals(".")) {
                throw new IOException("Empty or '.' segment rejected: " + raw);
            }
            if (part.equals("..")) {
                throw new IOException("Path traversal rejected: " + raw);
            }
            validateSegment(part, raw);
            parts.add(part);
        }
        if (parts.isEmpty()) {
            throw new IOException("Empty path after normalization: " + raw);
        }
        return String.join("/", parts);
    }

    public static void validateSegment(String segment, String context) throws IOException {
        if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
            throw new IOException("Unsafe path segment '" + segment + "' in " + context);
        }
        if (segment.endsWith(".") || segment.endsWith(" ")) {
            throw new IOException("Trailing dot or space rejected in Windows-safe path: " + context);
        }
        for (int i = 0; i < segment.length(); i++) {
            char c = segment.charAt(i);
            if (c < 0x20 || "<>:\"|?*".indexOf(c) >= 0) {
                throw new IOException("Forbidden character in path: " + context);
            }
        }
        if (WINDOWS_RESERVED.matcher(segment).matches()) {
            throw new IOException("Windows reserved filename rejected: " + context);
        }
    }

    public static String validatePackageName(String name) throws IOException {
        if (name == null) throw new IOException("Package name is null");
        String trimmed = name.trim();
        if (trimmed.isEmpty() || trimmed.length() > 128) {
            throw new IOException("Package name length must be 1..128: " + name);
        }
        if (PACKAGE_NAME_INVALID.matcher(trimmed).find()) {
            throw new IOException("Package name contains forbidden characters: " + name);
        }
        validateSegment(trimmed, name);
        if (trimmed.startsWith(".")) {
            throw new IOException("Package name must not start with '.': " + name);
        }
        return trimmed;
    }

    /**
     * Rejects symlinks AND Windows NTFS junctions / mount points (isOther() on Windows).
     */
    public static void rejectSymlinkOrReparsePoint(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return;
        BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attrs.isSymbolicLink() || attrs.isOther()) {
            throw new IOException("Symlink or reparse point rejected: " + path);
        }
    }

    /**
     * Validates that a trusted directory (and an optional child inside it) is not redirected
     * via symlinks or NTFS junctions, and enforces real-path containment.
     */
    public static Path validateContainedChildDir(Path trustedRoot, String childName) throws IOException {
        Path root = trustedRoot.toAbsolutePath().normalize();
        rejectSymlinkOrReparsePoint(root);
        if (Files.exists(root, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Trusted root is not a directory: " + root);
        }
        validateSegment(childName, childName);
        Path child = root.resolve(childName).normalize();
        if (!child.startsWith(root) || child.equals(root)) {
            throw new IOException("Child directory escapes trusted root: " + childName);
        }
        rejectSymlinkOrReparsePoint(child);
        if (Files.exists(root, LinkOption.NOFOLLOW_LINKS) && Files.exists(child, LinkOption.NOFOLLOW_LINKS)) {
            Path realRoot = root.toRealPath();
            Path realChild = child.toRealPath();
            if (!realChild.startsWith(realRoot) || realChild.equals(realRoot)) {
                throw new IOException("Real path of child escapes trusted root: " + child);
            }
        }
        return child;
    }

    /**
     * Resolves a validated relative path under baseDir, rejecting symlinks/reparse points on
     * baseDir itself and every existing intermediate/leaf component, and enforcing real-path containment.
     */
    public static Path resolveContained(Path baseDir, String normalizedRelPath) throws IOException {
        String cleanRel = normalizeRelativePath(normalizedRelPath);
        Path base = baseDir.toAbsolutePath().normalize();
        rejectSymlinkOrReparsePoint(base);
        Path baseReal = Files.exists(base, LinkOption.NOFOLLOW_LINKS) ? base.toRealPath() : base;

        Path current = base;
        Path deepestExisting = Files.exists(base, LinkOption.NOFOLLOW_LINKS) ? base : null;
        for (String seg : cleanRel.split("/")) {
            validateSegment(seg, cleanRel);
            current = current.resolve(seg);
            rejectSymlinkOrReparsePoint(current);
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                deepestExisting = current;
            }
        }
        Path normalized = current.normalize();
        if (!normalized.startsWith(base) || normalized.equals(base)) {
            throw new IOException("Path escapes target directory: " + cleanRel);
        }
        if (deepestExisting != null && Files.exists(base, LinkOption.NOFOLLOW_LINKS)) {
            Path existingReal = deepestExisting.toRealPath();
            if (!existingReal.startsWith(baseReal)) {
                throw new IOException("Real path escapes target directory: " + cleanRel);
            }
        }
        return normalized;
    }

    public static void checkCaseCollisions(Collection<String> normalizedPaths) throws IOException {
        Map<String, String> seen = new HashMap<>();
        for (String p : normalizedPaths) {
            String key = p.toLowerCase(Locale.ROOT);
            String prev = seen.put(key, p);
            if (prev != null) {
                throw new IOException("Case-insensitive path collision: '" + prev + "' vs '" + p + "'");
            }
        }
    }

    public static boolean isCp932Encodable(String path) {
        try {
            CharsetEncoder enc = Charset.forName("MS932").newEncoder();
            return enc.canEncode(path);
        } catch (Exception ignored) {
            return true;
        }
    }

    public static boolean isChartPath(String normalizedRelPath) {
        String lower = normalizedRelPath.toLowerCase(Locale.ROOT);
        return lower.endsWith(".bms") || lower.endsWith(".bme") || lower.endsWith(".bml")
                || lower.endsWith(".pms") || lower.endsWith(".bmson");
    }
}
