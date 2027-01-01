package bms.player.beatoraja.skin.json;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import bms.player.beatoraja.SkinConfig;
import bms.player.beatoraja.skin.MockTextureEnvironment;
import bms.player.beatoraja.skin.Skin;
import bms.player.beatoraja.skin.SkinFontSource;
import bms.player.beatoraja.skin.SkinHeader;
import bms.player.beatoraja.skin.SkinLoader;
import bms.player.beatoraja.skin.SkinType;
import bms.player.beatoraja.skin.lua.SkinLuaAccessor;
import com.badlogic.gdx.graphics.Texture;

/** Tests cleanup when an image loads but its destination is invalid. */
public final class JSONSkinResourceLifecycleTest {
    public static void main(String[] args) throws Exception {
        assertLuaLifecycle();
        assertRestrictedVectorFallback();
        try (var gl = new MockTextureEnvironment()) {
            Texture texture = gl.createTexture();
            int handle = texture.getTextureObjectHandle();
            var loader = new JSONSkinLoader() {
                @Override
                protected Object getSource(String id, Path path) {
                    registerResource(texture);
                    return texture;
                }
            };
            var skin = new JsonSkin.Skin();
            var image = new JsonSkin.Image();
            image.id = "image";
            image.src = "source";
            skin.image = new JsonSkin.Image[] { image };
            var destination = new JsonSkin.Destination();
            destination.id = "image";
            destination.dst = null;
            skin.destination = new JsonSkin.Destination[] { destination };
            var header = new SkinHeader();
            header.setCustomOptions(new SkinHeader.CustomOption[0]);
            header.setCustomOffsets(new SkinHeader.CustomOffset[0]);
            Skin result = loader.loadJsonSkin(header, skin, SkinType.DECIDE,
                    new SkinConfig.Property(), Path.of("skin/test.json"));
            if (result != null) throw new AssertionError("Invalid destination must fail skin loading");
            gl.assertDeletedOnce(handle);
        }
        System.out.println("JSONSkinResourceLifecycleTest passed");
    }

    /** A restricted preview must reject TTF fallbacks of a .fnt font outside the skin folder. */
    private static void assertRestrictedVectorFallback() throws Exception {
        Path root = Files.createTempDirectory("json-preview-font").toRealPath();
        var field = SkinLoader.class.getDeclaredField("previewSkinRoot");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        var previewRoot = (ThreadLocal<Path>) field.get(null);
        try (var gl = new MockTextureEnvironment()) {
            previewRoot.set(root);
            if (requestedFallbacks(root, "inside.ttf").size() != 1) {
                throw new AssertionError("Fallback inside the preview root must be used");
            }
            if (!requestedFallbacks(root, "../outside.ttf").isEmpty()) {
                throw new AssertionError("Fallback outside the preview root must be rejected");
            }
            Path fonts = Path.of("font").toAbsolutePath();
            Path bundled = fonts.resolve("VL-Gothic-Regular.ttf");
            // The unnormalized form must not reach the file system: ".." after a link resolves differently there.
            if (!requestedFallbacks(root, fonts.resolve("../font/VL-Gothic-Regular.ttf").toString()).equals(List.of(bundled.toString()))) {
                throw new AssertionError("Installed fonts must be readable by their checked path");
            }
            for (String denied : new String[] { "OFL-NotoEmoji.txt", "../outside.ttf", "page.fnt" }) {
                if (!requestedFallbacks(root, fonts.resolve(denied).toString()).isEmpty()) {
                    throw new AssertionError("Only TTF/OTF files below font/ may be read: " + denied);
                }
            }
        } finally {
            previewRoot.remove();
            Files.delete(root);
        }
    }

    private static List<String> requestedFallbacks(Path root, String fallbackPath) {
        var requested = new ArrayList<String>();
        var loader = new JSONSkinLoader() {
            @Override
            SkinFontSource getFontSource(String fontPath, String[] fallbackFontPaths) {
                requested.add(fontPath);
                return null;
            }
        };
        var fallback = new JsonSkin.FontFallback();
        fallback.path = fallbackPath;
        var font = new JsonSkin.Font();
        font.id = "font";
        font.path = "main.fnt";
        font.fallback = new JsonSkin.FontFallback[] { fallback };
        var text = new JsonSkin.Text();
        text.id = "text";
        text.font = "font";
        text.size = 10;
        var destination = new JsonSkin.Destination();
        destination.id = "text";
        destination.dst = new JsonSkin.Animation[0];
        var definition = new JsonSkin.Skin();
        definition.font = new JsonSkin.Font[] { font };
        definition.text = new JsonSkin.Text[] { text };
        definition.destination = new JsonSkin.Destination[] { destination };
        var header = new SkinHeader();
        header.setCustomOptions(new SkinHeader.CustomOption[0]);
        header.setCustomOffsets(new SkinHeader.CustomOffset[0]);
        Skin loaded = loader.loadJsonSkin(header, definition, SkinType.DECIDE,
                new SkinConfig.Property(), root.resolve("main.json"));
        if (loaded != null) loaded.dispose();
        return requested;
    }

    private static void assertLuaLifecycle() {
        int[] disposed = {0};
        var lua = new SkinLuaAccessor(false) {
            @Override public void dispose() { disposed[0]++; super.dispose(); }
        };
        var loader = new JSONSkinLoader(lua);
        var definition = new JsonSkin.Skin();
        definition.source = new JsonSkin.Source[0];
        definition.destination = new JsonSkin.Destination[0];
        var header = new SkinHeader();
        header.setCustomOptions(new SkinHeader.CustomOption[0]);
        header.setCustomOffsets(new SkinHeader.CustomOffset[0]);
        Skin loaded = loader.loadJsonSkin(header, definition, SkinType.DECIDE,
                new SkinConfig.Property(), Path.of("skin/test.json"));
        if (loaded == null) throw new AssertionError("Empty skin should load");
        if (disposed[0] != 0) throw new AssertionError("Lua must remain alive while skin is loaded");
        loaded.dispose();
        loaded.dispose();
        if (disposed[0] != 1) throw new AssertionError("Skin must release Lua exactly once");
    }
}
