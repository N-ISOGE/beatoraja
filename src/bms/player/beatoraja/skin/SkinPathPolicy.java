package bms.player.beatoraja.skin;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.logging.Logger;

/** Verifies paths below the skin root. スキンルート配下のパスを検査する。 */
public final class SkinPathPolicy {
    private SkinPathPolicy() { }

    public static boolean isSymlinkOrJunction(Path path) throws IOException {
        Path normalized = path.toAbsolutePath().normalize();
        return Files.isSymbolicLink(normalized)
                || (Files.exists(normalized, LinkOption.NOFOLLOW_LINKS) && redirects(normalized, normalized.toRealPath()));
    }

    /** macOS では大文字小文字だけが違うパスも同じファイルを指すので、リンクとみなさない */
    private static boolean redirects(Path path, Path real) {
        return !path.toString().equalsIgnoreCase(real.toString());
    }

    public static Path requireInside(Path root, Path path) throws IOException {
        return requireInside(root, path, false);
    }

    /**
     * The root is chosen by the application, so it may be or sit under a link; only links below it are checked.
     * ルート自体やその上位がリンクでも許可し、ルートより下のリンクだけを検査する。
     */
    public static Path requireInside(Path root, Path path, boolean allowLinks) throws IOException {
        if (root == null) throw new IOException("Skin directory is not specified");
        Path base = root.toAbsolutePath().normalize();
        Path candidate = path.toAbsolutePath().normalize();
        if (!candidate.startsWith(base) || !Files.isDirectory(base)) {
            throw new IOException("Skin path outside the allowed root");
        }
        if (candidate.equals(base)) return candidate;
        Path realBase = base.toRealPath();
        Path component = base;
        for (Path name : base.relativize(candidate)) {
            component = component.resolve(name);
            if (Files.isSymbolicLink(component)
                    || (Files.exists(component, LinkOption.NOFOLLOW_LINKS)
                        && redirects(realBase.resolve(base.relativize(component)), component.toRealPath()))) {
                if (!allowLinks) {
                    throw new IOException("Skin link access denied");
                }
                Logger.getGlobal().warning("Skin path uses symlink or junction: " + component);
            }
        }
        return candidate;
    }

    public static Path resolve(Path root, String text) throws IOException {
        return requireInside(root, locate(root, text));
    }

    /**
     * Lua file access outside a restricted preview: rejects symbolic links below the root but follows junctions.
     * 制限付きプレビュー以外の Lua 用。ルート配下のシンボリックリンクは拒否し、ジャンクションは許可する。
     */
    public static Path resolveAllowingJunctions(Path root, String text) throws IOException {
        Path candidate = locate(root, text);
        Path component = root.toAbsolutePath().normalize();
        if (!candidate.startsWith(component)) throw new IOException("Skin path outside the allowed root");
        for (Path name : component.relativize(candidate)) {
            component = component.resolve(name);
            if (Files.isSymbolicLink(component)) throw new IOException("Skin link access denied");
        }
        return candidate;
    }

    private static Path locate(Path root, String text) throws IOException {
        if (root == null) throw new IOException("Skin directory is not specified");
        try {
            Path base = root.toAbsolutePath().normalize();
            Path path = Path.of(text);
            Path workingRelative = path.toAbsolutePath().normalize();
            return workingRelative.startsWith(base) ? workingRelative : base.resolve(path).normalize();
        } catch (InvalidPathException e) {
            throw new IOException("Invalid skin path", e);
        }
    }

    public static byte[] read(Path path, int limit) throws IOException {
        return read(path, limit, false);
    }

    public static byte[] read(Path path, int limit, boolean allowLinks) throws IOException {
        try (InputStream stream = open(path, limit, allowLinks)) {
            return stream.readAllBytes();
        }
    }

    public static InputStream open(Path path, int limit) throws IOException {
        return open(path, limit, false);
    }

    public static InputStream open(Path path, int limit, boolean allowLinks) throws IOException {
        boolean regular = allowLinks ? Files.isRegularFile(path) : Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS);
        if (!regular || Files.size(path) > limit) {
            throw new IOException("Skin file unavailable or too large");
        }
        if (allowLinks && isSymlinkOrJunction(path)) {
            Logger.getGlobal().warning("Skin file uses symlink or junction: " + path);
        }
        InputStream raw = allowLinks ? Files.newInputStream(path) : Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS);
        return new FilterInputStream(raw) {
            private int remaining = limit;

            @Override
            public int read() throws IOException {
                int value = in.read();
                if (value != -1) {
                    if (remaining == 0) throw new IOException("Skin file too large");
                    remaining--;
                }
                return value;
            }

            @Override
            public int read(byte[] buffer, int offset, int length) throws IOException {
                int size = in.read(buffer, offset, Math.min(length, remaining + 1));
                if (size > remaining) throw new IOException("Skin file too large");
                if (size > 0) remaining -= size;
                return size;
            }

            @Override
            public int read(byte[] buffer) throws IOException {
                return read(buffer, 0, buffer.length);
            }

            @Override
            public long skip(long count) throws IOException {
                // Skip by reading so skipped bytes count against the limit.
                byte[] buffer = new byte[(int) Math.min(Math.max(count, 0), 8192)];
                long total = 0;
                while (total < count) {
                    int size = read(buffer, 0, (int) Math.min(buffer.length, count - total));
                    if (size <= 0) break;
                    total += size;
                }
                return total;
            }
        };
    }
}
