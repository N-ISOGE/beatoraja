package bms.player.beatoraja.download;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;

/**
 * IPFS の CID を指定して楽曲フォルダを ipfs/&lt;cid&gt;/ へ取得する。
 * 難易度表や外部ダウンローダーとは独立している。
 * 取得元はローカルの IPFS ノード（IPFS Desktop / Kubo の API）を優先し、
 * 見つからなければ、設定されたゲートウェイの tar 形式（?format=tar）を使う。
 * ipfs.io や dweb.link はブラウザ以外に内容を返さなくなったため、既定のゲートウェイは置かない。
 */
public final class IpfsFetcher {

	public static final long DEFAULT_MAX_BYTES = 1L << 30;
	public static final Path DEFAULT_ROOT = Path.of("ipfs");

	private static final Pattern CID = Pattern.compile("Qm[1-9A-HJ-NP-Za-km-z]{44}|b[a-z2-7]{50,100}");
	private static final Pattern IPFS_PATH = Pattern.compile("(?:^|/)ipfs/([^/?#]+)");
	private static final Pattern MULTIADDR = Pattern.compile("/(ip4|ip6|dns4|dns6|dns)/([^/]+)/tcp/(\\d{1,5})(?:/http)?/?");
	private static final Pattern WINDOWS_RESERVED = Pattern.compile("(?i)(con|prn|aux|nul|com[0-9]|lpt[0-9])(\\..*)?");

	/** 進捗通知。total が不明なら -1 */
	public interface Progress {
		void update(String source, long bytes, long total);
	}

	/** 取得結果。source は "local" / "gateway" / "existing" */
	public record Result(Path directory, String source, long bytes) {
	}

