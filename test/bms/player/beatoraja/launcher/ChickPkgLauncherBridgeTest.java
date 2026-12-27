package bms.player.beatoraja.launcher;

import bms.player.beatoraja.tool.ToolRegistry;
import bms.player.beatoraja.tool.ToolSettings;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Verifies the launcher embedded chick-pkg bridge: JSON wire format and fallback round-trip,
 * auth_token_env resolution (token never stored), seeding default, blank rpc_url loopback discovery,
 * explicit remote Kubo RPC policy (HTTPS for tokens, no embedded credentials),
 * Kubo POST /api/v0/version + /api/v0/diag/healthy, resource keys, and the plugin ZIP CLI handshake.
 */
public final class ChickPkgLauncherBridgeTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        testWireFormatAndFallbackRoundTrip();
        testCorruptFallbackFileRecovered();
        testKuboHealthWithTokenEnv();
        testResolveApiUriKeepsPathPrefix();
        testCliTimeoutCoversUndrainedStdin();
        testBlankRpcUrlLoopbackDiscovery();
        testRemoteKuboRpcPolicy();
        testUniqueSubscriptionIds();
        testResourceKeysPresent();
        testPluginZipHostHandshake();
        System.out.println("ChickPkgLauncherBridgeTest passed");
    }

    private static void testWireFormatAndFallbackRoundTrip() throws Exception {
        var defaults = new ChickPkgLauncherBridge.Settings();
        check("none".equals(defaults.seeding) && !defaults.gatewayFallback && defaults.authTokenEnv.isEmpty(),
                "Unexpected defaults (seeding must be 'none', gateway_fallback false)");
        check("none".equals(ChickPkgLauncherBridge.normalizeSeeding("bogus")), "Unknown seeding must fall back to 'none'");
        check("".equals(ChickPkgLauncherBridge.toWire(defaults).at("/kubo/rpc_url").asText("x")),
                "Blank rpc_url (plugin auto-discovery) must not be pinned to a fixed endpoint");

        Path tmp = Files.createTempDirectory("chickpkg-bridge-test-");
        try {
            check("none".equals(ChickPkgLauncherBridge.load(null, tmp, tmp).seeding), "Missing file must load defaults");

            var s = new ChickPkgLauncherBridge.Settings();
            s.rpcUrl = "http://127.0.0.1:5001";
            s.authTokenEnv = "CHICK_PKG_KUBO_TOKEN";
            s.gatewayFallback = true;
            s.seeding = "full_pack";
            s.includeBga = false;
            s.preserveOrig = false;
            s.ipfsRoot = "custom-ipfs-dir";
            s.subscriptions.add(new ChickPkgLauncherBridge.SubscriptionItem(
                    "pack1", "Pack One", "_dnslink.pack.example.org", false, "bafyLast", "bafyPinned"));

            // Exact wire format shared with --cli config-get/config-set.
            JsonNode wire = ChickPkgLauncherBridge.toWire(s);
            check(wire.path("ok").asBoolean(false), "wire.ok");
            check("http://127.0.0.1:5001".equals(wire.at("/kubo/rpc_url").asText()), "kubo.rpc_url");
            check("CHICK_PKG_KUBO_TOKEN".equals(wire.at("/kubo/auth_token_env").asText()), "kubo.auth_token_env");
            check(wire.at("/policy/gateway_fallback").asBoolean(false), "policy.gateway_fallback");
            check("full_pack".equals(wire.at("/policy/seeding").asText()), "policy.seeding");
            check(!wire.at("/policy/include_bga").asBoolean(true), "policy.include_bga");
            check(!wire.at("/policy/preserve_orig").asBoolean(true), "policy.preserve_orig");
            check("custom-ipfs-dir".equals(wire.at("/policy/ipfs_root").asText()), "policy.ipfs_root");
            JsonNode sub = wire.at("/subscriptions/0");
            check("pack1".equals(sub.path("id").asText()) && "Pack One".equals(sub.path("name").asText())
                    && "_dnslink.pack.example.org".equals(sub.path("source").asText())
                    && !sub.path("enabled").asBoolean(true)
                    && "bafyLast".equals(sub.path("last_cid").asText())
                    && "bafyPinned".equals(sub.path("pinned_cid").asText()), "subscription wire fields");
            for (String legacy : new String[] { "kuboBearerToken", "kuboEndpoint", "token", "auth_token" }) {
                check(!wire.toString().contains("\"" + legacy + "\""), "Legacy/plaintext key in wire: " + legacy);
            }

            // JSON fallback (tool == null) keeps unknown fields and round-trips.
            Files.writeString(tmp.resolve(ChickPkgLauncherBridge.FALLBACK_FILE), "{\"customExtra\":\"keep-me\"}\n", StandardCharsets.UTF_8);
            ChickPkgLauncherBridge.save(null, tmp, tmp, s);
            check(Files.readString(tmp.resolve(ChickPkgLauncherBridge.FALLBACK_FILE)).contains("\"customExtra\""), "Unknown field dropped");
            var r = ChickPkgLauncherBridge.load(null, tmp, tmp);
            check("CHICK_PKG_KUBO_TOKEN".equals(r.authTokenEnv) && r.gatewayFallback && "full_pack".equals(r.seeding)
                    && !r.includeBga && !r.preserveOrig && "custom-ipfs-dir".equals(r.ipfsRoot)
                    && r.subscriptions.size() == 1 && !r.subscriptions.get(0).enabled()
                    && "bafyPinned".equals(r.subscriptions.get(0).pinnedCid()), "Fallback round-trip mismatch");

            // A pasted token (not an env var name) must be rejected, never written.
            s.authTokenEnv = "Bearer abc.def-123";
            boolean rejected = false;
            try { ChickPkgLauncherBridge.save(null, tmp, tmp, s); } catch (IOException expected) { rejected = true; }
            check(rejected, "Non-env-name auth_token_env must be rejected");
            check(!Files.readString(tmp.resolve(ChickPkgLauncherBridge.FALLBACK_FILE)).contains("abc.def-123"), "Token leaked to disk");
        } finally {
            deleteTree(tmp);
        }
    }

    private static void testCorruptFallbackFileRecovered() throws Exception {
        Path tmp = Files.createTempDirectory("chickpkg-bridge-corrupt-");
        try {
            Path file = tmp.resolve(ChickPkgLauncherBridge.FALLBACK_FILE);
            for (String corrupt : new String[] { "{not-valid-json", "[1,2,3]", "\"just a string\"" }) {
                Files.writeString(file, corrupt, StandardCharsets.UTF_8);
                var s = new ChickPkgLauncherBridge.Settings();
                s.seeding = "installed_only";
                s.ipfsRoot = "recovered-root";
                s.subscriptions.add(new ChickPkgLauncherBridge.SubscriptionItem("pack1", "Pack One", "_dnslink.pack.example.org"));
                ChickPkgLauncherBridge.save(tmp, s);
                var r = ChickPkgLauncherBridge.load(tmp);
                check("installed_only".equals(r.seeding) && "recovered-root".equals(r.ipfsRoot)
                        && r.subscriptions.size() == 1 && "pack1".equals(r.subscriptions.get(0).id()),
                        "Corrupt fallback file must be overwritten cleanly: " + corrupt);
                check(JSON.readTree(Files.readString(file, StandardCharsets.UTF_8)).isObject(),
                        "Recovered fallback file must be a JSON object: " + corrupt);
            }
        } finally {
            deleteTree(tmp);
        }
    }

    private static void testResolveApiUriKeepsPathPrefix() throws Exception {
        check("http://127.0.0.1:5001/api/v0/version".equals(ChickPkgLauncherBridge.resolveApiUri(
                java.net.URI.create("http://127.0.0.1:5001"), "/api/v0/version").toString()), "Root endpoint");
        check("http://127.0.0.1:5001/api/v0/version".equals(ChickPkgLauncherBridge.resolveApiUri(
                java.net.URI.create("http://127.0.0.1:5001/"), "api/v0/version").toString()), "Root endpoint with slash");
        check("https://host/ipfs-api/api/v0/version".equals(ChickPkgLauncherBridge.resolveApiUri(
                java.net.URI.create("https://host/ipfs-api"), "/api/v0/version").toString()), "Prefix without slash");
        check("https://host/ipfs-api/api/v0/version".equals(ChickPkgLauncherBridge.resolveApiUri(
                java.net.URI.create("https://host/ipfs-api/"), "/api/v0/version").toString()), "Prefix with slash");
        check("https://host/ipfs-api/api/v0/pin/ls?arg=bafy%2Fx&type=recursive".equals(ChickPkgLauncherBridge.resolveApiUri(
                java.net.URI.create("https://host/ipfs-api/"), "/api/v0/pin/ls?arg=bafy%2Fx&type=recursive").toString()),
                "Query string must be kept without double encoding");

        List<String> hits = Collections.synchronizedList(new ArrayList<>());
        HttpServer server = startMockKubo(hits, "/ipfs-api");
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/ipfs-api";
            String res = ChickPkgLauncherBridge.checkKuboHealth(url, "", false, k -> null);
            check(res.startsWith("Kubo 0.43.1"), "Prefixed endpoint health result: " + res);
            check(hits.equals(List.of("/ipfs-api/api/v0/version null", "/ipfs-api/api/v0/diag/healthy null")),
                    "Prefixed endpoint must keep its path prefix, got " + hits);
        } finally {
            server.stop(0);
        }
    }

    /** Child process for the stdin timeout test: never reads stdin, just sleeps. */
    public static final class SleepingChild {
        public static void main(String[] args) throws Exception {
            Thread.sleep(60_000);
        }
    }

    private static void testCliTimeoutCoversUndrainedStdin() throws Exception {
        // The child writes nothing; the working and data/game dirs are only passed as arguments.
        Path cwd = Path.of("").toAbsolutePath();
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        List<String> cmd = List.of(java, "-cp", System.getProperty("java.class.path"), SleepingChild.class.getName());
        var tool = new ToolRegistry.Tool("chick-pkg", "chick-pkg", "0", cwd, null, Set.of(), Map.of(), cmd, Optional.empty());
        String payload = "x".repeat(1024 * 1024); // well above any OS pipe buffer
        long start = System.nanoTime();
        boolean timedOut = false;
        try {
            ChickPkgLauncherBridge.runPluginCli(tool, cwd, cwd, "config-set", List.of(), payload, Duration.ofMillis(500));
        } catch (IOException expected) {
            timedOut = expected.getMessage() != null && expected.getMessage().contains("timed out");
        }
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        check(timedOut, "runPluginCli must time out when the child never drains stdin");
        check(elapsedMs < 15_000, "runPluginCli timeout must bound the stdin write, took " + elapsedMs + "ms");
    }

    private static HttpServer startMockKubo(List<String> hits) throws IOException {
        return startMockKubo(hits, "");
    }

    private static HttpServer startMockKubo(List<String> hits, String prefix) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        for (String api : new String[] { "/api/v0/version", "/api/v0/diag/healthy" }) {
            String path = prefix + api;
            server.createContext(path, ex -> {
                if (!"POST".equals(ex.getRequestMethod())) {
                    ex.sendResponseHeaders(405, -1);
                    ex.close();
                    return;
                }
                hits.add(path + " " + ex.getRequestHeaders().getFirst("Authorization"));
                byte[] body = path.endsWith("version") ? "{\"Version\":\"0.43.1\"}".getBytes(StandardCharsets.UTF_8) : new byte[0];
                ex.sendResponseHeaders(200, body.length == 0 ? -1 : body.length);
                try (OutputStream os = ex.getResponseBody()) { os.write(body); }
            });
        }
        server.start();
        return server;
    }

    private static void testKuboHealthWithTokenEnv() throws Exception {
        List<String> hits = Collections.synchronizedList(new ArrayList<>());
        HttpServer server = startMockKubo(hits);
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            Map<String, String> env = Map.of("CHICK_PKG_KUBO_TOKEN", "tok123");
            String res = ChickPkgLauncherBridge.checkKuboHealth(url, "CHICK_PKG_KUBO_TOKEN", false, env::get);
            check(res.startsWith("Kubo 0.43.1"), "Unexpected health result: " + res);
            check(hits.equals(List.of("/api/v0/version Bearer tok123", "/api/v0/diag/healthy Bearer tok123")),
                    "Expected POST version then diag/healthy with env token, got " + hits);

            hits.clear();
            ChickPkgLauncherBridge.checkKuboHealth(url, "", false, env::get);
            check(hits.equals(List.of("/api/v0/version null", "/api/v0/diag/healthy null")), "Empty env name must send no token: " + hits);

            boolean missing = false;
            try { ChickPkgLauncherBridge.checkKuboHealth(url, "CHICK_PKG_UNSET_VAR", false, env::get); }
            catch (IOException expected) { missing = expected.getMessage().contains("CHICK_PKG_UNSET_VAR"); }
            check(missing, "Unset token env var must fail clearly");
        } finally {
            server.stop(0);
        }
    }

    private static void testBlankRpcUrlLoopbackDiscovery() throws Exception {
        List<String> hits = Collections.synchronizedList(new ArrayList<>());
        HttpServer server = startMockKubo(hits);
        Path ipfsPath = Files.createTempDirectory("chickpkg-ipfs-path-");
        Path home = Files.createTempDirectory("chickpkg-home-");
        try {
            int port = server.getAddress().getPort();
            Map<String, String> env = Map.of("IPFS_PATH", ipfsPath.toString());
            Files.writeString(ipfsPath.resolve("api"), "/ip4/127.0.0.1/tcp/" + port + "\n", StandardCharsets.UTF_8);
            String res = ChickPkgLauncherBridge.checkKuboHealth("", "", false, env::get, home);
            check(res.startsWith("Kubo 0.43.1"), "Blank rpc_url must reach discovered loopback Kubo: " + res);
            check(hits.equals(List.of("/api/v0/version null", "/api/v0/diag/healthy null")), "Discovery hits: " + hits);

            // Non-loopback api entries are ignored: IPFS_PATH remote -> ~/.ipfs/api loopback.
            Files.writeString(ipfsPath.resolve("api"), "/ip4/192.168.1.50/tcp/5001\n", StandardCharsets.UTF_8);
            Files.createDirectories(home.resolve(".ipfs"));
            Files.writeString(home.resolve(".ipfs").resolve("api"), "/ip4/127.0.0.1/tcp/" + port, StandardCharsets.UTF_8);
            check(("http://127.0.0.1:" + port).equals(
                    ChickPkgLauncherBridge.resolveKuboTarget("", "", env::get, home).endpoint().toString()),
                    "Non-loopback IPFS_PATH/api must fall through to ~/.ipfs/api");

            // Only non-loopback entries -> loopback default.
            Files.writeString(home.resolve(".ipfs").resolve("api"), "/ip4/10.0.0.7/tcp/5001", StandardCharsets.UTF_8);
            check(ChickPkgLauncherBridge.DEFAULT_ENDPOINT.equals(
                    ChickPkgLauncherBridge.resolveKuboTarget("", "", env::get, home).endpoint().toString()),
                    "Non-loopback api entries must fall back to the loopback default");

            // 127.0.0.1:<port> shorthand is accepted (matches the plugin) while non-loopback entries stay ignored.
            Files.writeString(ipfsPath.resolve("api"), "192.168.1.50:5001\n", StandardCharsets.UTF_8);
            Files.writeString(home.resolve(".ipfs").resolve("api"), "127.0.0.1:" + port + "\n", StandardCharsets.UTF_8);
            check(("http://127.0.0.1:" + port).equals(
                    ChickPkgLauncherBridge.resolveKuboTarget("", "", env::get, home).endpoint().toString()),
                    "127.0.0.1:<port> api shorthand must be accepted; non-loopback shorthand must be ignored");
            Files.writeString(home.resolve(".ipfs").resolve("api"), "10.0.0.7:5001", StandardCharsets.UTF_8);
            check(ChickPkgLauncherBridge.DEFAULT_ENDPOINT.equals(
                    ChickPkgLauncherBridge.resolveKuboTarget("", "", env::get, home).endpoint().toString()),
                    "Non-loopback host:port api entries must fall back to the loopback default");
        } finally {
            server.stop(0);
            deleteTree(ipfsPath);
            deleteTree(home);
        }
    }

    private static void testRemoteKuboRpcPolicy() throws Exception {
        Map<String, String> env = Map.of("T", "secret");
        Path home = Path.of("nonexistent-home");

        // gateway_fallback does not govern the RPC endpoint: explicit LAN RPC without a token is allowed.
        var lan = ChickPkgLauncherBridge.resolveKuboTarget("http://192.168.1.50:5001", "", env::get, home);
        check("192.168.1.50".equals(lan.endpoint().getHost()) && lan.token().isEmpty(),
                "Explicit non-loopback RPC without token must pass policy");
        var lanSettings = new ChickPkgLauncherBridge.Settings();
        lanSettings.rpcUrl = "http://192.168.1.50:5001";
        check("http://192.168.1.50:5001".equals(ChickPkgLauncherBridge.toWire(lanSettings).at("/kubo/rpc_url").asText()),
                "toWire must accept explicit LAN rpc_url");
        check(ChickPkgLauncherBridge.resolveKuboTarget("https://kubo.example.org", "T", env::get, home).token().equals("secret"),
                "Token over HTTPS to a remote node must be allowed");

        // Token over plain HTTP to a non-loopback node is refused (before any network I/O).
        boolean noPlainToken = false;
        try { ChickPkgLauncherBridge.checkKuboHealth("http://192.168.1.50:5001", "T", false, env::get, home); }
        catch (IOException expected) { noPlainToken = expected.getMessage().contains("plain HTTP"); }
        check(noPlainToken, "Token must not be sent over plain HTTP to a remote node");
        lanSettings.authTokenEnv = "T";
        boolean wirePlainToken = false;
        try { ChickPkgLauncherBridge.toWire(lanSettings); }
        catch (IOException expected) { wirePlainToken = expected.getMessage().contains("plain HTTP"); }
        check(wirePlainToken, "toWire must refuse auth_token_env with plain-HTTP non-loopback rpc_url");

        // Embedded credentials are rejected in both paths and never echoed.
        String withCreds = "http://user:pass@192.168.1.50:5001";
        boolean healthRejected = false;
        try { ChickPkgLauncherBridge.checkKuboHealth(withCreds, "", false, env::get, home); }
        catch (IOException expected) { healthRejected = !expected.getMessage().contains("pass"); }
        check(healthRejected, "checkKuboHealth must reject embedded credentials without echoing them");
        var credSettings = new ChickPkgLauncherBridge.Settings();
        credSettings.rpcUrl = withCreds;
        boolean wireRejected = false;
        try { ChickPkgLauncherBridge.toWire(credSettings); }
        catch (IOException expected) { wireRejected = !expected.getMessage().contains("pass"); }
        check(wireRejected, "toWire must reject embedded credentials without echoing them");

        for (String bad : new String[] { "ftp://127.0.0.1:5001", "http:///api", "not a url" }) {
            boolean rejected = false;
            try { ChickPkgLauncherBridge.resolveKuboTarget(bad, "", env::get, home); }
            catch (IOException expected) { rejected = true; }
            check(rejected, "Invalid rpc_url must be rejected: " + bad);
        }
    }

    private static void testUniqueSubscriptionIds() {
        var list = new ArrayList<ChickPkgLauncherBridge.SubscriptionItem>();
        String id1 = ChickPkgLauncherBridge.uniqueSubscriptionId("한국어팩", "cid1", list);
        list.add(new ChickPkgLauncherBridge.SubscriptionItem(id1, "한국어팩", "cid1"));
        String id2 = ChickPkgLauncherBridge.uniqueSubscriptionId("한국어팩", "cid1", list);
        check(!id1.equals(id2), "Duplicate subscription ID generated: " + id1);
    }

    private static void testPluginZipHostHandshake() throws Exception {
        String override = System.getenv("CHICKPKG_PLUGIN_ZIP");
        Path zip = (override != null && !override.isBlank() ? Path.of(override)
                : Path.of("plugins/chick-pkg/build/distributions/chick-pkg-0.1.0.zip")).toAbsolutePath().normalize();
        if (!Files.isRegularFile(zip)) {
            System.out.println("SKIP plugin handshake: " + zip + " not built");
            return;
        }
        Path tmp = Files.createTempDirectory("chickpkg-host-handshake-");
        try {
            Path gameRoot = Files.createDirectories(tmp.resolve("game"));
            Path dataDir = Files.createDirectories(tmp.resolve("data"));
            Path ipfsRoot = Files.createDirectories(gameRoot.resolve("ipfs"));
            try (InputStream fis = Files.newInputStream(zip);
                 ZipInputStream zis = new ZipInputStream(fis)) {
                ZipEntry e;
                while ((e = zis.getNextEntry()) != null) {
                    Path out = gameRoot.resolve(e.getName()).normalize();
                    if (!out.startsWith(gameRoot)) throw new AssertionError("Zip escape: " + e.getName());
                    if (e.isDirectory()) Files.createDirectories(out);
                    else {
                        Files.createDirectories(out.getParent());
                        Files.write(out, zis.readAllBytes());
                    }
                }
            }
            var entries = new ToolRegistry().discover(gameRoot);
            if (entries.size() != 1 || entries.get(0).tool() == null || !"chick-pkg".equals(entries.get(0).id())) {
                throw new AssertionError("ToolRegistry discovery failed: " + entries);
            }
            ToolRegistry.Tool tool = entries.get(0).tool();
            check(tool.gui().isEmpty(), "chick-pkg tool.json must omit gui");
            ToolSettings.check(tool, false, new String[] { ipfsRoot.toString() }, "fast");

            String statusJson = ChickPkgLauncherBridge.runPluginCli(tool, gameRoot, dataDir, "status", null);
            check(JSON.readTree(statusJson).path("ok").asBoolean(false), "Unexpected --cli status output: " + statusJson);

            String cfgJson;
            try {
                cfgJson = ChickPkgLauncherBridge.runPluginCli(tool, gameRoot, dataDir, "config-get", null);
            } catch (IOException ex) {
                if (ex.getMessage() != null && ex.getMessage().contains("Unknown --cli command")) {
                    System.out.println("SKIP config-get/config-set handshake: built plugin ZIP predates config-get (rebuild plugins/chick-pkg)");
                    return;
                }
                throw ex;
            }
            JsonNode cfg = JSON.readTree(cfgJson);
            check(cfg.path("ok").asBoolean(false) && cfg.at("/kubo/rpc_url").isTextual()
                    && cfg.at("/policy/seeding").isTextual() && cfg.path("subscriptions").isArray(),
                    "Unexpected --cli config-get output: " + cfgJson);
            check("none".equals(ChickPkgLauncherBridge.load(tool, gameRoot, dataDir).seeding), "Plugin default seeding must be 'none'");

            var s = ChickPkgLauncherBridge.load(tool, gameRoot, dataDir);
            s.authTokenEnv = "CHICK_PKG_KUBO_TOKEN";
            s.seeding = "installed_only";
            s.includeBga = false;
            s.subscriptions.add(new ChickPkgLauncherBridge.SubscriptionItem("pack1", "Pack One", "_dnslink.pack.example.org"));
            ChickPkgLauncherBridge.save(tool, gameRoot, dataDir, s);
            var r = ChickPkgLauncherBridge.load(tool, gameRoot, dataDir);
            check("CHICK_PKG_KUBO_TOKEN".equals(r.authTokenEnv) && "installed_only".equals(r.seeding) && !r.includeBga
                    && r.subscriptions.size() == 1 && "pack1".equals(r.subscriptions.get(0).id()),
                    "config-set/config-get round-trip mismatch");

            testPluginPublishingBridge(tool, gameRoot, dataDir, Files.createDirectories(tmp.resolve("pack")));
        } finally {
            deleteTree(tmp);
        }
    }

    /** Keys, package metadata and local scan through the real plugin CLI (no Kubo needed). */
    private static void testPluginPublishingBridge(ToolRegistry.Tool tool, Path gameRoot, Path dataDir, Path pack)
            throws Exception {
        try {
            check(ChickPkgLauncherBridge.listKeys(tool, gameRoot, dataDir).isEmpty(), "Fresh data dir must have no keys");
        } catch (IOException ex) {
            if (ex.getMessage() != null && ex.getMessage().contains("Unknown --cli command")) {
                System.out.println("SKIP publishing bridge: built plugin ZIP predates key-list (rebuild plugins/chick-pkg)");
                return;
            }
            throw ex;
        }
        var key = ChickPkgLauncherBridge.generateKey(tool, gameRoot, dataDir, "launcher-test", "package");
        check("launcher-test".equals(key.name()) && "package".equals(key.scope()) && !key.ipnsId().isEmpty(),
                "Unexpected key-gen result: " + key);
        check(key.toString().startsWith("launcher-test [package] ("), "KeyItem.toString: " + key);
        var keys = ChickPkgLauncherBridge.listKeys(tool, gameRoot, dataDir);
        check(keys.size() == 1 && keys.get(0).equals(key), "key-list must return the generated key: " + keys);

        Path song = Files.createDirectories(pack.resolve("song1"));
        Files.writeString(song.resolve("chart.bms"), "#TITLE Test\n#WAV01 a.wav\n", StandardCharsets.UTF_8);
        Files.write(song.resolve("a.wav"), new byte[] { 'R', 'I', 'F', 'F' });

        ChickPkgLauncherBridge.PackageMeta missing;
        try {
            missing = ChickPkgLauncherBridge.loadPackageMeta(tool, gameRoot, dataDir, pack);
        } catch (IOException ex) {
            if (ex.getMessage() != null && ex.getMessage().contains("Unknown --cli command")) {
                System.out.println("SKIP package metadata bridge: built plugin ZIP predates meta-get (rebuild plugins/chick-pkg)");
                return;
            }
            throw ex;
        }
        check(!missing.exists(), "meta-get on a folder without chick-pkg.toml must report exists=false");

        var meta = new ChickPkgLauncherBridge.PackageMeta(true, "launcher-pack", "Launcher Pack", "20250301-r1",
                List.of("Alice", "Bob"), "Test Event", true);
        ChickPkgLauncherBridge.savePackageMeta(tool, gameRoot, dataDir, pack, meta);
        check(Files.isRegularFile(pack.resolve("chick-pkg.toml")), "meta-save must write chick-pkg.toml");
        var loaded = ChickPkgLauncherBridge.loadPackageMeta(tool, gameRoot, dataDir, pack);
        check(loaded.exists() && "launcher-pack".equals(loaded.id()) && "Launcher Pack".equals(loaded.name())
                && "20250301-r1".equals(loaded.version()) && loaded.authors().equals(List.of("Alice", "Bob"))
                && "Test Event".equals(loaded.event()) && loaded.preserveStagefile(),
                "meta-save/meta-get round-trip mismatch: " + loaded);

        var scan = ChickPkgLauncherBridge.scanLocalPackage(tool, gameRoot, dataDir, pack);
        check("launcher-pack".equals(scan.id()) && "20250301-r1".equals(scan.version()), "scan-local metadata: " + scan);
        check(scan.songCount() == 1 && scan.chartCount() == 1 && scan.audioCount() == 1, "scan-local counts: " + scan);
        check(!scan.authoringState().isEmpty(), "scan-local must report authoring_state: " + scan);
    }

    private static void testResourceKeysPresent() {
        String[] required = {
                "CHICKPKG_SECTION", "CHICKPKG_ENDPOINT", "CHICKPKG_TOKEN_ENV", "CHICKPKG_CHECK_KUBO",
                "CHICKPKG_IPFS_ROOT",
                "CHICKPKG_SUBSCRIPTIONS", "CHICKPKG_NAME", "CHICKPKG_ADDRESS", "CHICKPKG_ADD",
                "CHICKPKG_REMOVE", "CHICKPKG_SYNC", "CHICKPKG_UNPIN", "CHICKPKG_POLICY", "CHICKPKG_INCLUDE_BGA",
                "CHICKPKG_PRESERVE_ORIG", "CHICKPKG_GATEWAY_FALLBACK", "CHICKPKG_SEEDING",
                "CHICKPKG_SEEDING_NONE", "CHICKPKG_SEEDING_INSTALLED_ONLY", "CHICKPKG_SEEDING_FULL_PACK",
                "CHICKPKG_PUBLISH_SECTION", "CHICKPKG_PUBLISH_DIR", "CHICKPKG_PUBLISH_BROWSE", "CHICKPKG_PUBLISH_SCAN",
                "CHICKPKG_META_ID", "CHICKPKG_META_NAME", "CHICKPKG_META_VERSION", "CHICKPKG_META_AUTHORS",
                "CHICKPKG_META_AUTHORS_HINT", "CHICKPKG_META_EVENT", "CHICKPKG_META_PRESERVE_STAGE",
                "CHICKPKG_META_SAVE", "CHICKPKG_META_SAVED", "CHICKPKG_KEY_LABEL", "CHICKPKG_KEY_NEW",
                "CHICKPKG_KEY_IMPORT", "CHICKPKG_KEY_DIALOG_TITLE", "CHICKPKG_KEY_NAME", "CHICKPKG_KEY_SCOPE",
                "CHICKPKG_KEY_CREATED", "CHICKPKG_KEY_IMPORTED", "CHICKPKG_PUBLISH_IPNS", "CHICKPKG_PUBLISH_BUTTON",
                "CHICKPKG_PUBLISH_CID", "CHICKPKG_PUBLISH_COPY", "CHICKPKG_PUBLISH_COPIED",
                "CHICKPKG_PUBLISH_SUBSCRIBE", "CHICKPKG_PUBLISH_NO_META", "CHICKPKG_PUBLISH_SCAN_RESULT",
                "CHICKPKG_PUBLISH_WARNINGS", "CHICKPKG_PUBLISH_DONE", "CHICKPKG_PUBLISH_IPNS_DONE"
        };
        for (Locale loc : new Locale[] { Locale.ROOT, Locale.JAPAN }) {
            ResourceBundle b = ResourceBundle.getBundle("resources.UIResources", loc);
            for (String k : required) {
                check(b.containsKey(k) && !b.getString(k).isBlank(), "Missing resource key " + k + " for locale " + loc);
            }
        }
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void deleteTree(Path root) throws IOException {
        try (var walk = Files.walk(root)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }
}
