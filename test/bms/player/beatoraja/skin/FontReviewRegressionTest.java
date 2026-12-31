package bms.player.beatoraja.skin;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.IntBuffer;
import java.util.function.BiFunction;

import com.badlogic.gdx.Application;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.Graphics;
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
 * 上流 #909 のレビュー指摘のうち、模擬 GL が必要な 2 件の回帰を防ぐ(窓なし・模擬 GL)。
 * Guards the 2 upstream #909 review points that require mock GL (no window, mock GL):
 * <ul>
 * <li>#2 通知のフォントは描画側の供給元を借り、同じ供給元を共有する。
 *     Message fonts borrow and share the renderer's exact font source.</li>
 * <li>#6 SDF のビットマップ文字でも、生成した代替字形には影を描く。
 *     In SDF bitmap text, generated fallback glyphs still get a shadow pass.</li>
 * </ul>
 */
public final class FontReviewRegressionTest {
    private static final Object VOID = new Object();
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
            int[] nextGlId = {1};
            Gdx.files = new Lwjgl3Files();
            Gdx.app = stub(Application.class, (name, a) -> switch (name) {
                case "postRunnable" -> { ((Runnable) a[0]).run(); yield VOID; }
                case "getType" -> Application.ApplicationType.Desktop;
                default -> null;
            });
            Gdx.graphics = stub(Graphics.class, (name, a) -> switch (name) {
                case "getWidth", "getBackBufferWidth" -> 1280;
                case "getHeight", "getBackBufferHeight" -> 720;
                default -> null;
            });
            Gdx.gl = Gdx.gl20 = stub(GL20.class, (name, a) -> switch (name) {
                case "glGetShaderiv", "glGetProgramiv" -> {
                    int pname = (Integer) a[1];
                    IntBuffer out = (IntBuffer) a[2];
                    out.put(out.position(), (pname == GL20.GL_ACTIVE_ATTRIBUTES || pname == GL20.GL_ACTIVE_UNIFORMS) ? 0 : 1);
                    yield VOID;
                }
                case "glCreateShader", "glCreateProgram", "glGenTexture", "glGenBuffer" -> nextGlId[0]++;
                case "glGetUniformLocation" -> 0;
                case "glGetShaderInfoLog", "glGetProgramInfoLog" -> "";
                default -> null;
            });
            ShaderProgram.pedantic = false;
            messageFontsBorrowRendererSource(fontPath);
            sdfFallbackShadow();
        } finally {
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
            for (int i = 0; i < 2; i++) {
                MessageRenderer.Message message = renderer.addMessage("message " + i, Color.WHITE, 0);
                Object font = field(MessageRenderer.Message.class, "font").get(message);
                check(font instanceof SystemFontFactory.FallbackBitmapFont f && f.source() == null,
                        "message font borrows renderer source without owning it");
                SystemFontFactory.OnDemandFallbackFontData data =
                        (SystemFontFactory.OnDemandFallbackFontData) ((SystemFontFactory.FallbackBitmapFont) font).getData();
                check(field(GlyphProvider.class, "source").get(data.glyphProvider()) == source,
                        "message font shares the renderer's exact font source");
            }
            check(field(MessageRenderer.class, "source").get(renderer) == source && ((SkinFontSource) source).isAvailable(),
                    "renderer keeps the same live source after messages");
        } finally {
            renderer.dispose();
        }
    }

    /** #6 */
    private static void sdfFallbackShadow() {
        Texture nativePage = new Texture(new GLOnlyTextureData(64, 64, 0, GL20.GL_RGBA, GL20.GL_RGBA, GL20.GL_UNSIGNED_BYTE));
        try {
            RecordingBatch batch = new RecordingBatch(nativePage);
            try {
                SkinObjectRenderer renderer = new SkinObjectRenderer(batch, new OrthographicCamera());
                int[] withoutShadow = drawSdf(renderer, batch, nativePage, new Vector2());
                int[] withShadow = drawSdf(renderer, batch, nativePage, new Vector2(2, 2));
                check(withoutShadow[1] > 0, "SDF text draws its generated fallback glyph");
                check(withShadow[1] == 2 * withoutShadow[1], "SDF text draws a shadow pass for generated fallback glyphs");
                check(withoutShadow[0] > 0 && withShadow[0] == withoutShadow[0],
                        "SDF text draws its own glyphs without an extra CPU shadow pass");
            } finally {
                batch.dispose();
            }
        } finally {
            nativePage.dispose();
        }
    }

    /** 元フォントと代替フォントの描画数を {nativeDraws, fallbackDraws} で返す。 / Returns {nativeDraws, fallbackDraws} for one draw. */
    private static int[] drawSdf(SkinObjectRenderer renderer, RecordingBatch batch, Texture nativePage, Vector2 shadow) {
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
            return new int[] {batch.nativeDraws, batch.fallbackDraws};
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

    private static final class RecordingBatch extends SpriteBatch {
        private final Texture nativePage;
        int nativeDraws, fallbackDraws;

        RecordingBatch(Texture nativePage) { super(16); this.nativePage = nativePage; }
        void reset() { nativeDraws = fallbackDraws = 0; }

        @Override
        public void draw(Texture texture, float[] spriteVertices, int offset, int count) {
            if (texture == nativePage) nativeDraws++;
            else fallbackDraws++;
        }
    }

    private static <T> T stub(Class<T> type, BiFunction<String, Object[], Object> overrides) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
            String name = method.getName();
            if ("equals".equals(name)) return proxy == args[0];
            if ("hashCode".equals(name)) return System.identityHashCode(proxy);
            Object result = overrides.apply(name, args);
            if (result != null) return result == VOID ? null : result;
            Class<?> ret = method.getReturnType();
            if (ret == int.class) throw new AssertionError("Unexpected int-returning call: " + type.getSimpleName() + "." + name);
            return ret == float.class ? 1f : ret == boolean.class ? false : null;
        }));
    }

    private static Field field(Class<?> owner, String name) throws NoSuchFieldException {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
