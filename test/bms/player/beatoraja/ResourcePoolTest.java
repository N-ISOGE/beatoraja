package bms.player.beatoraja;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import javax.imageio.ImageIO;

import com.badlogic.gdx.Files;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Files;
import com.badlogic.gdx.graphics.Pixmap;
import com.badlogic.gdx.utils.GdxNativesLoader;

/** Regression tests for concurrent resource loading and eviction. */
public final class ResourcePoolTest {
    public static void main(String[] args) throws Exception {
        assertSingleLoad();
        assertParallelLoads();
        assertEvictionWaitsForLoad(false);
        assertEvictionWaitsForLoad(true);
        assertGenerationsAndRetry();
        assertResourceFactory();
        assertImageSignatures();
        assertPixmapLoading();
        System.out.println("ResourcePoolTest passed");
    }

    private static void assertImageSignatures() throws Exception {
        byte[] webp = "RIFF\0\0\0\0WEBPVP8 ".getBytes(StandardCharsets.ISO_8859_1);
        byte[] wave = "RIFF\0\0\0\0WAVEfmt ".getBytes(StandardCharsets.ISO_8859_1);
        byte[] tga = { 0, 0, 2, 0, 0, 0, 0, 0, 0, 0, 0, 0 };
        byte[] os2Bmp = "BA\0\0\0\0\0\0\0\0\0\0".getBytes(StandardCharsets.ISO_8859_1);
        check(PixmapResourcePool.isWebpSignature(webp), "RIFF/WEBP magic must be detected");
        check(!PixmapResourcePool.isWebpSignature(wave), "RIFF/WAVE is not WebP");
        for (byte[] kept : new byte[][] { tga, os2Bmp }) {
            check(PixmapResourcePool.isSafeForNativeDecoder(kept) && !PixmapResourcePool.isWebpSignature(kept),
                    "Headerless TGA and OS/2 BMP must keep the native decoder");
        }
        check(PixmapResourcePool.readLimited(new ByteArrayInputStream(new byte[10]), 10).length == 10,
                "Image at the byte limit must load");
        try {
            PixmapResourcePool.readLimited(new ByteArrayInputStream(new byte[11]), 10);
            throw new AssertionError("Image over the byte limit must be rejected");
        } catch (IOException expected) {
        }
        check(PixmapResourcePool.maxSpriteFrames(256, 256, 4096) == 256, "256px frames fit 16x16 per texture");
        check(PixmapResourcePool.maxSpriteFrames(8192, 8192, 4096) == 1, "Oversized frame still yields one frame");
        check(PixmapResourcePool.maxSpriteFrames(1280, 720, 16384) == 72, "720p frames are capped by the pixel budget");
        assertWebpSize();
        check(PixmapResourcePool.isValidImageDimensions(1920, 1080, 4096), "1080p dimensions must be valid");
        check(!PixmapResourcePool.isValidImageDimensions(0, 100, 4096), "Zero width must be rejected");
        check(!PixmapResourcePool.isValidImageDimensions(100, -1, 4096), "Negative height must be rejected");
        check(!PixmapResourcePool.isValidImageDimensions(4097, 64, 4096), "Width above maxTextureSize must be rejected");
        check(!PixmapResourcePool.isValidImageDimensions(8192, 8193, 16384), "Pixel count above MAX_IMAGE_PIXELS must be rejected");
    }

    /** The size must come from the header alone, because FFmpeg allocates the picture in start(). */
    private static void assertWebpSize() {
        // Real 1x1 files, lossy and lossless.
        checkSize(java.util.Base64.getDecoder().decode("UklGRiIAAABXRUJQVlA4IBYAAAAwAQCdASoBAAEADsD+JaQAA3AAAAAA"), 1, 1);
        checkSize(java.util.Base64.getDecoder().decode("UklGRhoAAABXRUJQVlA4TA0AAAAvAAAAEAcQERGIiP4HAA=="), 1, 1);
        // 12000 = 0x2ee0, 9000 = 0x2328; VP8X and VP8L store the size minus one.
        checkSize(webpHeader("VP8X", 0, 0, 0, 0, 0xdf, 0x2e, 0, 0x27, 0x23, 0), 12000, 9000);
        checkSize(webpHeader("VP8X", 0, 0, 0, 0, 0xff, 0xff, 0xff, 0, 0, 0), 1 << 24, 1);
        checkSize(webpHeader("VP8L", 0x2f, 0xdf, 0xee, 0xc9, 0x08, 0, 0, 0, 0, 0), 12000, 9000);
        checkSize(webpHeader("VP8 ", 0, 0, 0, 0x9d, 0x01, 0x2a, 0xe0, 0x2e, 0x28, 0x23), 12000, 9000);
        check(PixmapResourcePool.webpSize(webpHeader("VP8 ", 0, 0, 0, 0, 0, 0, 1, 0, 1, 0)) == null,
                "VP8 without its start code has no size");
        check(PixmapResourcePool.webpSize(java.util.Arrays.copyOf(webpHeader("VP8X", new int[10]), 29)) == null,
                "Truncated WebP has no size");
    }

