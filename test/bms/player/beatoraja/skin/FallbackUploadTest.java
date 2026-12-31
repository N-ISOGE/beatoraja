package bms.player.beatoraja.skin;

import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

import com.badlogic.gdx.Application;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.Graphics;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Files;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.GL20;
import com.badlogic.gdx.graphics.g2d.BitmapFont.BitmapFontData;
import com.badlogic.gdx.graphics.g2d.PixmapPacker;
import com.badlogic.gdx.graphics.g2d.TextureRegion;
import com.badlogic.gdx.graphics.g2d.freetype.FreeTypeFontGenerator;
import com.badlogic.gdx.graphics.g2d.freetype.FreeTypeFontGenerator.FreeTypeFontParameter;
import com.badlogic.gdx.utils.Array;
import com.badlogic.gdx.utils.GdxNativesLoader;

import bms.player.beatoraja.skin.SystemFallbackGlyphs.SystemFallbackAtlas;

/**
 * 代替グリフを足したとき、送信済みのページは足した矩形だけを送り、テクスチャの画素はページと一致する。GL は模擬で、窓は作らない。
 * Adding a fallback glyph to an uploaded page sends only its rectangle, and the texture pixels equal the page. GL is a
 * mock that keeps the uploaded pixels; no window is created.
 */
public final class FallbackUploadTest {
    private static final String TEXT = "あいうえお漢字鬱機械学習人間世界総合開発技術研究所東京大阪名古屋";
    private static final Map<Integer, byte[]> pixels = new HashMap<>();
    private static final Map<Integer, Integer> widths = new HashMap<>();
    private static final List<Runnable> frame = new ArrayList<>();
    private static int bound, wholePages, rectangles;

    private FallbackUploadTest() {
    }

    public static void main(String[] args) {
        GdxNativesLoader.load();
        Gdx.files = new Lwjgl3Files();
        Gdx.app = stub(Application.class, (name, a) -> {
            if (name.equals("postRunnable")) frame.add((Runnable) a[0]);
            return name.equals("getType") ? Application.ApplicationType.Desktop : null;
        });
        Gdx.graphics = stub(Graphics.class, (name, a) -> name.equals("supportsExtension") ? true : null);
        int[] id = { 1 };
        Gdx.gl = Gdx.gl20 = stub(GL20.class, (name, a) -> {
            switch (name) {
                case "glGenTexture": return id[0]++;
                case "glBindTexture": bound = (Integer) a[1]; break;
                case "glGetIntegerv": ((IntBuffer) a[1]).put(0, 16384); break;
                case "glTexImage2D": wholePage((Integer) a[3], (Integer) a[4], (ByteBuffer) a[8]); break;
                case "glTexSubImage2D": rectangle((Integer) a[2], (Integer) a[3], (Integer) a[4], (Integer) a[5], (ByteBuffer) a[8]); break;
                default: break;
            }
            return null;
        });
        int pageSize = FreeTypeFontGenerator.getMaxTextureSize();
        FreeTypeFontGenerator.setMaxTextureSize(256);
        FreeTypeFontGenerator generator = new FreeTypeFontGenerator(new FileHandle("font/VL-Gothic-Regular.ttf"));
        try {
            freeTypeText(generator, false);
            freeTypeText(generator, true);
            bitmapText();
        } finally {
            generator.dispose();
            FreeTypeFontGenerator.setMaxTextureSize(pageSize);
        }
        System.out.println("FallbackUploadTest passed (MOCK_GL)");
    }

    private static void freeTypeText(FreeTypeFontGenerator generator, boolean mipMaps) {
        FreeTypeFontParameter p = new FreeTypeFontParameter();
        p.size = 48;
        p.characters = "";
        p.genMipMaps = mipMaps;
        FontSession session = FontSession.open(generator, p);
        try {
            wholePages = rectangles = 0;
            TEXT.codePoints().forEach(cp -> session.pack(generator.generateGlyphAndBitmap(cp, p.size, false), cp, cp));
            int pages = session.atlas().pageCount(), glyphs = TEXT.length();
            check(pages > 1, "the text needs more than one page");
            if (mipMaps) {
                check(wholePages == glyphs && rectangles == 0, "fonts with mipmaps keep sending whole pages");
            } else {
                check(wholePages == pages && rectangles == glyphs - pages,
                        "each page is sent once, then only rectangles: pages=" + wholePages + " rectangles=" + rectangles);
            }
            check(sameAsPages(session.atlas().packer), "texture pixels equal the pages, mipmaps=" + mipMaps);
        } finally {
            session.dispose();
            cleanUp();
        }
    }

    private static void bitmapText() {
        SkinFontSource source = new SkinFontSource(new FileHandle("font/VL-Gothic-Regular.ttf"), new String[0]);
        BitmapFontData data = new BitmapFontData();
        data.lineHeight = 48;
        data.capHeight = 36;
        Array<TextureRegion> regions = Array.with(new TextureRegion());
        SkinTextBitmap text = new SkinTextBitmap(data, regions, source, 48, 1, null);
        text.setOutlineWidth(2);
        try {
            text.prepareFont("あ");
            wholePages = rectangles = 0;
            text.prepareFont("あい");
            check(wholePages == 0 && rectangles == 1, "one more glyph on an uploaded page sends one rectangle");
            text.prepareFont(TEXT);
            SystemFallbackAtlas atlas = SystemFallbackAtlas.acquire(text.getFallbackParameter(), source, false);
            check(atlas.pageCount() > 1 && sameAsPages(atlas.packer), "texture pixels equal the pages of bitmap text");
            atlas.release();
        } finally {
            text.dispose();
            source.dispose();
            cleanUp();
        }
    }

    /** 次のフレームに予定された解放を実行する。 / Runs the cleanup scheduled for the next frame. */
    private static void cleanUp() {
        while (!frame.isEmpty()) frame.remove(0).run();
    }

    private static void wholePage(int width, int height, ByteBuffer source) {
        if (source == null) return;
        wholePages++;
        byte[] copy = new byte[4 * width * height];
        source.duplicate().position(0).get(copy);
        pixels.put(bound, copy);
        widths.put(bound, width);
    }

    private static void rectangle(int x, int y, int width, int height, ByteBuffer source) {
        rectangles++;
        byte[] target = pixels.get(bound);
        for (int row = 0; row < height; row++) {
            source.duplicate().position(4 * width * row).get(target, 4 * (widths.get(bound) * (y + row) + x), 4 * width);
        }
    }

    private static boolean sameAsPages(PixmapPacker packer) {
        for (PixmapPacker.Page page : packer.getPages()) {
            ByteBuffer source = page.getPixmap().getPixels().duplicate().position(0);
            byte[] expected = new byte[source.remaining()];
            source.get(expected);
            if (!Arrays.equals(expected, pixels.get(page.getTexture().getTextureObjectHandle()))) return false;
        }
        return true;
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
