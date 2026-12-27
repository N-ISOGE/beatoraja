package bms.player.beatoraja.launcher;

import bms.player.beatoraja.tool.ToolRegistry;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.UnaryOperator;

/**
 * Bridges the minimal embedded chick-pkg settings panel in ExternalToolsView with the plugin.
 * <p>
 * The host never parses TOML: when the plugin is installed, settings travel through
 * {@code chick-pkg --cli config-get} / {@code --cli config-set} (stdin) as JSON, and the plugin
 * owns {@code config.toml}. Without the plugin (isolated tests, missing install) the same JSON
 * wire object is kept in {@code launcher-config.json} under the data directory.
 * <pre>
 * {"ok":true,
 *  "kubo":{"rpc_url":..,"auth_token_env":..},
 *  "policy":{"gateway_fallback":..,"seeding":..,"include_bga":..,"preserve_orig":..,"ipfs_root":..},
 *  "subscriptions":[{"id":..,"name":..,"source":..,"enabled":..,"last_cid":..,"pinned_cid":..}]}
 * </pre>
 * Kubo tokens are never stored: only the environment variable name ({@code auth_token_env}) is.
 */
final class ChickPkgLauncherBridge {
    static final String PLUGIN_ID = "chick-pkg";
    static final String DEFAULT_ENDPOINT = "http://127.0.0.1:5001";
    static final String FALLBACK_FILE = "launcher-config.json";
    static final List<String> SEEDING_MODES = List.of("none", "installed_only", "full_pack");
    static final Duration CLI_DEFAULT_TIMEOUT = Duration.ofMinutes(5);
    static final Duration CLI_CONFIG_TIMEOUT = Duration.ofSeconds(30);

    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final ObjectMapper JSON_LINE = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    record SubscriptionItem(String id, String name, String source, boolean enabled, String lastCid, String pinnedCid) {
        SubscriptionItem(String id, String name, String source) {
            this(id, name, source, true, "", "");
        }

        @Override
        public String toString() {
            String cidPart = (lastCid == null || lastCid.isBlank()) ? "unsynced"
                    : (lastCid.length() > 14 ? lastCid.substring(0, 14) + "…" : lastCid);
            String pinPart = (pinnedCid != null && !pinnedCid.isBlank()) ? ", pinned" : "";
            String offPart = enabled ? "" : ", off";
            return name + " (" + source + ") [" + cidPart + pinPart + offPart + "]";
        }
    }

    static final class Settings {
        /**
         * Blank = discover the local (loopback) Kubo RPC from {@code $IPFS_PATH/api}, then {@code ~/.ipfs/api},
         * then {@link #DEFAULT_ENDPOINT}. Non-blank = explicit LAN/remote Kubo RPC (http/https, no credentials).
         */
        String rpcUrl = "";
        String authTokenEnv = "";
        boolean gatewayFallback = false;
        String seeding = "none";
        boolean includeBga = true;
        boolean preserveOrig = true;
        String ipfsRoot = "ipfs";
        final List<SubscriptionItem> subscriptions = new ArrayList<>();
    }

    private ChickPkgLauncherBridge() {}

    static Path defaultDataDir() {
        String env = System.getenv("CHICK_PKG_HOME");
        if (env != null && !env.isBlank()) return Path.of(env).toAbsolutePath().normalize();
        String prop = System.getProperty("chickpkg.home");
        if (prop != null && !prop.isBlank()) return Path.of(prop).toAbsolutePath().normalize();
        return Path.of(System.getProperty("user.home"), ".chick-pkg").toAbsolutePath().normalize();
    }

    // ---- settings load/save -------------------------------------------------------------

    /** Loads via {@code --cli config-get} when the plugin is installed, otherwise from the JSON fallback. */
    static Settings load(ToolRegistry.Tool tool, Path gameRoot, Path dataDir) throws IOException {
        if (tool == null) return load(dataDir);
        String out = runPluginCli(tool, gameRoot, dataDir, "config-get", List.of(), null, CLI_CONFIG_TIMEOUT);
        JsonNode root = JSON.readTree(out);
        if (!root.path("ok").asBoolean(false)) {
            throw new IOException("chick-pkg config-get failed: " + root.path("error").asText(out));
        }
        return fromWire(root);
    }