    private static void checkSize(byte[] webp, int width, int height) {
        int[] size = PixmapResourcePool.declaredSize(webp, new ByteArrayInputStream(webp));
        check(size != null && size[0] == width && size[1] == height,
                "WebP size must be " + width + "x" + height + ", was " + java.util.Arrays.toString(size));
    }

    private static byte[] webpHeader(String chunk, int... data) {
        byte[] header = java.util.Arrays.copyOf(("RIFF\0\0\0\0WEBP" + chunk).getBytes(StandardCharsets.ISO_8859_1), 30);
        for (int i = 0; i < data.length; i++) {
            header[20 + i] = (byte) data[i];
        }
        return header;
    }

    private static void assertPixmapLoading() throws Exception {
        GdxNativesLoader.load();
        Files oldFiles = Gdx.files;
        Gdx.files = new Lwjgl3Files();
        Path directory = java.nio.file.Files.createTempDirectory("d3-pixmap");
        try {
            // A JPEG renamed to .bmp must be decoded through ImageIO, not the native decoder.
            BufferedImage image = new BufferedImage(3, 2, BufferedImage.TYPE_INT_RGB);
            Path fakeBmp = directory.resolve("fake.bmp");
            check(ImageIO.write(image, "jpg", fakeBmp.toFile()), "JPEG writer must exist");
            Pixmap jpeg = PixmapResourcePool.loadPicture(fakeBmp.toString());
            check(jpeg != null && jpeg.getWidth() == 3 && jpeg.getHeight() == 2, "JPEG disguised as .bmp must load");
            jpeg.dispose();

            // Truevision TGA v1 has no magic bytes: 2x1, 24-bit, top-left origin, BGR pixels.
            byte[] tga = { 0, 0, 2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2, 0, 1, 0, 24, 0x20,
                    (byte) 0xff, 0, 0, 0, 0, (byte) 0xff };
            Path tgaFile = directory.resolve("plain.tga");
            java.nio.file.Files.write(tgaFile, tga);
            Pixmap pixmap = PixmapResourcePool.loadPicture(tgaFile.toString());
            check(pixmap != null && pixmap.getWidth() == 2 && pixmap.getHeight() == 1, "Headerless TGA must load");
            check(pixmap.getPixel(0, 0) == 0x0000ffff && pixmap.getPixel(1, 0) == 0xff0000ff,
                    "Headerless TGA pixels must be preserved");
            pixmap.dispose();

            assertDeclaredSizeChecked(directory);
            assertConvertKeepsSpriteSheet();
            assertOversizedSpriteSheetRejected();
        } finally {
            Gdx.files = oldFiles;
            try (var paths = java.nio.file.Files.walk(directory)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
            }
        }
    }

    /** A PNG header declaring 20000x20000 must be refused before any pixel is decoded. */
    private static void assertDeclaredSizeChecked(Path directory) throws Exception {
        check(PixmapResourcePool.isWithinPixelBudget(8192, 8192), "8192x8192 fits the pixel budget");
        check(!PixmapResourcePool.isWithinPixelBudget(8192, 8193), "Above MAX_IMAGE_PIXELS must be refused");
        check(!PixmapResourcePool.isWithinPixelBudget(0, 1), "Zero width must be refused");

        byte[] png = pngHeader(20000, 20000);
        int[] size = PixmapResourcePool.probeSize(new ByteArrayInputStream(png));
        check(size != null && size[0] == 20000 && size[1] == 20000, "PNG header size must be probed");
        try {
            PixmapResourcePool.readImage(png);
            throw new AssertionError("Oversized PNG must be refused before decoding");
        } catch (IOException expected) {
            // The PNG has no pixel data, so the reader would fail as well; only the budget check says "exceeds".
            check(String.valueOf(expected.getMessage()).contains("exceeds"),
                    "Oversized PNG must fail on the pixel budget, was: " + expected);
        }
        Path huge = directory.resolve("huge.png");
        java.nio.file.Files.write(huge, png);
        check(PixmapResourcePool.loadPicture(huge.toString()) == null, "Oversized local PNG must not reach a decoder");

        BufferedImage small = new BufferedImage(4, 3, BufferedImage.TYPE_INT_ARGB);
        Path smallPng = directory.resolve("small.png");
        check(ImageIO.write(small, "png", smallPng.toFile()), "PNG writer must exist");
        Pixmap pixmap = PixmapResourcePool.loadPicture(smallPng.toString());
        check(pixmap != null && pixmap.getWidth() == 4 && pixmap.getHeight() == 3, "Small PNG must still load");
        pixmap.dispose();
    }

