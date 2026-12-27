package bms.player.beatoraja.skin;

import java.util.Locale;

import com.badlogic.gdx.files.FileHandle;

/**
 * スケーラブルフォントファイルの拡張子判定と代替拡張子(.ttf ↔ .otf)解決。
 * {@link FontGeneratorPool}・{@link FallbackFontPolicy}・{@link SkinFontSource} の共通下位ユーティリティ。
 *
 * Scalable font file extension checks and alternate-extension (.ttf <-> .otf) resolution,
 * shared as a leaf helper by {@link FontGeneratorPool}, {@link FallbackFontPolicy}, and {@link SkinFontSource}.
 */
final class FontFiles {

    private FontFiles() {
    }

    static boolean isScalablePath(String path) {
        if (path == null) {
            return false;
        }
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".ttf") || lower.endsWith(".otf") || lower.endsWith(".ttc");
    }

    /**
     * 見つからないファイルの拡張子だけを置き換える。フォルダー・基本名・ハンドル種別は保つ。
     * Only substitutes a missing file's extension; preserves directory, basename, and handle type.
     */
    static FileHandle resolveFontFile(FileHandle file) {
        if (file == null || file.exists()) {
            return file;
        }
        String alt = getAlternativeExtension(file.name());
        if (alt == null) {
            return file;
        }
        FileHandle sibling = file.sibling(alt);
        return sibling.exists() ? sibling : file;
    }

    static String getAlternativeExtension(String path) {
        if (path == null) {
            return null;
        }
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".otf")) {
            return path.substring(0, path.length() - 4) + ".ttf";
        } else if (lower.endsWith(".ttf")) {
            return path.substring(0, path.length() - 4) + ".otf";
        }
        return null;
    }
}