    /** Saves via {@code --cli config-set} (JSON on stdin) when installed, otherwise to the JSON fallback. */
    static void save(ToolRegistry.Tool tool, Path gameRoot, Path dataDir, Settings s) throws IOException {
        if (tool == null) {
            save(dataDir, s);
            return;
        }
        String payload = JSON_LINE.writeValueAsString(toWire(s));
        String out = runPluginCli(tool, gameRoot, dataDir, "config-set", List.of(), payload, CLI_CONFIG_TIMEOUT);
        JsonNode root = JSON.readTree(out);
        if (!root.path("ok").asBoolean(false)) {
            throw new IOException("chick-pkg config-set failed: " + root.path("error").asText(out));
        }
    }

    /** JSON fallback (no plugin). */
    static Settings load(Path dataDir) throws IOException {
        Path file = dataDir.resolve(FALLBACK_FILE);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return new Settings();
        return fromWire(JSON.readTree(Files.readString(file, StandardCharsets.UTF_8)));
    }

    /** JSON fallback (no plugin); keeps unknown top-level fields and writes atomically. */
    static void save(Path dataDir, Settings s) throws IOException {
        ObjectNode wire = toWire(s);
        Files.createDirectories(dataDir);
        Path file = dataDir.resolve(FALLBACK_FILE);
        ObjectNode root = JSON.createObjectNode();
        if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            JsonNode existing;
            try {
                existing = JSON.readTree(Files.readString(file, StandardCharsets.UTF_8));
            } catch (JsonProcessingException | CharacterCodingException e) {
                // Corrupt fallback file: overwrite it with a clean object instead of failing every save.
                existing = null;
            }
            if (existing != null && existing.isObject()) root = (ObjectNode) existing;
        }
        root.setAll(wire);
        Path tmp = dataDir.resolve(FALLBACK_FILE + ".tmp." + ProcessHandle.current().pid());
        Files.writeString(tmp, JSON.writeValueAsString(root) + "\n", StandardCharsets.UTF_8);
        try {
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static Settings fromWire(JsonNode root) {
        Settings s = new Settings();
        JsonNode kubo = root.path("kubo");
        s.rpcUrl = textOr(kubo, "rpc_url", "");
        s.authTokenEnv = textOr(kubo, "auth_token_env", "");
        JsonNode policy = root.path("policy");
        s.gatewayFallback = boolOr(policy, "gateway_fallback", false);
        s.seeding = normalizeSeeding(textOr(policy, "seeding", "none"));
        s.includeBga = boolOr(policy, "include_bga", true);
        s.preserveOrig = boolOr(policy, "preserve_orig", true);
        s.ipfsRoot = textOr(policy, "ipfs_root", "ipfs");
        JsonNode subs = root.path("subscriptions");
        if (subs.isArray()) {
            for (JsonNode n : subs) {
                String id = textOr(n, "id", "");
                String source = textOr(n, "source", "");
                if (id.isEmpty() || source.isEmpty()) continue;
                s.subscriptions.add(new SubscriptionItem(id, textOr(n, "name", id), source,
                        boolOr(n, "enabled", true), textOr(n, "last_cid", ""), textOr(n, "pinned_cid", "")));
            }
        }
        return s;
    }

    /**
     * Builds the wire object; rejects an auth_token_env that is not an environment variable name,
     * an invalid explicit rpc_url (non-http(s), no host, embedded credentials), and a token env
     * combined with a plain-HTTP non-loopback rpc_url.
     */
    static ObjectNode toWire(Settings s) throws IOException {
        String envName = s.authTokenEnv == null ? "" : s.authTokenEnv.trim();
        if (!envName.isEmpty() && !isValidEnvName(envName)) {
            throw new IOException("auth_token_env must be an environment variable name (e.g. CHICK_PKG_KUBO_TOKEN), not a token");
        }
        String rpcUrl = s.rpcUrl == null ? "" : s.rpcUrl.trim();
        if (!rpcUrl.isEmpty()) {
            URI endpoint = validateRpcUrl(rpcUrl);
            if (!envName.isEmpty()) requireHttpsForToken(endpoint);
        }
        ObjectNode root = JSON.createObjectNode();
        root.put("ok", true);
        ObjectNode kubo = root.putObject("kubo");
        kubo.put("rpc_url", rpcUrl);
        kubo.put("auth_token_env", envName);
        ObjectNode policy = root.putObject("policy");
        policy.put("gateway_fallback", s.gatewayFallback);
        policy.put("seeding", normalizeSeeding(s.seeding));
        policy.put("include_bga", s.includeBga);
        policy.put("preserve_orig", s.preserveOrig);
        policy.put("ipfs_root", s.ipfsRoot == null || s.ipfsRoot.isBlank() ? "ipfs" : s.ipfsRoot.trim());
        ArrayNode subs = root.putArray("subscriptions");
        for (SubscriptionItem item : s.subscriptions) {
            ObjectNode n = subs.addObject();
            n.put("id", item.id());
            n.put("name", item.name());
            n.put("source", item.source());
            n.put("enabled", item.enabled());
            n.put("last_cid", item.lastCid() == null ? "" : item.lastCid());
            n.put("pinned_cid", item.pinnedCid() == null ? "" : item.pinnedCid());
        }
        return root;
    }

    static String normalizeSeeding(String seeding) {
        String v = seeding == null ? "" : seeding.trim().toLowerCase(Locale.ROOT);
        return SEEDING_MODES.contains(v) ? v : "none";
    }

    static boolean isValidEnvName(String name) {
        return name != null && name.matches("[A-Za-z_][A-Za-z0-9_]{0,127}");
    }

    /** Generates a unique, collision-free subscription ID even for non-ASCII names. */
    static String uniqueSubscriptionId(String name, String source, Collection<SubscriptionItem> existing) {
        Set<String> used = new HashSet<>();
        for (SubscriptionItem item : existing) used.add(item.id().toLowerCase(Locale.ROOT));
        String slug = (name == null ? "" : name).toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9._-]+", "-")
                .replaceAll("^-+|-+$", "");
        if (slug.isEmpty()) {
            slug = "pack-" + Integer.toHexString(Objects.hash(name, source));
        }
        if (slug.length() > 40) slug = slug.substring(0, 40);
        if (!used.contains(slug)) return slug;
        for (int i = 2; i <= 9999; i++) {
            String cand = slug + "-" + i;
            if (!used.contains(cand)) return cand;
        }
        return slug + "-" + System.currentTimeMillis();
    }