    /** PNG signature and IHDR only: enough for a reader to report the size, no pixel data. */
    private static byte[] pngHeader(int width, int height) {
        java.nio.ByteBuffer ihdr = java.nio.ByteBuffer.allocate(17);
        ihdr.put("IHDR".getBytes(StandardCharsets.ISO_8859_1)).putInt(width).putInt(height)
                .put((byte) 8).put((byte) 6).put((byte) 0).put((byte) 0).put((byte) 0);
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(ihdr.array());
        java.nio.ByteBuffer png = java.nio.ByteBuffer.allocate(8 + 4 + 17 + 4);
        png.put(new byte[] { (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n' });
        png.putInt(13).put(ihdr.array()).putInt((int) crc.getValue());
        return png.array();
    }

    private static void assertOversizedSpriteSheetRejected() {
        List<Pixmap> frames = new ArrayList<>();
        frames.add(new Pixmap(65, 65, Pixmap.Format.RGBA8888));
        check(PixmapResourcePool.toSpriteSheetPixmap(frames, 64) == null,
                "Oversized sprite sheet must be rejected instead of allocating");

        // 71 frames fit the budget, but their 7x11 grid does not; 70 frames fill a 7x10 grid.
        frames.clear();
        for (int i = 0; i < 71; i++) {
            frames.add(new Pixmap(1280, 720, Pixmap.Format.Alpha));
        }
        var sheet = PixmapResourcePool.toSpriteSheetPixmap(frames, 16384);
        check(sheet != null && sheet.getFrameCount() == 70,
                "A sheet over the budget only by empty cells must drop frames, not the image");
        sheet.dispose();
    }

    private static void assertConvertKeepsSpriteSheet() {
        var copying = new PixmapResourcePool() {
            @Override
            protected Pixmap convert(Pixmap pixmap) {
                Pixmap copy = new Pixmap(pixmap.getWidth(), pixmap.getHeight(), pixmap.getFormat());
                copy.drawPixmap(pixmap, 0, 0);
                pixmap.dispose();
                return copy;
            }
        };
        var resource = copying.convert(new PixmapResourcePool.PixmapResource(
                new Pixmap(8, 4, Pixmap.Format.RGBA8888), 2, 4, 4, 2, 1));
        check(resource.getFrameCount() == 2 && resource.getColumns() == 2 && resource.getFrameWidth() == 4,
                "Same-size conversion must keep sprite-sheet metadata");
        resource.dispose();

        var resizing = new PixmapResourcePool() {
            @Override
            protected Pixmap convert(Pixmap pixmap) {
                pixmap.dispose();
                return new Pixmap(16, 16, Pixmap.Format.RGBA8888);
            }
        };
        resource = resizing.convert(new PixmapResourcePool.PixmapResource(
                new Pixmap(8, 4, Pixmap.Format.RGBA8888), 2, 4, 4, 2, 1));
        check(resource.getFrameCount() == 1 && resource.getFrameWidth() == 16,
                "Resized conversion must fall back to a single frame");
        resource.dispose();
    }

    private static void assertResourceFactory() {
        var pool = new TestPool(0);
        Resource resource = pool.get("archive-key", Resource::new);
        check(pool.get("archive-key", () -> {
            throw new AssertionError("Cache hit must not invoke the resource factory");
        }) == resource, "Resource-backed loads must use the same cache");
        check(pool.loads.get() == 0, "Resource-backed loads must bypass path loading");
        pool.disposeOld();
        check(resource.disposals.get() == 1, "Resource-backed loads must be evicted normally");
    }

    private static void assertSingleLoad() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        var pool = new TestPool(1) {
            @Override
            protected Resource load(String key) {
                Resource resource = super.load(key);
                entered.countDown();
                await(finish);
                return resource;
            }
        };
        var executor = Executors.newFixedThreadPool(8);
        try {
            var results = new ArrayList<Future<Resource>>();
            for (int i = 0; i < 8; i++) {
                results.add(executor.submit(() -> pool.get("same")));
            }
            await(entered);
            finish.countDown();
            Resource first = results.get(0).get(5, TimeUnit.SECONDS);
            for (Future<Resource> result : results) {
                check(result.get(5, TimeUnit.SECONDS) == first, "Same key must share one resource");
            }
            check(pool.loads.get() == 1, "Same key must be loaded only once");
            pool.dispose();
            pool.dispose();
            check(first.disposals.get() == 1, "Resource must be disposed exactly once");
        } finally {
            finish.countDown();
            executor.shutdownNow();
        }
    }

    private static void assertParallelLoads() throws Exception {
        CountDownLatch entered = new CountDownLatch(2);
        var pool = new TestPool(1) {
            @Override
            protected Resource load(String key) {
                entered.countDown();
                await(entered);
                return super.load(key);
            }
        };
        var executor = Executors.newFixedThreadPool(2);
        try {
            Future<Resource> first = executor.submit(() -> pool.get("first"));
            Future<Resource> second = executor.submit(() -> pool.get("second"));
            check(first.get(5, TimeUnit.SECONDS) != second.get(5, TimeUnit.SECONDS),
                    "Different keys must load concurrently");
            pool.dispose();
        } finally {
            executor.shutdownNow();
        }
    }

    private static void assertEvictionWaitsForLoad(boolean oldOnly) throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        CountDownLatch evictionStarted = new CountDownLatch(1);
        var pool = new TestPool(0) {
            @Override
            protected Resource load(String key) {
                Resource resource = super.load(key);
                entered.countDown();
                await(finish);
                return resource;
            }
        };
        var executor = Executors.newFixedThreadPool(2);
        try {
            Future<Resource> loading = executor.submit(() -> pool.get("loading"));
            await(entered);
            Future<?> eviction = executor.submit(() -> {
                evictionStarted.countDown();
                if (oldOnly) {
                    pool.disposeOld();
                } else {
                    pool.dispose();
                }
            });
            await(evictionStarted);
            try {
                eviction.get(100, TimeUnit.MILLISECONDS);
                throw new AssertionError("Eviction must wait for resource registration");
            } catch (TimeoutException expected) {
            }
            finish.countDown();
            Resource resource = loading.get(5, TimeUnit.SECONDS);
            eviction.get(5, TimeUnit.SECONDS);
            check(pool.size() == 0, "In-flight resource must not survive eviction");
            check(resource.disposals.get() == 1, "In-flight resource must be disposed once");
            pool.dispose();
            check(resource.disposals.get() == 1, "Repeated eviction must not double-dispose");
        } finally {
            finish.countDown();
            executor.shutdownNow();
        }
    }

    private static void assertGenerationsAndRetry() {
        var pool = new TestPool(1);
        Resource resource = pool.get("generation");
        pool.disposeOld();
        check(pool.get("generation") == resource, "Cache hit must reset the generation");
        pool.disposeOld();
        check(resource.disposals.get() == 0, "Recently used resource must survive");
        pool.disposeOld();
        check(resource.disposals.get() == 1 && !pool.exists("generation"),
                "Expired resource must be removed and disposed");
        Resource replacement = pool.get("generation");
        check(replacement != resource, "Expired resource must be reloaded");
        check(pool.getStatistics(value -> 16).estimatedBytes() == 16, "Statistics must reflect live entries");
        pool.dispose();
        check(replacement.disposals.get() == 1, "Reloaded resource must be disposed");

        var retryPool = new TestPool(1) {
            @Override
            protected Resource load(String key) {
                int attempt = loads.incrementAndGet();
                if (attempt == 1) {
                    return null;
                }
                if (attempt == 2) {
                    throw new IllegalStateException("Expected test failure");
                }
                return new Resource();
            }
        };
        check(retryPool.get("retry") == null, "Null loads must not be cached");
        try {
            retryPool.get("retry");
            throw new AssertionError("Load exception must propagate");
        } catch (IllegalStateException expected) {
        }
        check(retryPool.get("retry") != null, "Failed loads must be retryable");
        retryPool.dispose();
    }

    private static void await(CountDownLatch latch) {
        try {
            check(latch.await(5, TimeUnit.SECONDS), "Timed out waiting for concurrent operation");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static class TestPool extends ResourcePool<String, Resource> {
        final AtomicInteger loads = new AtomicInteger();

        TestPool(int generations) {
            super(generations);
        }

        @Override
        protected Resource load(String key) {
            loads.incrementAndGet();
            return new Resource();
        }

        @Override
        protected void dispose(Resource resource) {
            resource.disposals.incrementAndGet();
        }
    }

    private static final class Resource {
        final AtomicInteger disposals = new AtomicInteger();
    }
}
