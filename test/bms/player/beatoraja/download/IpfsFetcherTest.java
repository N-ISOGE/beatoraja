package bms.player.beatoraja.download;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;

import com.sun.net.httpserver.HttpServer;

/** CID の直接取得を、偽のローカルノードと偽のゲートウェイ（JDK の HttpServer）で確認する */
public final class IpfsFetcherTest {

	private static final String CID = "QmVa7gDobEZNitQ2hoU34Qt2YSAWimqCgKhXon71PUUcRh";
	private static Path temp;

	public static void main(String[] args) throws Exception {
		temp = Files.createTempDirectory("beatoraja-ipfs-");
		try {
			parsing();
			apiDiscovery();
			unsafeArchives();
			localNodeThenGateway();
		} finally {
			try (var paths = Files.walk(temp)) {
				for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
					Files.deleteIfExists(p);
				}
			}
		}
		System.out.println("IpfsFetcherTest passed");
	}

	private static void parsing() {
		check(CID.equals(IpfsFetcher.parseCid(" " + CID + " ")), "bare CID");
		check(CID.equals(IpfsFetcher.parseCid("/ipfs/" + CID)), "/ipfs/ path");
		check(CID.equals(IpfsFetcher.parseCid("ipfs://" + CID + "/sub")), "ipfs:// link");
		check(CID.equals(IpfsFetcher.parseCid("https://ipfs.io/ipfs/" + CID + "?filename=x")), "gateway URL");
		String v1 = "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi";
		check(v1.equals(IpfsFetcher.parseCid(v1)), "CIDv1");
		check(IpfsFetcher.parseCid("QmShort") == null, "short hash rejected");
		check(IpfsFetcher.parseCid("../" + CID) == null, "path rejected");
		check(IpfsFetcher.parseCid("") == null && IpfsFetcher.parseCid(null) == null, "empty rejected");
	}

	private static void apiDiscovery() throws Exception {
		check(URI.create("http://127.0.0.1:5002").equals(IpfsFetcher.apiFromMultiaddr("/ip4/127.0.0.1/tcp/5002")), "ip4");
		check(URI.create("http://[::1]:5001").equals(IpfsFetcher.apiFromMultiaddr("/ip6/::1/tcp/5001")), "ip6");
		check(IpfsFetcher.apiFromMultiaddr("/ip4/192.0.2.1/tcp/5001") == null, "non-loopback rejected");
		check(IpfsFetcher.apiFromMultiaddr("/dns4/example.com/tcp/5001") == null, "remote dns rejected");

		Path repo = Files.createDirectories(temp.resolve("repo"));
		Files.writeString(repo.resolve("api"), "/ip4/127.0.0.1/tcp/5002\n");
		List<URI> apis = IpfsFetcher.localApiCandidates(repo.toString(), null);
		check(apis.equals(List.of(URI.create("http://127.0.0.1:5002"), URI.create("http://127.0.0.1:5001"))),
				"api file first, then default: " + apis);
		check(IpfsFetcher.localApiCandidates(temp.resolve("none").toString(), null)
				.equals(List.of(URI.create("http://127.0.0.1:5001"))), "default only");
	}

	private static void unsafeArchives() throws Exception {
		IpfsFetcher f = new IpfsFetcher(temp.resolve("u"), List.of(), "", 64);
		Path dir = Files.createDirectories(temp.resolve("u-out"));
		check(throwsIO(() -> f.extractTar(tar(CID + "/../evil.bms", "x"), CID, dir, "t", -1, null)), "dot-dot rejected");
		check(throwsIO(() -> f.extractTar(tar("/abs.bms", "x"), CID, dir, "t", -1, null)), "absolute rejected");
		check(throwsIO(() -> f.extractTar(tar(CID + "/big.wav", "x".repeat(100)), CID, dir, "t", -1, null)),
				"size limit");
		f.extractTar(tar(CID + "/[A] B: C?/song.bms", "#TITLE"), CID, dir, "t", -1, null);
		check(Files.isRegularFile(dir.resolve("[A] B_ C_").resolve("song.bms")), "Windows-unsafe names replaced");
		check(IpfsFetcher.safeName("con.txt").equals("_con.txt") && IpfsFetcher.safeName("a. ").equals("a"),
				"reserved names and trailing dots");
	}

	private static void localNodeThenGateway() throws Exception {
		byte[] pack = tarBytes(CID + "/[Artist]Song/song.bms", "#TITLE Song");
		List<String> calls = new ArrayList<>();
		HttpServer node = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		node.createContext("/", ex -> {
			calls.add("node " + ex.getRequestMethod() + " " + ex.getRequestURI().getPath());
			byte[] body = switch (ex.getRequestURI().getPath()) {
				case "/api/v0/version" -> "{\"Version\":\"test\"}".getBytes(StandardCharsets.UTF_8);
				case "/api/v0/files/stat" -> ("{\"CumulativeSize\":" + pack.length + "}").getBytes(StandardCharsets.UTF_8);
				case "/api/v0/get" -> pack;
				default -> null;
			};
			int status = body == null ? 404 : "POST".equals(ex.getRequestMethod()) ? 200 : 405;
			ex.sendResponseHeaders(status, status == 200 ? body.length : -1);
			if (status == 200) {
				ex.getResponseBody().write(body);
			}
			ex.close();
		});
		HttpServer gw = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		gw.createContext("/", ex -> {
			calls.add("gw " + ex.getRequestMethod() + " " + ex.getRequestURI());
			boolean ok = ex.getRequestURI().toString().equals("/ipfs/" + CID + "?format=tar");
			ex.sendResponseHeaders(ok ? 200 : 404, ok ? pack.length : -1);
			if (ok) {
				ex.getResponseBody().write(pack);
			}
			ex.close();
		});
		node.start();
		gw.start();
		try {
			URI nodeUri = URI.create("http://127.0.0.1:" + node.getAddress().getPort());
			String gwUri = "http://127.0.0.1:" + gw.getAddress().getPort();
			URI dead = URI.create("http://127.0.0.1:9");

			Path root1 = temp.resolve("ipfs1");
			IpfsFetcher.Result r = new IpfsFetcher(root1, List.of(dead, nodeUri), gwUri, 1 << 20).fetch(CID, null);
			check(r.source().equals("local"), "local node used: " + r);
			check(Files.readString(root1.resolve(CID).resolve("[Artist]Song").resolve("song.bms")).equals("#TITLE Song"),
					"extracted under ipfs/<cid>/");
			check(calls.stream().noneMatch(c -> c.startsWith("gw")), "gateway not touched when node works");
			check(new IpfsFetcher(root1, List.of(nodeUri), gwUri, 1 << 20).fetch(CID, null).source().equals("existing"),
					"existing folder reused");

			Path root2 = temp.resolve("ipfs2");
			r = new IpfsFetcher(root2, List.of(dead), gwUri, 1 << 20).fetch(CID, null);
			check(r.source().equals("gateway") && Files.isRegularFile(root2.resolve(CID).resolve("[Artist]Song/song.bms")),
					"gateway fallback: " + r);

			Path root3 = temp.resolve("ipfs3");
			check(throwsIO(() -> new IpfsFetcher(root3, List.of(nodeUri), gwUri, 4).fetch(CID, null)), "stat over limit");
			check(!Files.exists(root3.resolve(CID)) && !Files.exists(root3.resolve(".partial-" + CID)),
					"nothing left after failure");
			check(calls.stream().filter(c -> c.startsWith("gw")).count() == 1, "too large is not retried on the gateway");
			String noGateway = ioMessage(() -> new IpfsFetcher(temp.resolve("ipfs4"), List.of(dead), "", 1 << 20).fetch(CID, null));
			check(noGateway.contains("Start IPFS Desktop"), "no node and no gateway explains what to do: " + noGateway);
			String refused = ioMessage(() -> new IpfsFetcher(temp.resolve("ipfs5"), List.of(dead), gwUri + "/refuse", 1 << 20)
					.fetch(CID, null));
			check(refused.contains("Start IPFS Desktop") && refused.contains("HTTP 404 from 127.0.0.1:"),
					"refused gateway keeps the node hint: " + refused);
		} finally {
			node.stop(0);
			gw.stop(0);
		}
	}

	private interface IoAction {
		void run() throws IOException;
	}

	private static String ioMessage(IoAction a) {
		try {
			a.run();
			return "";
		} catch (IOException e) {
			return e.getMessage();
		}
	}

	private static boolean throwsIO(IoAction a) {
		try {
			a.run();
			return false;
		} catch (IOException e) {
			return true;
		}
	}

	private static ByteArrayInputStream tar(String name, String content) throws IOException {
		return new ByteArrayInputStream(tarBytes(name, content));
	}

	private static byte[] tarBytes(String name, String content) throws IOException {
		ByteArrayOutputStream bos = new ByteArrayOutputStream();
		try (TarArchiveOutputStream out = new TarArchiveOutputStream(bos, StandardCharsets.UTF_8.name())) {
			out.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
			byte[] data = content.getBytes(StandardCharsets.UTF_8);
			TarArchiveEntry e = new TarArchiveEntry(name, true);
			e.setSize(data.length);
			out.putArchiveEntry(e);
			out.write(data);
			out.closeArchiveEntry();
		}
		return bos.toByteArray();
	}

	private static void check(boolean condition, String message) {
		if (!condition) {
			throw new AssertionError(message);
		}
	}
}
