package bms.player.beatoraja.song.archive;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Archive entry names that are legal in a ZIP but unsafe on the local file system. */
public final class ArchiveExtractionSafetyTest {

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("archive-extraction-safety-");
        try {
            boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
            boolean caseInsensitive = isCaseInsensitive(root);

            // Plain archive still expands.
            Path ok = zip(root, "ok", List.of("pkg/chart.bms", "pkg/a.wav"));
            Path expanded = SongArchives.expandToSongDirectory(ok);
            check(Files.isRegularFile(expanded.resolve("chart.bms")), "plain archive expands");

            if (windows) {
                // An alternate data stream name must fail as IOException, not as an unchecked exception.
                expectIOException("ADS entry", () -> new ZipSongArchive().extract(
                        zip(root, "ads", List.of("pkg/chart.bms", "pkg/chart.bms:evil")), fresh(root, "ads-out")));
                expectIOException("trailing space entry", () -> new ZipSongArchive().extract(
                        zip(root, "space", List.of("pkg/chart.bms", "pkg/x.wav ")), fresh(root, "space-out")));
                // A root directory named like a drive must not resolve outside the archive's folder.
                Path drive = zip(root, "drive", List.of("C:/chart.bms"));
                expectIOException("drive-like root", () -> SongArchives.expandToSongDirectory(drive));
                check(Files.isRegularFile(drive), "archive kept after drive-like root failure");
            }

            if (caseInsensitive) {
                Path dup = zip(root, "dup", List.of("pkg/A.bms", "pkg/a.bms"));
                Path out = fresh(root, "dup-out");
                expectIOException("case-only duplicate", () -> new ZipSongArchive().extract(dup, out));
                expectIOException("case-only duplicate expand", () -> SongArchives.expandToSongDirectory(dup));
                check(Files.isRegularFile(dup) && !Files.exists(dup.resolveSibling("pkg")),
                        "archive kept and no partial folder after duplicate failure");
            }
            System.out.println("ArchiveExtractionSafetyTest passed (windows=" + windows
                    + ", caseInsensitive=" + caseInsensitive + ")");
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
    }

    private static boolean isCaseInsensitive(Path root) throws IOException {
        Path probe = Files.createFile(root.resolve("CaseProbe"));
        boolean result = Files.exists(root.resolve("caseprobe"));
        Files.delete(probe);
        return result;
    }

    private static Path fresh(Path root, String name) throws IOException {
        return Files.createDirectory(root.resolve(name));
    }

    private static Path zip(Path root, String label, List<String> names) throws IOException {
        Path dir = Files.createDirectory(root.resolve(label + "-src"));
        Path zip = dir.resolve(label + ".zip");
        try (var out = new ZipOutputStream(Files.newOutputStream(zip), StandardCharsets.UTF_8)) {
            for (String n : names) {
                out.putNextEntry(new ZipEntry(n));
                out.write(("#TITLE " + n + "\n").getBytes(StandardCharsets.UTF_8));
                out.closeEntry();
            }
        }
        return zip;
    }

    private interface IoAction {
        void run() throws Exception;
    }

    private static void expectIOException(String label, IoAction action) throws Exception {
        try {
            action.run();
        } catch (IOException expected) {
            return;
        } catch (RuntimeException e) {
            throw new AssertionError(label + ": expected IOException but got " + e, e);
        }
        throw new AssertionError(label + ": expected IOException");
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError(label);
        }
    }
}
