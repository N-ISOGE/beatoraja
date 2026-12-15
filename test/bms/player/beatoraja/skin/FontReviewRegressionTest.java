package bms.player.beatoraja.skin;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.IntBuffer;

import com.badlogic.gdx.Application;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Files;
import com.badlogic.gdx.graphics.Color;
import com.badlogic.gdx.graphics.GL20;
import com.badlogic.gdx.graphics.OrthographicCamera;
import com.badlogic.gdx.graphics.Texture;
import com.badlogic.gdx.graphics.g2d.BitmapFont.BitmapFontData;
import com.badlogic.gdx.graphics.g2d.BitmapFont.Glyph;
import com.badlogic.gdx.graphics.g2d.SpriteBatch;
import com.badlogic.gdx.graphics.g2d.TextureRegion;
import com.badlogic.gdx.graphics.glutils.GLOnlyTextureData;
import com.badlogic.gdx.graphics.glutils.ShaderProgram;
import com.badlogic.gdx.math.Vector2;
import com.badlogic.gdx.utils.Array;
import com.badlogic.gdx.utils.GdxNativesLoader;

import bms.player.beatoraja.MessageRenderer;
import bms.player.beatoraja.skin.Skin.SkinObjectRenderer;

/**
 * 上流 #909 のレビュー指摘のうち、master で直っているものが戻らないことを確かめる(窓なし・模擬 GL)。
 * Guards review points on upstream #909 that master already fixes (no window, mock GL):
 * <ul>
 * <li>#2 通知のフォントは描画側の供給元を借り、通知ごとにフォントファイルを開かない。
 *     Message fonts borrow the renderer's source instead of opening the font file per message.</li>
 * <li>#5 画像文字のキャッシュ済み配置は描画の高さが変われば無効になる。
 *     A cached image-text layout is invalid once the region height changes.</li>
 * <li>#6 SDF のビットマップ文字でも、生成した代替字形には影を描く。
 *     In SDF bitmap text, generated fallback glyphs still get a shadow.</li>
 * </ul>
 */
public final class FontReviewRegressionTest {
    private static int checks;

    private static void check(boolean condition, String name) {
        checks++;
        if (!condition) throw new AssertionError(name);
        System.out.println("PASS " + name);
    }

    public static void main(String[] args) throws Exception {
        String fontPath = args.length == 0 ? "font/VL-Gothic-Regular.ttf" : args[0];
        GdxNativesLoader.load();
        var previousFiles = Gdx.files;
        var previousApp = Gdx.app;
        var previousGl = Gdx.gl;
        var previousGl20 = Gdx.gl20;
        var previousGraphics = Gdx.graphics;
        boolean previousPedantic = ShaderProgram.pedantic;
        try {
            Gdx.files = new Lwjgl3Files();
            Gdx.app = immediateApp();
            Gdx.gl = Gdx.gl20 = mockGl();
            Gdx.graphics = mockGraphics();
            // 模擬 GL は uniform を報告しない。 / The mock GL reports no uniforms.
            ShaderProgram.pedantic = false;
            messageFontsBorrowRendererSource(fontPath);
            imageLayoutFollowsHeight();
            sdfFallbackShadow();
        } finally {
            // 退役処理は即時実行の Application で済んでいる。 / Retirement already ran through the immediate Application.
            ShaderProgram.pedantic = previousPedantic;
            Gdx.files = previousFiles;
            Gdx.app = previousApp;
            Gdx.gl = previousGl;
            Gdx.gl20 = previousGl20;
            Gdx.graphics = previousGraphics;
        }
        System.out.println("FontReviewRegressionTest CHECKS=" + checks + " FAILURES=0 SCOPE=MOCK_GL");
    }

    /** #2 */
    private static void messageFontsBorrowRendererSource(String fontPath) throws Exception {
        MessageRenderer renderer = new MessageRenderer(fontPath);
        try {
            Object source = field(MessageRenderer.class, "source").get(renderer);
            check(source instanceof SkinFontSource s && s.isAvailable(), "message renderer opens one font source");
            for (int i = 0; i < 3; i++) {
                renderer.addMessage("message " + i, Color.WHITE, 0);
            }
            Array<?> messages = (Array<?>) field(MessageRenderer.class, "messages").get(renderer);
            check(messages.size == 3, "messages are initialized on the render thread");
            boolean allBorrow = true;
            for (Object message : messages) {
                Object font = field(MessageRenderer.Message.class, "font").get(message);
                allBorrow &= font instanceof SystemFontFactory.FallbackBitmapFont f && f.source() == null;
            }
            check(allBorrow, "each message font borrows the renderer source and owns none");
            check(field(MessageRenderer.class, "source").get(renderer) == source && ((SkinFontSource) source).isAvailable(),
                    "the renderer keeps the same source after messages");
        } finally {
            renderer.dispose();
        }
    }

    /** #5 */
    private static void imageLayoutFollowsHeight() {
        SkinTextImage.SkinTextImageSource source = new SkinTextImage.SkinTextImageSource(false);
        source.setSize(20);
        SkinTextImage text = new SkinTextImage(source);
        try {
            text.region.set(0, 0, 400, 10);
            SkinText.CachedTextLayout layout = text.createCachedTextLayout("  ");
            check(text.isCachedTextLayoutValid(layout), "cached image layout is valid at the height it was built for");
            text.region.height = 30;
            check(!text.isCachedTextLayoutValid(layout), "cached image layout is invalid after a height change");
        } finally {
            text.dispose();
        }
    }

