package bms.player.beatoraja.external;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

import bms.player.beatoraja.song.SongData;
import com.badlogic.gdx.utils.Json;

import bms.player.beatoraja.*;
import bms.player.beatoraja.TableData.TableFolder;

/**
 * BMS Searchアクセス用クラス
 * @see <a href="https://bmssearch.stoplight.io/docs/bmssearch-api/YXBpOjg0MzMw-bms-search-api">bmssearch-api</a>
 * @author exch
 */
public class BMSSearchAccessor extends TableDataAccessor.TableAccessor {
	private static String API_STRING = "https://api.bmssearch.net/v1/bmses/search?orderBy=PUBLISHED&orderDirection=DESC&limit=20";
	private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
	private static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024;
	private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NORMAL).build();
	private static final ScheduledExecutorService BODY_TIMEOUT = Executors.newSingleThreadScheduledExecutor(task -> {
		Thread thread = new Thread(task, "bms-search-http-body-timeout");
		thread.setDaemon(true);
		return thread;
	});

	private String tabledir;

	public BMSSearchAccessor(String tabledir) {
		super("BMS Search");
		this.tabledir = tabledir;
	}

	/**
	 * 新着譜面を取得する。一覧を取れなかったとき、曲が 1 つも取れなかったときは null を返し、保存済みの一覧を残す。
	 * 一部の曲の取得に失敗したときは、その曲を除いた一覧を返す。
	 * Returns null, keeping the saved table, when nothing usable was fetched; a song that fails is left out.
	 */
	public TableData read() {
		final BMSSearchElement[] elements;
		try (InputStream input = open(BMSSearchAccessor.API_STRING)) {
			Json json = new Json();
			json.setIgnoreUnknownFields(true);
			elements = json.fromJson(BMSSearchElement[].class, input);
		} catch (Exception e) {
			Logger.getGlobal().severe("BMS Search更新中の例外:" + e.getMessage());
			return null;
		}
		if (elements == null) {
			return null;
		}

		List<SongData> songs = new ArrayList<SongData>();
		int failures = 0;
		for (BMSSearchElement element : elements) {
			if (element == null) {
				continue;
			}
			SongData song = new SongData();
			song.setTitle(element.getTitle());
			song.setArtist(element.getArtist());
			song.setGenre(element.getGenre());
			if (element.getDownloads() != null && element.getDownloads().length > 0 && element.getDownloads()[0] != null) {
				song.setUrl(element.getDownloads()[0].getUrl());
			}

			// MD5取得処理
			String safeId = pathSegment(element.getId());
			if (safeId == null) {
				failures++;
				Logger.getGlobal().warning("BMS Searchの譜面 ID が不正です: " + element.getTitle());
				continue;
			}
			try (InputStream bmsInput = open("https://api.bmssearch.net/v1/bmses/" + safeId + "/patterns?limit=1")) {
				Json _json = new Json();
				_json.setIgnoreUnknownFields(true);
				BMSPatterns[] patterns = _json.fromJson(BMSPatterns[].class, bmsInput);
				if (patterns != null && patterns.length > 0 && patterns[0] != null && patterns[0].getFile() != null) {
					song.setMd5(patterns[0].getFile().getHashMd5());
				}
			} catch (Exception e) {
				failures++;
				Logger.getGlobal().warning("BMS Searchの譜面情報を取得できません: " + element.getTitle() + " : " + e.getMessage());
				continue;
			}
			// ハッシュのない曲は難易度表として使えない。 / A song without a hash cannot be listed.
			if (song.validate()) {
				songs.add(song);
			}
		}
		if (songs.isEmpty()) {
			Logger.getGlobal().warning("BMS Searchから曲を取得できませんでした。保存済みの一覧を使います");
			return null;
		}

		TableData td = new TableData();
		TableFolder tdenew = new TableFolder();
		tdenew.setName("New");
		tdenew.setSong(songs.toArray(new SongData[songs.size()]));
		td.setFolder(new TableFolder[] { tdenew });
		td.setName("BMS Search");
		Logger.getGlobal().info("BMS Search取得完了" + (failures > 0 ? " (" + failures + "曲は取得失敗)" : ""));
		return td;
	}

	/**
	 * 応答の ID を URL の 1 区画として使えるときだけ符号化して返す。 / Returns the response ID encoded as one URL path
	 * segment, or null when it could leave that segment.
	 */
	static String pathSegment(String id) {
		if (id == null) {
			return null;
		}
		String trimmed = id.trim();
		if (trimmed.isEmpty() || trimmed.contains("..") || trimmed.chars().anyMatch(c -> c == '/' || c == '\\'
				|| c == '?' || c == '#' || Character.isISOControl(c))) {
			return null;
		}
		return URLEncoder.encode(trimmed, StandardCharsets.UTF_8).replace("+", "%20");
	}

	/**
	 * URL を開く。テストで差し替える。応答は信頼せず、http(s)・時間・大きさを制限して読み切る。
	 * Opens a URL; replaced in tests. The response is untrusted: http(s) only, bounded in time and size.
	 */
	protected InputStream open(String url) throws IOException {
		final URI uri;
		try {
			uri = URI.create(url);
		} catch (IllegalArgumentException e) {
			throw new IOException("Invalid BMS Search URL: " + url, e);
		}
		String scheme = uri.getScheme();
		if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme) || uri.getHost() == null) {
			throw new IOException("Unsupported BMS Search URL: " + url);
		}
		HttpRequest request = HttpRequest.newBuilder(uri).timeout(REQUEST_TIMEOUT)
				.header("User-Agent", "beatoraja").header("Accept", "application/json").GET().build();
		final HttpResponse<InputStream> response;
		try {
			response = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofInputStream());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new InterruptedIOException("BMS Search request interrupted");
		}
		long deadline = System.nanoTime() + REQUEST_TIMEOUT.toNanos();
		try (InputStream body = response.body()) {
			if (response.statusCode() < 200 || response.statusCode() >= 300) {
				throw new IOException("HTTP " + response.statusCode());
			}
			// 止まった本文も期限で閉じる / A stalled body is closed at the deadline
			AtomicBoolean timedOut = new AtomicBoolean();
			ScheduledFuture<?> timeout = BODY_TIMEOUT.schedule(() -> {
				timedOut.set(true);
				try { body.close(); } catch (IOException ignored) { }
			}, Math.max(1L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
			try {
				byte[] bytes = body.readNBytes(MAX_RESPONSE_BYTES + 1);
				if (timedOut.get()) throw new HttpTimeoutException("BMS Search response timed out");
				if (bytes.length > MAX_RESPONSE_BYTES) throw new IOException("BMS Search response exceeds " + MAX_RESPONSE_BYTES + " bytes");
				return new ByteArrayInputStream(bytes);
			} catch (IOException e) {
				if (timedOut.get() && !(e instanceof HttpTimeoutException)) {
					throw (IOException) new HttpTimeoutException("BMS Search response timed out").initCause(e);
				}
				throw e;
			} finally {
				timeout.cancel(false);
			}
		}
	}

	@Override
	public void write(TableData td) {
		new TableDataAccessor(tabledir).write(td);
	}

	public static class BMSSearchElement {

		private String id;
		private String title;
		private String genre;
		private String artist;
		private Downloads[] downloads;

		public String getId() {
			return id;
		}

		public void setId(String id) {
			this.id = id;
		}

		public String getTitle() {
			return title;
		}

		public void setTitle(String title) {
			this.title = title;
		}

		public String getGenre() {
			return genre;
		}

		public void setGenre(String genre) {
			this.genre = genre;
		}

		public Downloads[] getDownloads() {
			return downloads;
		}

		public void setDownloads(Downloads[] downloads) {
			this.downloads = downloads;
		}

		public String getArtist() {
			return artist;
		}

		public void setArtist(String artist) {
			this.artist = artist;
		}
	}

	public static class Downloads {
		private String url;
		private String description;

		public String getUrl() {
			return url;
		}

		public void setUrl(String url) {
			this.url = url;
		}

		public String getDescription() {
			return description;
		}

		public void setDescription(String description) {
			this.description = description;
		}
	}

	public static class BMSPatterns {
		private BMSPatternsFile file;

		public BMSPatternsFile getFile() {
			return file;
		}

		public void setFile(BMSPatternsFile file) {
			this.file = file;
		}
	}

	public static class BMSPatternsFile {
		private String hashMd5;

		public String getHashMd5() {
			return hashMd5;
		}

		public void setHashMd5(String hashMd5) {
			this.hashMd5 = hashMd5;
		}
	}
}