    // ---- Kubo health ----------------------------------------------------------------------

    static boolean isLoopbackEndpoint(URI uri) {
        if (uri == null || uri.getHost() == null) return false;
        String host = uri.getHost();
        if (host.equalsIgnoreCase("localhost")) return true;
        String stripped = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        if (!stripped.matches("\\d{1,3}(\\.\\d{1,3}){3}") && !stripped.contains(":")) return false;
        try {
            return InetAddress.getByName(stripped).isLoopbackAddress();
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Validates an explicit Kubo RPC URL: http/https, non-blank host, no embedded credentials.
     * Error messages never echo the URL so credentials cannot leak into logs or dialogs.
     */
    static URI validateRpcUrl(String rpcUrl) throws IOException {
        URI endpoint;
        try {
            endpoint = new URI(rpcUrl.trim());
        } catch (URISyntaxException e) {
            throw new IOException("Invalid Kubo RPC URL");
        }
        String scheme = endpoint.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw new IOException("Kubo RPC URL must use http or https");
        }
        String authority = endpoint.getRawAuthority();
        if (endpoint.getRawUserInfo() != null || (authority != null && authority.contains("@"))) {
            throw new IOException("Kubo RPC URL must not embed credentials; use auth_token_env");
        }
        if (endpoint.getHost() == null || endpoint.getHost().isBlank()) {
            throw new IOException("Kubo RPC URL has no valid host");
        }
        return endpoint;
    }

    private static void requireHttpsForToken(URI endpoint) throws IOException {
        if (!isLoopbackEndpoint(endpoint) && !"https".equalsIgnoreCase(endpoint.getScheme())) {
            throw new IOException("Refusing to send Bearer token over plain HTTP to non-loopback endpoint "
                    + endpoint.getHost() + "; use https");
        }
    }

    /**
     * Blank rpc_url: loopback endpoint from {@code $IPFS_PATH/api}, then {@code <userHome>/.ipfs/api},
     * then {@link #DEFAULT_ENDPOINT}. Non-loopback entries in api files are ignored.
     */
    static URI discoverLoopbackEndpoint(UnaryOperator<String> env, Path userHome) {
        List<Path> apiFiles = new ArrayList<>();
        String ipfsPath = env.apply("IPFS_PATH");
        try {
            if (ipfsPath != null && !ipfsPath.isBlank()) apiFiles.add(Path.of(ipfsPath.trim()).resolve("api"));
            if (userHome != null) apiFiles.add(userHome.resolve(".ipfs").resolve("api"));
        } catch (InvalidPathException ignored) {
            // Unusable IPFS_PATH: fall through to the remaining candidates.
        }
        for (Path api : apiFiles) {
            URI u = readLoopbackApiFile(api);
            if (u != null) return u;
        }
        return URI.create(DEFAULT_ENDPOINT);
    }

    /**
     * Parses a Kubo api file multiaddr ({@code /ip4/127.0.0.1/tcp/5001}) or the {@code 127.0.0.1:<port>}
     * shorthand (as accepted by the plugin); returns null unless it is loopback.
     */
    private static URI readLoopbackApiFile(Path api) {
        try {
            if (!Files.isRegularFile(api) || Files.size(api) > 4096) return null;
            String line = Files.readString(api, StandardCharsets.UTF_8).trim();
            if (line.matches("127[.]0[.]0[.]1:[0-9]{1,5}")) {
                line = "/ip4/127.0.0.1/tcp/" + line.substring(line.indexOf(':') + 1);
            }
            String[] p = line.split("/");
            if (p.length < 5 || !p[0].isEmpty() || !"tcp".equals(p[3])) return null;
            String host = switch (p[1]) {
                case "ip4" -> p[2];
                case "ip6" -> "[" + p[2] + "]";
                case "dns", "dns4", "dns6" -> p[2];
                default -> null;
            };
            if (host == null || !p[4].matches("\\d{1,5}")) return null;
            int port = Integer.parseInt(p[4]);
            if (port < 1 || port > 65535) return null;
            URI u = new URI("http://" + host + ":" + port);
            return isLoopbackEndpoint(u) ? u : null;
        } catch (IOException | URISyntaxException | RuntimeException e) {
            return null;
        }
    }

    record KuboTarget(URI endpoint, String token) {}

    /**
     * Resolves the endpoint (explicit or loopback-discovered) and the token from the named environment
     * variable, applying the policy without any network I/O: explicit URLs are validated, and a token
     * is only allowed over HTTPS or to loopback.
     */
    static KuboTarget resolveKuboTarget(String rpcUrl, String authTokenEnv, UnaryOperator<String> env,
                                        Path userHome) throws IOException {
        String explicit = rpcUrl == null ? "" : rpcUrl.trim();
        URI endpoint = explicit.isEmpty() ? discoverLoopbackEndpoint(env, userHome) : validateRpcUrl(explicit);
        String envName = authTokenEnv == null ? "" : authTokenEnv.trim();
        String tok = "";
        if (!envName.isEmpty()) {
            if (!isValidEnvName(envName)) throw new IOException("auth_token_env is not a valid environment variable name");
            String v = env.apply(envName);
            if (v == null || v.isBlank()) throw new IOException("Environment variable " + envName + " is not set");
            tok = v.trim();
        }
        if (!tok.isEmpty()) requireHttpsForToken(endpoint);
        return new KuboTarget(endpoint, tok);
    }

    static String checkKuboHealth(String rpcUrl, String authTokenEnv, boolean gatewayFallback) throws IOException {
        return checkKuboHealth(rpcUrl, authTokenEnv, gatewayFallback, System::getenv);
    }

    static String checkKuboHealth(String rpcUrl, String authTokenEnv, boolean gatewayFallback,
                                  UnaryOperator<String> env) throws IOException {
        return checkKuboHealth(rpcUrl, authTokenEnv, gatewayFallback, env, Path.of(System.getProperty("user.home")));
    }

    /**
     * POST /api/v0/version then POST /api/v0/diag/healthy. The token is read from the named
     * environment variable at call time and never persisted. {@code gatewayFallback} only governs the
     * plugin's HTTP gateway fallback and does not restrict which Kubo RPC endpoint may be used.
     */
    static String checkKuboHealth(String rpcUrl, String authTokenEnv, boolean gatewayFallback,
                                  UnaryOperator<String> env, Path userHome) throws IOException {
        KuboTarget target = resolveKuboTarget(rpcUrl, authTokenEnv, env, userHome);
        URI endpoint = target.endpoint();
        String tok = target.token();
        HttpResponse<String> ver = postKubo(endpoint, "/api/v0/version", tok);
        if (ver.statusCode() != 200) throw new IOException("Kubo /api/v0/version HTTP " + ver.statusCode());
        String version = JSON.readTree(ver.body()).path("Version").asText("");
        if (version.isBlank()) throw new IOException("Unexpected /api/v0/version response");
        HttpResponse<String> healthy = postKubo(endpoint, "/api/v0/diag/healthy", tok);
        if (healthy.statusCode() != 200) throw new IOException("Kubo /api/v0/diag/healthy HTTP " + healthy.statusCode());
        return "Kubo " + version + " · healthy";
    }

    /**
     * Appends {@code apiPathAndQuery} to the endpoint while keeping any configured path prefix
     * (e.g. {@code https://host/ipfs-api} + {@code /api/v0/version} = {@code https://host/ipfs-api/api/v0/version}).
     * Raw components are reused so already-encoded paths and queries are not encoded twice.
     */
    static URI resolveApiUri(URI endpoint, String apiPathAndQuery) {
        String prefix = endpoint.getRawPath() == null ? "" : endpoint.getRawPath();
        while (prefix.endsWith("/")) prefix = prefix.substring(0, prefix.length() - 1);
        String suffix = apiPathAndQuery.startsWith("/") ? apiPathAndQuery : "/" + apiPathAndQuery;
        String suffixQuery = null;
        int q = suffix.indexOf('?');
        if (q >= 0) {
            suffixQuery = suffix.substring(q + 1);
            suffix = suffix.substring(0, q);
        }
        String baseQuery = endpoint.getRawQuery();
        String query = baseQuery == null || baseQuery.isEmpty() ? suffixQuery
                : (suffixQuery == null || suffixQuery.isEmpty() ? baseQuery : baseQuery + "&" + suffixQuery);
        StringBuilder sb = new StringBuilder()
                .append(endpoint.getScheme()).append("://").append(endpoint.getRawAuthority())
                .append(prefix).append(suffix);
        if (query != null && !query.isEmpty()) sb.append('?').append(query);
        return URI.create(sb.toString());
    }

    private static HttpResponse<String> postKubo(URI endpoint, String path, String tok) throws IOException {
        HttpRequest.Builder b = HttpRequest.newBuilder(resolveApiUri(endpoint, path))
                .timeout(Duration.ofSeconds(5))
                .POST(HttpRequest.BodyPublishers.noBody());
        if (!tok.isEmpty()) b.header("Authorization", "Bearer " + tok);
        try {
            return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted", e);
        }
    }

    // ---- plugin CLI -----------------------------------------------------------------------

    static String runPluginCli(ToolRegistry.Tool tool, Path gameRoot, Path dataDir, String cliAction, String targetId) throws IOException {
        return runPluginCli(tool, gameRoot, dataDir, cliAction, targetId, null, CLI_DEFAULT_TIMEOUT);
    }

    static String runPluginCli(
            ToolRegistry.Tool tool,
            Path gameRoot,
            Path dataDir,
            String cliAction,
            String targetId,
            String stdinJson,
            Duration timeout
    ) throws IOException {
        List<String> extra = targetId == null || targetId.isBlank() ? List.of() : List.of("--id", targetId);
        return runPluginCli(tool, gameRoot, dataDir, cliAction, extra, stdinJson, timeout);
    }

    /**
     * Invokes chick-pkg --cli with {@code extraArgs}, optionally writing {@code stdinJson}, draining
     * stdout and stderr concurrently with a bounded timeout.
     */
    static String runPluginCli(
            ToolRegistry.Tool tool,
            Path gameRoot,
            Path dataDir,
            String cliAction,
            List<String> extraArgs,
            String stdinJson,
            Duration timeout
    ) throws IOException {
        if (tool == null) throw new IOException("chick-pkg plugin is not installed under tools/chick-pkg/");
        List<String> baseCmd = new ArrayList<>(tool.command());
        baseCmd.remove("--stdio");
        baseCmd.add("--cli");
        baseCmd.add(cliAction);
        baseCmd.add("--data-dir");
        baseCmd.add(dataDir.toAbsolutePath().normalize().toString());
        baseCmd.add("--game-dir");
        baseCmd.add(gameRoot.toAbsolutePath().normalize().toString());
        if (extraArgs != null) baseCmd.addAll(extraArgs);
        ProcessBuilder pb = new ProcessBuilder(baseCmd);
        pb.directory(tool.directory().toFile());
        pb.redirectErrorStream(false);
        Process p = pb.start();

        // One deadline bounds the wait, the stdin write and the stdout/stderr drains together, so a child
        // that never reads stdin (payload larger than the pipe buffer) cannot block past the timeout.
        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        byte[] stdinBytes = stdinJson == null ? null : stdinJson.getBytes(StandardCharsets.UTF_8);
        ExecutorService ioPool = Executors.newFixedThreadPool(3, r -> {
            Thread t = new Thread(r, "chickpkg-cli-io");
            t.setDaemon(true);
            return t;
        });
        List<Future<?>> futures = new ArrayList<>(3);
        try {
            Future<String> outFut = ioPool.submit(() -> new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim());
            futures.add(outFut);
            Future<String> errFut = ioPool.submit(() -> new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8).trim());
            futures.add(errFut);
            Future<Void> inFut = ioPool.submit(() -> {
                try (OutputStream in = p.getOutputStream()) {
                    if (stdinBytes != null) {
                        in.write(stdinBytes);
                        in.flush();
                    }
                } catch (IOException ignored) {
                    // The process may exit or close stdin early; its exit status reports the failure.
                }
                return null;
            });
            futures.add(inFut);
            if (!p.waitFor(remainingNanos(deadlineNanos), TimeUnit.NANOSECONDS)) throw new TimeoutException();
            int exit = p.exitValue();
            inFut.get(remainingNanos(deadlineNanos), TimeUnit.NANOSECONDS);
            String stdout = outFut.get(remainingNanos(deadlineNanos), TimeUnit.NANOSECONDS);
            String stderr = errFut.get(remainingNanos(deadlineNanos), TimeUnit.NANOSECONDS);
            if (exit != 0) {
                String detail = stdout.isBlank() ? stderr : stdout;
                throw new IOException("chick-pkg " + cliAction + " failed (" + exit + "): " + detail);
            }
            return stdout;
        } catch (TimeoutException e) {
            destroyProcessTree(p);
            throw new IOException("chick-pkg " + cliAction + " timed out after " + timeout.toMillis() + "ms");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            destroyProcessTree(p);
            throw new IOException("Interrupted waiting for chick-pkg CLI", e);
        } catch (ExecutionException e) {
            destroyProcessTree(p);
            throw new IOException("Failed reading chick-pkg CLI output: " + e.getMessage(), e);
        } finally {
            for (Future<?> f : futures) f.cancel(true);
            ioPool.shutdownNow();
        }
    }

