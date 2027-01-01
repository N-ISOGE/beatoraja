package bms.player.beatoraja.skin.lr2;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import bms.player.beatoraja.Config;
import bms.player.beatoraja.MainState;
import bms.player.beatoraja.Resolution;
import bms.player.beatoraja.skin.MockTextureEnvironment;
import bms.player.beatoraja.skin.Skin;
import bms.player.beatoraja.skin.SkinHeader;
import bms.player.beatoraja.skin.SkinLoader;
import com.badlogic.gdx.utils.IntIntMap;

/** Tests cleanup when an LR2 skin file cannot be read. */
public final class LR2SkinResourceLifecycleTest {
    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("lr2-skin-resource-test");
        try (var gl = new MockTextureEnvironment()) {
            var header = new SkinHeader();
            header.setSourceResolution(Resolution.HD);
            header.setDestinationResolution(Resolution.HD);
            var skin = new Skin(header);
            var texture = gl.createTexture();
            int handle = texture.getTextureObjectHandle();
            skin.addResource(texture);
            var loader = new LR2SkinCSVLoader<Skin>(Resolution.HD, new Config()) {
                @Override
                public Skin loadSkin(MainState state, SkinHeader ignored, IntIntMap options) throws IOException {
                    loadSkin0(skin, directory.resolve("missing.lr2skin"), state, options);
                    return skin;
                }
            };
            loader.skin = skin;
            try {
                loader.loadSkin(null, header, new IntIntMap());
                throw new AssertionError("Missing LR2 file must fail loading");
            } catch (IOException expected) {
            }
            gl.assertDeletedOnce(handle);
        } finally {
            Files.delete(directory);
        }
        verifyIncludeState();
        verifyRestrictedPreviewIndexes();
        System.out.println("LR2SkinResourceLifecycleTest passed");
    }

    /** Images and fonts refused by a restricted preview must keep their list index. */
    private static void verifyRestrictedPreviewIndexes() throws Exception {
        Path directory = Files.createTempDirectory("lr2-preview-index-test").toRealPath();
        Path main = directory.resolve("main.lr2skin");
        String outside = directory.resolveSibling("outside").toString().replace('\\', '/');
        var field = SkinLoader.class.getDeclaredField("previewSkinRoot");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        var previewRoot = (ThreadLocal<Path>) field.get(null);
        try {
            Files.writeString(main, "#IMAGE," + outside + ".png\n#IMAGE,LR2files\\Theme/missing.png\n"
                    + "#LR2FONT," + outside + ".lr2font\n#LR2FONT,LR2files\\Theme/missing.lr2font\n");
            var header = new SkinHeader();
            header.setSourceResolution(Resolution.HD);
            header.setDestinationResolution(Resolution.HD);
            var config = new Config();
            config.setSkinpath(directory.toString().replace('\\', '/'));
            var skin = new Skin(header);
            try {
                var loader = new LR2SkinCSVLoader<Skin>(Resolution.HD, config) {
                    @Override
                    public Skin loadSkin(MainState state, SkinHeader ignored, IntIntMap options) throws IOException {
                        loadSkin0(skin, main, state, options);
                        return skin;
                    }
                };
                loader.skin = skin;
                previewRoot.set(directory);
                loader.loadSkin(null, header, new IntIntMap());
                if (loader.imagelist.size != 2 || loader.fontlist.size != 2) {
                    throw new AssertionError("Refused resources must keep their index: images="
                            + loader.imagelist.size + " fonts=" + loader.fontlist.size);
                }
            } finally {
                previewRoot.remove();
                skin.dispose();
            }
        } finally {
            Files.deleteIfExists(main);
            Files.deleteIfExists(directory);
        }
    }

    private static void verifyIncludeState() throws IOException {
        Path directory = Files.createTempDirectory("lr2-include-test");
        Path main = directory.resolve("main.lr2skin");
        Path child = directory.resolve("child.csv");
        Path outside = Files.createTempFile("lr2-shared-include", ".csv");
        try {
            Files.writeString(main, "#SETOPTION,1,1\n#IF,1\n#INCLUDE,LR2files\\Theme/child.csv\n#SETOPTION,2,1\n#ENDIF\n"
                    + "#INCLUDE," + outside.toString().replace('\\', '/') + "\n");
            Files.writeString(outside, "#SETOPTION,4,1\n");
            Files.writeString(child, "#SETOPTION,3,1\n#IF,99\n");
            var header = new SkinHeader();
            header.setSourceResolution(Resolution.HD);
            header.setDestinationResolution(Resolution.HD);
            var config = new Config();
            config.setSkinpath(directory.toString().replace('\\', '/'));
            var skin = new Skin(header);
            try {
                var options = new IntIntMap();
                var loader = new LR2SkinCSVLoader<Skin>(Resolution.HD, config) {
                    @Override
                    public Skin loadSkin(MainState state, SkinHeader ignored, IntIntMap ignoredOptions) throws IOException {
                        loadSkin0(skin, main, state, options);
                        return skin;
                    }
                };
                loader.skin = skin;
                loader.loadSkin(null, header, options);
                if (loader.getOption().get(2, 0) != 1 || loader.getOption().get(3, 0) != 1) {
                    throw new AssertionError("Child include must preserve parent conditions and contribute valid options");
                }
                if (loader.getOption().get(4, 0) != 1) {
                    throw new AssertionError("Normal play must read an include outside the skin root");
                }
            } finally {
                skin.dispose();
            }
        } finally {
            Files.deleteIfExists(outside);
            Files.deleteIfExists(child);
            Files.deleteIfExists(main);
            Files.deleteIfExists(directory);
        }
    }
}
