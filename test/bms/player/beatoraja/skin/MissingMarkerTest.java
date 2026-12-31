package bms.player.beatoraja.skin;

import java.lang.reflect.Proxy;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;

import com.badlogic.gdx.Application;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.Graphics;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Files;
import com.badlogic.gdx.graphics.GL20;
import com.badlogic.gdx.graphics.g2d.BitmapFont;
import com.badlogic.gdx.graphics.g2d.BitmapFont.Glyph;
import com.badlogic.gdx.graphics.g2d.GlyphLayout;
import com.badlogic.gdx.graphics.g2d.freetype.FreeTypeFontGenerator;
import com.badlogic.gdx.graphics.g2d.freetype.FreeTypeFontGenerator.FreeTypeFontParameter;
import com.badlogic.gdx.utils.GdxNativesLoader;

/**
 * どのフォントにもない文字は一つの欠落記号を共有し、代替ページを移った後は新しいページに詰め直す。GL は模擬で、窓は作らない。
 * Characters that no font has share one packed marker, which is packed again after the fallback pages were renewed.
 * GL is a mock; no window is created.
 */
public final class MissingMarkerTest {
    private static final List<Runnable> frame = new ArrayList<>();

    private MissingMarkerTest() {
    }

    public static void main(String[] args) {
        GdxNativesLoader.load();
        Gdx.files = new Lwjgl3Files();
        Gdx.app = stub(Application.class, (name, a) -> {
            if (name.equals("postRunnable")) frame.add((Runnable) a[0]);
            return name.equals("getType") ? Application.ApplicationType.Desktop : null;
        });
        Gdx.graphics = stub(Graphics.class, (name, a) -> null);
        int[] id = { 1 };
        Gdx.gl = Gdx.gl20 = stub(GL20.class, (name, a) -> {
            if (name.equals("glGetIntegerv")) ((IntBuffer) a[1]).put(0, 16384);
            return name.equals("glGenTexture") ? id[0]++ : null;
        });
        int pageSize = FreeTypeFontGenerator.getMaxTextureSize();
        // 一ページに一文字だけ入る大きさ。 / One glyph per page.
        FreeTypeFontGenerator.setMaxTextureSize(64);
        SkinFontSource source = new SkinFontSource("font/VL-Gothic-Regular.ttf", new String[0]);
        try {
            FreeTypeFontParameter p = new FreeTypeFontParameter();
            p.size = 47;
            p.characters = "";
            BitmapFont font = SystemFontFactory.createFont(source, p);
            FontSession session = ((SystemFontFactory.FallbackBitmapFont) font).session();
            StringBuilder missing = new StringBuilder();
            for (char c = '\uAC00'; c < '\uAC00' + 200; c++) missing.append(c);
            missing.appendCodePoint(0x10FFFD);
            GlyphLayout layout = new GlyphLayout(font, missing);
            check(session.atlas().pageCount() == 1, "201 missing characters pack one marker, pages=" + session.atlas().pageCount());
            Glyph first = font.getData().getGlyph('\uAC00');
            int shown = 0;
            for (Glyph glyph : layout.runs.first().glyphs) {
                if (glyph.width > 0 && samePlace(glyph, first)) shown++;
            }
            check(shown == 201, "BMP and supplementary characters show the same marker, shown=" + shown);
            check(first.id == '\uAC00' && font.getData().getGlyph('\uAC01').id == '\uAC01', "each character keeps its own id");

            FontSession.FallbackAtlas before = session.atlas();
            new GlyphLayout(font, "あいうえお");
            check(before.isFull(), "the pages are full");
            runFrame();
            check(session.atlas() != before && session.atlas().pageCount() == 0, "the font moved to empty fallback pages");
            Glyph again = font.getData().getGlyph('\uAC00');
            check(session.atlas().pageCount() == 1 && samePlace(again, font.getData().getGlyph('\uAC01'))
                    && again.width == first.width && again.xadvance == first.xadvance && again.yoffset == first.yoffset,
                    "the marker is packed again on the new pages with the same metrics");
            font.dispose();
            runFrame();
            check(FontSession.FallbackAtlas.liveOwnerCount() == 0, "all fallback pages are released");
        } finally {
            source.dispose();
            SystemFallbackGlyphs.resetGlobalSource();
            runFrame();
            FreeTypeFontGenerator.setMaxTextureSize(pageSize);
        }
        System.out.println("MissingMarkerTest passed (MOCK_GL)");
    }

    private static boolean samePlace(Glyph a, Glyph b) {
        return a.page == b.page && a.u == b.u && a.v == b.v && a.u2 == b.u2 && a.v2 == b.v2;
    }

    /** 次のフレームに予定された処理を実行する。 / Runs what was scheduled for the next frame. */
    private static void runFrame() {
        while (!frame.isEmpty()) frame.remove(0).run();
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