    private static long remainingNanos(long deadlineNanos) {
        return Math.max(0L, deadlineNanos - System.nanoTime());
    }

    /** Kills descendants first (they are re-parented once the parent dies), then the process itself. */
    private static void destroyProcessTree(Process p) {
        p.descendants().forEach(ProcessHandle::destroyForcibly);
        p.destroyForcibly();
    }

    // ---- publishing (keys, package metadata, scan, publish) --------------------------------

    /** Upload of a large package to Kubo may take minutes; metadata/key/scan commands use {@link #CLI_CONFIG_TIMEOUT}. */
    static final Duration CLI_PUBLISH_TIMEOUT = Duration.ofMinutes(10);

    record KeyItem(String name, String scope, String ipnsId) {
        @Override
        public String toString() {
            String id = ipnsId == null ? "" : ipnsId;
            String shortIpns = id.length() > 12 ? id.substring(0, 12) + "…" : id;
            return name + " [" + scope + "] (" + shortIpns + ")";
        }
    }

    record PackageMeta(boolean exists, String id, String name, String version, List<String> authors,
                       String event, boolean preserveStagefile) {}

    record ScanSummary(String id, String name, String version, int songCount, int chartCount, int audioCount,
                       int bgaCount, int otherCount, int ignoredCount, String authoringState, List<String> warnings) {}

