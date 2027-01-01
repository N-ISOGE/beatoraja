package bms.player.beatoraja.skin;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

import com.badlogic.gdx.Application;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.Graphics;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Files;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.GL20;
import com.badlogic.gdx.graphics.Pixmap;
import com.badlogic.gdx.graphics.Texture;
import com.badlogic.gdx.graphics.g2d.BitmapFont;
import com.badlogic.gdx.graphics.g2d.PixmapPacker;
import com.badlogic.gdx.graphics.g2d.freetype.FreeTypeFontGenerator;
import com.badlogic.gdx.utils.GdxNativesLoader;

import bms.player.beatoraja.skin.property.StringPropertyFactory;

/**
 * 元フォントと代替フォントのページがどの順で増えても、各グリフは自分を詰めたページを指す。GL は模擬で、窓は作らない。
 * Every glyph keeps pointing at the page it was packed on, in whatever order main and fallback pages are added. GL is a
 * mock; no window is created.
 */
public final class FontPageGrowthTest {
    /** VL-Gothic にない絵文字。代替ページに載る。 / Emoji that VL-Gothic lacks; they go to fallback pages. */
    private static final int[] FALLBACK = { 0x1F600, 0x1F680, 0x1F431, 0x1F355, 0x1F3B5, 0x1F30D, 0x1F4A1, 0x1F697, 0x1F33B, 0x1F384 };

    private FontPageGrowthTest() {
    }

    public static void main(String[] args) throws Exception {
        GdxNativesLoader.load();
        Gdx.files = new Lwjgl3Files();
        Gdx.app = stub(Application.class, (name, a) -> name.equals("getType") ? Application.ApplicationType.Desktop : null);
        Gdx.graphics = stub(Graphics.class, (name, a) -> name.equals("supportsExtension") ? true : null);
        int[] id = { 1 };
        Gdx.gl = Gdx.gl20 = stub(GL20.class, (name, a) -> {
            if (name.equals("glGenTexture")) return id[0]++;
            if (name.equals("glGetIntegerv")) ((IntBuffer) a[1]).put(0, 16384);
            return null;
        });
        int pageSize = FreeTypeFontGenerator.getMaxTextureSize();
        SkinFontSource source = new SkinFontSource(new FileHandle("font/VL-Gothic-Regular.ttf"),
                new String[] { "font/NotoEmoji-VariableFont_wght.ttf" });
        try {
            FreeTypeFontGenerator.setMaxTextureSize(256);
            grow(source, "fallback first", 48, emoji(0, 1), kana(0, 80));
            grow(source, "main font first", 48, kana(0, 80), emoji(0, 10));
            grow(source, "alternating", 48, emoji(0, 1), kana(0, 40), emoji(1, 10), kana(40, 80));
            // グリフ表(512 字ごと)の境目。表の中の位置が 511 と 0 の、VL-Gothic が持つ漢字。
            // An edge between glyph tables (512 characters each): kanji that VL-Gothic has, at positions 511 and 0.
            grow(source, "table edge", 48, emoji(0, 1), kana(0, 40), "\u61FF\u6200");
            // 元フォントのページが代替ページより小さい場合。 / Main pages smaller than the fallback pages.
            FreeTypeFontGenerator.setMaxTextureSize(1024);
            grow(source, "different page sizes", 16, emoji(0, 1), kanji(1500), emoji(1, 10));
            FreeTypeFontGenerator.setMaxTextureSize(128);
            renew(source);
        } finally {
            FreeTypeFontGenerator.setMaxTextureSize(pageSize);
            source.dispose();
        }
        System.out.println("FontPageGrowthTest passed (MOCK_GL)");
    }

    private static void grow(SkinFontSource source, String label, int size, String... steps) throws Exception {
        SkinTextFont text = new SkinTextFont(source, 0, size, 0, StringPropertyFactory.getStringProperty(-1));
        try {
            text.region.set(0, 0, 100000, size);
            text.prepareFont("A");
            Field field = SkinTextFont.class.getDeclaredField("session");
            field.setAccessible(true);
            FontSession session = (FontSession) field.get(text);
            BitmapFont font = text.getFont();
            Map<BitmapFont.Glyph, Integer> given = new IdentityHashMap<>();
            Map<BitmapFont.Glyph, PixmapPacker.Page> packedOn = new IdentityHashMap<>();
            for (BitmapFont.Glyph glyph : glyphs(font)) given.put(glyph, glyph.page);
            int mainGlyphs = 0, fallbackGlyphs = 0;
            // 1 文字ずつ足す。packer は最後のページにだけ詰めるので、増えたグリフの正しいページがその場で分かる。
            // Add one character at a time. The packer only packs onto its last page, so the right page of a new glyph is known.
            for (int cp : String.join("", steps).codePoints().toArray()) {
                text.getTextWidth(new String(Character.toChars(cp)));
                boolean fallback = cp > 0xFFFF;
                PixmapPacker.Page last = (fallback ? session.atlas().packer : session.packer()).getPages().peek();
                for (BitmapFont.Glyph glyph : glyphs(font)) {
                    if (given.putIfAbsent(glyph, glyph.page) != null) continue;
                    packedOn.put(glyph, last);
                    if (fallback) fallbackGlyphs++; else mainGlyphs++;
                }
            }
            check(field.get(text) == session && text.getFont() == font, label + ": one session is used throughout");
            check(session.packer().getPages().size > 1, label + ": the main font needs more than one page");
            int[] wanted = String.join("", steps).codePoints().toArray();
            int wantedFallback = (int) java.util.Arrays.stream(wanted).filter(cp -> cp > 0xFFFF).count();
            check(fallbackGlyphs == wantedFallback && mainGlyphs == wanted.length - wantedFallback,
                    label + ": " + mainGlyphs + " main and " + fallbackGlyphs + " fallback glyphs were added");

            // 同じ文字を何度引いても、同じグリフと同じ番号が返る。 / Looking a character up again returns the same glyph and number.
            for (BitmapFont.Glyph glyph : packedOn.keySet()) {
                for (int i = 0; i < 2; i++) {
                    if (font.getData().getGlyph((char) glyph.id) != glyph) throw new AssertionError(label + ": " + name(glyph) + " was made again");
                }
            }
            check(given.entrySet().stream().allMatch(e -> e.getKey().page == e.getValue()), label + ": page numbers never change");
            packedOn.forEach((glyph, page) -> verify(label, font, glyph, page));
            check(true, label + ": every glyph points at the page it was packed on");
        } finally {
            text.dispose();
        }
    }

