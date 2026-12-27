package bms.player.beatoraja.skin;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import com.badlogic.gdx.files.FileHandle;

/**
 * Boundary tests for extracted leaf helpers {@link FontFiles} and {@link FontLanguageTags}.
 */
public final class FontUtilitiesBoundaryTest {

    private static int checks;

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError("FAIL: " + message);
        }
        checks++;
    }

    public static void main(String[] args) throws Exception {
        testFontFiles();
        testFontLanguageTags();
        System.out.println("FontUtilitiesBoundaryTest passed (" + checks + " checks)");
    }

    private static void testFontFiles() throws Exception {
        check(FontFiles.isScalablePath("font/VL-Gothic-Regular.ttf"), ".ttf is scalable");
        check(FontFiles.isScalablePath("FONT/SAMPLE.OTF"), ".OTF uppercase is scalable");
        check(FontFiles.isScalablePath("NotoSansCJK.ttc"), ".ttc is scalable");
        check(!FontFiles.isScalablePath("font/score.fnt"), ".fnt is not scalable");
        check(!FontFiles.isScalablePath("font/score.woff2"), ".woff2 is not scalable");
        check(!FontFiles.isScalablePath(""), "empty path is not scalable");
        check(!FontFiles.isScalablePath(null), "null path is not scalable");

        check("sample.otf".equals(FontFiles.getAlternativeExtension("sample.ttf")), ".ttf alternates to .otf");
        check("Sample.ttf".equals(FontFiles.getAlternativeExtension("Sample.OTF")), ".OTF alternates to .ttf preserving basename case");
        check(FontFiles.getAlternativeExtension("collection.ttc") == null, ".ttc has no alternate extension");
        check(FontFiles.getAlternativeExtension("bitmap.fnt") == null, ".fnt has no alternate extension");
        check(FontFiles.getAlternativeExtension(null) == null, "null path has no alternate extension");

        check(FontFiles.resolveFontFile(null) == null, "resolveFontFile(null) returns null");

        Path tempDir = Files.createTempDirectory("font-files-boundary-");
        try {
            Path existingTtf = Files.writeString(tempDir.resolve("exact.ttf"), "stub");
            FileHandle existingHandle = new FileHandle(existingTtf.toFile());
            check(FontFiles.resolveFontFile(existingHandle) == existingHandle, "existing file returns same handle");

            Path siblingOtf = Files.writeString(tempDir.resolve("swap.otf"), "stub");
            FileHandle missingTtf = new FileHandle(tempDir.resolve("swap.ttf").toFile());
            FileHandle resolvedOtf = FontFiles.resolveFontFile(missingTtf);
            check(resolvedOtf.file().toPath().equals(siblingOtf), "missing .ttf resolves to existing sibling .otf");

            Path siblingTtf = Files.writeString(tempDir.resolve("rev.ttf"), "stub");
            FileHandle missingOtf = new FileHandle(tempDir.resolve("rev.otf").toFile());
            FileHandle resolvedTtf = FontFiles.resolveFontFile(missingOtf);
            check(resolvedTtf.file().toPath().equals(siblingTtf), "missing .otf resolves to existing sibling .ttf");

            FileHandle missingBoth = new FileHandle(tempDir.resolve("absent.ttf").toFile());
            check(FontFiles.resolveFontFile(missingBoth) == missingBoth, "missing both returns original handle");

            FileHandle missingTtc = new FileHandle(tempDir.resolve("absent.ttc").toFile());
            check(FontFiles.resolveFontFile(missingTtc) == missingTtc, "missing .ttc returns original handle");
        } finally {
            try (var stream = Files.list(tempDir)) {
                for (Path p : stream.toList()) {
                    Files.deleteIfExists(p);
                }
            }
            Files.deleteIfExists(tempDir);
        }
    }

    private static void testFontLanguageTags() {
        check(FontLanguageTags.canonicalBcp47((String) null) == null, "null string returns null");
        check(FontLanguageTags.canonicalBcp47((Locale) null) == null, "null locale returns null");
        check(FontLanguageTags.canonicalBcp47("") == null, "empty string returns null");
        check(FontLanguageTags.canonicalBcp47("   ") == null, "whitespace returns null");
        check(FontLanguageTags.canonicalBcp47("x") == null, "invalid private subtag returns null");
        check(FontLanguageTags.canonicalBcp47("한국") == null, "non-ASCII returns null");

        check("ko-Kore".equals(FontLanguageTags.canonicalBcp47("Kore")), "Kore -> ko-Kore");
        check("ja-Jpan".equals(FontLanguageTags.canonicalBcp47("Jpan")), "Jpan -> ja-Jpan");
        check("zh-Hant-HK".equals(FontLanguageTags.canonicalBcp47("Hant-HK")), "Hant-HK -> zh-Hant-HK");
        check("und-Latn".equals(FontLanguageTags.canonicalBcp47("Latn")), "Latn -> und-Latn");
        check("ja-Hani".equals(FontLanguageTags.canonicalBcp47("Hani")), "Hani -> ja-Hani (BMS convention)");
        check("ko-Hani".equals(FontLanguageTags.canonicalBcp47("ko-Hani")), "ko-Hani preserved");
        check("zh-Hani".equals(FontLanguageTags.canonicalBcp47("zh-Hani")), "zh-Hani preserved");

        check("ko-Kore-KR".equals(FontLanguageTags.canonicalBcp47(Locale.KOREA)), "Locale.KOREA -> ko-Kore-KR");
        check("ja-Jpan-JP".equals(FontLanguageTags.canonicalBcp47(Locale.JAPAN)), "Locale.JAPAN -> ja-Jpan-JP");
        check("zh-Hant-TW".equals(FontLanguageTags.canonicalBcp47("zh-TW")), "zh-TW -> zh-Hant-TW");
        check("zh-Hans-CN".equals(FontLanguageTags.canonicalBcp47("zh_CN")), "zh_CN underscore -> zh-Hans-CN");
        check("en-Latn-US".equals(FontLanguageTags.canonicalBcp47(Locale.US)), "Locale.US -> en-Latn-US");
        check("ar-EG".equals(FontLanguageTags.canonicalBcp47("ar-EG")), "unlisted script language passes through");
    }
}