    record PublishResult(String id, String name, String version, String cid, String ipnsId, boolean ipnsPublished,
                         int fileCount, long totalBytes, String keyName) {}

    static List<KeyItem> listKeys(ToolRegistry.Tool tool, Path gameRoot, Path dataDir) throws IOException {
        JsonNode root = cliJson(tool, gameRoot, dataDir, "key-list", List.of(), null, CLI_CONFIG_TIMEOUT);
        List<KeyItem> keys = new ArrayList<>();
        for (JsonNode k : root.path("keys")) {
            KeyItem item = keyFromJson(k);
            if (!item.name().isEmpty()) keys.add(item);
        }
        return keys;
    }

    static KeyItem generateKey(ToolRegistry.Tool tool, Path gameRoot, Path dataDir, String name, String scope)
            throws IOException {
        return keyFromJson(cliJson(tool, gameRoot, dataDir, "key-gen",
                List.of("--name", name, "--scope", scope), null, CLI_CONFIG_TIMEOUT));
    }

    static KeyItem importKeyToKubo(ToolRegistry.Tool tool, Path gameRoot, Path dataDir, String name) throws IOException {
        return keyFromJson(cliJson(tool, gameRoot, dataDir, "key-import-kubo",
                List.of("--name", name), null, CLI_CONFIG_TIMEOUT));
    }

