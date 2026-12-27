package chickpkg.rpc;

import chickpkg.ipfs.KuboClient;
import chickpkg.json.MiniJson;
import chickpkg.pkg.ChickPkgConfig;
import chickpkg.pkg.PackageService;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Protocol v1 NDJSON JSON-RPC 2.0 persistent daemon (--stdio):
 * - Bounded responses (never silently drops oversized responses)
 * - Clean shutdown awaiting worker termination within 5s host budget
 * - Flushes pending launcher-synced charts via library/added when negotiated
 */
public final class StdioDaemon {
    public enum JobState { ACCEPTED, RUNNING, SUCCEEDED, FAILED, CANCELLED }
    public static final int MAX_LINE_BYTES = 1 << 20;      // 1 MiB
    public static final int MAX_LIBRARY_FILES = 10_000;
    public static final long PROGRESS_INTERVAL_MS = 100L;

    public static final int ERR_METHOD_NOT_FOUND = -32601;
    public static final int ERR_INVALID_PARAMS = -32602;
    public static final int ERR_NOT_FOUND = -32001;
    public static final int ERR_POLICY_REFUSED = -32002;
    public static final int ERR_NETWORK = -32003;
    public static final int ERR_PLACEMENT = -32004;
    public static final int ERR_CANCELLED = -32800;

    private final Path dataDir;
    private final Path gameBaseDir;
    private final BufferedReader in;
    private final OutputStream protocolOut;
    private final PrintStream logOut;
    private final PackageService service;
    private final ExecutorService downloadWorker;
    private final ExecutorService controls = Executors.newFixedThreadPool(2, task -> {
        Thread thread = new Thread(task, "chickpkg-control");
        thread.setDaemon(true);
        return thread;
    });
    private final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor();
    private final Map<Object, KuboClient.CancellationToken> activeDownloads = new ConcurrentHashMap<>();
    private final Map<String, KuboClient.CancellationToken> jobs = new ConcurrentHashMap<>();
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    private volatile boolean libraryAddedSupported;