    /** #6 */
    private static void sdfFallbackShadow() {
        Texture nativePage = new Texture(new GLOnlyTextureData(64, 64, 0, GL20.GL_RGBA, GL20.GL_RGBA, GL20.GL_UNSIGNED_BYTE));
        RecordingBatch batch = new RecordingBatch(nativePage);
        SkinObjectRenderer renderer = new SkinObjectRenderer(batch, new OrthographicCamera());
        int withoutShadow = fallbackDraws(renderer, batch, nativePage, new Vector2());
        int withShadow = fallbackDraws(renderer, batch, nativePage, new Vector2(2, 2));
        check(withoutShadow > 0, "SDF text draws its generated fallback glyph");
        check(withShadow == 2 * withoutShadow, "SDF text draws a shadow pass for generated fallback glyphs");
        check(batch.nativeDraws > 0, "SDF text draws its own glyphs");
        batch.dispose();
        nativePage.dispose();
    }

    /** 元フォントの文字と、元フォントにない文字を一度描き、代替ページへの描画数を返す。 / Draws native and missing characters once; returns draws on fallback pages. */
    private static int fallbackDraws(SkinObjectRenderer renderer, RecordingBatch batch, Texture nativePage, Vector2 shadow) {
        Array<TextureRegion> regions = new Array<>();
        regions.add(new TextureRegion(nativePage));
        SkinTextBitmap text = new SkinTextBitmap(data(), regions, null, 32,
                SkinTextBitmap.SkinTextBitmapSource.TYPE_DISTANCE_FIELD, null);
        try {
            text.region.set(0, 0, 200, 32);
            text.setOverflow(SkinText.OVERFLOW_OVERFLOW);
            text.setOutlineColor(new Color(0, 0, 0, 1));
            text.setShadowColor(new Color(0, 0, 0, 1));
            text.setShadowOffset(shadow);
            text.prepareFont("Aあ");
            text.setText("Aあ");
            batch.reset();
            text.draw(renderer, 0, 0);
            return batch.fallbackDraws;
        } finally {
            text.dispose();
        }
    }

    private static BitmapFontData data() {
        BitmapFontData data = new BitmapFontData();
        data.lineHeight = 32; data.capHeight = 24; data.ascent = 2;
        data.descent = -6; data.down = -32; data.spaceXadvance = 10;
        Glyph a = new Glyph();
        a.id = 'A'; a.width = 20; a.height = 24; a.xadvance = 22; a.yoffset = -24;
        data.setGlyph('A', a);
        return data;
    }

    /** 描画を数えるだけで GL に送らない。 / Counts draws without sending them to GL. */
    private static final class RecordingBatch extends SpriteBatch {
        private final Texture nativePage;
        int nativeDraws, fallbackDraws;

        RecordingBatch(Texture nativePage) {
            super(16);
            this.nativePage = nativePage;
        }

        void reset() {
            nativeDraws = fallbackDraws = 0;
        }

        @Override
        public void draw(Texture texture, float[] spriteVertices, int offset, int count) {
            if (texture == nativePage) nativeDraws++;
            else fallbackDraws++;
        }
    }

    private static Application immediateApp() {
        return (Application) Proxy.newProxyInstance(Application.class.getClassLoader(), new Class<?>[] {Application.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("postRunnable")) {
                        ((Runnable) args[0]).run();
                        return null;
                    }
                    if (method.getName().startsWith("log") || method.getName().startsWith("error")
                            || method.getName().startsWith("debug")) {
                        return null;
                    }
                    if (method.getName().equals("getType")) return Application.ApplicationType.Desktop;
                    // libGDX は Application を管理資源の鍵に使う。 / libGDX keys managed resources by Application.
                    if (method.getName().equals("equals")) return proxy == args[0];
                    if (method.getName().equals("hashCode")) return System.identityHashCode(proxy);
                    return method.getReturnType() == int.class ? 0 : null;
                });
    }

    /** 1280x720 の画面。拡張はない。 / A 1280x720 screen without extensions. */
    private static com.badlogic.gdx.Graphics mockGraphics() {
        return (com.badlogic.gdx.Graphics) Proxy.newProxyInstance(com.badlogic.gdx.Graphics.class.getClassLoader(),
                new Class<?>[] {com.badlogic.gdx.Graphics.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getWidth", "getBackBufferWidth" -> 1280;
                    case "getHeight", "getBackBufferHeight" -> 720;
                    case "supportsExtension" -> false;
                    default -> {
                        Class<?> type = method.getReturnType();
                        yield type == int.class ? 0 : type == float.class ? 1f : type == boolean.class ? false : null;
                    }
                });
    }

    /** シェーダーのコンパイルとリンクは成功として扱う模擬 GL。 / Mock GL that reports shader compilation and linking as successful. */
    private static GL20 mockGl() {
        int[] next = {1};
        return (GL20) Proxy.newProxyInstance(GL20.class.getClassLoader(), new Class<?>[] {GL20.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "glGetShaderiv", "glGetProgramiv" -> {
                            IntBuffer out = (IntBuffer) args[2];
                            int pname = (Integer) args[1];
                            boolean count = pname == GL20.GL_ACTIVE_ATTRIBUTES || pname == GL20.GL_ACTIVE_UNIFORMS;
                            out.put(out.position(), count ? 0 : 1);
                            return null;
                        }
                        case "glCreateShader", "glCreateProgram", "glGenTexture", "glGenBuffer" -> {
                            return next[0]++;
                        }
                        case "glGetShaderInfoLog", "glGetProgramInfoLog" -> {
                            return "";
                        }
                        default -> {
                            Class<?> type = method.getReturnType();
                            return type == int.class ? 0 : type == boolean.class ? false : null;
                        }
                    }
                });
    }

    private static Field field(Class<?> owner, String name) throws NoSuchFieldException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
