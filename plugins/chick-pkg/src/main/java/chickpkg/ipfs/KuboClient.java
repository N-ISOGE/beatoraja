package chickpkg.ipfs;

import chickpkg.json.MiniJson;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.FilterInputStream;
import java.io.UncheckedIOException;
import java.util.function.BiConsumer;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Thin Java 17 Kubo HTTP RPC v0 client (POST /api/v0/*):
 * - Single shared process-wide HttpClient (avoids JDK 17 HttpClient leak)
 * - Watchdog-guarded streaming for both success and error response bodies
 * - Loopback enforcement for localNodeOnly policy and safe Bearer token handling
 * - POST-only endpoints, ls?size=false, safe pin/update with pin/ls pre-check fallback
 */
public final class KuboClient implements AutoCloseable {
    private static final HttpClient SHARED_HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private static final Pattern CID_PATTERN = Pattern.compile("Qm[1-9A-HJ-NP-Za-km-z]{44}|b[a-z2-7]{50,100}");
    private static final Pattern IPFS_PATH = Pattern.compile("(?:^|/)ipfs/([^/?#]+)");
    private static final Pattern IPNS_PATH = Pattern.compile("(?:^|/)ipns/([^/?#]+)");
    private static final Pattern MULTIADDR =
            Pattern.compile("/(ip4|ip6|dns4|dns6|dns)/([^/]+)/tcp/(\\d{1,5})(?:/http)?/?");

    public static final Duration DEFAULT_CONTROL_TIMEOUT = Duration.ofSeconds(10);
    public static final Duration DEFAULT_RESOLVE_TIMEOUT = Duration.ofSeconds(30);
    public static final Duration DEFAULT_PUBLISH_TIMEOUT = Duration.ofMinutes(5);
    public static final Duration DEFAULT_STREAM_IDLE_TIMEOUT = Duration.ofSeconds(30);
    public static final long MAX_MANIFEST_BYTES = 16L * 1024 * 1024;

    public record VersionInfo(String version, String commit, URI endpoint) {}

    public record LsLink(String name, String hash, int type, long size) {
        /** Kubo UnixFS ls type: 1 = Directory, 2 = File, 0 = Unspecified */
        public boolean isDirectory() { return type == 1; }
        public boolean isFile() { return type == 2; }
        public boolean isUnknownType() { return type == 0; }
    }

    public record CatResult(long bytes, String sha256) {}

    public record ParsedAddress(String kind, String target) {}

    @FunctionalInterface
    public interface ProgressCallback {
        void onBytes(long bytesWritten);
    }

    /** Thread-safe cancellation token with race-free listener registration. */
    public static final class CancellationToken {
        private boolean cancelled = false;
        private final List<Runnable> listeners = new ArrayList<>();

        public synchronized boolean isCancelled() { return cancelled; }

        public void cancel() {
            List<Runnable> snapshot;
            synchronized (this) {
                if (cancelled) return;
                cancelled = true;
                snapshot = new ArrayList<>(listeners);
                listeners.clear();
            }
            for (Runnable r : snapshot) {
                try { r.run(); } catch (Throwable ignored) {}
            }
        }

        public AutoCloseable onCancel(Runnable r) {
            boolean alreadyCancelled;
            synchronized (this) {
                alreadyCancelled = cancelled;
                if (!alreadyCancelled) listeners.add(r);
            }
            if (alreadyCancelled) {
                try { r.run(); } catch (Throwable ignored) {}
                return () -> {};
            }
            return () -> {
                synchronized (this) {
                    listeners.remove(r);
                }
            };
        }

        public void throwIfCancelled() throws CancelledException {
            if (isCancelled()) throw new CancelledException();
        }
    }

    private final URI endpoint;
    private final String bearerToken;
    private final HttpClient http;
    private final ScheduledExecutorService watchdog;
    private final Duration controlTimeout;
    private final Duration streamIdleTimeout;

    public KuboClient(URI endpoint, String bearerToken) {
        this(endpoint, bearerToken, false, DEFAULT_CONTROL_TIMEOUT, DEFAULT_STREAM_IDLE_TIMEOUT);
    }

    public KuboClient(URI endpoint, String bearerToken, Duration controlTimeout, Duration streamIdleTimeout) {
        this(endpoint, bearerToken, false, controlTimeout, streamIdleTimeout);
    }

    public static void validateEndpoint(URI endpoint) {
        if (endpoint == null) throw new IllegalArgumentException("Kubo endpoint is null");
        if (endpoint.getUserInfo() != null) throw new IllegalArgumentException("Kubo endpoint must not contain credentials");
        if (endpoint.getHost() == null || endpoint.getHost().isBlank())
            throw new IllegalArgumentException("Kubo endpoint requires a host");
        String scheme = endpoint.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException("Kubo endpoint requires HTTP or HTTPS");
        }
    }

    public KuboClient(URI endpoint, String bearerToken, boolean enforceLoopback, Duration controlTimeout, Duration streamIdleTimeout) {
        validateEndpoint(endpoint);
        String scheme = endpoint.getScheme();
        boolean loopback = isLoopbackUri(endpoint);
        if (enforceLoopback && !loopback) {
            throw new IllegalArgumentException("Non-loopback Kubo endpoint rejected while localNodeOnly=true: " + endpoint);
        }
        String tok = bearerToken == null ? "" : bearerToken.trim();
        if (!tok.isEmpty() && !loopback && !"https".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException("Refusing to send Bearer token over plain HTTP to non-loopback endpoint: " + endpoint);
        }
        this.endpoint = endpoint;
        this.bearerToken = tok;
        this.controlTimeout = controlTimeout;
        this.streamIdleTimeout = streamIdleTimeout;
        this.http = SHARED_HTTP;
        this.watchdog = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "chickpkg-kubo-watchdog");
            t.setDaemon(true);
            return t;
        });
    }

    public URI endpoint() { return endpoint; }

    public static boolean isLoopbackUri(URI uri) {
        if (uri == null) return false;
        String host = uri.getHost();
        if (host == null || host.isBlank()) return false;
        if (host.equalsIgnoreCase("localhost")) return true;
        String stripped = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        if (stripped.matches("\\d{1,3}(\\.\\d{1,3}){3}") || stripped.contains(":")) {
            return isLoopbackLiteral(stripped);
        }
        return false;
    }

    public static boolean isValidCid(String s) {
        return s != null && CID_PATTERN.matcher(s).matches();
    }

    public static ParsedAddress parseAddress(String raw) throws IOException {
        if (raw == null || raw.isBlank()) throw new IOException("Empty IPFS address");
        String s = raw.trim();
        if (s.regionMatches(true, 0, "ipfs://", 0, 7)) {
            String cid = stripSuffix(s.substring(7));
            if (isValidCid(cid)) return new ParsedAddress("cid", cid);
            throw new IOException("Invalid ipfs:// CID: " + raw);
        }
        if (s.regionMatches(true, 0, "ipns://", 0, 7)) {
            return classifyIpnsTarget(stripSuffix(s.substring(7)));
        }
        Matcher mIpfs = IPFS_PATH.matcher(s);
        if (mIpfs.find()) {
            String cid = mIpfs.group(1);
            if (isValidCid(cid)) return new ParsedAddress("cid", cid);
            throw new IOException("Invalid /ipfs/ CID: " + raw);
        }
        Matcher mIpns = IPNS_PATH.matcher(s);
        if (mIpns.find()) {
            return classifyIpnsTarget(mIpns.group(1));
        }
        if (isValidCid(s)) {
            return new ParsedAddress("cid", s);
        }
        if (s.startsWith("_dnslink.")) {
            return classifyIpnsTarget(s.substring("_dnslink.".length()));
        }
        if (s.contains(".") && !s.contains("/") && !s.contains(" ") && !s.contains("://")) {
            return classifyIpnsTarget(s);
        }
        if (s.startsWith("k51") || s.startsWith("k2k4")) {
            return new ParsedAddress("ipns", s);
        }
        throw new IOException("Unrecognized CID / IPNS / DNSLink address: " + raw);
    }

    private static ParsedAddress classifyIpnsTarget(String target) throws IOException {
        if (target == null || target.isBlank() || target.contains("..") || target.indexOf('\0') >= 0) {
            throw new IOException("Invalid IPNS/DNSLink target: " + target);
        }
        if (target.contains(".") && !target.startsWith("k51") && !target.startsWith("k2k4")) {
            return new ParsedAddress("dnslink", target);
        }
        return new ParsedAddress("ipns", target);
    }

    private static String stripSuffix(String s) {
        int end = s.length();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                end = i;
                break;
            }
        }
        return s.substring(0, end);
    }

    public static List<URI> discoverLoopbackEndpoints(String ipfsPathEnv, String userHome) {
        List<URI> result = new ArrayList<>();
        if (ipfsPathEnv != null && !ipfsPathEnv.isBlank()) {
            addApiFile(result, Path.of(ipfsPathEnv, "api"));
        }
        if (userHome != null && !userHome.isBlank()) {
            addApiFile(result, Path.of(userHome, ".ipfs", "api"));
        }
        if (result.isEmpty()) addApiFile(result, Path.of("/api"));
        URI fallback = URI.create("http://127.0.0.1:5001");
        if (!result.contains(fallback)) result.add(fallback);
        return List.copyOf(result);
    }

    private static void addApiFile(List<URI> result, Path file) {
        try {
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                String raw = Files.readString(file, StandardCharsets.UTF_8).trim();
                if (raw.matches("127[.]0[.]0[.]1:[0-9]{1,5}"))
                    raw = "/ip4/127.0.0.1/tcp/" + raw.substring(raw.indexOf(':') + 1);
                URI uri = apiFromMultiaddr(raw);
                if (uri != null && !result.contains(uri)) result.add(uri);
            }
        } catch (IOException ignored) {}
    }

    public static URI apiFromMultiaddr(String multiaddr) {
        Matcher m = MULTIADDR.matcher(multiaddr == null ? "" : multiaddr);
        if (!m.matches()) return null;
        String proto = m.group(1);
        String host = m.group(2);
        int port = Integer.parseInt(m.group(3));
        if (port < 1 || port > 65535) return null;
        boolean loopback;
        if (proto.startsWith("dns")) {
            loopback = host.equalsIgnoreCase("localhost");
        } else if (proto.equals("ip4")) {
            loopback = host.matches("\\d{1,3}(\\.\\d{1,3}){3}") && isLoopbackLiteral(host);
        } else {
            loopback = host.contains(":") && isLoopbackLiteral(host);
        }
        if (!loopback) return null;
        return URI.create("http://" + (host.contains(":") ? "[" + host + "]" : host) + ":" + port);
    }

    private static boolean isLoopbackLiteral(String host) {
        try {
            return InetAddress.getByName(host).isLoopbackAddress();
        } catch (IOException e) {
            return false;
        }
    }

    public VersionInfo version() throws IOException {
        Map<String, Object> obj = postJson("/api/v0/version", controlTimeout);
        String ver = MiniJson.asString(obj, "Version");
        String commit = MiniJson.asString(obj, "Commit");
        if (ver == null || ver.isBlank()) throw new IOException("Missing Version in /api/v0/version response");
        return new VersionInfo(ver, commit == null ? "" : commit, endpoint);
    }

    public enum NodeState { ONLINE, DEGRADED, OFFLINE }

    public Map<String, Object> healthCheck() throws IOException {
        String version = "";
        NodeState state;
        try {
            version = version().version();
            state = diagnosticHealthy() ? NodeState.ONLINE : NodeState.DEGRADED;
        } catch (IOException | IllegalArgumentException e) {
            if (Thread.currentThread().isInterrupted()) throw new IOException(e);
            state = e instanceof KuboHttpException || e instanceof IllegalArgumentException
                    ? NodeState.DEGRADED : NodeState.OFFLINE;
        }
        return Map.of("healthy", state == NodeState.ONLINE, "version", version,
                "endpoint", endpoint.toString(), "nodeState", state.name());
    }

    private boolean diagnosticHealthy() throws IOException {
        var response = sendRaw(buildPost("/api/v0/diag/healthy", controlTimeout));
        String body = response.body().trim();
        boolean healthy = response.statusCode() == 200 && !body.equalsIgnoreCase("false");
        if (healthy && body.startsWith("{")) {
            var status = MiniJson.parseObject(body);
            healthy = !Boolean.FALSE.equals(status.get("Healthy")) && !Boolean.FALSE.equals(status.get("healthy"));
        }
        return healthy;
    }

    public String keyImportPkcs8Pem(String keyName, String pemText) throws IOException {
        URI ep = Objects.requireNonNull(this.endpoint, "endpoint");
        if (!isLoopbackUri(ep) && (!"https".equalsIgnoreCase(ep.getScheme()) || bearerToken.isEmpty()))
            throw new IOException("Refusing private-key import over non-loopback endpoint without authenticated HTTPS: " + ep);
        String boundary = "chickpkg-" + UUID.randomUUID();
        String body = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"key.pem\"\r\n"
                + "Content-Type: application/octet-stream\r\n\r\n" + pemText + "\r\n--" + boundary + "--\r\n";
        var base = buildPost("/api/v0/key/import?arg=" + enc(keyName) + "&format=pem-pkcs8-cleartext", controlTimeout);
        var request = HttpRequest.newBuilder(base, (k, v) -> true)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        var response = sendRaw(request);
        // Never surface a server response that could echo private material.
        if (response.statusCode() != 200) throw new IOException("Key import HTTP " + response.statusCode());
        try {
            String id = MiniJson.asString(MiniJson.parseObject(response.body()), "Id");
            if (id != null && !id.isBlank()) return id;
        } catch (IllegalArgumentException ignored) {}
        throw new IOException("Invalid key import response");
    }

    public String addDirectory(Path rootDir, List<String> relativePaths, boolean pin,
            CancellationToken cancel, BiConsumer<Integer, String> progress) throws IOException {
        CancellationToken token = cancel == null ? new CancellationToken() : cancel;
        String boundary = "chickpkg-" + UUID.randomUUID();
        List<HttpRequest.BodyPublisher> parts = new ArrayList<>();
        for (String relative : relativePaths) {
            token.throwIfCancelled();
            String path = PathSafety.normalizeRelativePath(relative);
            Path file = PathSafety.resolveContained(rootDir, path);
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Expected a regular file: " + path);
            String encoded = enc(path).replace("%2F", "/").replace("+", "%20")
                    .replace("*", "%2A").replace("%7E", "~");
            parts.add(HttpRequest.BodyPublishers.ofString("--" + boundary
                    + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + encoded
                    + "\"\r\nContent-Type: application/octet-stream\r\n\r\n"));
            // concat subscribes sequentially, so only one file is open at a time.
            parts.add(HttpRequest.BodyPublishers.ofInputStream(() -> {
                try {
                    token.throwIfCancelled();
                    Path current = PathSafety.resolveContained(rootDir, path);
                    return new FilterInputStream(Files.newInputStream(current, LinkOption.NOFOLLOW_LINKS)) {
                        @Override public int read(byte[] bytes, int off, int len) throws IOException {
                            token.throwIfCancelled();
                            return super.read(bytes, off, len);
                        }
                    };
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }));
            parts.add(HttpRequest.BodyPublishers.ofString("\r\n"));
        }
        parts.add(HttpRequest.BodyPublishers.ofString("--" + boundary + "--\r\n"));
        // Kubo can wait for the entire upload before returning response headers.
        Duration timeout = Duration.ofHours(24);
        var base = buildPost("/api/v0/add?wrap-with-directory=true&cid-version=1&raw-leaves=true"
                + "&chunker=size-1048576&pin=" + pin, timeout);
        var request = HttpRequest.newBuilder(base, (k, v) -> true)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.concat(parts.toArray(HttpRequest.BodyPublisher[]::new))).build();
        var response = sendStream(request, token, timeout);
        try (InputStream body = response.body()) {
            checkStreamErrorHeaders(response);
            AddResponse lines = new AddResponse(progress);
            streamWithWatchdog(body, token, lines::accept);
            lines.finishLine();
            token.throwIfCancelled();
            if (lines.root == null || lines.root.isBlank()) throw new IOException("Missing Kubo root CID");
            return lines.root;
        }
    }

    private static final class AddResponse {
        private final ByteArrayOutputStream line = new ByteArrayOutputStream();
        private final BiConsumer<Integer, String> progress;
        private int index;
        private String root;

        AddResponse(BiConsumer<Integer, String> progress) { this.progress = progress; }

        void accept(byte[] bytes, int length) throws IOException {
            for (int i = 0; i < length; i++) {
                if (bytes[i] == '\n') finishLine();
                else if (line.size() >= 1024 * 1024) throw new IOException("Oversized Kubo add response line");
                else line.write(bytes[i]);
            }
        }

        void finishLine() throws IOException {
            String json = line.toString(StandardCharsets.UTF_8);
            line.reset();
            if (json.isBlank()) return;
            try {
                var entry = MiniJson.parseObject(json);
                String name = MiniJson.asString(entry, "Name");
                if (name == null) throw new IOException("Missing Kubo add entry name");
                if (name.isEmpty()) root = MiniJson.asString(entry, "Hash");
                if (progress != null) progress.accept(++index, name);
            } catch (IllegalArgumentException e) {
                throw new IOException("Invalid Kubo add response", e);
            }
        }
    }

    public String namePublish(String cid, String keyName, String lifetime) throws IOException {
        var result = postJson("/api/v0/name/publish?arg=" + enc("/ipfs/" + cid)
                + "&key=" + enc(keyName) + "&lifetime=" + enc(lifetime), DEFAULT_PUBLISH_TIMEOUT);
        String name = MiniJson.asString(result, "Name");
        if (name == null || name.isBlank()) throw new IOException("Missing published IPNS name");
        return name;
    }

    /**
     * Exposes a pinned root CID under Kubo MFS (e.g. {@code /chick-pkg/<name>}) so it appears immediately
     * in IPFS Desktop's Files tab without duplicating any stored blocks.
     */
    public String mfsLink(String mfsDir, String entryName, String cid) throws IOException {
        if (!isValidCid(cid)) throw new IOException("Invalid CID for MFS link: " + cid);
        String safeEntry = PathSafety.validatePackageName(entryName);
        String dir = mfsDir == null || mfsDir.isBlank() ? "/chick-pkg" : mfsDir.trim();
        if (!dir.startsWith("/")) dir = "/" + dir;
        while (dir.length() > 1 && dir.endsWith("/")) dir = dir.substring(0, dir.length() - 1);
        String target = "/".equals(dir) ? "/" + safeEntry : dir + "/" + safeEntry;

        var mkdir = sendRaw(buildPost("/api/v0/files/mkdir?arg=" + enc(dir) + "&parents=true", controlTimeout));
        if (mkdir.statusCode() != 200) {
            throw new IOException("Kubo files/mkdir failed: HTTP " + mkdir.statusCode() + " " + truncate(mkdir.body()));
        }
        var rm = sendRaw(buildPost("/api/v0/files/rm?arg=" + enc(target) + "&recursive=true", controlTimeout));
        String rmMsg = rm.body() == null ? "" : rm.body().toLowerCase(Locale.ROOT);
        if (rm.statusCode() != 200 && rm.statusCode() != 404
                && !(rm.statusCode() == 500 && (rmMsg.contains("does not exist") || rmMsg.contains("not found")))) {
            throw new IOException("Kubo files/rm failed: HTTP " + rm.statusCode() + " " + truncate(rm.body()));
        }
        var cp = sendRaw(buildPost("/api/v0/files/cp?arg=" + enc("/ipfs/" + cid) + "&arg=" + enc(target), controlTimeout));
        if (cp.statusCode() != 200) {
            throw new IOException("Kubo files/cp failed: HTTP " + cp.statusCode() + " " + truncate(cp.body()));
        }
        return target;
    }

    public void keyRemove(String keyName) throws IOException {
        var res = sendRaw(buildPost("/api/v0/key/rm?arg=" + enc(keyName), controlTimeout));
        String msg = res.body().toLowerCase(Locale.ROOT);
        if (res.statusCode() == 200 || res.statusCode() == 404 || (res.statusCode() == 500
                && (msg.contains("not found") || msg.contains("not exist") || msg.contains("not-exist")
                    || msg.contains("no key named") || msg.contains("no such key")))) return;
        throw new IOException("Key removal HTTP " + res.statusCode());
    }

    public Map<String, String> keyList() throws IOException {
        var keys = MiniJson.asList(postJson("/api/v0/key/list", controlTimeout), "Keys");
        Map<String, String> result = new LinkedHashMap<>();
        if (keys != null) for (Object item : keys) {
            if (!(item instanceof Map<?, ?> key) || !(key.get("Name") instanceof String name)
                    || !(key.get("Id") instanceof String id)) throw new IOException("Invalid Kubo key entry");
            result.put(name, id);
        }
        return result;
    }

    public CatResult hashFile(String path, long limit, CancellationToken cancel) throws IOException {
        var response = sendStream(buildPost("/api/v0/cat?arg=" + enc(path), controlTimeout), cancel);
        var digest = sha256Digest();
        long[] size = {0};
        try (var in = response.body()) {
            streamWithWatchdog(in, cancel, (bytes, n) -> {
                if ((size[0] += n) > limit) throw new IOException("Signed package exceeds download limit");
                digest.update(bytes, 0, n);
            });
            checkStreamErrorHeaders(response);
        }
        return new CatResult(size[0], HexFormat.of().formatHex(digest.digest()));
    }

    public Map<String, Object> pinList() throws IOException {
        return postJson("/api/v0/pin/ls?type=all", controlTimeout);
    }

    public void pinAddFile(String cid) throws IOException {
        postJson("/api/v0/pin/add?arg=" + enc(cid) + "&recursive=false", DEFAULT_RESOLVE_TIMEOUT);
    }

    public String peerId() throws IOException {
        Map<String, Object> obj = postJson("/api/v0/id", controlTimeout);
        String id = MiniJson.asString(obj, "ID");
        if (id == null || id.isBlank()) throw new IOException("Missing ID in /api/v0/id response");
        return id;
    }

    public String resolveName(String nameOrPath) throws IOException {
        String arg = nameOrPath.startsWith("/ipns/") ? nameOrPath : "/ipns/" + nameOrPath;
        Map<String, Object> obj = postJson("/api/v0/name/resolve?arg=" + enc(arg), DEFAULT_RESOLVE_TIMEOUT);
        String path = MiniJson.asString(obj, "Path");
        if (path == null) throw new IOException("Missing Path in /api/v0/name/resolve response");
        ParsedAddress parsed = parseAddress(path);
        if (!"cid".equals(parsed.kind())) {
            throw new IOException("name/resolve did not return an /ipfs/ CID: " + path);
        }
        return parsed.target();
    }

    /** Default fast listing with size=false&resolve-type=false. */
    public List<LsLink> listDir(String cidOrSubpath) throws IOException {
        return listDir(cidOrSubpath, false);
    }

    /**
     * Lists directory links with size=false (avoids recursive stat latency).
     * Pass resolveType=true when traversing legacy directories lacking chick-pkg.json so link types (dir vs file) are resolved.
     */
    public List<LsLink> listDir(String cidOrSubpath, boolean resolveType) throws IOException {
        String path = "/api/v0/ls?arg=" + enc(cidOrSubpath) + "&size=false&resolve-type=" + resolveType;
        Map<String, Object> obj = postJson(path, DEFAULT_RESOLVE_TIMEOUT);
        List<Object> objects = MiniJson.asList(obj, "Objects");
        if (objects == null || objects.isEmpty()) return List.of();
        List<LsLink> links = new ArrayList<>();
        for (Object item : objects) {
            if (!(item instanceof Map<?, ?> m)) continue;
            @SuppressWarnings("unchecked")
            List<Object> rawLinks = MiniJson.asList((Map<String, Object>) m, "Links");
            if (rawLinks == null) continue;
            for (Object lObj : rawLinks) {
                if (!(lObj instanceof Map<?, ?> lm)) continue;
                @SuppressWarnings("unchecked")
                Map<String, Object> linkMap = (Map<String, Object>) lm;
                String name = MiniJson.asString(linkMap, "Name");
                String hash = MiniJson.asString(linkMap, "Hash");
                Long type = MiniJson.asLong(linkMap, "Type");
                Long size = MiniJson.asLong(linkMap, "Size");
                if (name != null && hash != null) {
                    links.add(new LsLink(name, hash, type == null ? 0 : type.intValue(), size == null ? -1 : size));
                }
            }
        }
        return links;
    }

    /**
     * Queries exact file size via POST /api/v0/files/stat?arg=/ipfs/<cidPath> (used to verify legacy cat EOF size
     * when no manifest hash/size is available). Returns -1 if stat is unsupported by endpoint.
     */
    public long statFileSize(String cidPath) {
        try {
            String arg = cidPath.startsWith("/ipfs/") ? cidPath : "/ipfs/" + cidPath;
            Map<String, Object> obj = postJson("/api/v0/files/stat?arg=" + enc(arg), controlTimeout);
            Long size = MiniJson.asLong(obj, "Size");
            return size == null ? -1L : size;
        } catch (IOException ignored) {
            return -1L;
        }
    }

    public String catString(String cidPath, long maxBytes, CancellationToken cancel) throws IOException {
        return new String(catBytes(cidPath, Math.min(maxBytes, MAX_MANIFEST_BYTES), cancel), StandardCharsets.UTF_8);
    }

    public byte[] catBytes(String cidPath, long limit, CancellationToken cancel) throws IOException {
        HttpRequest req = buildPost("/api/v0/cat?arg=" + enc(cidPath), controlTimeout);
        HttpResponse<InputStream> res = sendStream(req, cancel);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = res.body()) {
            streamWithWatchdog(in, cancel, (buf, n) -> {
                if (out.size() + n > limit) {
                    throw new IOException("Content exceeds limit of " + limit + " bytes");
                }
                out.write(buf, 0, n);
            });
            checkStreamErrorHeaders(res);
        }
        return out.toByteArray();
    }

    public CatResult catToFile(
            String cidPath,
            Path destFile,
            long maxBytes,
            Long expectedSize,
            String expectedSha256,
            CancellationToken cancel,
            ProgressCallback progress
    ) throws IOException {
        Files.createDirectories(destFile.getParent());
        HttpRequest req = buildPost("/api/v0/cat?arg=" + enc(cidPath), controlTimeout);
        HttpResponse<InputStream> res = sendStream(req, cancel);
        long contentLengthHeader = res.headers().firstValueAsLong("Content-Length").orElse(-1L);
        MessageDigest digest = sha256Digest();
        long[] written = {0L};
        try (InputStream in = res.body();
             FileChannel ch = FileChannel.open(destFile,
                     StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            streamWithWatchdog(in, cancel, (buf, n) -> {
                written[0] += n;
                if (written[0] > maxBytes) {
                    throw new IOException("File exceeds maximum allowed size (" + maxBytes + " bytes): " + cidPath);
                }
                digest.update(buf, 0, n);
                ByteBuffer bb = ByteBuffer.wrap(buf, 0, n);
                while (bb.hasRemaining()) ch.write(bb);
                if (progress != null) progress.onBytes(written[0]);
            });
            checkStreamErrorHeaders(res);
            ch.force(true);
        } catch (IOException | RuntimeException e) {
            try { Files.deleteIfExists(destFile); } catch (IOException ignored) {}
            throw e;
        }
        String actualSha = HexFormat.of().formatHex(digest.digest());
        if (contentLengthHeader >= 0 && written[0] != contentLengthHeader) {
            try { Files.deleteIfExists(destFile); } catch (IOException ignored) {}
            throw new IOException("Truncated Kubo stream for " + cidPath + ": Content-Length=" + contentLengthHeader + ", got=" + written[0]);
        }
        if (expectedSize != null && expectedSize >= 0 && written[0] != expectedSize) {
            try { Files.deleteIfExists(destFile); } catch (IOException ignored) {}
            throw new IOException("Size mismatch for " + cidPath + ": expected " + expectedSize + ", got " + written[0]);
        }
        if (expectedSha256 != null && !expectedSha256.isBlank() && !expectedSha256.equalsIgnoreCase(actualSha)) {
            try { Files.deleteIfExists(destFile); } catch (IOException ignored) {}
            throw new IOException("SHA-256 mismatch for " + cidPath + ": expected " + expectedSha256 + ", got " + actualSha);
        }
        return new CatResult(written[0], actualSha);
    }

    public boolean isRecursivelyPinned(String cid) throws IOException {
        if (!isValidCid(cid)) return false;
        HttpRequest req = buildPost("/api/v0/pin/ls?arg=" + enc(cid) + "&type=recursive", controlTimeout);
        HttpResponse<String> res = sendRaw(req);
        if (res.statusCode() == 500 && res.body() != null && res.body().toLowerCase(Locale.ROOT).contains("not pinned")) {
            return false;
        }
        if (res.statusCode() != 200) {
            throw new IOException("Kubo pin/ls failed: HTTP " + res.statusCode() + " " + truncate(res.body()));
        }
        Map<String, Object> obj = MiniJson.parseObject(res.body());
        Map<String, Object> keys = MiniJson.asObject(obj, "Keys");
        return keys != null && keys.containsKey(cid);
    }

    public void pinAdd(String cid) throws IOException {
        postJson("/api/v0/pin/add?arg=" + enc(cid) + "&recursive=true", DEFAULT_RESOLVE_TIMEOUT);
    }

    public void pinRemove(String cid) throws IOException {
        HttpRequest req = buildPost("/api/v0/pin/rm?arg=" + enc(cid) + "&recursive=true", controlTimeout);
        HttpResponse<String> res = sendRaw(req);
        if (res.statusCode() == 200) return;
        if (res.statusCode() == 500 && res.body() != null && res.body().toLowerCase(Locale.ROOT).contains("not pinned")) {
            return;
        }
        throw new IOException("Kubo pin/rm failed: HTTP " + res.statusCode() + " " + truncate(res.body()));
    }

    /**
     * Migrates a pin safely. When oldCidShared is true, keeps oldCid pinned and only adds newCid.
     */
    public void pinUpdateSafe(String oldCid, String newCid, boolean oldCidShared) throws IOException {
        if (!isValidCid(newCid)) throw new IOException("Invalid target pin CID: " + newCid);
        if (oldCid != null && oldCid.equals(newCid)) {
            if (!isRecursivelyPinned(newCid)) pinAdd(newCid);
            return;
        }
        if (oldCidShared || oldCid == null || !isValidCid(oldCid)) {
            pinAdd(newCid);
            return;
        }
        if (isRecursivelyPinned(oldCid)) {
            postJson("/api/v0/pin/update?arg=" + enc(oldCid) + "&arg=" + enc(newCid) + "&unpin=true",
                    DEFAULT_RESOLVE_TIMEOUT);
        } else {
            pinAdd(newCid);
            try { pinRemove(oldCid); } catch (IOException ignored) {}
        }
    }

    public void pinUpdateSafe(String oldCid, String newCid) throws IOException {
        pinUpdateSafe(oldCid, newCid, false);
    }

    static URI resolveApiUri(URI baseEndpoint, String apiPathAndQuery) {
        String prefix = baseEndpoint.getRawPath();
        int end = prefix.length();
        while (end > 0 && prefix.charAt(end - 1) == '/') end--;
        String suffix = apiPathAndQuery.startsWith("/") ? apiPathAndQuery : "/" + apiPathAndQuery;
        return URI.create(baseEndpoint.getScheme() + "://" + baseEndpoint.getRawAuthority()
                + prefix.substring(0, end) + suffix);
    }

    private HttpRequest buildPost(String pathAndQuery, Duration timeout) {
        HttpRequest.Builder b = HttpRequest.newBuilder(resolveApiUri(endpoint, pathAndQuery))
                .timeout(timeout)
                .POST(HttpRequest.BodyPublishers.noBody());
        if (!bearerToken.isEmpty()) b.header("Authorization", "Bearer " + bearerToken);
        return b.build();
    }

    private static final class KuboHttpException extends IOException {
        KuboHttpException(String message) { super(message); }
    }

    private Map<String, Object> postJson(String pathAndQuery, Duration timeout) throws IOException {
        HttpRequest req = buildPost(pathAndQuery, timeout);
        HttpResponse<String> res = sendRaw(req);
        if (res.statusCode() != 200) {
            throw new KuboHttpException("Kubo HTTP " + res.statusCode() + " at " + pathAndQuery + ": " + truncate(res.body()));
        }
        return MiniJson.parseObject(res.body());
    }

    private HttpResponse<String> sendRaw(HttpRequest req) throws IOException {
        try {
            return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted calling Kubo", e);
        }
    }

    private HttpResponse<InputStream> sendStream(HttpRequest req, CancellationToken cancel) throws IOException {
        return sendStream(req, cancel, controlTimeout);
    }

    private HttpResponse<InputStream> sendStream(HttpRequest req, CancellationToken cancel, Duration headerTimeout) throws IOException {
        if (cancel != null) cancel.throwIfCancelled();
        CompletableFuture<HttpResponse<InputStream>> fut = http.sendAsync(req, HttpResponse.BodyHandlers.ofInputStream());
        AutoCloseable reg = cancel == null ? () -> {} : cancel.onCancel(() -> fut.cancel(true));
        try {
            HttpResponse<InputStream> res = fut.get(headerTimeout.toMillis() + 1000, TimeUnit.MILLISECONDS);
            if (res.statusCode() != 200) {
                ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
                try (InputStream body = res.body()) {
                    streamWithWatchdog(body, cancel, (buf, n) -> {
                        int allow = Math.min(n, 512 - errBuf.size());
                        if (allow > 0) errBuf.write(buf, 0, allow);
                    });
                } catch (IOException ignored) {}
                throw new IOException("Kubo HTTP " + res.statusCode() + ": " + truncate(errBuf.toString(StandardCharsets.UTF_8)));
            }
            return res;
        } catch (CancellationException e) {
            throw new CancelledException();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fut.cancel(true);
            throw new IOException("Interrupted", e);
        } catch (TimeoutException e) {
            fut.cancel(true);
            throw new IOException("Timed out waiting for Kubo response headers");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException io) throw io;
            throw new IOException("Kubo stream error: " + e.getCause(), e.getCause());
        } finally {
            try { reg.close(); } catch (Exception ignored) {}
        }
    }

    @FunctionalInterface
    private interface ChunkConsumer {
        void accept(byte[] buf, int len) throws IOException;
    }

    private void streamWithWatchdog(InputStream in, CancellationToken cancel, ChunkConsumer consumer) throws IOException {
        AtomicLong lastActivityNanos = new AtomicLong(System.nanoTime());
        AtomicBoolean timedOut = new AtomicBoolean(false);
        long idleNanos = streamIdleTimeout.toNanos();
        long checkMs = Math.max(50L, Math.min(500L, streamIdleTimeout.toMillis() / 4));
        ScheduledFuture<?> guard = watchdog.scheduleAtFixedRate(() -> {
            if (System.nanoTime() - lastActivityNanos.get() > idleNanos) {
                timedOut.set(true);
                try { in.close(); } catch (IOException ignored) {}
            }
        }, checkMs, checkMs, TimeUnit.MILLISECONDS);
        AutoCloseable cancelReg = cancel == null ? () -> {} : cancel.onCancel(() -> {
            try { in.close(); } catch (IOException ignored) {}
        });
        try {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (cancel != null) cancel.throwIfCancelled();
                if (n > 0) {
                    lastActivityNanos.set(System.nanoTime());
                    consumer.accept(buf, n);
                }
            }
            if (timedOut.get()) {
                throw new IOException("Kubo stream stalled beyond " + streamIdleTimeout.toMillis() + " ms");
            }
            if (cancel != null) cancel.throwIfCancelled();
        } catch (IOException e) {
            if (timedOut.get()) {
                throw new IOException("Kubo stream stalled beyond " + streamIdleTimeout.toMillis() + " ms", e);
            }
            if (cancel != null && cancel.isCancelled()) throw new CancelledException();
            throw e;
        } finally {
            guard.cancel(false);
            try { cancelReg.close(); } catch (Exception ignored) {}
        }
    }

    private static void checkStreamErrorHeaders(HttpResponse<?> res) throws IOException {
        Optional<String> streamErr = res.headers().firstValue("X-Stream-Error");
        if (streamErr.isPresent() && !streamErr.get().isBlank()) {
            throw new IOException("Kubo stream error: " + streamErr.get());
        }
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String truncate(String s) {
        if (s == null) return "";
        String flat = s.replaceAll("\\s+", " ").trim();
        return flat.length() <= 200 ? flat : flat.substring(0, 200);
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    @Override
    public void close() {
        watchdog.shutdownNow();
    }

    public static final class CancelledException extends IOException {
        public CancelledException() { super("Cancelled"); }
    }
}