    static PackageMeta loadPackageMeta(ToolRegistry.Tool tool, Path gameRoot, Path dataDir, Path packageDir)
            throws IOException {
        JsonNode root = cliJson(tool, gameRoot, dataDir, "meta-get", dirArgs(packageDir), null, CLI_CONFIG_TIMEOUT);
        List<String> authors = new ArrayList<>();
        for (JsonNode a : root.path("authors")) {
            if (a.isTextual() && !a.asText().isBlank()) authors.add(a.asText().trim());
        }
        return new PackageMeta(boolOr(root, "exists", false), textOr(root, "id", ""), textOr(root, "name", ""),
                textOr(root, "version", ""), List.copyOf(authors), textOr(root, "event", ""),
                boolOr(root, "preserve_stagefile", false));
    }

    /** Writes chick-pkg.toml through the plugin; returns the written path reported by the plugin. */
    static String savePackageMeta(ToolRegistry.Tool tool, Path gameRoot, Path dataDir, Path packageDir, PackageMeta meta)
            throws IOException {
        ObjectNode payload = JSON_LINE.createObjectNode();
        payload.put("id", nullToEmpty(meta.id()));
        payload.put("name", nullToEmpty(meta.name()));
        payload.put("version", nullToEmpty(meta.version()));
        ArrayNode authors = payload.putArray("authors");
        if (meta.authors() != null) meta.authors().forEach(authors::add);
        payload.put("event", nullToEmpty(meta.event()));
        payload.put("preserve_stagefile", meta.preserveStagefile());
        JsonNode root = cliJson(tool, gameRoot, dataDir, "meta-save", dirArgs(packageDir),
                JSON_LINE.writeValueAsString(payload), CLI_CONFIG_TIMEOUT);
        return textOr(root, "path", "");
    }