	private final Path root;
	private final List<URI> apis;
	private final String gateway;
	private final long maxBytes;
	private final HttpClient http = HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(3))
			.followRedirects(HttpClient.Redirect.NORMAL)
			.build();
	private volatile boolean cancelled;

	public IpfsFetcher(Path root, List<URI> apis, String gateway, long maxBytes) {
		this.root = root.toAbsolutePath().normalize();
		this.apis = List.copyOf(apis);
		this.gateway = gateway == null ? "" : gateway.trim();
		this.maxBytes = maxBytes;
	}

	/** ipfs/ フォルダ、ローカルノードの自動検出、指定ゲートウェイ（空ならなし）で作る */
	public static IpfsFetcher createDefault(String gateway) {
		return new IpfsFetcher(DEFAULT_ROOT, localApiCandidates(System.getenv("IPFS_PATH"), System.getProperty("user.home")),
				gateway, DEFAULT_MAX_BYTES);
	}

	public void cancel() {
		cancelled = true;
	}

	/** CID、/ipfs/&lt;cid&gt;、ipfs://&lt;cid&gt;、ゲートウェイ URL から CID を取り出す。不正なら null */
	public static String parseCid(String input) {
		if (input == null) {
			return null;
		}
		String s = input.trim();
		if (s.regionMatches(true, 0, "ipfs://", 0, 7)) {
			s = s.substring(7);
		} else {
			Matcher m = IPFS_PATH.matcher(s);
			if (m.find()) {
				s = m.group(1);
			}
		}
		int end = indexOfAny(s, "/?#");
		if (end >= 0) {
			s = s.substring(0, end);
		}
		return CID.matcher(s).matches() ? s : null;
	}

	/** $IPFS_PATH/api、~/.ipfs/api、既定の 127.0.0.1:5001 の順に、ループバックの API だけを返す */
	public static List<URI> localApiCandidates(String ipfsPath, String home) {
		List<URI> result = new ArrayList<>();
		if (ipfsPath != null && !ipfsPath.isBlank()) {
			addApiFile(result, Path.of(ipfsPath, "api"));
		} else if (home != null) {
			addApiFile(result, Path.of(home, ".ipfs", "api"));
		}
		URI fallback = URI.create("http://127.0.0.1:5001");
		if (!result.contains(fallback)) {
			result.add(fallback);
		}
		return result;
	}

	private static void addApiFile(List<URI> result, Path file) {
		try {
			if (Files.isRegularFile(file)) {
				URI uri = apiFromMultiaddr(Files.readString(file, StandardCharsets.UTF_8).trim());
				if (uri != null && !result.contains(uri)) {
					result.add(uri);
				}
			}
		} catch (IOException e) {
			Logger.getGlobal().fine("IPFS api file unreadable: " + file);
		}
	}

	/** /ip4/127.0.0.1/tcp/5001 のような multiaddr を http URI にする。ループバック以外は null */
	static URI apiFromMultiaddr(String multiaddr) {
		Matcher m = MULTIADDR.matcher(multiaddr == null ? "" : multiaddr);
		if (!m.matches()) {
			return null;
		}
		String host = m.group(2);
		int port = Integer.parseInt(m.group(3));
		if (port < 1 || port > 65535) {
			return null;
		}
		boolean loopback;
		if (m.group(1).startsWith("dns")) {
			loopback = host.equalsIgnoreCase("localhost");
		} else {
			try {
				loopback = InetAddress.getByName(host).isLoopbackAddress();
			} catch (IOException e) {
				loopback = false;
			}
		}
		if (!loopback) {
			return null;
		}
		return URI.create("http://" + (host.contains(":") ? "[" + host + "]" : host) + ":" + port);
	}

	/**
	 * CID を ipfs/&lt;cid&gt;/ に取得する。既にあれば取得しない。
	 *
	 * @throws IOException 取得・展開に失敗した場合（途中のファイルは消す）
	 */
	public Result fetch(String cid, Progress progress) throws IOException {
		if (!CID.matcher(cid == null ? "" : cid).matches()) {
			throw new IOException("Not an IPFS CID: " + cid);
		}
		cancelled = false;
		Path target = root.resolve(cid);
		if (Files.isDirectory(target)) {
			try (Stream<Path> s = Files.list(target)) {
				if (s.findAny().isPresent()) {
					return new Result(target, "existing", 0);
				}
			}
		}
		IOException localError = null;
		for (URI api : apis) {
			if (!isNodeAvailable(api)) {
				continue;
			}
			long total;
			try {
				total = cumulativeSize(api, cid);
			} catch (IOException e) {
				localError = e;
				Logger.getGlobal().warning("IPFS local node failed (" + api + "): " + e.getMessage());
				continue;
			}
			if (total > maxBytes) {
				throw new IOException("IPFS content is too large: " + total + " bytes (limit " + maxBytes + ")");
			}
			try {
				HttpRequest req = HttpRequest.newBuilder(api.resolve("/api/v0/get?arg=" + cid + "&archive=true"))
						.POST(HttpRequest.BodyPublishers.noBody()).build();
				return new Result(target, "local", download(req, cid, target, "local", total, progress));
			} catch (IOException e) {
				if (cancelled) {
					throw e;
				}
				localError = e;
				Logger.getGlobal().warning("IPFS local node failed (" + api + "): " + e.getMessage());
			}
		}
		String noNode = localError == null ? "No local IPFS node found. Start IPFS Desktop (or Kubo)" : null;
		if (gateway.isEmpty()) {
			throw localError != null ? localError : new IOException(noNode + ", or set an IPFS gateway.");
		}
		try {
			return fetchFromGateway(cid, target, progress);
		} catch (IOException e) {
			if (noNode == null || cancelled) {
				throw e;
			}
			throw new IOException(noNode + ". Gateway: " + e.getMessage(), e);
		}
	}

	private Result fetchFromGateway(String cid, Path target, Progress progress) throws IOException {
		URI gw;
		try {
			gw = URI.create(gateway.endsWith("/") ? gateway : gateway + "/");
		} catch (IllegalArgumentException e) {
			throw new IOException("Invalid IPFS gateway: " + gateway);
		}
		if (!"https".equalsIgnoreCase(gw.getScheme()) && !"http".equalsIgnoreCase(gw.getScheme())) {
			throw new IOException("Invalid IPFS gateway: " + gateway);
		}
		HttpRequest req = HttpRequest.newBuilder(gw.resolve("ipfs/" + cid + "?format=tar"))
				.header("Accept", "application/x-tar").GET().build();
		return new Result(target, "gateway", download(req, cid, target, "gateway", -1, progress));
	}

	private boolean isNodeAvailable(URI api) {
		try {
			HttpRequest req = HttpRequest.newBuilder(api.resolve("/api/v0/version"))
					.timeout(Duration.ofSeconds(3)).POST(HttpRequest.BodyPublishers.noBody()).build();
			return http.send(req, HttpResponse.BodyHandlers.discarding()).statusCode() == 200;
		} catch (IOException e) {
			return false;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		}
	}

	private long cumulativeSize(URI api, String cid) throws IOException {
		HttpRequest req = HttpRequest.newBuilder(api.resolve("/api/v0/files/stat?arg=/ipfs/" + cid))
				.timeout(Duration.ofMinutes(2)).POST(HttpRequest.BodyPublishers.noBody()).build();
		String body = send(req, HttpResponse.BodyHandlers.ofString()).body();
		Matcher m = Pattern.compile("\"CumulativeSize\"\\s*:\\s*(\\d+)").matcher(body);
		return m.find() ? Long.parseLong(m.group(1)) : -1;
	}

	private long download(HttpRequest req, String cid, Path target, String source, long total, Progress progress)
			throws IOException {
		HttpResponse<InputStream> res = send(req, HttpResponse.BodyHandlers.ofInputStream());
		Path partial = root.resolve(".partial-" + cid);
		deleteTree(partial);
		Files.createDirectories(partial);
		try (InputStream body = res.body()) {
			long bytes = extractTar(body, cid, partial, source, total, progress);
			deleteTree(target);
			Files.move(partial, target);
			return bytes;
		} catch (IOException | RuntimeException e) {
			deleteTree(partial);
			throw e;
		}
	}

	private <T> HttpResponse<T> send(HttpRequest req, HttpResponse.BodyHandler<T> handler) throws IOException {
		HttpResponse<T> res;
		try {
			res = http.send(req, handler);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IOException("Interrupted", e);
		}
		if (res.statusCode() != 200) {
			if (res.body() instanceof InputStream in) {
				in.close();
			}
			throw new IOException("HTTP " + res.statusCode() + " from " + req.uri().getAuthority());
		}
		return res;
	}

	/** tar を dir へ展開する。先頭の &lt;cid&gt; フォルダは取り除く。リンク等は飛ばし、外へ出る名前は拒否する */
	long extractTar(InputStream in, String cid, Path dir, String source, long total, Progress progress) throws IOException {
		Path base = dir.toAbsolutePath().normalize();
		long written = 0;
		byte[] buf = new byte[1 << 16];
		TarArchiveInputStream tar = new TarArchiveInputStream(in, StandardCharsets.UTF_8.name());
		TarArchiveEntry entry;
		while ((entry = tar.getNextEntry()) != null) {
			checkCancelled();
			String name = entry.getName().replace('\\', '/');
			if (name.startsWith("/") || name.matches("^[A-Za-z]:.*")) {
				throw new IOException("Unsafe path in IPFS archive: " + entry.getName());
			}
			List<String> parts = new ArrayList<>(List.of(name.split("/")));
			parts.removeIf(p -> p.isEmpty() || p.equals("."));
			if (!parts.isEmpty() && parts.get(0).equals(cid)) {
				parts.remove(0);
			}
			if (!entry.isDirectory() && !entry.isFile()) {
				Logger.getGlobal().warning("IPFS: skipped non-regular entry " + entry.getName());
				continue;
			}
			if (parts.isEmpty()) {
				if (entry.isDirectory()) {
					continue;
				}
				parts.add(cid);
			}
			Path out = base;
			for (String part : parts) {
				out = out.resolve(safeName(part));
			}
			if (!out.normalize().startsWith(base)) {
				throw new IOException("Unsafe path in IPFS archive: " + entry.getName());
			}
			if (entry.isDirectory()) {
				Files.createDirectories(out);
				continue;
			}
			Files.createDirectories(out.getParent());
			try (OutputStream os = Files.newOutputStream(out)) {
				int n;
				while ((n = tar.read(buf)) > 0) {
					written += n;
					if (written > maxBytes) {
						throw new IOException("IPFS content is too large (limit " + maxBytes + " bytes)");
					}
					checkCancelled();
					os.write(buf, 0, n);
					if (progress != null) {
						progress.update(source, written, total);
					}
				}
			}
		}
		return written;
	}

	/** Windows で使えない文字を _ にし、末尾の点・空白と予約名を避ける。.. は拒否 */
	static String safeName(String part) throws IOException {
		if (part.equals("..")) {
			throw new IOException("Unsafe path in IPFS archive: ..");
		}
		StringBuilder sb = new StringBuilder(part.length());
		for (char c : part.toCharArray()) {
			sb.append(c < 0x20 || "<>:\"|?*".indexOf(c) >= 0 ? '_' : c);
		}
		String s = sb.toString().replaceAll("[. ]+$", "");
		if (s.isEmpty()) {
			s = "_";
		}
		if (WINDOWS_RESERVED.matcher(s).matches()) {
			s = "_" + s;
		}
		return s;
	}

	private void checkCancelled() throws IOException {
		if (cancelled) {
			throw new IOException("Cancelled");
		}
	}

	private static int indexOfAny(String s, String chars) {
		for (int i = 0; i < s.length(); i++) {
			if (chars.indexOf(s.charAt(i)) >= 0) {
				return i;
			}
		}
		return -1;
	}

	private static void deleteTree(Path p) throws IOException {
		if (!Files.exists(p)) {
			return;
		}
		try (Stream<Path> s = Files.walk(p)) {
			for (Path q : s.sorted(Comparator.reverseOrder()).toList()) {
				Files.deleteIfExists(q);
			}
		}
	}

}
