package bms.player.beatoraja.skin;

import java.util.Locale;
import java.util.Map;

/**
 * BCP 47 および OpenType ScriptLangTag の正規化ユーティリティ。
 * {@link FontCoverage} と {@link FallbackFontPolicy} の相互参照を切り離すための下位ヘルパー。
 *
 * BCP 47 and OpenType ScriptLangTag normalization helper extracted to break the
 * {@link FontCoverage} <-> {@link FallbackFontPolicy} cyclic dependency.
 */
final class FontLanguageTags {

    /** 言語(と地域)に既定の文字体系。CLDR likelySubtags の一部で、一行足せば広げられる。 / Default script per language (and region); a CLDR likelySubtags subset, extended one line at a time. */
    private static final Map<String, String> LIKELY_SCRIPTS = Map.ofEntries(
            Map.entry("ja", "Jpan"), Map.entry("ko", "Kore"), Map.entry("zh", "Hans"), Map.entry("zh-TW", "Hant"),
            Map.entry("zh-HK", "Hant"), Map.entry("zh-MO", "Hant"), Map.entry("th", "Thai"), Map.entry("en", "Latn"),
            Map.entry("de", "Latn"), Map.entry("es", "Latn"), Map.entry("fr", "Latn"), Map.entry("it", "Latn"),
            Map.entry("pt", "Latn"), Map.entry("vi", "Latn"), Map.entry("ru", "Cyrl"), Map.entry("uk", "Cyrl"));

    /**
     * 一つの言語だけが使う文字体系とその言語(und-Jpan → ja-Jpan)。Latn・Hani など複数の言語が使う文字体系は載せず、言語を作り出さない
     * (Hani だけは {@link #UNDETERMINED_HAN_LANGUAGE} の慣習で補う)。
     * Scripts used by a single language, with that language (und-Jpan becomes ja-Jpan). Scripts shared by several
     * languages (Latn, Hani, ...) are not listed, so no language is invented for them (Hani alone gets
     * {@link #UNDETERMINED_HAN_LANGUAGE} by convention).
     */
    private static final Map<String, String> SINGLE_LANGUAGE_SCRIPTS = Map.of(
            "Jpan", "ja", "Hira", "ja", "Kana", "ja", "Kore", "ko", "Hang", "ko", "Hans", "zh", "Hant", "zh", "Thai", "th");

    private static final String UNDETERMINED = "und";

    /**
     * 言語のない漢字(und-Hani)に補う言語。BMS の文字列は慣習的に MS932(日本語)なので、言語が分からない漢字は日本語とみなす。
     * The language given to Han without a language (und-Hani): BMS text is conventionally MS932 (Japanese), so Han of unknown
     * language is taken as Japanese.
     */
    private static final String HAN = "Hani", UNDETERMINED_HAN_LANGUAGE = "ja";

    private FontLanguageTags() {
    }

    /**
     * 言語タグ(BCP 47、または言語を省いた OpenType ScriptLangTag)を language-Script-REGION の正規 BCP 47 にする。
     * 文字体系だけのタグには und- を付け、一つの言語だけが使う文字体系なら言語を補い、文字体系のない言語には既定の文字体系を補う
     * (ko-KR → ko-Kore-KR、Kore → ko-Kore、Latn → und-Latn、zh-TW → zh-Hant-TW)。表にないものはそのまま。不正なら null。
     * Normalizes a language tag (BCP 47, or an OpenType ScriptLangTag without a language) to canonical
     * language-Script-REGION BCP 47: a script-only tag gains und-, a single-language script gains its language, and a
     * language without a script gains its default script (ko-KR to ko-Kore-KR, Kore to ko-Kore, Latn to und-Latn,
     * zh-TW to zh-Hant-TW). Tags not in the tables keep their parts. Null when malformed.
     */
    static String canonicalBcp47(String rawTag) {
        if (rawTag == null) {
            return null;
        }
        String tag = rawTag.trim().replace('_', '-');
        if (tag.isEmpty() || !tag.chars().allMatch(c -> c > ' ' && c < 0x7f)) {
            return null;
        }
        int dash = tag.indexOf('-');
        String first = dash < 0 ? tag : tag.substring(0, dash);
        if (first.length() == 4 && first.chars().allMatch(Character::isLetter)) {
            tag = UNDETERMINED + "-" + tag;
        }
        Locale parsed = Locale.forLanguageTag(tag);
        // Java は und を空の言語として返す。 / Java reports und as an empty language.
        String language = parsed.getLanguage(), script = parsed.getScript(), region = parsed.getCountry();
        if (language.isEmpty() && script.isEmpty()) {
            return null;
        }
        if (language.isEmpty()) {
            language = HAN.equals(script) ? UNDETERMINED_HAN_LANGUAGE : SINGLE_LANGUAGE_SCRIPTS.getOrDefault(script, "");
        }
        if (script.isEmpty()) {
            script = LIKELY_SCRIPTS.getOrDefault(language + "-" + region, LIKELY_SCRIPTS.getOrDefault(language, ""));
        }
        return new Locale.Builder().setLanguage(language).setScript(script).setRegion(region).build().toLanguageTag();
    }

    /** ロケールの正規 BCP 47。 / Canonical BCP 47 of a locale. */
    static String canonicalBcp47(Locale locale) {
        return locale != null ? canonicalBcp47(locale.toLanguageTag()) : null;
    }
}