    static ScanSummary scanLocalPackage(ToolRegistry.Tool tool, Path gameRoot, Path dataDir, Path packageDir)
            throws IOException {
        JsonNode root = cliJson(tool, gameRoot, dataDir, "scan-local", dirArgs(packageDir), null, CLI_CONFIG_TIMEOUT);
        int chart = 0, audio = 0, bga = 0, other = 0;
        for (JsonNode f : root.path("files")) {
            switch (f.path("category").asText("")) {
                case "chart" -> chart++;
                case "audio" -> audio++;
                case "bga" -> bga++;
                default -> other++;
            }
        }
        List<String> warnings = new ArrayList<>();
        for (JsonNode w : root.path("warnings")) warnings.add(w.isTextual() ? w.asText() : w.toString());
        return new ScanSummary(textOr(root, "id", ""), textOr(root, "name", ""), textOr(root, "version", ""),
                root.path("song_dirs").size(), chart, audio, bga, other, root.path("ignored_count").asInt(0),
                textOr(root, "authoring_state", ""), List.copyOf(warnings));
    }

    static PublishResult publishPackage(ToolRegistry.Tool tool, Path gameRoot, Path dataDir, Path packageDir,
                                        String keyName, boolean publishIpns) throws IOException {
        List<String> args = new ArrayList<>(dirArgs(packageDir));
        args.add("--key");
        args.add(keyName);
        if (publishIpns) args.add("--ipns");
        JsonNode root = cliJson(tool, gameRoot, dataDir, "publish", args, null, CLI_PUBLISH_TIMEOUT);
        String cid = textOr(root, "cid", "");
        if (cid.isEmpty()) throw new IOException("chick-pkg publish returned no CID");
        return new PublishResult(textOr(root, "id", ""), textOr(root, "name", ""), textOr(root, "version", ""),
                cid, textOr(root, "ipnsId", ""), boolOr(root, "ipnsPublished", false),
                root.path("fileCount").asInt(0), root.path("totalBytes").asLong(0L), textOr(root, "keyName", keyName));
    }