    /** ページと UV の四辺が、そのグリフを詰めた場所を指す。 / The page and all four UV edges point at the place the glyph was packed. */
    private static void verify(String label, BitmapFont font, BitmapFont.Glyph glyph, PixmapPacker.Page page) {
        if (font.getRegion(glyph.page).getTexture() != page.getTexture()) {
            throw new AssertionError(label + ": " + name(glyph) + " points at another page, number " + glyph.page);
        }
        float w = page.getPixmap().getWidth(), h = page.getPixmap().getHeight();
        if (differs(glyph.u, glyph.srcX / w) || differs(glyph.u2, (glyph.srcX + glyph.width) / w)
                || differs(Math.min(glyph.v, glyph.v2), glyph.srcY / h)
                || differs(Math.max(glyph.v, glyph.v2), (glyph.srcY + glyph.height) / h)) {
            throw new AssertionError(label + ": " + name(glyph) + " has UVs of another place");
        }
    }

    private static boolean differs(float a, float b) {
        return Math.abs(a - b) > 1e-5f;
    }

    private static String name(BitmapFont.Glyph glyph) {
        return "U+" + Integer.toHexString(glyph.id);
    }

    private static List<BitmapFont.Glyph> glyphs(BitmapFont font) {
        List<BitmapFont.Glyph> result = new ArrayList<>();
        for (BitmapFont.Glyph[] table : font.getData().glyphs) {
            if (table == null) continue;
            for (BitmapFont.Glyph glyph : table) if (glyph != null) result.add(glyph);
        }
        return result;
    }

    /**
     * 代替ページを何度替えても、領域は使い回され、使い終えたテクスチャを指さない。
     * However often the fallback pages are renewed, regions are reused and never show a retired texture.
     */
    private static void renew(SkinFontSource source) throws Exception {
        SkinTextFont text = new SkinTextFont(source, 0, 48, 0, StringPropertyFactory.getStringProperty(-1));
        try {
            text.region.set(0, 0, 100000, 48);
            text.prepareFont("A");
            Field field = SkinTextFont.class.getDeclaredField("session");
            field.setAccessible(true);
            FontSession session = (FontSession) field.get(text);
            int emoji = 0x1F400, renewals = 0, kana = 0;
            while (emoji < 0x1F4F0) {
                text.getTextWidth(new String(Character.toChars(emoji++)));
                // 代替ページの間に主ページを挟む。 / Put main pages between the fallback pages.
                if (emoji % 8 == 0 && kana < 80) text.getTextWidth(kana(kana, kana += 2));
                if (session.atlas().isFull()) {
                    session.renewFallbackAtlas();
                    renewals++;
                }
                Map<Texture, Pixmap> live = pages(session.packer());
                live.putAll(pages(session.atlas().packer));
                text.getFont().getRegions().forEach(region -> {
                    if (!live.containsKey(region.getTexture())) throw new AssertionError("a region shows a retired texture");
                });
            }
            check(field.get(text) == session && renewals > 3, "renewal: " + renewals + " renewals in one session");
            check(text.getFont().getRegions().size <= session.packer().getPages().size + FontSession.FallbackAtlas.MAX_ACTIVE_PAGES,
                    "renewal: regions are reused (" + text.getFont().getRegions().size + ")");
        } finally {
            text.dispose();
        }
    }

    private static Map<Texture, Pixmap> pages(PixmapPacker packer) {
        Map<Texture, Pixmap> result = new HashMap<>();
        for (PixmapPacker.Page page : packer.getPages()) result.put(page.getTexture(), page.getPixmap());
        return result;
    }

    private static String emoji(int from, int to) {
        StringBuilder s = new StringBuilder();
        for (int i = from; i < to; i++) s.appendCodePoint(FALLBACK[i]);
        return s.toString();
    }

    private static String kana(int from, int to) {
        StringBuilder s = new StringBuilder();
        for (int i = from; i < to; i++) s.append((char) (0x3042 + i));
        return s.toString();
    }

    /** VL-Gothic が持つ漢字。 / Kanji that VL-Gothic has. */
    private static String kanji(int count) {
        FontCoverage coverage = FontCoverage.read(new FileHandle("font/VL-Gothic-Regular.ttf"), 0);
        StringBuilder s = new StringBuilder();
        for (char c = 0x4E00; s.length() < count; c++) if (coverage.mayContain(c)) s.append(c);
        return s.toString();
    }

    /** 答えない呼び出しには戻り値の型の既定値を返す。 / Calls without an answer return the default value of their type. */
    private static <T> T stub(Class<T> type, BiFunction<String, Object[], Object> answer) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type }, (proxy, method, a) -> {
            Object value = answer.apply(method.getName(), a);
            Class<?> result = method.getReturnType();
            if (value != null || !result.isPrimitive() || result == void.class) return value;
            return java.lang.reflect.Array.get(java.lang.reflect.Array.newInstance(result, 1), 0);
        }));
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
        System.out.println("OK " + message);
    }
}
