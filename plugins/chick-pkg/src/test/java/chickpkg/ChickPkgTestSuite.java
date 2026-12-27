package chickpkg;

import chickpkg.crypto.ChickPkgKeyStore;
import chickpkg.crypto.PackageSigner;
import chickpkg.ipfs.KuboClient;
import chickpkg.ipfs.PathSafety;
import chickpkg.json.MiniJson;
import chickpkg.toml.MiniToml;
import chickpkg.pkg.*;
import chickpkg.rpc.StdioDaemon;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Self-contained unit, fake-Kubo v0.43, 3-way diff, 4-stage WAL crash-recovery,
 * and protocol v1 stdio test suite (zero external test framework dependencies).
 */
public final class ChickPkgTestSuite {
    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        run("TOML syntax, metadata and config migration", ChickPkgTestSuite::testToml);
        run("Kubo RPC endpoint policy", ChickPkgTestSuite::testRpcEndpoints);
        run("Song-scoped BGA and nested packages", ChickPkgTestSuite::testClassifier);
        run("Leaf songs and video-only BGA", ChickPkgTestSuite::testLeafSongs);
        run("Nested packages and ignore rules", ChickPkgTestSuite::testBoundaries);
        run("Signing, crypto agility and subpackage chains", ChickPkgTestSuite::testSignatures);
        run("CLI public output and verification exit status", ChickPkgTestSuite::testAuthorCli);
        run("Publisher metadata, multipart upload, IPNS and subscriptions", ChickPkgTestSuite::testPublisher);
        run("Kubo key recovery and node states", ChickPkgTestSuite::testKeyRecovery);
        run("Signed sync, failed jobs and trust continuity", ChickPkgTestSuite::testSignedSync);
        run("Remote TOML, reload, seeding, BGA states and controls", ChickPkgTestSuite::testPolicies);
        run("Control timeout and independent async acceptance", ChickPkgTestSuite::testControlDeadline);
        run("MiniJson strict parse & serialize", ChickPkgTestSuite::testMiniJson);
        run("PathSafety traversal, reserved names, collisions, CP932", ChickPkgTestSuite::testPathSafety);
        run("KuboClient POST-only, Bearer, ls flags, watchdog, pin fallback", ChickPkgTestSuite::testKuboClient);
        run("ChickPkgManifest schema v1, org_md5 string/array, limits", ChickPkgTestSuite::testManifest);
        run("ThreeWayDiff OSTree rules (normal, H1==H2 user edit, .orig, preserve, deleted BGA, case rename)", ChickPkgTestSuite::testThreeWayDiff);
        run("WalUpdater 4-stage WAL commit, file+state rollback (<COMMITTED), malicious journal refusal", ChickPkgTestSuite::testWalUpdater);
        run("Append collision, rollback and numbered backups", ChickPkgTestSuite::testAppendCommit);
        run("StdioDaemon protocol v1 initialize, download, BOM bmson diff, append mismatch rollback, library/added 1MiB chunking", ChickPkgTestSuite::testStdioDaemon);
        run("JSON subscription sync, offline cache and unpin", ChickPkgTestSuite::testPackageServiceSync);
        System.out.println("ALL TESTS PASSED (" + passed + " groups)");
    }

    private interface TestBody { void run() throws Exception; }

    private static void run(String name, TestBody body) throws Exception {
        body.run();
        passed++;
        System.out.println("[PASS] " + name);
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("Assertion failed: " + msg);
    }

    private static void expectIOException(String message, TestBody body) {
        IOException error = expectThrows(IOException.class, message, body);
        check(error.getMessage().contains(message), "unexpected error: " + error);
    }

    private static <T extends Throwable> T expectThrows(Class<T> exType, String label, TestBody body) {
        try {
            body.run();
        } catch (Throwable t) {
            if (exType.isInstance(t)) return exType.cast(t);
            throw new AssertionError(label + ": expected " + exType.getSimpleName() + ", got " + t, t);
        }
        throw new AssertionError(label + ": expected " + exType.getSimpleName() + " but succeeded");
    }

    private static String sha256(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    private static String md5(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    private static final String META = """
            schema = 1
            id = 'sample'
            name = "Sample #1" # comment
            version = '20000101-r1'
            authors = ["One", "Two"]
            [bga]
            include = ["extra.png"]
            exclude = ["keep.mp4"]
            [preserve]
            paths = ["readme.txt"]
            """;

    private static void testToml() throws Exception {
        var parsed = MiniToml.parse(META + "\n[[items]]\nx = true\n[[items]]\nx = false\n");
        check(parsed.equals(MiniToml.parse(MiniToml.stringify(parsed))), "round trip tables and arrays");
        check(MiniToml.asTableArray(parsed, "items").size() == 2, "array of tables");
        expectThrows(IOException.class, "duplicate", () -> MiniToml.parse("a=1\na=2"));
        expectThrows(IOException.class, "invalid value", () -> MiniToml.parse("a=unquoted"));
        var meta = ChickPkgToml.parse(META);
        check(meta.name.equals("Sample #1") && meta.authors.size() == 2 && meta.preserveStagefile, "metadata");
        for (String bad : List.of(META.replace("sample", "BAD"), META.replace("schema = 1", "schema = 2"),
                META.replace("20000101-r1", "v1")))
            expectThrows(IOException.class, "invalid metadata", () -> ChickPkgToml.parse(bad));
        Path data = Files.createTempDirectory("config");
        try {
            var defaults = ChickPkgConfig.load(data);
            check(defaults.includeBga && defaults.preserveOrig && !defaults.gatewayFallback
                    && defaults.seeding == ChickPkgConfig.Seeding.none && defaults.ipfsRoot.equals("ipfs"), "defaults");
            Files.writeString(data.resolve("api"), "/ip4/127.0.0.1/tcp/5002");
            check(KuboClient.discoverLoopbackEndpoints(data.toString(), null).get(0).getPort() == 5002, "api file");
            Files.writeString(data.resolve("config.json"), "{\"includeBga\":false,\"kuboBearerToken\":\"secret\"}");
            var cfg = ChickPkgConfig.load(data);
            check(!cfg.includeBga && cfg.kuboBearerToken.equals("secret"), "legacy fallback");
            cfg.includeBga = true;
            cfg.authTokenEnv = "CHICKPKG_MISSING_" + UUID.randomUUID().toString().replace("-", "_");
            var missingEnvCfg = ChickPkgConfig.fromMap(cfg.toMap(null));
            expectIOException("Environment variable " + cfg.authTokenEnv + " is not set",
                    () -> new PackageService(data, data).openKubo(missingEnvCfg));
            cfg.authTokenEnv = "";
            ChickPkgConfig.appendPendingAddedCharts(data, List.of(data.resolve("song.bms")));
            try (var lock = ChickPkgConfig.acquireDataLock(data)) {
                expectIOException("already in progress in this JVM",
                        () -> ChickPkgConfig.appendPendingAddedCharts(data, List.of(data.resolve("blocked.bms"))));
                expectIOException("already in progress in this JVM", () -> ChickPkgConfig.drainPendingAddedCharts(data));
            }
            check(ChickPkgConfig.drainPendingAddedCharts(data).equals(List.of(data.resolve("song.bms"))), "pending retained");
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("a", "A", "example.org", false));
            cfg.save(data);
            var loaded = ChickPkgConfig.load(data);
            check(loaded.includeBga && !loaded.subscriptions.get(0).enabled()
                    && loaded.authTokenEnv.equals(cfg.authTokenEnv), "toml priority");
            check(!Files.readString(data.resolve("config.toml")).contains("secret"), "no token persisted");
            var json = loaded.toMap(new ChickPkgConfig.State());
            check(json.equals(ChickPkgConfig.fromMap(json).toMap(new ChickPkgConfig.State())), "config JSON roundtrip");
            Files.writeString(data.resolve("config.toml"), "[policy]\nseeding='bad'");
            expectThrows(IOException.class, "invalid policy", () -> ChickPkgConfig.load(data));
        } finally {
            WalUpdater.deleteTree(data);
        }
    }

    private static void testClassifier() throws Exception {
        Path root = Files.createTempDirectory("scan");
        try {
            Path song = Files.createDirectories(root.resolve("group/sub/song"));
            Files.writeString(root.resolve("chick-pkg.toml"), META);
            Files.writeString(song.resolve("a.bms"), "#BMP01 movie.avi\n#BMP02 cover.png\n#STAGEFILE cover.png\n");
            Files.writeString(song.resolve("movie.mp4"), "video");
            Files.writeString(song.resolve("movie.png"), "stem");
            Files.writeString(song.resolve("cover.png"), "cover");
            Files.writeString(Files.createDirectories(root.resolve("docs")).resolve("movie.mp4"), "docs");
            Files.writeString(Files.createDirectories(root.resolve("child")).resolve("chick-pkg.toml"), META);
            Files.writeString(root.resolve("child/other.bms"), "other");
            Files.writeString(root.resolve("readme.txt"), "text");
            Files.writeString(root.resolve("extra.png"), "extra");
            var scan = BgaClassifier.scanLocalPackage(root);
            var bga = ChickPkgManifest.Category.BGA;
            check(scan.excludedNestedPackages().equals(List.of("child")) && !scan.files().containsKey("child/other.bms"),
                    "nested package boundary");
            check(scan.files().get("group/sub/song/movie.mp4").category() == bga
                    && scan.files().get("group/sub/song/movie.png").category() == ChickPkgManifest.Category.OTHER, "video-only stem fallback");
            check(scan.files().get("docs/movie.mp4").category() != bga, "non-song");
            check(scan.files().get("group/sub/song/cover.png").category() != bga, "stage protected");
            Path clips = Files.createDirectory(song.resolve("clips"));
            for (String name : List.of("one", "two", "invalid")) Files.writeString(clips.resolve(name + ".mp4"), name);
            Files.writeString(song.resolve("stage.mp4"), "stage");
            Files.writeString(song.resolve("mac.bms"), "#BMP01\t clips/one.mp4  \r#videoFile clips/two.mp4\r"
                    + "#BMPé1 clips/invalid.mp4\r#BMP02 " + " ".repeat(8192) + "\r#STAGEFILE stage.mp4 \r");
            var mac = BgaClassifier.scanLocalPackage(root).files();
            check(mac.get("group/sub/song/clips/one.mp4").category() == bga
                    && mac.get("group/sub/song/clips/two.mp4").category() == bga
                    && mac.get("group/sub/song/clips/invalid.mp4").category() != bga
                    && mac.get("group/sub/song/stage.mp4").category() != bga, "CR-only BMS headers");
            check(scan.files().get("extra.png").category() == bga && scan.files().get("readme.txt").preserve(), "globs");
            Files.writeString(root.resolve("chick-pkg.toml"), "preserve_stagefile=false\n" + META);
            check(BgaClassifier.scanLocalPackage(root).files().get("group/sub/song/cover.png").category() == ChickPkgManifest.Category.OTHER,
                    "static image retained without stage protection");
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static final String ROOT_CID = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi";

    private static void testLeafSongs() throws Exception {
        Path root = Files.createTempDirectory("leaf");
        try {
            Files.writeString(root.resolve("chick-pkg.toml"), META);
            String leaf = "Random/_play_like_you_never_did_before";
            Path song = Files.createDirectories(root.resolve(leaf));
            Files.writeString(song.resolve("chart.bme"), """
                    #BMP01 BGA.mpg
                    #BMP02 art.bmp
                    #BMP03 art.png
                    #RANDOM 2
                    #IF 1
                    #STAGEFILE first.mp4
                    #ENDIF
                    #IF 2
                    #STAGEFILE second.mpg
                    #ENDIF
                    #ENDRANDOM
                    """);
            String legal = "[Aoi] !nterroban(？,, ・遽.bms";
            Files.writeString(song.resolve(legal), "#TITLE test");
            var other = List.of("first.mp4", "second.mpg", "art.bmp", "art.png", "extra.bms_", "extra.xxx", "readme.txt");
            for (var name : other) Files.writeString(song.resolve(name), name);
            var videos = List.of("BGA.mpg", "BGA.mp4");
            for (var name : videos) Files.writeString(song.resolve(name), name);
            var scan = BgaClassifier.scanLocalPackage(root);
            check(scan.songDirs().equals(List.of(leaf)), "leaf only");
            check(scan.files().get(leaf + "/" + legal).category() == ChickPkgManifest.Category.CHART, "legal chart");
            for (var name : videos)
                check(scan.files().get(leaf + "/" + name).category() == ChickPkgManifest.Category.BGA, name);
            for (var name : other)
                check(scan.files().get(leaf + "/" + name).category() == ChickPkgManifest.Category.OTHER, name);
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static void testBoundaries() throws Exception {
        Path root = Files.createTempDirectory("boundaries");
        try {
            var config = root.resolve("chick-pkg.toml");
            var ignore = "\n[ignore]\npatterns=['*.tmp']\n";
            Files.writeString(config, META + ignore);
            Files.writeString(Files.createDirectory(root.resolve(".beatoraja-archives")).resolve("cache.bms"), "");
            for (var file : List.of(".DS_Store", "Thumbs.db", "desktop.ini", "cache.tmp"))
                Files.writeString(root.resolve(file), "ignored");
            Path child = Files.createDirectory(root.resolve("child"));
            Files.writeString(child.resolve("chick-pkg.toml"), META);
            Files.writeString(child.resolve("chart.bms"), "#TITLE child");
            var separate = BgaClassifier.scanLocalPackage(root);
            check(separate.files().keySet().equals(Set.of("chick-pkg.toml"))
                    && separate.ignoredPaths().size() == 5 && separate.excludedNestedPackages().contains("child"), "filters");
            Files.writeString(config, "absorb_nested=true\n" + META + ignore);
            check(BgaClassifier.scanLocalPackage(root).files().keySet().equals(Set.of("chick-pkg.toml", "child/chart.bms")),
                    "absorb only child content");
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static void testSignatures() throws Exception {
        Path root = Files.createTempDirectory("signing");
        try {
            var publisher = ChickPkgKeyStore.generateKey(root, "publisher", ChickPkgToml.KeyScope.publisher);
            if (Files.getFileStore(root).supportsFileAttributeView("posix")) {
                check(Files.getPosixFilePermissions(root.resolve("keys/publisher.json")).equals(
                        java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")), "private key permissions");
                var restrict = ChickPkgKeyStore.class.getDeclaredMethod("restrictPermissionsBestEffort", Path.class);
                restrict.setAccessible(true);
                var error = expectThrows(java.lang.reflect.InvocationTargetException.class, "chmod failure",
                        () -> restrict.invoke(null, root.resolve("missing")));
                check(error.getCause() instanceof IOException, "chmod I/O errors propagate");
            }
            var key = ChickPkgKeyStore.generateKey(root, "child", ChickPkgToml.KeyScope.package_scope);
            check(key.ipnsId().startsWith("k51") && Arrays.equals(ChickPkgKeyStore.rawPublicKeyFromIpnsId(key.ipnsId()),
                    Base64.getDecoder().decode(key.publicKeyB64())), "Ed25519 IPNS round trip");
            check(ChickPkgKeyStore.listKeys(root).size() == 2 && !MiniJson.stringify(key.toPublicMap())
                    .contains(key.privateKeyPkcs8B64()), "public only");
            Path pack = Files.createDirectory(root.resolve("pack"));
            Path child = Files.createDirectory(pack.resolve("child"));
            check(!key.toString().contains(key.privateKeyPkcs8B64()), "private key redacted");
            var stored = MiniJson.parseObject(Files.readString(root.resolve("keys/child.json")));
            String childMeta = META.replace("'sample'", "'child'");
            Files.writeString(child.resolve("chick-pkg.toml"), "key_scope='publisher'\n" + childMeta);
            expectIOException("key_scope mismatch", () -> PackageSigner.signLocalPackage(child, key));
            Files.writeString(child.resolve("chick-pkg.toml"), childMeta);
            Files.writeString(pack.resolve("chick-pkg.toml"), "absorb_nested=true\n" + META + """
                    [[subpackages]]
                    id='fixed'
                    cid='%s'
                    [[subpackages]]
                    id='child'
                    ipns='%s'
                    """.formatted(ROOT_CID, key.ipnsId()));
            Path chart = Files.writeString(pack.resolve("song.bms"), "#TITLE original");
            var parent = PackageSigner.signLocalPackage(pack, publisher);
            var signedChild = PackageSigner.signLocalPackage(child, key);
            var signature = MiniJson.parseObject(Files.readString(child.resolve(PackageSigner.SIG_FILE_NAME)));
            for (var fields : List.of(stored, signature)) {
                check("ed25519".equals(fields.get("key_algo"))
                        && "pem-pkcs8-cleartext".equals(fields.get("key_format")), "key metadata");
            }
            signature.put("key_algo", "unsupported");
            var unsupported = PackageSigner.verifyEnvelope(PackageSigner.parseEnvelope(MiniJson.stringify(signature)),
                    signedChild.id(), signedChild.filesDigest(), signedChild.subpackages(), key.ipnsId());
            check(!unsupported.valid() && unsupported.reason().contains("Unsupported key_algo"), "unsupported algorithm");
            check(!PackageSigner.verifySubpackageChain(parent, "child", null, signedChild, null).valid(), "missing digest");
            check(parent.keyScope() == ChickPkgToml.KeyScope.publisher
                    && signedChild.keyScope() == ChickPkgToml.KeyScope.package_scope, "scopes");
            check(PackageSigner.verifyLocalPackage(pack, publisher.publicKeyB64()).valid()
                    && PackageSigner.evaluateAuthoringState(pack) == PackageSigner.AuthoringState.PUBLISHED, "published");
            check(PackageSigner.verifySubpackageChain(parent, "fixed", ROOT_CID, null, null).valid()
                    && !PackageSigner.verifySubpackageChain(parent, "fixed", "wrong", null, null).valid(), "pinned CID");
            check(PackageSigner.verifySubpackageChain(parent, "child", null, signedChild, signedChild.filesDigest()).valid(),
                    "trusted child");
            var wrong = PackageSigner.signLocalPackage(child, publisher);
            check(!PackageSigner.verifySubpackageChain(parent, "child", null, wrong, signedChild.filesDigest()).valid(),
                    "wrong child key");
            Files.writeString(chart, "#TITLE changed");
            check(PackageSigner.evaluateAuthoringState(pack) == PackageSigner.AuthoringState.DIRTY, "dirty");
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static String cli(Path root, int expectedExit, String... args) throws Exception {
        return cliWithInput(root, expectedExit, "", args);
    }

    private static String cliWithInput(Path root, int expectedExit, String input, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", Path.of(Main.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString(),
                Main.class.getName(), "--data-dir", root.toString(), "--cli"));
        command.addAll(List.of(args));
        var process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try (var stdin = process.getOutputStream()) {
            stdin.write(input.getBytes(StandardCharsets.UTF_8));
        }
        var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        check(process.waitFor() == expectedExit, args[0] + " exit code");
        return output;
    }

    private static void testAuthorCli() throws Exception {
        Path root = Files.createTempDirectory("author-cli");
        try {
            Path dir = Files.createDirectory(root.resolve("pack"));
            Files.writeString(dir.resolve("chick-pkg.toml"), "key_scope='package'\n" + META);
            var generated = cli(root, 0, "key-gen", "--name", "test", "--scope", "package");
            var listed = cli(root, 0, "key-list");
            var key = ChickPkgKeyStore.loadKey(root, "test");
            var publicKey = MiniJson.parseObject(generated);
            check(Boolean.TRUE.equals(publicKey.remove("ok")) && publicKey.equals(key.toPublicMap())
                    && MiniJson.parseObject(listed).equals(Map.of("ok", true, "keys", List.of(publicKey))), "only public fields");
            var typo = MiniJson.parseObject(cli(root, 2, "verify-sig", "--dir", dir.toString(), "--trust", key.ipnsId()));
            check(Boolean.FALSE.equals(typo.get("ok")) && typo.get("error").toString().contains("--trust"), "unknown flag");
            var missing = MiniJson.parseObject(cli(root, 2, "sign", "--dir"));
            check(Boolean.FALSE.equals(missing.get("ok")) && missing.containsKey("error"), "missing option value");
            var signed = MiniJson.parseObject(cli(root, 0, "sign", "--dir", dir.toString(), "--key", "test"));
            check(Boolean.TRUE.equals(signed.get("ok")) && "PUBLISHED".equals(signed.get("authoring_state"))
                    && key.ipnsId().equals(signed.get("ipns_id")),
                    "sign result");
            var scan = MiniJson.parseObject(cli(root, 0, "scan-local", "--dir", dir.toString()));
            check(scan.keySet().containsAll(List.of("ignored_count", "song_dirs", "excluded_nested", "authoring_state")),
                    "scan fields");
            var verified = cli(root, 0, "verify-sig", "--dir", dir.toString(), "--trusted", key.ipnsId());
            var valid = MiniJson.parseObject(verified);
            check(Boolean.TRUE.equals(valid.get("ok")) && Boolean.TRUE.equals(valid.get("valid")), "verify exit success");
            Files.writeString(dir.resolve("extra.xxx"), "changed");
            var dirty = MiniJson.parseObject(cli(root, 1, "verify-sig", "--dir", dir.toString()));
            check(Boolean.FALSE.equals(dirty.get("ok")) && Boolean.FALSE.equals(dirty.get("valid"))
                    && "DIRTY".equals(dirty.get("authoring_state")), "verify invalid");
        } finally {
            WalUpdater.deleteTree(root);
        }
    }

    private static void testPublisher() throws Exception {
        Path data = Files.createTempDirectory("publisher");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            Path pack = Files.createDirectory(data.resolve("My Pack"));
            Path song = Files.createDirectory(pack.resolve("[artist] ★Song★"));
            Path chart = Files.writeString(song.resolve("chart.bms"), "#TITLE Test\n");
            Files.writeString(pack.resolve(".DS_Store"), "excluded");
            var authors = List.of("Team \"A\"", "作者\\B");
            String event = "Event #1\nFinal";
            String revision = ChickPkgToml.parse(META).version;
            Path toml = pack.resolve(ChickPkgToml.FILE_NAME);
            var today = LocalDate.now();
            var defaults = MiniJson.parseObject(cli(data, 0, "meta-get", "--dir", pack.toString()));
            check(Files.notExists(toml) && defaults.equals(Map.of("ok", true, "exists", false,
                    "id", "my-pack", "name", "My Pack", "authors", List.of(), "event", "",
                    "version", today.format(DateTimeFormatter.BASIC_ISO_DATE) + "-r1",
                    "preserve_stagefile", true)), "metadata suggestions without writing");
            var fields = new LinkedHashMap<String, Object>(Map.of("id", "test-pack", "name", "Test",
                    "version", revision, "authors", authors, "event", event, "preserve_stagefile", false));
            var saved = MiniJson.parseObject(cliWithInput(data, 0, MiniJson.stringify(fields),
                    "meta-save", "--dir", pack.toString()));
            check(saved.equals(Map.of("ok", true, "path", toml.toString())), "metadata save path");
            var existing = MiniJson.parseObject(cli(data, 0, "meta-get", "--dir", pack.toString()));
            fields.put("ok", true);
            fields.put("exists", true);
            check(existing.equals(fields), "saved metadata CLI round trip");
            fields.put("authors", List.of(42));
            var rejected = MiniJson.parseObject(cliWithInput(data, 1, MiniJson.stringify(fields),
                    "meta-save", "--dir", pack.toString()));
            check(Boolean.FALSE.equals(rejected.get("ok")), "reject non-string authors");
            Files.writeString(toml, "\n[ignore]\npatterns = [\"*.tmp\"]\n", StandardOpenOption.APPEND);
            Files.writeString(pack.resolve("hidden.tmp"), "excluded");
            PackagePublisher.writeMetadataToml(pack, "test-pack", "Test", revision + ".2", authors, event, false);
            var meta = ChickPkgToml.parse(Files.readString(toml));
            check(meta.id.equals("test-pack") && meta.name.equals("Test") && meta.version.equals(revision + ".2")
                    && meta.authors.equals(authors) && meta.event.equals(event) && !meta.preserveStagefile
                    && meta.ignorePatterns.equals(List.of("*.tmp")), "metadata round trip");
            expectThrows(IOException.class, "invalid id", () -> PackagePublisher.writeMetadataToml(
                    pack, "Bad", "Test", meta.version, authors, event, true));
            var key = ChickPkgKeyStore.generateKey(data, "author", ChickPkgToml.KeyScope.publisher);
            var calls = new CopyOnWriteArrayList<String>();
            String prefix = "/proxy/api/v0/";
            server.createContext(prefix, ex -> {
                String method = ex.getRequestURI().getPath().substring(prefix.length());
                var q = parseQuery(ex.getRequestURI().getRawQuery());
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                calls.add(method);
                if (!"POST".equals(ex.getRequestMethod())) { sendText(ex, 405, ""); return; }
                switch (method) {
                    case "add" -> {
                        if (!"true".equals(first(q, "wrap-with-directory")) || !"1".equals(first(q, "cid-version"))
                                || !"true".equals(first(q, "raw-leaves")) || !"true".equals(first(q, "pin"))
                                || !"size-1048576".equals(first(q, "chunker"))
                                || !body.contains("filename=\"%5Bartist%5D%20%E2%98%85Song%E2%98%85/chart.bms\"")
                                || !body.contains("#TITLE Test") || !body.contains("filename=\"chick-pkg.sig.json\"")
                                || !body.contains("filename=\"chick-pkg.toml\"") || body.contains(".DS_Store")
                                || body.contains("hidden.tmp") || body.contains("excluded")) {
                            sendText(ex, 400, "unexpected upload"); return;
                        }
                        sendText(ex, 200, "{\"Name\":\"chart.bms\",\"Hash\":\"leaf\"}\n"
                                + "{\"Name\":\"\",\"Hash\":\"" + ROOT_CID + "\"}");
                    }
                    case "files/mkdir" -> sendText(ex, "/chick-pkg".equals(first(q, "arg"))
                            && "true".equals(first(q, "parents")) ? 200 : 400, "");
                    case "files/rm" -> sendText(ex, "/chick-pkg/Test".equals(first(q, "arg"))
                            && "true".equals(first(q, "recursive")) ? 500 : 400, "file does not exist");
                    case "files/cp" -> {
                        List<String> args = q.getOrDefault("arg", List.of());
                        sendText(ex, args.equals(List.of("/ipfs/" + ROOT_CID, "/chick-pkg/Test")) ? 200 : 400, "");
                    }
                    case "key/list" -> sendText(ex, 200, "{\"Keys\":[]}");
                    case "key/import" -> sendText(ex, body.contains("BEGIN PRIVATE KEY") ? 200 : 400,
                            MiniJson.stringify(Map.of("Id", key.ipnsId())));
                    case "name/publish" -> sendText(ex, ("/ipfs/" + ROOT_CID).equals(first(q, "arg"))
                            && "author".equals(first(q, "key")) && "8760h".equals(first(q, "lifetime")) ? 200 : 400,
                            MiniJson.stringify(Map.of("Name", key.ipnsId())));
                    default -> sendText(ex, 404, "");
                }
            });
            server.start();
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/proxy/";
            cfg.save(data);
            var messages = new ArrayList<String>();
            var result = PackagePublisher.publish(data, data, pack, "author", true, null,
                    new KuboClient.CancellationToken(), messages::add);
            check(calls.equals(List.of("add", "files/mkdir", "files/rm", "files/cp", "key/list", "key/import", "name/publish")),
                    "publish sequence: " + calls);
            check(result.cid().equals(ROOT_CID) && result.ipnsPublished() && result.ipnsId().equals(key.ipnsId())
                    && "/chick-pkg/Test".equals(result.mfsPath())
                    && messages.contains("1 chart.bms") && result.fileCount() == 3
                    && result.totalBytes() == Files.size(chart) + Files.size(toml)
                    + Files.size(pack.resolve(PackageSigner.SIG_FILE_NAME)), "published package");
            calls.clear();
            var output = MiniJson.parseObject(cli(data, 0, "publish", "--dir", pack.toString(), "--key", "author"));
            check(Boolean.TRUE.equals(output.get("ok")) && ROOT_CID.equals(output.get("cid"))
                    && meta.id.equals(output.get("id")) && meta.name.equals(output.get("name"))
                    && meta.version.equals(output.get("version")) && key.ipnsId().equals(output.get("ipnsId"))
                    && "/chick-pkg/Test".equals(output.get("mfsPath"))
                    && "author".equals(output.get("keyName")) && MiniJson.asLong(output, "fileCount") == result.fileCount()
                    && MiniJson.asLong(output, "totalBytes") > 0
                    && Boolean.FALSE.equals(output.get("ipnsPublished"))
                    && calls.equals(List.of("add", "files/mkdir", "files/rm", "files/cp")),
                    "CID-only CLI publish");
            calls.clear();
            try (var client = new PackageService(data, data).openKubo()) {
                var cancelled = new KuboClient.CancellationToken();
                cancelled.cancel();
                expectThrows(KuboClient.CancelledException.class, "cancel upload",
                        () -> client.addDirectory(pack, List.of("chick-pkg.toml"), true, cancelled, null));
                expectThrows(IOException.class, "reject traversal",
                        () -> client.addDirectory(pack, List.of("../config.toml"), true, null, null));
                check(calls.isEmpty(), "no request on cancellation or invalid input");
            }
            PackagePublisher.addCidSubscription(data, meta.id, meta.name, ROOT_CID);
            check(ChickPkgConfig.load(data).subscriptions.size() == 1, "subscription added");
            String updated = "b" + "a".repeat(58);
            PackagePublisher.addCidSubscription(data, meta.id, "Updated", updated);
            check(ChickPkgConfig.load(data).subscriptions.equals(List.of(
                    new ChickPkgConfig.Subscription(meta.id, "Updated", updated, true))), "subscription replaced");
        } finally {
            server.stop(0);
            WalUpdater.deleteTree(data);
        }
    }

    private static void testKeyRecovery() throws Exception {
        Path root = Files.createTempDirectory("key-import");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            var key = ChickPkgKeyStore.generateKey(root, "restore", ChickPkgToml.KeyScope.publisher);
            var pem = ChickPkgKeyStore.toPkcs8Pem(ChickPkgKeyStore.loadKey(root, "restore"));
            for (String endpoint : List.of("http://192.0.2.1", "https://192.0.2.1")) {
                try (var client = new KuboClient(URI.create(endpoint), "")) {
                    expectIOException("Refusing private-key import", () -> client.keyImportPkcs8Pem("restore", "dummy"));
                }
            }
            AtomicBoolean present = new AtomicBoolean();
            server.createContext("/api/v0/", ex -> {
                var query = parseQuery(ex.getRequestURI().getRawQuery());
                var info = Map.of("Name", "restore", "Id", key.ipnsId());
                if (!"POST".equals(ex.getRequestMethod())) { sendText(ex, 405, ""); return; }
                switch (ex.getRequestURI().getPath()) {
                    case "/api/v0/key/import" -> {
                        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                        if (!"restore".equals(first(query, "arg")) || !"pem-pkcs8-cleartext".equals(first(query, "format"))
                                || !ex.getRequestHeaders().getFirst("Content-Type").startsWith("multipart/form-data; boundary=")
                                || !body.contains("name=\"file\"") || !body.contains(pem)) {
                            sendText(ex, 400, "bad multipart");
                            return;
                        }
                        present.set(true);
                        sendText(ex, 200, MiniJson.stringify(info));
                    }
                    case "/api/v0/key/rm" -> sendText(ex, present.getAndSet(false) ? 200 : 500, "key does not exist");
                    case "/api/v0/key/list" -> sendText(ex, 200, MiniJson.stringify(
                            Map.of("Keys", present.get() ? List.of(info) : List.of())));
                    case "/api/v0/version" -> sendText(ex, 200, "{\"Version\":\"test\"}");
                    default -> sendText(ex, 401, "unauthorized");
                }
            });
            server.start();
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            cfg.save(root);
            var imported = cli(root, 0, "key-import-kubo", "--name", "restore");
            check(present.get() && key.ipnsId().equals(MiniJson.parseObject(imported).get("ipns_id"))
                    && !imported.contains(key.privateKeyPkcs8B64()), "CLI import");
            var reimported = cli(root, 0, "key-import-kubo", "--name", "restore");
            check(Boolean.TRUE.equals(MiniJson.parseObject(reimported).get("already_present")), "CLI re-import idempotent");
            try (var client = new PackageService(root, root).openKubo(cfg)) {
                check("DEGRADED".equals(client.healthCheck().get("nodeState")), "unauthorized diagnostic");
                client.keyRemove("restore");
                check(client.keyImportPkcs8Pem("restore", pem).equals(key.ipnsId()), "import ID");
                check(client.keyList().equals(Map.of("restore", key.ipnsId())), "listed");
                client.keyRemove("restore");
                check(client.keyList().isEmpty() && client.keyImportPkcs8Pem("restore", pem).equals(key.ipnsId()), "restore");
                server.stop(0);
                check("OFFLINE".equals(client.healthCheck().get("nodeState")), "offline");
            }
        } finally {
            server.stop(0);
            WalUpdater.deleteTree(root);
        }
    }

    private static void testSignedSync() throws Exception {
        var legacy = ChickPkgConfig.State.PackageRecord.fromMap("old", Map.of("files",
                Map.of("song.bms", Map.of("state", "INSTALLED", "category", "chart"))));
        check(legacy.lifecycle == ChickPkgConfig.PackageLifecycle.UNINSTALLED
                && legacy.files.get("song.bms").state() == ChickPkgConfig.FileState.MANAGED, "legacy state");
        Path root = Files.createTempDirectory("signed");
        Path source = Files.createDirectory(root.resolve("author"));
        var bodies = new ConcurrentHashMap<String, String>();
        var links = new CopyOnWriteArrayList<Map<String, Object>>();
        HttpServer server = startContentServer(bodies, Map.of(ROOT_CID, links));
        try {
            var signer = ChickPkgKeyStore.generateKey(root, "first", ChickPkgToml.KeyScope.publisher);
            var other = ChickPkgKeyStore.generateKey(root, "other", ChickPkgToml.KeyScope.publisher);
            Files.writeString(source.resolve("chick-pkg.toml"), META);
            Files.writeString(source.resolve("song.bms"), "#TITLE original");
            var envelope = PackageSigner.signLocalPackage(source, signer);
            for (String name : List.of("chick-pkg.toml", "song.bms", PackageSigner.SIG_FILE_NAME)) {
                bodies.put(ROOT_CID + "/" + name, Files.readString(source.resolve(name)));
                links.add(Map.of("Name", name, "Type", 2, "Hash", ROOT_CID));
            }
            server.createContext("/api/v0/name/resolve", ex -> sendText(ex, 200, "{\"Path\":\"/ipfs/" + ROOT_CID + "\"}"));
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("sub", "Pack", ROOT_CID, true));
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("wrong", "Wrong", other.ipnsId(), true));
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("right", "Right", signer.ipnsId(), true));
            cfg.save(root);
            var svc = new PackageService(root, root);
            expectThrows(IOException.class, "wrong IPNS key", () -> svc.syncSubscriptions("wrong", null, null));
            svc.syncSubscriptions("right", null, null);
            svc.syncSubscriptions("sub", null, null);
            var installed = ChickPkgConfig.State.load(root);
            var rec = installed.packages.get("sub");
            check(rec.signedAtEpochMs == envelope.signedAtEpochMs() && rec.signedAtEpochMs > 0
                    && envelope.id().equals(rec.authenticatedPackageId), "authenticated version persisted");
            rec.signedAtEpochMs++;
            installed.save(root);
            expectIOException("Signed package rollback rejected", () -> svc.syncSubscriptions("sub", null, null));
            rec.signedAtEpochMs = envelope.signedAtEpochMs();
            rec.authenticatedPackageId = "different";
            installed.save(root);
            expectIOException("previously authenticated package ID", () -> svc.syncSubscriptions("sub", null, null));
            rec.authenticatedPackageId = envelope.id();
            installed.save(root);
            check(rec.trustedIpnsId.equals(signer.ipnsId()) && rec.keyScope.equals("publisher")
                    && rec.lifecycle == ChickPkgConfig.PackageLifecycle.INSTALLED, "trusted signer persisted");
            var status = MiniJson.parseObject(cli(root, 0, "status"));
            var item = (Map<?, ?>) MiniJson.asList(status, "subscriptions").get(0);
            check("INSTALLED".equals(item.get("lifecycle")) && "UNPINNED".equals(item.get("seedingState")), "CLI status");
            var changed = new ChickPkgConfig.Subscription("sub", "Pack", ROOT_CID.replace("gdyr", "gdyq"), true);
            check(ChickPkgConfig.lifecycleOf(changed, rec) == ChickPkgConfig.PackageLifecycle.UPDATE_AVAILABLE, "changed CID");
            String before = Files.readString(root.resolve("state.json"));
            String sig = ROOT_CID + "/" + PackageSigner.SIG_FILE_NAME;
            bodies.put(sig, MiniJson.stringify(PackageSigner.signLocalPackage(source, other).toMap()));
            expectThrows(IOException.class, "changed signer", () -> svc.syncSubscriptions("sub", null, null));
            var original = cfg.subscriptions.set(0, new ChickPkgConfig.Subscription("sub", "Pack", other.ipnsId(), true));
            cfg.save(root);
            expectIOException("Signer key changed from previously trusted IPNS ID", () -> svc.syncSubscriptions("sub", null, null));
            cfg.subscriptions.set(0, original);
            cfg.save(root);
            bodies.put(sig, MiniJson.stringify(envelope.toMap()));
            bodies.put(ROOT_CID + "/song.bms", "#TITLE tampered");
            expectThrows(IOException.class, "changed payload", () -> svc.syncSubscriptions("sub", null, null));
            bodies.put(ROOT_CID + "/song.bms", "#TITLE original");
            bodies.put(sig, bodies.get(sig).replace(envelope.signatureB64(), Base64.getEncoder().encodeToString(new byte[64])));
            String input = """
                    {"id":1,"method":"pack.syncNow","params":{"id":"sub"}}
                    {"id":2,"method":"shutdown"}
                    """;
            var out = new ByteArrayOutputStream();
            new StdioDaemon(root, root, new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), out, System.err).run();
            check(out.toString(StandardCharsets.UTF_8).contains("\"jobState\":\"FAILED\""), "bad signature fails job");
            links.removeIf(link -> PackageSigner.SIG_FILE_NAME.equals(link.get("Name")));
            expectThrows(IOException.class, "missing signature", () -> svc.syncSubscriptions("sub", null, null));
            check(Files.readString(root.resolve("state.json")).equals(before) && Files.notExists(root.resolve("tx.journal"))
                    && Files.readString(root.resolve("ipfs/Pack/song.bms")).equals("#TITLE original"), "no WAL mutation");
        } finally {
            server.stop(0);
            WalUpdater.deleteTree(root);
        }
    }

    private static void testPolicies() throws Exception {
        String cid = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi";
        var content = Map.of("chick-pkg.toml", META, "song.bms", "#BMP01 frame.mpg", "frame.mpg", "frame",
                "edit.mp4", "original", "removed.mp4", "removed", "keep.mp4", "keep");
        var links = content.keySet().stream().map(n -> Map.of("Name", n, "Type", 2, "Hash", cid)).toList();
        List<String> pins = new CopyOnWriteArrayList<>();
        AtomicInteger diagnostics = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v0/", ex -> {
            if (!ex.getRequestMethod().equals("POST")) { sendText(ex, 405, ""); return; }
            var query = parseQuery(ex.getRequestURI().getRawQuery());
            String arg = first(query, "arg");
            switch (ex.getRequestURI().getPath()) {
                case "/api/v0/version" -> sendText(ex, 200, "{\"Version\":\"test\"}");
                case "/api/v0/diag/healthy" -> {
                    diagnostics.incrementAndGet();
                    sendText(ex, 200, "ok");
                }
                case "/api/v0/ls" -> sendText(ex, 200, MiniJson.stringify(Map.of("Objects", List.of(Map.of("Links", links)))));
                case "/api/v0/cat" -> sendText(ex, 200, content.get(arg.substring(cid.length() + 1)));
                case "/api/v0/pin/add" -> {
                    pins.add(first(query, "recursive") + ":" + arg);
                    sendText(ex, 200, "{}");
                }
                case "/api/v0/pin/ls" -> sendText(ex, 200, "{\"Keys\":{}}");
                case "/api/v0/pin/rm" -> sendText(ex, 200, "{}");
                default -> sendText(ex, 404, "unsupported");
            }
        });
        server.start();
        Path root = Files.createTempDirectory("policies");
        try {
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("sub", "Pack", cid, true));
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("disabled", "Other", cid, false));
            cfg.save(root);
            var service = new PackageService(root, root);
            var installed = service.syncSubscriptions(null, null, null);
            check(installed.size() == 1 && installed.get(0).downloadedFiles() == content.size() && pins.isEmpty(), "none");
            Path pack = root.resolve("ipfs/Pack");
            Files.writeString(pack.resolve("edit.mp4"), "mine");
            Files.delete(pack.resolve("removed.mp4"));
            cfg.includeBga = false;
            cfg.seeding = ChickPkgConfig.Seeding.installed_only;
            cfg.save(root);
            var off = service.syncSubscriptions(null, null, null).get(0);
            check(off.deletedFiles() == 1 && Files.notExists(pack.resolve("frame.mpg")), "off only deletes unmodified BGA");
            check(Files.exists(pack.resolve("keep.mp4")) && Files.readString(pack.resolve("edit.mp4")).equals("mine"), "keep edits");
            var state = ChickPkgConfig.State.load(root);
            check(state.packages.get("disabled").lifecycle == ChickPkgConfig.PackageLifecycle.DISABLED, "disabled");
            var installedRecord = state.packages.get("sub");
            check(installedRecord.lifecycle == ChickPkgConfig.PackageLifecycle.INSTALLED
                    && installedRecord.seedingState() == ChickPkgConfig.SeedingState.PINNED_INSTALLED, "installed only");
            var files = installedRecord.files;
            check(files.get("frame.mpg").state() == ChickPkgConfig.FileState.EXCLUDED_BY_POLICY
                    && files.get("removed.mp4").state() == ChickPkgConfig.FileState.USER_DELETED
                    && files.get("edit.mp4").state() == ChickPkgConfig.FileState.MODIFIED_BY_USER
                    && files.get("song.bms").state() == ChickPkgConfig.FileState.MANAGED, "four file states");
            check(Set.copyOf(pins).equals(Set.of("false:" + cid, "false:" + cid + "/song.bms",
                    "false:" + cid + "/keep.mp4", "false:" + cid + "/chick-pkg.toml")), "installed pins");
            pins.clear();
            cfg.seeding = ChickPkgConfig.Seeding.full_pack;
            cfg.save(root);
            var full = service.syncSubscriptions(null, null, null).get(0);
            check(ChickPkgConfig.State.load(root).packages.get("sub").seedingState()
                    == ChickPkgConfig.SeedingState.PINNED_FULL, "recursive pin");
            check(pins.equals(List.of("true:" + cid)) && full.warnings().stream().anyMatch(w -> w.contains("full_pack")), "full warning");
            cfg.includeBga = true;
            cfg.seeding = ChickPkgConfig.Seeding.none;
            cfg.save(root);
            check(service.syncSubscriptions(null, null, null).get(0).downloadedFiles() == 1, "on restores only excluded");
            check(Files.readString(pack.resolve("frame.mpg")).equals("frame") && Files.notExists(pack.resolve("removed.mp4"))
                    && Files.readString(pack.resolve("edit.mp4")).equals("mine"), "toggle preserves user intent");
            testControls(root, cid);
            check(diagnostics.get() == 1, "health diagnostics");
        } finally {
            server.stop(0);
            WalUpdater.deleteTree(root);
        }
    }

    private static void testControls(Path root, String cid) throws Exception {
        String input = """
                {"id":1,"method":"ipfs.healthCheck"}
                {"id":2,"method":"pack.syncNow","params":{"id":"sub"}}
                {"id":3,"method":"ipfs.pinControl","params":{"action":"pin","cid":"%s"}}
                {"id":4,"method":"ipfs.pinControl","params":{"action":"list"}}
                {"id":5,"method":"ipfs.pinControl","params":{"action":"unpin","cid":"%s"}}
                {"id":6,"method":"ipfs.pinControl","params":{"action":"invalid"}}
                {"id":7,"method":"shutdown"}
                """.formatted(cid, cid);
        var out = new ByteArrayOutputStream();
        long start = System.nanoTime();
        new StdioDaemon(root, root, new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), out, System.err).run();
        check(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10), "control deadline");
        Set<String> accepted = new HashSet<>();
        Set<Long> responses = new HashSet<>();
        for (String line : out.toString(StandardCharsets.UTF_8).lines().toList()) {
            var msg = MiniJson.parseObject(line);
            if ("chickpkg/jobStatus".equals(msg.get("method"))) {
                var status = MiniJson.asObject(msg, "params");
                if ("RUNNING".equals(status.get("jobState"))) {
                    check(accepted.contains(status.get("jobId")), line);
                    continue;
                }
                check("SUCCEEDED".equals(status.get("jobState")) && accepted.remove(status.get("jobId")) && "completed".equals(status.get("status")), line);
                continue;
            }
            long id = MiniJson.asLong(msg, "id");
            check(responses.add(id), "unique response");
            var result = MiniJson.asObject(msg, "result");
            if (id == 6) check(msg.containsKey("error"), line);
            else check(result != null, line);
            if (id == 1) check("ONLINE".equals(result.get("nodeState")) && Boolean.TRUE.equals(result.get("healthy")), line);
            if (id == 4) check(result.containsKey("Keys"), line);
            if (id == 5) check("UNPINNED".equals(result.get("seedingState")) && Boolean.TRUE.equals(result.get("ok")), line);
            if (id == 2 || id == 3) check(Boolean.TRUE.equals(result.get("accepted"))
                    && "ACCEPTED".equals(result.get("jobState")) && accepted.add(MiniJson.asString(result, "jobId")), line);
        }
        check(responses.size() == 7 && accepted.isEmpty(), "responses and completion notifications");
    }

    private static void testControlDeadline() throws Exception {
        Path data = Files.createTempDirectory("deadline");
        var release = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v0/version", ex -> {
            try {
                release.await(15, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                ex.close();
            }
        });
        server.start();
        try {
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            cfg.save(data);
            String input = """
                    {"id":1,"method":"ipfs.healthCheck"}
                    {"id":2,"method":"pack.syncNow"}
                    {"id":3,"method":"shutdown"}
                    """;
            var out = new ByteArrayOutputStream();
            long start = System.nanoTime();
            new StdioDaemon(data, data, new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                    out, System.err).run();
            check(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10), "timeout budget");
            var lines = out.toString(StandardCharsets.UTF_8).lines().map(MiniJson::parseObject).toList();
            check(Long.valueOf(2).equals(lines.get(0).get("id"))
                    && Boolean.TRUE.equals(MiniJson.asObject(lines.get(0), "result").get("accepted")), "immediate acceptance");
            var health = lines.stream().filter(m -> Long.valueOf(1).equals(m.get("id"))).toList();
            check(health.size() == 1 && health.get(0).containsKey("error"), "one timeout response");
        } finally {
            release.countDown();
            server.stop(0);
            WalUpdater.deleteTree(data);
        }
    }

    private static void testMiniJson() {
        Map<String, Object> obj = MiniJson.parseObject("{\"a\":1,\"b\":\"한글\\n줄\",\"c\":[true,null,false]}");
        check(MiniJson.asLong(obj, "a") == 1L, "int parse");
        check("한글\n줄".equals(MiniJson.asString(obj, "b")), "unicode escape");
        check(MiniJson.asList(obj, "c").size() == 3, "array size");
        String wire = MiniJson.stringify(obj);
        check(!wire.contains("\n"), "single-line NDJSON");
        check(MiniJson.parseObject(wire).equals(obj), "round-trip");
        expectThrows(IllegalArgumentException.class, "trailing garbage", () -> MiniJson.parse("{\"a\":1} extra"));
        expectThrows(IllegalArgumentException.class, "control char", () -> MiniJson.parse("\"raw\nnewline\""));
    }

    private static void testPathSafety() throws Exception {
        check("song01/chart.bms".equals(PathSafety.normalizeRelativePath("song01\\chart.bms")), "slash normalize");
        expectThrows(IOException.class, "traversal", () -> PathSafety.normalizeRelativePath("a/../b.bms"));
        expectThrows(IOException.class, "absolute", () -> PathSafety.normalizeRelativePath("/etc/passwd"));
        expectThrows(IOException.class, "drive", () -> PathSafety.normalizeRelativePath("C:/Windows/a.bms"));
        expectThrows(IOException.class, "ads", () -> PathSafety.normalizeRelativePath("song/a.bms:stream"));
        expectThrows(IOException.class, "reserved CON", () -> PathSafety.normalizeRelativePath("song/CON.bms"));
        expectThrows(IOException.class, "trailing dot", () -> PathSafety.normalizeRelativePath("song/bad./a.bms"));
        expectThrows(IOException.class, "case collision",
                () -> PathSafety.checkCaseCollisions(List.of("Song/Chart.bms", "song/chart.bms")));
        check(PathSafety.isCp932Encodable("song01/日本語.bms"), "CP932 Japanese");
        check(!PathSafety.isCp932Encodable("song01/한국어.bms"), "Non-CP932 Korean warning");
        check("pack-01".equals(PathSafety.validatePackageName("pack-01")), "valid package name");
        expectThrows(IOException.class, "dot package name", () -> PathSafety.validatePackageName(".hidden"));
    }

    private static void testRpcEndpoints() throws Exception {
        var resolve = KuboClient.class.getDeclaredMethod("resolveApiUri", URI.class, String.class);
        resolve.setAccessible(true);
        String api = "api/v0/cat?arg=a%2Fb%20c%25&other=x+y";
        for (String prefix : List.of("https://host/ipfs-api", "https://host:8443/ipfs%20api")) {
            URI expected = URI.create(prefix + "/" + api);
            check(expected.equals(resolve.invoke(null, URI.create(prefix), "/" + api)), "raw API path and query");
            check(expected.equals(resolve.invoke(null, URI.create(prefix + "/"), api)), "trailing slash on endpoint");
        }
        var service = new PackageService(Path.of("."), Path.of("."));
        var automatic = ChickPkgConfig.fromMap(MiniToml.parse("[kubo]\nrpc_url='   '"));
        check(automatic.localNodeOnly && KuboClient.isLoopbackUri(URI.create(automatic.kuboEndpoint)),
                "blank RPC URL requires loopback discovery");

        var lan = ChickPkgConfig.fromMap(MiniToml.parse("""
                [kubo]
                rpc_url = 'http://192.168.1.50:5001'
                [policy]
                gateway_fallback = false
                """));
        check(!lan.localNodeOnly && !lan.gatewayFallback, "explicit RPC independent of gateway fallback");
        try (var client = service.openKubo(lan)) {
            check(client.endpoint().equals(URI.create("http://192.168.1.50:5001")), "LAN RPC without token");
        }
        lan.kuboBearerToken = "tok";
        expectThrows(IllegalArgumentException.class, "reject Bearer over plain HTTP remote",
                () -> service.openKubo(lan));

        var secure = ChickPkgConfig.fromMap(MiniToml.parse("""
                [kubo]
                rpc_url = 'https://kubo.example.test:5001'
                """));
        secure.kuboBearerToken = "tok";
        try (var client = service.openKubo(secure)) {
            check(client.endpoint().equals(URI.create("https://kubo.example.test:5001")), "HTTPS RPC with token");
        }

        for (String url : List.of("http://user:pass@192.168.1.50:5001", "http:///missing", "ftp://example.test")) {
            var config = MiniToml.parse("[kubo]\nrpc_url='" + url + "'");
            expectThrows(IOException.class, "invalid TOML endpoint", () -> ChickPkgConfig.fromMap(config));
            URI endpoint = URI.create(url);
            expectThrows(IllegalArgumentException.class, "invalid client endpoint",
                    () -> new KuboClient(endpoint, "", false, Duration.ofSeconds(1), Duration.ofSeconds(1)));
        }
    }

    private static void testKuboClient() throws Exception {
        String cidV1 = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi";
        String cidV2 = "bafybeihkoviema7g3gxyt6la7vd5ho32ictqbilu3wnlo3rs7ewhnp7lly";
        String sampleData = "#TITLE Hello\n#BPM 120\n";
        String sampleSha = sha256(sampleData);

        AtomicBoolean sawAuthHeader = new AtomicBoolean(false);
        AtomicBoolean sawLsFlags = new AtomicBoolean(false);
        AtomicInteger pinAddCount = new AtomicInteger(0);
        AtomicInteger pinUpdateCount = new AtomicInteger(0);
        AtomicBoolean isV1Pinned = new AtomicBoolean(false);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "chickpkg-test-http");
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/api/v0/", ex -> {
            if (!"POST".equals(ex.getRequestMethod())) {
                sendText(ex, 405, "Method Not Allowed");
                return;
            }
            if ("Bearer secret-token".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                sawAuthHeader.set(true);
            }
            String path = ex.getRequestURI().getPath();
            Map<String, List<String>> q = parseQuery(ex.getRequestURI().getRawQuery());
            switch (path) {
                case "/api/v0/version" -> sendText(ex, 200, "{\"Version\":\"0.43.1\",\"Commit\":\"abc123\"}");
                case "/api/v0/id" -> sendText(ex, 200, "{\"ID\":\"12D3KooWTest\"}");
                case "/api/v0/name/resolve" -> sendText(ex, 200, "{\"Path\":\"/ipfs/" + cidV1 + "\"}");
                case "/api/v0/ls" -> {
                    boolean noSize = "false".equals(first(q, "size"));
                    boolean noResolve = "false".equals(first(q, "resolve-type"));
                    if (noSize && noResolve) sawLsFlags.set(true);
                    sendText(ex, 200, "{\"Objects\":[{\"Links\":[{\"Name\":\"song.bms\",\"Hash\":\"" + cidV2 + "\",\"Type\":2}]}]}");
                }
                case "/api/v0/cat" -> {
                    String arg = first(q, "arg");
                    if (arg != null && arg.contains("stall")) {
                        ex.sendResponseHeaders(200, 0);
                        OutputStream os = ex.getResponseBody();
                        os.write("partial".getBytes(StandardCharsets.UTF_8));
                        os.flush();
                        try { Thread.sleep(2000); } catch (InterruptedException ignored) {}
                        ex.close();
                        return;
                    }
                    if (arg != null && arg.contains("streamerr")) {
                        ex.getResponseHeaders().add("X-Stream-Error", "block not found");
                        sendText(ex, 200, "corrupt");
                        return;
                    }
                    sendText(ex, 200, sampleData);
                }
                case "/api/v0/pin/ls" -> {
                    String arg = first(q, "arg");
                    if (isV1Pinned.get() && cidV1.equals(arg)) {
                        sendText(ex, 200, "{\"Keys\":{\"" + cidV1 + "\":{\"Type\":\"recursive\"}}}");
                    } else {
                        sendText(ex, 500, "{\"Message\":\"path '" + arg + "' is not pinned\"}");
                    }
                }
                case "/api/v0/pin/add" -> {
                    pinAddCount.incrementAndGet();
                    sendText(ex, 200, "{\"Pins\":[\"" + first(q, "arg") + "\"]}");
                }
                case "/api/v0/pin/update" -> {
                    pinUpdateCount.incrementAndGet();
                    sendText(ex, 200, "{\"Pins\":[\"" + cidV1 + "\",\"" + cidV2 + "\"]}");
                }
                case "/api/v0/pin/rm" -> sendText(ex, 200, "{\"Pins\":[\"" + first(q, "arg") + "\"]}");
                default -> sendText(ex, 404, "Not Found");
            }
        });
        server.start();
        Path tmpDir = Files.createTempDirectory("chickpkg-kubo-test-");
        try (KuboClient client = new KuboClient(
                URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                "secret-token",
                Duration.ofSeconds(5),
                Duration.ofMillis(350))) {
            KuboClient.VersionInfo ver = client.version();
            check("0.43.1".equals(ver.version()), "version parse");
            check(sawAuthHeader.get(), "Bearer header sent");
            check(cidV1.equals(client.resolveName("_dnslink.pack.example.org")), "name/resolve");
            List<KuboClient.LsLink> links = client.listDir(cidV1);
            check(sawLsFlags.get() && links.size() == 1 && links.get(0).isFile(), "ls flags and parse");

            Path out = tmpDir.resolve("song.bms");
            KuboClient.CatResult res = client.catToFile(cidV1 + "/song.bms", out, 1024, (long) sampleData.length(), sampleSha, null, null);
            check(res.bytes() == sampleData.length() && sampleSha.equals(res.sha256()), "catToFile verified");

            // Watchdog timeout on stalled /api/v0/cat
            expectThrows(IOException.class, "stalled stream watchdog",
                    () -> client.catToFile(cidV1 + "/stall", tmpDir.resolve("stall.bin"), 1024, null, null, null, null));

            // X-Stream-Error rejection
            expectThrows(IOException.class, "X-Stream-Error",
                    () -> client.catToFile(cidV1 + "/streamerr", tmpDir.resolve("err.bin"), 1024, null, null, null, null));

            // pinUpdateSafe fallback when unpinned -> calls pin/add
            isV1Pinned.set(false);
            client.pinUpdateSafe(cidV1, cidV2);
            check(pinAddCount.get() == 1 && pinUpdateCount.get() == 0, "unpinned fallback calls pin/add");

            // pinUpdateSafe when pinned -> calls pin/update
            isV1Pinned.set(true);
            client.pinUpdateSafe(cidV1, cidV2);
            check(pinUpdateCount.get() == 1, "pinned uses pin/update");

            // Multiaddr loopback & remote policy check
            check(URI.create("http://127.0.0.1:5001").equals(KuboClient.apiFromMultiaddr("/ip4/127.0.0.1/tcp/5001")), "loopback multiaddr");
            check(KuboClient.apiFromMultiaddr("/ip4/192.168.1.50/tcp/5001") == null, "reject non-loopback");
            expectThrows(IllegalArgumentException.class, "enforceLoopback rejects remote",
                    () -> new KuboClient(URI.create("http://192.168.1.50:5001"), "", true, Duration.ofSeconds(1), Duration.ofSeconds(1)));
        } finally {
            server.stop(0);
            WalUpdater.deleteTree(tmpDir);
        }
    }

    private static void testManifest() throws Exception {
        String h1 = sha256("chart-a");
        String m1 = md5("chart-a");
        String org = md5("base-chart");
        String json = """
                {
                  "schemaVersion": 1,
                  "id": "pack-1",
                  "name": "Pack One",
                  "version": "1.0.0",
                  "charts": [
                    {"path": "a/diff.bms", "md5": "%s", "org_md5": "%s"},
                    {"path": "a/diff2.bms", "sha256": "%s", "org_md5": ["%s"]}
                  ],
                  "files": [
                    {"path": "a/diff.bms", "fileSize": 7, "sha256": "%s", "category": "chart", "preserve": false},
                    {"path": "a/diff2.bms", "fileSize": 7, "sha256": "%s", "category": "chart", "preserve": true}
                  ]
                }
                """.formatted(m1, org, h1, org, h1, h1);
        ChickPkgManifest manifest = ChickPkgManifest.parse(json);
        check(manifest.charts.size() == 2 && manifest.isDiffOnlyPackage(), "org_md5 string & array accepted");
        check(manifest.files.get("a/diff2.bms").preserve(), "preserve flag");

        ChickPkgManifest.Limits tiny = new ChickPkgManifest.Limits(10, 10, 10, 1);
        expectThrows(IOException.class, "entry limit", () -> ChickPkgManifest.parse(json, tiny));
    }

    private static void testThreeWayDiff() throws Exception {
        Path pkgDir = Files.createTempDirectory("chickpkg-diff-");
        try {
            String v1Chart = "#TITLE v1\n";
            String v2Chart = "#TITLE v2\n";
            String userEdit = "#TITLE user-edited\n";
            String v1Pres = "pres-v1";
            String v2Pres = "pres-v2";
            String userPres = "pres-user";
            String v1Bga = "bga-bytes";
            String removedData = "old-file";

            // Write local disk state
            Files.createDirectories(pkgDir.resolve("s"));
            Files.writeString(pkgDir.resolve("s/normal.bms"), v1Chart);
            Files.writeString(pkgDir.resolve("s/unchanged_edited.bms"), userEdit);
            Files.writeString(pkgDir.resolve("s/conflict.bms"), userEdit);
            Files.writeString(pkgDir.resolve("s/preserve.txt"), userPres);
            // Note: s/bga.mp4 intentionally deleted by user!
            Files.writeString(pkgDir.resolve("s/CaseRename.bms"), v1Chart);
            Files.writeString(pkgDir.resolve("s/removed.bms"), removedData);
            Files.writeString(pkgDir.resolve("s/custom_user.bms"), "my-custom-diff");

            Map<String, ChickPkgConfig.State.ManagedFile> prev = new LinkedHashMap<>();
            prev.put("s/normal.bms", new ChickPkgConfig.State.ManagedFile(sha256(v1Chart), v1Chart.length(), ChickPkgManifest.Category.CHART, false));
            prev.put("s/unchanged_edited.bms", new ChickPkgConfig.State.ManagedFile(sha256(v1Chart), v1Chart.length(), ChickPkgManifest.Category.CHART, false));
            prev.put("s/conflict.bms", new ChickPkgConfig.State.ManagedFile(sha256(v1Chart), v1Chart.length(), ChickPkgManifest.Category.CHART, false));
            prev.put("s/preserve.txt", new ChickPkgConfig.State.ManagedFile(sha256(v1Pres), v1Pres.length(), ChickPkgManifest.Category.OTHER, true));
            prev.put("s/bga.mp4", new ChickPkgConfig.State.ManagedFile(sha256(v1Bga), v1Bga.length(), ChickPkgManifest.Category.BGA, false));
            prev.put("s/CaseRename.bms", new ChickPkgConfig.State.ManagedFile(sha256(v1Chart), v1Chart.length(), ChickPkgManifest.Category.CHART, false));
            prev.put("s/removed.bms", new ChickPkgConfig.State.ManagedFile(sha256(removedData), removedData.length(), ChickPkgManifest.Category.CHART, false));

            Map<String, ChickPkgManifest.FileEntry> next = new LinkedHashMap<>();
            next.put("s/normal.bms", new ChickPkgManifest.FileEntry("s/normal.bms", v2Chart.length(), sha256(v2Chart), ChickPkgManifest.Category.CHART, false));
            next.put("s/unchanged_edited.bms", new ChickPkgManifest.FileEntry("s/unchanged_edited.bms", v1Chart.length(), sha256(v1Chart), ChickPkgManifest.Category.CHART, false));
            next.put("s/conflict.bms", new ChickPkgManifest.FileEntry("s/conflict.bms", v2Chart.length(), sha256(v2Chart), ChickPkgManifest.Category.CHART, false));
            next.put("s/preserve.txt", new ChickPkgManifest.FileEntry("s/preserve.txt", v2Pres.length(), sha256(v2Pres), ChickPkgManifest.Category.OTHER, true));
            next.put("s/bga.mp4", new ChickPkgManifest.FileEntry("s/bga.mp4", v1Bga.length(), sha256(v1Bga), ChickPkgManifest.Category.BGA, false));
            next.put("s/caserename.bms", new ChickPkgManifest.FileEntry("s/caserename.bms", v1Chart.length(), sha256(v1Chart), ChickPkgManifest.Category.CHART, false));

            ThreeWayDiff.DiffPlan plan = ThreeWayDiff.compute(prev, next, pkgDir, true, true);
            Map<String, ThreeWayDiff.ActionKind> byPath = new HashMap<>();
            for (var a : plan.actions()) byPath.put(a.path(), a.kind());

            check(byPath.get("s/normal.bms") == ThreeWayDiff.ActionKind.DOWNLOAD_UPDATE, "normal H1->H2");
            check(byPath.get("s/unchanged_edited.bms") == ThreeWayDiff.ActionKind.KEEP_UNCHANGED_UPSTREAM_LOCAL_EDIT, "H1==H2 keeps user edit");
            check(byPath.get("s/conflict.bms") == ThreeWayDiff.ActionKind.BACKUP_ORIG_AND_UPDATE, "conflict -> .orig");
            check(byPath.get("s/preserve.txt") == ThreeWayDiff.ActionKind.SKIP_PRESERVED_CONFLICT, "preserve=true skipped");
            check(byPath.get("s/bga.mp4") == ThreeWayDiff.ActionKind.SKIP_DELETED_BGA, "deleted BGA not resurrected");
            check(!byPath.containsKey("s/CaseRename.bms"), "case-only rename does not delete physical file");
            check(byPath.get("s/removed.bms") == ThreeWayDiff.ActionKind.DELETE_MANAGED, "removed managed deleted");
            check(!byPath.containsKey("s/custom_user.bms"), "untracked user file untouched");
            check(plan.warnings().stream().anyMatch(w -> w.contains("Song DB Update")), "DB refresh warning");
        } finally {
            WalUpdater.deleteTree(pkgDir);
        }
    }

    private static void testWalUpdater() throws Exception {
        String cidV1 = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi";
        String cidV2 = "bafybeihkoviema7g3gxyt6la7vd5ho32ictqbilu3wnlo3rs7ewhnp7lly";
        String contentV1 = "#TITLE v1\n";
        String contentV2 = "#TITLE v2\n";
        String newFileV2 = "#TITLE extra\n";

        HttpServer server = startContentServer(Map.of(
                cidV1 + "/s/a.bms", contentV1,
                cidV2 + "/s/a.bms", contentV2,
                cidV2 + "/s/new.bms", newFileV2
        ));
        Path root = Files.createTempDirectory("chickpkg-wal-");
        Path dataDir = root.resolve("data");
        Path ipfsRoot = root.resolve("ipfs");
        try (KuboClient kubo = new KuboClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "")) {
            ChickPkgConfig.State state = new ChickPkgConfig.State();
            ChickPkgConfig.State.PackageRecord rec = new ChickPkgConfig.State.PackageRecord();
            rec.id = "p1";
            rec.name = "PackOne";
            rec.address = cidV1;

            // Install v1 cleanly
            ChickPkgManifest m1 = new ChickPkgManifest(1, "p1", "PackOne", "1", "", List.of(),
                    Map.of("s/a.bms", new ChickPkgManifest.FileEntry("s/a.bms", contentV1.length(), sha256(contentV1), ChickPkgManifest.Category.CHART, false)),
                    List.of());
            WalUpdater normalUpdater = new WalUpdater(dataDir, ipfsRoot, kubo);
            ThreeWayDiff.DiffPlan p1 = ThreeWayDiff.compute(rec.files, m1.files, ipfsRoot.resolve("PackOne"), true, true);
            normalUpdater.apply(state, rec, cidV1, m1, p1, true, true, null, null);
            check(contentV1.equals(Files.readString(ipfsRoot.resolve("PackOne/s/a.bms"))), "v1 installed");
            check(!Files.exists(normalUpdater.journalFile()), "journal cleaned");

            // Simulate crash right BEFORE COMMITTED (after state.save)
            ChickPkgManifest m2 = new ChickPkgManifest(1, "p1", "PackOne", "2", "", List.of(),
                    Map.of(
                            "s/a.bms", new ChickPkgManifest.FileEntry("s/a.bms", contentV2.length(), sha256(contentV2), ChickPkgManifest.Category.CHART, false),
                            "s/new.bms", new ChickPkgManifest.FileEntry("s/new.bms", newFileV2.length(), sha256(newFileV2), ChickPkgManifest.Category.CHART, false)
                    ),
                    List.of());
            WalUpdater crashingUpdater = new WalUpdater(dataDir, ipfsRoot, kubo, ChickPkgManifest.Limits.DEFAULT, next -> {
                if (next == WalUpdater.Stage.COMMITTED) throw new IOException("Simulated power loss before COMMITTED");
            });
            ThreeWayDiff.DiffPlan p2 = ThreeWayDiff.compute(rec.files, m2.files, ipfsRoot.resolve("PackOne"), true, true);
            expectThrows(IOException.class, "crash before COMMITTED",
                    () -> crashingUpdater.apply(state, rec, cidV2, m2, p2, true, true, null, null));
            check(ChickPkgConfig.State.load(dataDir).packages.get("p1").lifecycle
                    == ChickPkgConfig.PackageLifecycle.RECOVERY_PENDING, "pending rollback");
            check(Files.exists(crashingUpdater.journalFile()), "journal persisted on crash");

            if (File.separatorChar == '\\') {
                try (var lock = java.nio.channels.FileChannel.open(ipfsRoot.resolve("PackOne/s/new.bms"),
                        StandardOpenOption.READ, com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE)) {
                    expectThrows(IOException.class, "locked rollback", normalUpdater::recoverIfNeeded);
                    check(Files.readString(normalUpdater.journalFile()).contains("RECOVERY_PENDING"), "recovery marker");
                }
            }
            Path backup = ipfsRoot.resolve(".staging-PackOne/rollback/s/a.bms");
            Path saved = Files.move(backup, root.resolve("saved-backup"));
            expectIOException("Missing or invalid rollback backup:", normalUpdater::recoverIfNeeded);
            check(Files.isRegularFile(normalUpdater.journalFile()), "missing backup retains journal");
            Files.move(saved, backup);
            // Recover -> must roll back BOTH files AND state.json lastCid back to v1!
            check(normalUpdater.recoverIfNeeded(), "recovery ran");
            check(contentV1.equals(Files.readString(ipfsRoot.resolve("PackOne/s/a.bms"))), "rolled back to v1");
            check(!Files.exists(ipfsRoot.resolve("PackOne/s/new.bms")), "partial new file removed");
            check(!Files.exists(ipfsRoot.resolve(".staging-PackOne")), "staging cleaned");
            ChickPkgConfig.State recoveredState = ChickPkgConfig.State.load(dataDir);
            check(cidV1.equals(recoveredState.packages.get("p1").lastCid), "state.json rolled back to cidV1");

            if (File.separatorChar == '\\') {
                List<java.nio.channels.FileChannel> locks = new ArrayList<>();
                var locked = new WalUpdater(dataDir, ipfsRoot, kubo, ChickPkgManifest.Limits.DEFAULT, next -> {
                    if (next == WalUpdater.Stage.COMMITTED) {
                        locks.add(java.nio.channels.FileChannel.open(ipfsRoot.resolve(".staging-PackOne/rollback/s/a.bms"),
                                StandardOpenOption.READ, com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE));
                    }
                });
                try {
                    expectThrows(IOException.class, "locked cleanup", () -> locked.apply(recoveredState,
                            recoveredState.packages.get("p1"), cidV2, m2, p2, true, true, null, null));
                    check(ChickPkgConfig.State.load(dataDir).packages.get("p1").lifecycle
                            == ChickPkgConfig.PackageLifecycle.CLEANUP_PENDING, "pending cleanup");
                    check(Files.readString(locked.journalFile()).contains("CLEANUP_PENDING"), "cleanup marker");
                } finally {
                    for (var lock : locks) lock.close();
                }
                check(normalUpdater.recoverIfNeeded() && Files.notExists(locked.journalFile()), "cleanup resumed");
                check(contentV2.equals(Files.readString(ipfsRoot.resolve("PackOne/s/a.bms"))), "commit survived cleanup");
            }
            // Malicious journal targeting traversal path is refused without touching outside files
            Path outsideVictim = root.resolve("victim.txt");
            Files.writeString(outsideVictim, "safe");
            Files.writeString(normalUpdater.journalFile(),
                    "{\"schemaVersion\":2,\"stage\":\"MOVED_NEW\",\"packageId\":\"p1\",\"packageName\":\"..\",\"createdTargets\":[\"../victim.txt\"]}");
            expectThrows(IOException.class, "malicious journal refused", normalUpdater::recoverIfNeeded);
            check("safe".equals(Files.readString(outsideVictim)), "outside file untouched");
            Files.deleteIfExists(normalUpdater.journalFile());
        } finally {
            server.stop(0);
            WalUpdater.deleteTree(root);
        }
    }

    private static void testAppendCommit() throws Exception {
        String chart = "#TITLE Added\n";
        HttpServer server = startContentServer(Map.of(ROOT_CID + "/first.bms", chart, ROOT_CID + "/second.txt", "new"),
                Map.of(ROOT_CID, List.of(Map.of("Name", "first.bms", "Hash", ROOT_CID, "Type", 2),
                        Map.of("Name", "second.txt", "Hash", ROOT_CID, "Type", 2))));
        Path root = Files.createTempDirectory("append");
        try {
            Path data = root.resolve("data");
            var cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            cfg.preserveOrig = false;
            cfg.save(data);
            Path base = Files.createDirectories(cfg.resolveIpfsRoot(root).resolve("base"));
            Files.writeString(base.resolve("parent.bms"), "parent");
            Path first = base.resolve("first.bms");
            Path second = Files.writeString(base.resolve("second.txt"), "old");
            var record = new ChickPkgConfig.State.PackageRecord();
            record.id = record.name = "base";
            record.chartHashIndex.put("md5:" + md5("parent"), "parent.bms");
            var state = new ChickPkgConfig.State();
            state.packages.put(record.id, record);
            state.save(data);
            TestBody append = () -> new PackageService(data, root).downloadByRequest(
                    sha256(chart), null, null, ROOT_CID, List.of(md5("parent")), null, null);
            expectIOException("Refusing to overwrite existing file", append);
            check(Files.notExists(first) && Files.readString(second).equals("old"), "late collision leaves base intact");

            cfg.preserveOrig = true;
            cfg.save(data);
            append.run();
            check(Files.readString(first).equals(chart) && Files.readString(second).equals("new"), "append committed");
            Files.writeString(first, "edited");
            if (File.separatorChar == '\\') {
                try (var lock = java.nio.channels.FileChannel.open(second, StandardOpenOption.READ,
                        com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE)) {
                    expectThrows(IOException.class, "second move blocked", append);
                    check(Files.readString(first).equals("edited") && Files.notExists(base.resolve("first.bms.orig")),
                            "rollback restores earlier target and removes temporary backup");
                }
            }
            append.run();
            check(Files.readString(base.resolve("second.txt.orig")).equals("old")
                    && Files.readString(base.resolve("second.txt.orig.1")).equals("new")
                    && Files.readString(base.resolve("first.bms.orig")).equals("edited"), "numbered append backups");
        } finally {
            server.stop(0);
            WalUpdater.deleteTree(root);
        }
    }

    private static void testStdioDaemon() throws Exception {
        String cidPack = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi";
        String cidDiff = "bafybeihkoviema7g3gxyt6la7vd5ho32ictqbilu3wnlo3rs7ewhnp7lly";
        String chartText = "#TITLE TestSong\n#BPM 140\n";
        String chartSha = sha256(chartText);
        String chartMd5 = md5(chartText);
        String bmsonDiff = "\uFEFF{\"version\":\"1.0.0\",\"info\":{\"title\":\"Diff\"}}"; // BOM-prefixed bmson
        String bmsonSha = sha256(bmsonDiff);
        String manifestJson = """
                {
                  "schemaVersion": 1,
                  "id": "demo-pack",
                  "name": "DemoPack",
                  "version": "1.0.0",
                  "charts": [{"path": "song/main.bms", "md5": "%s", "sha256": "%s"}],
                  "files": [{"path": "song/main.bms", "fileSize": %d, "sha256": "%s", "category": "chart", "preserve": false}]
                }
                """.formatted(chartMd5, chartSha, chartText.length(), chartSha);

        Map<String, String> files = new LinkedHashMap<>();
        files.put(cidPack + "/chick-pkg.json", manifestJson);
        files.put(cidPack + "/song/main.bms", chartText);
        files.put(cidDiff, bmsonDiff);
        HttpServer server = startContentServer(files, Map.of(
                cidPack, List.of(Map.of("Name", "chick-pkg.json", "Hash", cidDiff, "Type", 2)),
                cidDiff, List.of()
        ));

        Path root = Files.createTempDirectory("chickpkg-rpc-");
        Path dataDir = root.resolve("data");
        Path gameDir = root.resolve("game");
        Files.createDirectories(gameDir.resolve("ipfs"));

        ChickPkgConfig cfg = new ChickPkgConfig();
        cfg.kuboEndpoint = "http://127.0.0.1:" + server.getAddress().getPort();
        cfg.save(dataDir);

        try {
            StringBuilder input = new StringBuilder();
            // 1. initialize (bmsRoots omits ipfs -> expects stderr warning; libraryAdded=true)
            input.append("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":1,\"bmsRoots\":[],\"capabilities\":{\"libraryAdded\":true}}}\n");
            // 2. download with hints.ipfs
            input.append("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"download\",\"params\":{\"sha256\":\"").append(chartSha)
                    .append("\",\"md5\":\"").append(chartMd5).append("\",\"hints\":{\"ipfs\":\"").append(cidPack).append("\"}}}\n");
            // 3. download diff with appendIpfs (bmson) matching parentMd5
            input.append("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"download\",\"params\":{\"sha256\":\"").append(bmsonSha)
                    .append("\",\"hints\":{\"appendIpfs\":\"").append(cidDiff).append("\",\"parentMd5\":[\"").append(chartMd5).append("\"]}}}\n");
            // 4. download missing hints -> -32001
            input.append("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"download\",\"params\":{\"md5\":\"00000000000000000000000000000000\"}}\n");
            // 5. unknown method -> -32601
            input.append("{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"unknown/op\"}\n");

            ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
            ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
            PipedOutputStream pipeWrite = new PipedOutputStream();
            PipedInputStream pipeRead = new PipedInputStream(pipeWrite);

            StdioDaemon daemon = new StdioDaemon(dataDir, gameDir, pipeRead, outBuf, new PrintStream(errBuf, true, StandardCharsets.UTF_8));
            Thread runner = new Thread(() -> {
                try { daemon.run(); } catch (IOException ignored) {}
            });
            runner.start();

            pipeWrite.write(input.toString().getBytes(StandardCharsets.UTF_8));
            pipeWrite.flush();

            // Wait for 5 responses (id 1..5)
            long deadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deadline) {
                String current = outBuf.toString(StandardCharsets.UTF_8);
                long count = Arrays.stream(current.split("\n")).filter(l -> l.contains("\"id\":")).count();
                if (count >= 5) break;
                Thread.sleep(25);
            }
            // Send shutdown
            pipeWrite.write("{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"shutdown\"}\n".getBytes(StandardCharsets.UTF_8));
            pipeWrite.flush();
            pipeWrite.close();
            runner.join(5000);
            check(!runner.isAlive(), "daemon exited cleanly on shutdown");

            String[] lines = outBuf.toString(StandardCharsets.UTF_8).split("\n");
            Map<Long, Map<String, Object>> responses = new HashMap<>();
            for (String l : lines) {
                if (l.isBlank()) continue;
                Map<String, Object> msg = MiniJson.parseObject(l); // Verifies every stdout line is valid JSON!
                Long id = MiniJson.asLong(msg, "id");
                if (id != null) responses.put(id, msg);
            }
            check(MiniJson.asLong(MiniJson.asObject(responses.get(1L), "result"), "maxConcurrent") == 1L, "initialize maxConcurrent=1");
            check(errBuf.toString(StandardCharsets.UTF_8).contains("bmsRoots"), "stderr warning for missing ipfs root");
            List<Object> dlFiles = MiniJson.asList(MiniJson.asObject(responses.get(2L), "result"), "files");
            check(dlFiles != null && !dlFiles.isEmpty() && dlFiles.get(0).toString().endsWith("main.bms"), "download returned main.bms");
            List<Object> diffFiles = MiniJson.asList(MiniJson.asObject(responses.get(3L), "result"), "files");
            check(diffFiles != null && diffFiles.get(0).toString().endsWith(".bmson"), "single-file diff preserved .bmson extension");
            check(MiniJson.asLong(MiniJson.asObject(responses.get(4L), "error"), "code") == -32001L, "missing hints -> -32001");
            check(MiniJson.asLong(MiniJson.asObject(responses.get(5L), "error"), "code") == -32601L, "unknown method -> -32601");
            check(MiniJson.asObject(responses.get(6L), "result") != null, "shutdown result {}");

            // library/added UTF-8 byte-budget chunking test (Korean/Japanese 3-byte UTF-8 paths)
            List<Path> manyCharts = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                manyCharts.add(gameDir.resolve("ipfs/한국어팩_日本語_" + i + "/악보_" + i + ".bms"));
            }
            List<String> chunks = StdioDaemon.buildLibraryAddedLines(manyCharts, 10_000, 400);
            check(chunks.size() > 1, "chunked by UTF-8 byte budget");
            for (String chunk : chunks) {
                check(chunk.getBytes(StandardCharsets.UTF_8).length + 1 <= 400, "each chunk <= byte limit");
                Map<String, Object> parsed = MiniJson.parseObject(chunk);
                check("library/added".equals(MiniJson.asString(parsed, "method")), "valid library/added JSON");
            }
        } finally {
            server.stop(0);
            WalUpdater.deleteTree(root);
        }
    }

    private static void testPackageServiceSync() throws Exception {
        String cidV1 = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi";
        String chartText = "#TITLE SubPack\n";
        String chartSha = sha256(chartText);
        String manifestJson = """
                {
                  "schemaVersion": 1,
                  "id": "sub1",
                  "name": "SubPack",
                  "version": "1.0.0",
                  "charts": [{"path": "a/c.bms", "sha256": "%s"}],
                  "files": [{"path": "a/c.bms", "fileSize": %d, "sha256": "%s", "category": "chart", "preserve": false}]
                }
                """.formatted(chartSha, chartText.length(), chartSha);

        AtomicBoolean failResolve = new AtomicBoolean(false);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v0/", ex -> {
            String path = ex.getRequestURI().getPath();
            Map<String, List<String>> q = parseQuery(ex.getRequestURI().getRawQuery());
            switch (path) {
                case "/api/v0/name/resolve" -> {
                    if (failResolve.get()) sendText(ex, 500, "offline");
                    else sendText(ex, 200, "{\"Path\":\"/ipfs/" + cidV1 + "\"}");
                }
                case "/api/v0/ls" -> sendText(ex, 200, "{\"Objects\":[{\"Links\":[{\"Name\":\"chick-pkg.json\",\"Hash\":\"" + cidV1 + "\",\"Type\":2}]}]}");
                case "/api/v0/cat" -> {
                    String arg = first(q, "arg");
                    if (arg != null && arg.endsWith("chick-pkg.json")) sendText(ex, 200, manifestJson);
                    else sendText(ex, 200, chartText);
                }
                case "/api/v0/pin/ls" -> sendText(ex, 500, "not pinned");
                case "/api/v0/pin/add", "/api/v0/pin/rm" -> sendText(ex, 200, "{\"Pins\":[]}");
                default -> sendText(ex, 404, "Not Found");
            }
        });
        server.start();

        Path root = Files.createTempDirectory("chickpkg-sync-");
        Path dataDir = root.resolve("data");
        Path gameDir = root.resolve("game");
        try {
            ChickPkgConfig cfg = new ChickPkgConfig();
            cfg.kuboEndpoint = "http://127.0.0.1:" + server.getAddress().getPort();
            cfg.seeding = ChickPkgConfig.Seeding.full_pack;
            cfg.subscriptions.add(new ChickPkgConfig.Subscription("sub1", "SubPack", "_dnslink.sub.example.org", true));
            cfg.save(dataDir);

            PackageService svc = new PackageService(dataDir, gameDir);
            List<PackageService.SyncSummary> s1 = svc.syncSubscriptions("sub1", null, null);
            check(s1.size() == 1 && !s1.get(0).upToDate() && s1.get(0).downloadedFiles() == 1, "initial sync downloaded 1");
            check(ChickPkgConfig.drainPendingAddedCharts(dataDir).equals(s1.get(0).addedCharts())
                    && !s1.get(0).addedCharts().isEmpty(), "sync appends under its existing lock");

            // DNSLink failure keeps cached lastCid cleanly
            failResolve.set(true);
            List<PackageService.SyncSummary> s2 = svc.syncSubscriptions("sub1", null, null);
            check(s2.get(0).upToDate() && cidV1.equals(s2.get(0).resolvedCid()), "offline fallback keeps cached CID");
            check(ChickPkgConfig.State.load(dataDir).packages.get("sub1").lifecycle
                    == ChickPkgConfig.PackageLifecycle.INSTALLED, "cached fallback retains installed lifecycle");

            svc.unpinSubscription("sub1");
            ChickPkgConfig.State st = ChickPkgConfig.State.load(dataDir);
            check(st.packages.get("sub1").pinnedCid.isEmpty(), "unpin cleared pinnedCid");
            ChickPkgConfig cfgAfterUnpin = ChickPkgConfig.load(dataDir);
            check(cfgAfterUnpin.subscriptions.get(0).enabled(), "unpin keeps subscription enabled");

            // Verify legacy package (no chick-pkg.json) records real SHA-256 & chartHashIndex
            failResolve.set(false);
            ChickPkgConfig.State legacyState = ChickPkgConfig.State.load(dataDir);
            check(!legacyState.packages.get("sub1").files.get("a/c.bms").sha256().isBlank(), "real SHA-256 stored");
        } finally {
            server.stop(0);
            WalUpdater.deleteTree(root);
        }
    }

    private static HttpServer startContentServer(Map<String, String> catBodies) throws IOException {
        return startContentServer(catBodies, Map.of());
    }

    private static HttpServer startContentServer(Map<String, String> catBodies, Map<String, List<Map<String, Object>>> lsMap) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "chickpkg-test-http");
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/api/v0/", ex -> {
            String path = ex.getRequestURI().getPath();
            Map<String, List<String>> q = parseQuery(ex.getRequestURI().getRawQuery());
            String arg = first(q, "arg");
            switch (path) {
                case "/api/v0/cat" -> {
                    String body = catBodies.get(arg);
                    if (body == null) sendText(ex, 404, "not found: " + arg);
                    else sendText(ex, 200, body);
                }
                case "/api/v0/ls" -> {
                    List<Map<String, Object>> links = lsMap.getOrDefault(arg, List.of());
                    sendText(ex, 200, MiniJson.stringify(Map.of("Objects", List.of(Map.of("Links", links)))));
                }
                case "/api/v0/pin/ls" -> sendText(ex, 500, "not pinned");
                case "/api/v0/pin/add", "/api/v0/pin/update", "/api/v0/pin/rm" -> sendText(ex, 200, "{\"Pins\":[]}");
                default -> sendText(ex, 404, "unknown");
            }
        });
        server.start();
        return server;
    }

    private static void sendText(HttpExchange ex, int status, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static Map<String, List<String>> parseQuery(String raw) {
        Map<String, List<String>> map = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return map;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8) : pair;
            String v = eq >= 0 ? URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8) : "";
            map.computeIfAbsent(k, ignored -> new ArrayList<>()).add(v);
        }
        return map;
    }

    private static String first(Map<String, List<String>> q, String key) {
        List<String> list = q.get(key);
        return list == null || list.isEmpty() ? null : list.get(0);
    }
}