    private static List<String> dirArgs(Path packageDir) {
        return List.of("--dir", packageDir.toAbsolutePath().normalize().toString());
    }

    /** Runs a --cli action and returns its JSON object, failing unless {@code "ok":true}. */
    private static JsonNode cliJson(ToolRegistry.Tool tool, Path gameRoot, Path dataDir, String action,
                                    List<String> args, String stdinJson, Duration timeout) throws IOException {
        String out = runPluginCli(tool, gameRoot, dataDir, action, args, stdinJson, timeout);
        JsonNode root = JSON.readTree(out);
        if (!root.path("ok").asBoolean(false)) {
            throw new IOException("chick-pkg " + action + " failed: " + root.path("error").asText(out));
        }
        return root;
    }

    private static KeyItem keyFromJson(JsonNode k) {
        return new KeyItem(textOr(k, "name", ""), textOr(k, "key_scope", ""), textOr(k, "ipns_id", ""));
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s.trim();
    }

    private static String textOr(JsonNode node, String key, String fallback) {
        JsonNode v = node.path(key);
        if (!v.isTextual() || v.asText().isBlank()) return fallback;
        return v.asText().trim();
    }

    private static boolean boolOr(JsonNode node, String key, boolean fallback) {
        JsonNode v = node.path(key);
        return v.isBoolean() ? v.asBoolean() : fallback;
    }
}