    public StdioDaemon(
            Path dataDir,
            Path gameBaseDir,
            InputStream stdin,
            OutputStream stdout,
            PrintStream stderr
    ) {
        this.dataDir = dataDir;
        this.gameBaseDir = gameBaseDir;
        this.in = new BufferedReader(new InputStreamReader(stdin, StandardCharsets.UTF_8));
        this.protocolOut = stdout;
        this.logOut = stderr;
        this.service = new PackageService(dataDir, gameBaseDir);
        this.downloadWorker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "chickpkg-download-worker");
            t.setDaemon(true);
            return t;
        });
    }

    public void run() throws IOException {
        try {
            String line;
            while (!shuttingDown.get() && (line = in.readLine()) != null) {
                if (line.isBlank()) continue;
                handleLine(line);
            }
        } finally {
            controls.shutdown();
            try {
                controls.awaitTermination(9500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                controls.shutdownNow();
                deadlines.shutdownNow();
                cancelAllActive();
                downloadWorker.shutdownNow();
            }
        }
    }

    private void handleLine(String line) {
        Map<String, Object> msg;
        try {
            msg = MiniJson.parseObject(line);
        } catch (IllegalArgumentException e) {
            logOut.println("Invalid JSON-RPC line: " + e.getMessage());
            return;
        }
        String method = MiniJson.asString(msg, "method");
        Object id = msg.get("id");
        Map<String, Object> params = MiniJson.asObject(msg, "params");

        if (method == null) return;

        switch (method) {
            case "initialize" -> handleInitialize(id, params);
            case "ipfs.healthCheck", "pack.syncNow", "ipfs.pinControl" ->
                    handleControl(id, method, params == null ? Map.of() : params);
            case "download" -> handleDownload(id, params);
            case "$/cancelRequest" -> handleCancel(params);
            case "shutdown" -> handleShutdown(id);
            default -> {
                if (id != null) {
                    sendError(id, ERR_METHOD_NOT_FOUND, "Method not found: " + method, null);
                }
            }
        }
    }

    private void handleControl(Object id, String method, Map<String, Object> params) {
        if (id == null) return;
        String target = MiniJson.asString(params, "id");
        if (target == null) target = MiniJson.asString(params, "subscriptionId");
        final String subscription = target;
        String action = MiniJson.asString(params, "action");
        String cid = MiniJson.asString(params, "cid");
        if ("pack.syncNow".equals(method)
                && (params.containsKey("id") || params.containsKey("subscriptionId"))
                && (subscription == null || subscription.isBlank())) {
            sendError(id, ERR_INVALID_PARAMS, "Invalid subscription id", null);
            return;
        }
        if ("pack.syncNow".equals(method)) {
            var token = new KuboClient.CancellationToken();
            acceptJob(id, token, () -> {
                var results = service.syncSubscriptions(subscription, token, null);
                return Map.of("packages", results.size(), "warnings",
                        results.stream().flatMap(r -> r.warnings().stream()).limit(20).toList());
            });
        } else if ("ipfs.healthCheck".equals(method)) {
            runControl(id, () -> {
                try (var client = service.openKubo()) { return client.healthCheck(); }
            });
        } else if ("list".equals(action)) {
            runControl(id, () -> {
                try (var client = service.openKubo()) {
                    var pins = client.pinList();
                    var keys = MiniJson.asObject(pins, "Keys");
                    Map<String, String> states = new LinkedHashMap<>();
                    if (keys != null) keys.forEach((key, value) -> {
                        if (value instanceof Map<?, ?> info) {
                            if ("recursive".equals(info.get("Type"))) states.put(key, "PINNED_FULL");
                            if ("direct".equals(info.get("Type"))) states.put(key, "PINNED_INSTALLED");
                        }
                    });
                    pins.put("seedingStates", states);
                    if (cid != null) pins.put("seedingState", states.getOrDefault(cid, "UNPINNED"));
                    return pins;
                }
            });
        } else if ("unpin".equals(action) && subscription != null && !subscription.isBlank()) {
            runControl(id, () -> {
                service.unpinSubscription(subscription);
                return Map.of("ok", true, "seedingState", "UNPINNED");
            });
        } else if (("pin".equals(action) || "unpin".equals(action)) && cid != null && KuboClient.isValidCid(cid)) {
            Callable<Object> op = () -> {
                try (var client = service.openKubo()) {
                    if ("pin".equals(action)) client.pinAdd(cid);
                    else client.pinRemove(cid);
                    return Map.of("ok", true, "cid", cid, "seedingState", "pin".equals(action) ? "PINNED_FULL" : "UNPINNED");
                }
            };
            if ("pin".equals(action)) acceptJob(id, new KuboClient.CancellationToken(), op);
            else runControl(id, op);
        } else {
            sendError(id, ERR_INVALID_PARAMS, "Expected list, pin or unpin with a valid target", null);
        }
    }

    private void runControl(Object id, Callable<Object> op) {
        AtomicBoolean done = new AtomicBoolean();
        Future<?> task = controls.submit(() -> {
            try {
                Object result = op.call();
                if (done.compareAndSet(false, true) && !trySendResult(id, result))
                    sendError(id, ERR_PLACEMENT, "Control response too large", null);
            } catch (Exception e) {
                if (done.compareAndSet(false, true)) sendError(id, ERR_NETWORK, e.getMessage(), null);
            }
        });
        deadlines.schedule(() -> {
            if (done.compareAndSet(false, true)) {
                task.cancel(true);
                sendError(id, ERR_NETWORK, "Control request timed out", null);
            }
        }, 9, TimeUnit.SECONDS);
    }

    private void acceptJob(Object id, KuboClient.CancellationToken token, Callable<Object> work) {
        String jobId = UUID.randomUUID().toString();
        jobs.put(jobId, token);
        sendResult(id, Map.of("accepted", true, "jobId", jobId, "jobState", JobState.ACCEPTED.name()));
        downloadWorker.execute(() -> {
            try {
                sendNotification("chickpkg/jobStatus", Map.of("jobId", jobId, "status", "running",
                        "jobState", JobState.RUNNING.name()));
                token.throwIfCancelled();
                Object result = work.call();
                sendNotification("chickpkg/jobStatus", Map.of("jobId", jobId, "status", "completed", "jobState", JobState.SUCCEEDED.name(), "result", result));
            } catch (Exception e) {
                boolean cancelled = e instanceof KuboClient.CancelledException || e instanceof CancellationException || e instanceof InterruptedException
                        || Thread.currentThread().isInterrupted();
                sendNotification("chickpkg/jobStatus", Map.of("jobId", jobId, "status", cancelled ? "cancelled" : "failed",
                        "jobState", (cancelled ? JobState.CANCELLED : JobState.FAILED).name(),
                        "error", truncateMessage(e.getMessage())));
            } finally {
                jobs.remove(jobId);
            }
        });
    }

    private void handleInitialize(Object id, Map<String, Object> params) {
        Long proto = MiniJson.asLong(params, "protocolVersion");
        if (proto != null && proto.intValue() != 1) {
            sendError(id, ERR_INVALID_PARAMS, "Unsupported protocolVersion: " + proto, null);
            return;
        }
        Map<String, Object> caps = MiniJson.asObject(params, "capabilities");
        libraryAddedSupported = Boolean.TRUE.equals(MiniJson.asBoolean(caps, "libraryAdded"));

        try {
            ChickPkgConfig cfg = ChickPkgConfig.load(dataDir);
            Path ipfsRoot = cfg.resolveIpfsRoot(gameBaseDir);
            List<Object> roots = MiniJson.asList(params, "bmsRoots");
            boolean found = false;
            if (roots != null) {
                for (Object r : roots) {
                    if (r instanceof String s && !s.isBlank()) {
                        try {
                            if (Path.of(s).toAbsolutePath().normalize().equals(ipfsRoot)) {
                                found = true;
                                break;
                            }
                        } catch (Exception ignored) {}
                    }
                }
            }
            if (!found) {
                logOut.println("WARNING: bmsRoots does not include chick-pkg placement root: " + ipfsRoot);
            }
        } catch (IOException e) {
            logOut.println("WARNING: failed to inspect config during initialize: " + e.getMessage());
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("maxConcurrent", 1);
        sendResult(id, result);

        // Flush any charts synced via launcher CLI since last session
        if (libraryAddedSupported) {
            try {
                List<Path> pending = ChickPkgConfig.drainPendingAddedCharts(dataDir);
                if (!pending.isEmpty()) emitLibraryAdded(pending);
            } catch (IOException e) {
                logOut.println("WARNING: failed to drain pending library/added queue: " + e.getMessage());
            }
        }
    }

    private void handleDownload(Object id, Map<String, Object> params) {
        if (id == null) return;
        String sha256 = MiniJson.asString(params, "sha256");
        String md5 = MiniJson.asString(params, "md5");
        if ((sha256 == null || sha256.isBlank()) && (md5 == null || md5.isBlank())) {
            sendError(id, ERR_INVALID_PARAMS, "sha256 or md5 is required", null);
            return;
        }
        Map<String, Object> hints = MiniJson.asObject(params, "hints");
        String ipfsHint = MiniJson.asString(hints, "ipfs");
        String appendIpfsHint = MiniJson.asString(hints, "appendIpfs");
        String fallbackUrl = MiniJson.asString(hints, "url");
        List<String> parentMd5 = new ArrayList<>();
        List<Object> rawParents = MiniJson.asList(hints, "parentMd5");
        if (rawParents != null) {
            for (Object o : rawParents) {
                if (o instanceof String s && !s.isBlank()) parentMd5.add(s);
            }
        }

        KuboClient.CancellationToken token = new KuboClient.CancellationToken();
        activeDownloads.put(id, token);
        AtomicLong lastProgressMs = new AtomicLong(0);

        downloadWorker.execute(() -> {
            try {
                KuboClient.ProgressCallback progress = bytes -> {
                    long now = System.currentTimeMillis();
                    long prev = lastProgressMs.get();
                    if (now - prev >= PROGRESS_INTERVAL_MS && lastProgressMs.compareAndSet(prev, now)) {
                        Map<String, Object> p = new LinkedHashMap<>();
                        p.put("id", id);
                        p.put("receivedBytes", bytes);
                        p.put("message", "Downloading from IPFS");
                        sendNotification("download/progress", p);
                    }
                };
                PackageService.DownloadOutcome outcome = service.downloadByRequest(
                        sha256, md5, ipfsHint, appendIpfsHint, parentMd5, token, progress);
                sendBoundedDownloadResult(id, outcome, fallbackUrl);
            } catch (KuboClient.CancelledException e) {
                sendError(id, ERR_CANCELLED, "Download cancelled", null);
            } catch (PackageService.NotFoundException e) {
                sendError(id, ERR_NOT_FOUND, e.getMessage(), fallbackUrl);
            } catch (PackageService.PolicyRefusedException e) {
                sendError(id, ERR_POLICY_REFUSED, e.getMessage(), fallbackUrl);
            } catch (IOException e) {
                int code = isNetworkLike(e) ? ERR_NETWORK : ERR_PLACEMENT;
                sendError(id, code, e.getMessage(), fallbackUrl);
            } catch (RuntimeException e) {
                sendError(id, ERR_PLACEMENT, "Internal error: " + e.getMessage(), fallbackUrl);
            } finally {
                activeDownloads.remove(id);
            }
        });
    }

    /**
     * Guarantees every download request receives a response <= 1 MiB:
     * prefers allCharts, trims to matchedCharts if oversized, or returns -32004 error.
     */
    private void sendBoundedDownloadResult(Object id, PackageService.DownloadOutcome outcome, String fallbackUrl) {
        List<String> all = outcome.allCharts().stream().map(Path::toString).limit(MAX_LIBRARY_FILES).toList();
        if (trySendResult(id, Map.of("files", all))) return;

        List<String> matchedOnly = outcome.matchedCharts().stream().map(Path::toString).limit(MAX_LIBRARY_FILES).toList();
        if (trySendResult(id, Map.of("files", matchedOnly))) return;

        sendError(id, ERR_PLACEMENT, "Download response exceeded 1 MiB protocol frame limit", fallbackUrl);
    }

    private void handleCancel(Map<String, Object> params) {
        Object targetId = params == null ? null : params.get("id");
        if (targetId == null) return;
        KuboClient.CancellationToken token = activeDownloads.get(targetId);
        if (token == null && targetId instanceof String jobId) token = jobs.get(jobId);
        if (token != null) token.cancel();
    }

    private void handleShutdown(Object id) {
        shuttingDown.set(true);
        cancelAllActive();
        downloadWorker.shutdown();
        try {
            if (!downloadWorker.awaitTermination(3500, TimeUnit.MILLISECONDS)) {
                downloadWorker.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            downloadWorker.shutdownNow();
        }
        if (id != null) {
            sendResult(id, Map.of());
        }
    }

    private void cancelAllActive() {
        for (KuboClient.CancellationToken t : activeDownloads.values()) {
            t.cancel();
        }
    }

    public void emitLibraryAdded(List<Path> chartFiles) {
        if (!libraryAddedSupported || chartFiles == null || chartFiles.isEmpty()) return;
        for (String line : buildLibraryAddedLines(chartFiles)) {
            writeRawLine(line);
        }
    }

    public static List<String> buildLibraryAddedLines(List<Path> chartFiles) {
        return buildLibraryAddedLines(chartFiles, MAX_LIBRARY_FILES, MAX_LINE_BYTES);
    }

    public static List<String> buildLibraryAddedLines(List<Path> chartFiles, int maxFilesPerLine, int maxLineBytes) {
        List<String> lines = new ArrayList<>();
        List<String> batch = new ArrayList<>();
        for (Path p : chartFiles) {
            String abs = p.toAbsolutePath().normalize().toString();
            batch.add(abs);
            String candidate = formatLibraryAdded(batch);
            int byteLen = candidate.getBytes(StandardCharsets.UTF_8).length + 1;
            if (batch.size() > maxFilesPerLine || byteLen > maxLineBytes) {
                batch.remove(batch.size() - 1);
                if (!batch.isEmpty()) {
                    lines.add(formatLibraryAdded(batch));
                    batch.clear();
                }
                batch.add(abs);
                String single = formatLibraryAdded(batch);
                if (single.getBytes(StandardCharsets.UTF_8).length + 1 > maxLineBytes) {
                    batch.clear();
                }
            }
        }
        if (!batch.isEmpty()) {
            lines.add(formatLibraryAdded(batch));
        }
        return lines;
    }

    private static String formatLibraryAdded(List<String> paths) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("files", paths);
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("jsonrpc", "2.0");
        msg.put("method", "library/added");
        msg.put("params", params);
        return MiniJson.stringify(msg);
    }

    private boolean trySendResult(Object id, Object result) {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("jsonrpc", "2.0");
        msg.put("id", id);
        msg.put("result", result);
        return writeRawLine(MiniJson.stringify(msg));
    }

    private void sendResult(Object id, Object result) {
        trySendResult(id, result);
    }

    private void sendError(Object id, int code, String message, String fallbackUrl) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("code", code);
        err.put("message", truncateMessage(message));
        if (fallbackUrl != null && (fallbackUrl.startsWith("http://") || fallbackUrl.startsWith("https://"))) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("fallbackUrl", fallbackUrl);
            err.put("data", data);
        }
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("jsonrpc", "2.0");
        msg.put("id", id);
        msg.put("error", err);
        writeRawLine(MiniJson.stringify(msg));
    }

    private void sendNotification(String method, Map<String, Object> params) {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("jsonrpc", "2.0");
        msg.put("method", method);
        msg.put("params", params);
        writeRawLine(MiniJson.stringify(msg));
    }

    private synchronized boolean writeRawLine(String jsonLine) {
        try {
            byte[] bytes = (jsonLine + "\n").getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_LINE_BYTES) {
                logOut.println("ERROR: Refused to emit JSON-RPC line exceeding 1 MiB (" + bytes.length + " bytes)");
                return false;
            }
            protocolOut.write(bytes);
            protocolOut.flush();
            return true;
        } catch (IOException e) {
            shuttingDown.set(true);
            return false;
        }
    }

    private static boolean isNetworkLike(IOException e) {
        String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
        return msg.contains("kubo") || msg.contains("connect") || msg.contains("timed out")
                || msg.contains("http ") || msg.contains("stalled");
    }

    private static String truncateMessage(String s) {
        if (s == null) return "Error";
        String clean = s.replaceAll("\\p{Cntrl}", " ").trim();
        return clean.length() <= 200 ? clean : clean.substring(0, 200);
    }
}
