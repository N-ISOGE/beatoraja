package bms.player.beatoraja.download;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Logger;
import java.util.stream.Stream;

import com.badlogic.gdx.utils.JsonValue;
import com.badlogic.gdx.utils.JsonValue.ValueType;

import bms.player.beatoraja.song.SongData;

/**
 * 外部楽曲ダウンローダーへの要求を管理する。
 * <p>
 * 要求の順番待ち、同じ譜面の重複防止、同時実行数の制御、異常終了時の再起動、応答の検証を受け持つ。
 * 結果は {@link #drainEvents()} でメインスレッドが受け取り、楽曲データベースの更新を行う。
 * 仕様は {@code docs/song-downloader-protocol-ja.md} を参照。
 * </p>
 */
public final class SongDownloadService implements AutoCloseable {

	public static final int PROTOCOL_VERSION = 1;
	/** {@link #openDownloadSite} の結果。{@link DownloadText} のキー */
	public static final String NO_DOWNLOAD_SITE = "DOWNLOAD_SITE_NONE";
	public static final String DOWNLOAD_SITE_OPENED = "DOWNLOAD_SITE_OPENED";
	public static final String DOWNLOAD_SITE_NOT_OPENED = "DOWNLOAD_SITE_NOT_OPENED";
	/** 再起動だけでは直らないため、設定の確認を先に求める */
	private static final String REFUSED_TO_START = "DOWNLOAD_REFUSED";
	static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(5);
	private static final long[] RESTART_DELAYS_MS = { 1000, 5000, 30000 };
	private static final int MAX_CONCURRENT_LIMIT = 16;
	private static final int MAX_FALLBACK_URLS = 256;

	/** {@link #submit} の結果 */
	public enum SubmitResult {
		/** 要求を受け付けた */
		QUEUED,
		/** 同じ譜面を既に処理中 */
		ALREADY_QUEUED,
		/** ダウンローダーを利用できない */
		UNAVAILABLE
	}

	/** メインスレッドへ渡す出来事 */
	public sealed interface Event permits Completed, Failed, Notice, LibraryAdded {
	}

	/** ダウンロードと検証が終わった。{@code folders} を楽曲データベースへ登録する */
	public record Completed(DownloadRequest request, List<String> folders) implements Event {
	}

	public record Failed(DownloadRequest request, DownloaderException error) implements Event {
	}

	/** ダウンローダーが要求によらず楽曲を配置した（{@code library/added}）。{@code folders} を楽曲データベースへ登録する */
	public record LibraryAdded(List<String> folders) implements Event {
	}

	/** ダウンローダー自体の状態の知らせ */
	public record Notice(String message, boolean error) implements Event {
	}

	/**
	 * {@link #submitAll} の結果
	 *
	 * @param requested 新しく要求した譜面数
	 * @param active 既に処理中だった譜面数
	 * @param rejected ハッシュがない等で要求できなかった譜面数
	 */
	public record BatchResult(int requested, int active, int rejected) {
	}

	/** スキンへ渡す譜面の状態。順番（ordinal）がスキンから見える値なので、並べ替えない */
	public enum ChartStatus {
		IDLE, WAITING, DOWNLOADING, CANCELLING, REGISTERING, FAILED, UNAVAILABLE
	}

	private enum State {
		STARTING, READY, RESTARTING, DISABLED, CLOSED
	}

	private static final class Job {
		final DownloadRequest request;
		long callId = -1;
		String message;
		long receivedBytes = -1;
		long totalBytes = -1;
		/** 取り消しを送り、ダウンローダーの応答を待っている */
		boolean cancelling;

		Job(DownloadRequest request) {
			this.request = request;
		}
	}

	private final DownloaderManifest manifest;
	private final Supplier<String[]> bmsroot;
	private final String hostVersion;
	private final ScheduledExecutorService executor;
	private final Queue<Event> events = new ConcurrentLinkedQueue<>();

	// 以下は this で同期する
	private State state = State.STARTING;
	/** 無効化した理由と対処（{@link DownloadText} のキー） */
	private String disabledKey = "DOWNLOAD_DISABLED";
	private DownloaderProcess process;
	private int maxConcurrent = 1;
	private int restarts;
	private boolean started;
	private final Deque<Job> waiting = new ArrayDeque<>();
	private final Map<Long, Job> running = new HashMap<>();
	private final Map<String, String> fallbackUrls = new LinkedHashMap<>();
	/** 直近の要求が失敗した譜面のハッシュ。取り消しは含めない */
	private final Set<String> failedCharts = new HashSet<>();
	/** 受け取ったが、楽曲データベースへの登録が終わっていない要求 */
	private final List<DownloadRequest> registering = new ArrayList<>();

	/**
	 * @param bmsroot 楽曲ルートの供給元（検証のたびに参照する）
	 * @param hostVersion {@code initialize} で渡す本体のバージョン
	 */
	public SongDownloadService(DownloaderManifest manifest, Supplier<String[]> bmsroot, String hostVersion) {
		this.manifest = manifest;
		this.bmsroot = bmsroot;
		this.hostVersion = hostVersion;
		ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, r -> {
			Thread t = new Thread(r, "downloader-" + manifest.id);
			t.setDaemon(true);
			return t;
		});
		executor.setRemoveOnCancelPolicy(true);
		this.executor = executor;
	}

	/** ダウンローダーを起動する（非同期） */
	public synchronized void start() {
		if (started || state == State.CLOSED || state == State.DISABLED) return;
		started = true;
		executor.execute(this::launch);
	}

	public DownloaderManifest getManifest() {
		return manifest;
	}

	/** 要求を受け付けられる状態か（再起動中も含む） */
	public synchronized boolean isAvailable() {
		return state != State.DISABLED && state != State.CLOSED;
	}

	/**
	 * 譜面のダウンロードを要求する。
	 */
	public synchronized SubmitResult submit(DownloadRequest request) {
		if (!isAvailable()) {
			return SubmitResult.UNAVAILABLE;
		}
		if (isActive(request) || registering.stream().anyMatch(r -> r.isSameChart(request))) {
			return SubmitResult.ALREADY_QUEUED;
		}
		failedCharts.remove(request.sha256);
		failedCharts.remove(request.md5);
		waiting.add(new Job(request));
		dispatch();
		return SubmitResult.QUEUED;
	}

	/** {@link Completed} の登録処理が終わった。登録されなかった譜面は、これ以降もう一度要求できる */
	public synchronized void registered(DownloadRequest request) {
		registering.remove(request);
	}

	/**
	 * 複数の譜面（コースの不足分など）をまとめて要求する。同じ譜面は1回だけ数える。
	 */
	public synchronized BatchResult submitAll(List<SongData> songs, String tableUrl) {
		List<DownloadRequest> seen = new ArrayList<>();
		int requested = 0;
		int active = 0;
		int rejected = 0;
		for (SongData song : songs) {
			DownloadRequest request = DownloadRequest.of(song, tableUrl);
			if (request == null) {
				rejected++;
				continue;
			}
			if (seen.stream().anyMatch(r -> r.isSameChart(request))) {
				continue;
			}
			seen.add(request);
			switch (submit(request)) {
			case QUEUED -> requested++;
			case ALREADY_QUEUED -> active++;
			case UNAVAILABLE -> rejected++;
			}
		}
		return new BatchResult(requested, active, rejected);
	}

	/** 直近の要求が失敗したか。利用者が取り消した場合と、要求し直した後は false */
	public synchronized boolean isFailed(SongData song) {
		return song != null && (failedCharts.contains(lower(song.getSha256())) || failedCharts.contains(lower(song.getMd5())));
	}

	/** 譜面の要求が処理中（順番待ちを含む）か */
	public synchronized boolean isActive(SongData song) {
		return waiting.stream().anyMatch(j -> j.request.isSameChart(song))
				|| running.values().stream().anyMatch(j -> j.request.isSameChart(song));
	}

	private boolean isActive(DownloadRequest request) {
		return waiting.stream().anyMatch(j -> j.request.isSameChart(request))
				|| running.values().stream().anyMatch(j -> j.request.isSameChart(request));
	}

	/** 譜面の要求を取り消す。応答待ちなら {@code $/cancelRequest} を送る */
	public synchronized void cancel(SongData song) {
		waiting.removeIf(j -> {
			if (j.request.isSameChart(song)) {
				events.add(new Failed(j.request, new DownloaderException(DownloaderException.CANCELLED, "取り消しました")));
				return true;
			}
			return false;
		});
		if (process != null) {
			for (Job job : running.values()) {
				if (!job.cancelling && job.request.isSameChart(song)) {
					job.cancelling = true;
					process.cancel(job.callId);
				}
			}
		}
	}

	/** 直近の失敗でダウンローダーが示した、配布サイト等のURL。なければ null */
	public synchronized String getFallbackUrl(SongData song) {
		if (song == null) {
			return null;
		}
		for (String key : new String[] { lower(song.getSha256()), lower(song.getMd5()) }) {
			if (key != null && fallbackUrls.containsKey(key)) {
				return fallbackUrls.get(key);
			}
		}
		return null;
	}

	/**
	 * ダウンロードを要求できない理由として画面へ出す文言。
	 *
	 * @param downloaderId 設定されたダウンローダーの id（空なら未選択）
	 * @param service 起動したダウンローダー。見つからないか互換性がなければ null
	 * @param song 対象の楽曲。なければ null
	 */
	public static String unavailableMessage(String downloaderId, SongDownloadService service, SongData song) {
		String reason;
		if (downloaderId == null || downloaderId.isEmpty()) {
			reason = DownloadText.get("DOWNLOAD_NOT_SELECTED");
		} else if (service == null) {
			reason = DownloadText.get("DOWNLOAD_NOT_FOUND", DownloaderManifest.DEFAULT_ROOT.resolve(downloaderId)
					.resolve(DownloaderManifest.FILE_NAME).toString().replace('\\', '/'));
		} else if (!service.isAvailable()) {
			reason = service.getDisabledText();
		} else if (DownloadRequest.of(song, null) == null) {
			reason = DownloadText.get("DOWNLOAD_NO_HASH");
		} else {
			reason = DownloadText.get("DOWNLOAD_UNAVAILABLE");
		}
		return reason;
	}

	private synchronized String getDisabledText() {
		return DownloadText.get(disabledKey);
	}

	/** 失敗の理由。本体が判定した失敗は翻訳した文言、ダウンローダーの失敗は送られた文言のまま返す */
	public String errorText(DownloaderException error) {
		return switch (error.code) {
		case DownloaderException.HOST_CRASHED -> DownloadText.get("DOWNLOAD_ERROR_CRASHED");
		case DownloaderException.HOST_REJECTED -> DownloadText.get("DOWNLOAD_ERROR_REJECTED");
		case DownloaderException.HOST_UNAVAILABLE -> getDisabledText();
		default -> error.getMessage();
		};
	}

	/** 楽曲と差分の配布サイト、ダウンローダーが失敗時に示したURL（重複は除く） */
	private static List<String> downloadSites(SongDownloadService service, SongData song) {
		return Stream.of(song.getUrl(), song.getAppendurl(), service != null ? service.getFallbackUrl(song) : null)
				.filter(url -> url != null && !url.isEmpty()).distinct().toList();
	}

	/**
	 * 配布サイトをすべて開き、画面に出す結果の文言のキーを返す。
	 *
	 * @param opener URLを開き、成功したかを返す
	 */
	public static String openDownloadSite(SongDownloadService service, SongData song, Predicate<String> opener) {
		List<String> sites = downloadSites(service, song);
		if (sites.isEmpty()) {
			return NO_DOWNLOAD_SITE;
		}
		return sites.stream().filter(opener).count() > 0 ? DOWNLOAD_SITE_OPENED : DOWNLOAD_SITE_NOT_OPENED;
	}

	/** 表示する要求。選択中の譜面を優先し、なければ処理中、順番待ちの順。要求がなければ null */
	private Job shownJob(SongData selected) {
		return Stream.concat(running.values().stream(), waiting.stream())
				.filter(j -> j.request.isSameChart(selected)).findFirst()
				.orElseGet(() -> running.isEmpty() ? waiting.peekFirst() : running.values().iterator().next());
	}

	private static ChartStatus statusOf(Job job) {
		return job.cancelling ? ChartStatus.CANCELLING : job.callId < 0 ? ChartStatus.WAITING : ChartStatus.DOWNLOADING;
	}

	/** 譜面の状態 */
	public synchronized ChartStatus getStatus(SongData song) {
		Job job = shownJob(song);
		if (job != null && job.request.isSameChart(song)) {
			return statusOf(job);
		}
		if (registering.stream().anyMatch(r -> r.isSameChart(song))) {
			return ChartStatus.REGISTERING;
		}
		return !isAvailable() ? ChartStatus.UNAVAILABLE : isFailed(song) ? ChartStatus.FAILED : ChartStatus.IDLE;
	}

	/** {@link #getStatusText} が示す要求の進捗（0～100）。全体の大きさが分からなければ -1 */
	public synchronized int getProgress(SongData selected) {
		Job job = shownJob(selected);
		return job == null || job.receivedBytes < 0 || job.totalBytes <= 0 ? -1
				: (int) Math.min(100, 100.0 * job.receivedBytes / job.totalBytes);
	}

	/** 処理中と順番待ちの要求数 */
	public synchronized int getRequestCount() {
		return running.size() + waiting.size();
	}

	/**
	 * 画面に表示する進捗。処理中の要求がなければ null。
	 *
	 * @param selected 選択中の楽曲。処理中ならこの譜面の状態を優先して返す。なければ null
	 * @param cancelHint 選択中の譜面を取り消せるときに添える操作の案内。不要なら null
	 */
	public synchronized String getStatusText(SongData selected, String cancelHint) {
		Job job = shownJob(selected);
		if (job == null) {
			return null;
		}
		StringBuilder sb = new StringBuilder(DownloadText.get(switch (statusOf(job)) {
		case CANCELLING -> "DOWNLOAD_CANCELLING";
		case WAITING -> "DOWNLOAD_WAITING";
		default -> "DOWNLOAD_RUNNING";
		}, shorten(job.request.displayName())));
		int others = getRequestCount() - 1;
		if (others > 0) {
			sb.append(" (+").append(others).append(")");
		}
		// 長い進捗の文言で画面の外に出ないよう、操作の案内を先に置く
		if (cancelHint != null && !job.cancelling && job.request.isSameChart(selected)) {
			sb.append(" ").append(cancelHint);
		}
		if (job.message != null) {
			sb.append(" ").append(job.message);
		} else if (job.receivedBytes >= 0) {
			sb.append(" ").append(job.receivedBytes / (1024 * 1024)).append("MB");
			if (job.totalBytes > 0) {
				sb.append(" / ").append(job.totalBytes / (1024 * 1024)).append("MB");
			}
		}
		return sb.toString();
	}

	/** 進捗の1行に収まるよう、曲名を半角36文字分（全角は2文字と数える）までに縮める */
	private static String shorten(String name) {
		int width = 0;
		for (int i = 0; i < name.length(); i += Character.charCount(name.codePointAt(i))) {
			width += name.codePointAt(i) < 0x80 ? 1 : 2;
			if (width > 36) {
				return name.substring(0, i) + "...";
			}
		}
		return name;
	}

	/** 溜まった出来事を取り出す（メインスレッドから呼ぶ） */
	public List<Event> drainEvents() {
		List<Event> result = new ArrayList<>();
		Event e;
		while ((e = events.poll()) != null) {
			result.add(e);
		}
		return result;
	}

	/**
	 * ダウンローダーを終了させる。応答待ちの要求は破棄する。
	 */
	@Override
	public void close() {
		DownloaderProcess p;
		synchronized (this) {
			if (state == State.CLOSED) {
				return;
			}
			state = State.CLOSED;
			p = process;
			process = null;
			waiting.clear();
			running.clear();
		}
		if (p != null) {
			p.shutdown(SHUTDOWN_TIMEOUT);
		}
		executor.shutdownNow();
	}

	// ---- 以下は executor 上で動く ----

	private void launch() {
		synchronized (this) {
			if (state == State.CLOSED || state == State.DISABLED) {
				return;
			}
		}
		int protocol = manifest.selectProtocol(PROTOCOL_VERSION);
		if (protocol < 0) {
			disable("ダウンローダー " + manifest.name + " は対応していないプロトコルです",
					"DOWNLOAD_INCOMPATIBLE");
			return;
		}
		DownloaderProcess p;
		try {
			p = DownloaderProcess.start(manifest, new ProcessListener(), executor);
		} catch (IOException e) {
			Logger.getGlobal().warning("ダウンローダーを起動できません: " + manifest + " : " + e.getMessage());
			handleTermination(null, "起動できません: " + e.getMessage());
			return;
		}
		synchronized (this) {
			if (state == State.CLOSED) {
				p.shutdown(SHUTDOWN_TIMEOUT);
				return;
			}
			// close() must also own the process while initialize is still pending.
			process = p;
		}
		JsonValue result;
		try {
			result = p.call("initialize", initializeParams(protocol), DownloaderProcess.REQUEST_TIMEOUT).result()
					.get(DownloaderProcess.REQUEST_TIMEOUT.toMillis() + 1000, TimeUnit.MILLISECONDS);
		} catch (ExecutionException | TimeoutException e) {
			Throwable cause = e instanceof ExecutionException ? e.getCause() : e;
			if (cause instanceof DownloaderException de && de.code != DownloaderException.HOST_CRASHED) {
				// initialize をエラーで拒否した。再起動しても同じなので無効化する
				p.shutdown(SHUTDOWN_TIMEOUT);
				disable("ダウンローダーの初期化に失敗しました: " + de.getMessage(), REFUSED_TO_START);
			} else if (!p.isTerminated()) {
				p.shutdown(SHUTDOWN_TIMEOUT);
				handleTermination(null, "初期化に失敗しました");
			}
			// 異常終了の場合は ProcessListener が再起動を扱う
			return;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			p.shutdown(SHUTDOWN_TIMEOUT);
			return;
		}
		if (!result.isObject()) {
			p.shutdown(SHUTDOWN_TIMEOUT);
			disable("ダウンローダーの初期化応答が不正です", REFUSED_TO_START);
			return;
		}
		int concurrent = 1;
		if (result.isObject() && result.get("maxConcurrent") != null && result.get("maxConcurrent").isLong()) {
			concurrent = (int) Math.max(1, Math.min(MAX_CONCURRENT_LIMIT, result.get("maxConcurrent").asLong()));
		}
		boolean closeNow;
		synchronized (this) {
			closeNow = state == State.CLOSED;
			if (!closeNow) {
				process = p;
				maxConcurrent = concurrent;
				state = State.READY;
				Logger.getGlobal().info("ダウンローダーを起動しました: " + manifest);
				dispatch();
			}
		}
		if (closeNow) {
			p.shutdown(SHUTDOWN_TIMEOUT);
		}
	}

	private JsonValue initializeParams(int protocol) {
		JsonValue params = new JsonValue(ValueType.object);
		params.addChild("protocolVersion", new JsonValue(protocol));
		JsonValue host = new JsonValue(ValueType.object);
		host.addChild("name", new JsonValue("beatoraja"));
		host.addChild("version", new JsonValue(hostVersion));
		params.addChild("host", host);
		params.addChild("locale", new JsonValue(Locale.getDefault().toLanguageTag()));
		JsonValue roots = new JsonValue(ValueType.array);
		String[] configured = bmsroot.get();
		if (configured != null) {
			for (String r : configured) {
				if (r == null || r.isBlank()) {
					continue;
				}
				try {
					roots.addChild(new JsonValue(java.nio.file.Paths.get(r).toAbsolutePath().normalize().toString()));
				} catch (RuntimeException e) {
					// 不正なパスは渡さない
				}
			}
		}
		params.addChild("bmsRoots", roots);
		JsonValue capabilities = new JsonValue(ValueType.object);
		capabilities.addChild("libraryAdded", new JsonValue(true));
		params.addChild("capabilities", capabilities);
		return params;
	}

	/** this で同期した状態で呼ぶ */
	private void dispatch() {
		// 異常終了した直後は再起動を待つ（順番待ちの要求は失敗させない）
		if (state != State.READY || process == null || process.isTerminated()) {
			return;
		}
		while (running.size() < maxConcurrent && !waiting.isEmpty()) {
			Job job = waiting.pollFirst();
			DownloaderProcess.Call call = process.call("download", job.request.toParams(), null);
			job.callId = call.id();
			running.put(call.id(), job);
			Logger.getGlobal().info("ダウンロード要求: " + job.request.displayName());
			call.result().whenCompleteAsync((result, error) -> finish(job, result, error), executor);
		}
	}

	private void finish(Job job, JsonValue result, Throwable error) {
		Event event;
		if (error != null) {
			Throwable cause = error instanceof java.util.concurrent.CompletionException && error.getCause() != null
					? error.getCause() : error;
			DownloaderException de = cause instanceof DownloaderException d ? d
					: new DownloaderException(DownloaderException.HOST_CRASHED, String.valueOf(cause));
			event = new Failed(job.request, de);
		} else {
			try {
				event = new Completed(job.request, DownloadedChartValidator.validate(result, bmsroot.get(), job.request));
			} catch (DownloaderException e) {
				event = new Failed(job.request, e);
			}
		}
		synchronized (this) {
			running.remove(job.callId);
			if (state == State.CLOSED) {
				return;
			}
			// 取り消しを求めた後の失敗は、ダウンローダーがどのコードで応答しても取り消しとして扱う
			if (job.cancelling && event instanceof Failed f && f.error.code != DownloaderException.CANCELLED) {
				Logger.getGlobal().info("取り消し中に届いた失敗: code " + f.error.code);
				event = new Failed(job.request, new DownloaderException(DownloaderException.CANCELLED, f.error.getMessage()));
			}
			if (event instanceof Failed f) {
				rememberFallback(job.request, f.error.fallbackUrl);
				if (f.error.code != DownloaderException.CANCELLED) {
					for (String key : new String[] { job.request.sha256, job.request.md5 }) {
						if (key != null) {
							failedCharts.add(key);
						}
					}
				}
				Logger.getGlobal().warning("ダウンロード失敗: " + job.request.displayName() + " : " + f.error.getMessage()
						+ " (code " + f.error.code + ")");
			} else {
				registering.add(job.request);
				Logger.getGlobal().info("ダウンロード完了: " + job.request.displayName());
			}
			events.add(event);
			dispatch();
		}
	}

	private void rememberFallback(DownloadRequest request, String url) {
		if (url == null) {
			return;
		}
		for (String key : new String[] { request.sha256, request.md5 }) {
			if (key != null) {
				fallbackUrls.remove(key);
				fallbackUrls.put(key, url);
			}
		}
		while (fallbackUrls.size() > MAX_FALLBACK_URLS) {
			fallbackUrls.remove(fallbackUrls.keySet().iterator().next());
		}
	}

	private void handleTermination(DownloaderProcess source, String reason) {
		long delay;
		synchronized (this) {
			if (state == State.CLOSED || state == State.DISABLED) {
				return;
			}
			if (source != null && process != null && source != process) {
				return;
			}
			process = null;
			if (restarts >= RESTART_DELAYS_MS.length) {
				delay = -1;
			} else {
				delay = RESTART_DELAYS_MS[restarts++];
				state = State.RESTARTING;
			}
		}
		if (delay < 0) {
			disable("ダウンローダーが繰り返し異常終了したため無効化しました: " + reason, null);
			return;
		}
		Logger.getGlobal().warning("ダウンローダーを " + delay + "ms 後に再起動します: " + reason);
		try {
			executor.schedule(this::launch, delay, TimeUnit.MILLISECONDS);
		} catch (RejectedExecutionException e) {
			// 終了中
		}
	}

	/** @param key 画面に出す理由と対処（{@link DownloadText} のキー）。null なら再起動を促す既定の文言 */
	private void disable(String message, String key) {
		List<Job> dropped;
		synchronized (this) {
			if (state == State.CLOSED) {
				return;
			}
			state = State.DISABLED;
			if (key != null) {
				disabledKey = key;
			}
			dropped = new ArrayList<>(waiting);
			waiting.clear();
			for (Job job : dropped) {
				events.add(new Failed(job.request, new DownloaderException(DownloaderException.HOST_UNAVAILABLE, message)));
			}
			events.add(new Notice(getDisabledText(), true));
		}
		Logger.getGlobal().warning(message);
	}

	private static String lower(String s) {
		return s == null || s.isEmpty() ? null : s.toLowerCase(Locale.ROOT);
	}

	private final class ProcessListener implements DownloaderProcess.Listener {
		@Override
		public void onProgress(long requestId, JsonValue params) {
			synchronized (SongDownloadService.this) {
				Job job = running.get(requestId);
				if (job == null) {
					return;
				}
				JsonValue received = params.get("receivedBytes");
				JsonValue total = params.get("totalBytes");
				job.receivedBytes = received != null && received.isLong() ? received.asLong() : -1;
				job.totalBytes = total != null && total.isLong() ? total.asLong() : -1;
				String message = DownloaderProcess.string(params.get("message"));
				job.message = message != null ? DownloaderProcess.truncate(message.replaceAll("\\p{Cntrl}", " "), 200) : null;
			}
		}

		@Override
		public void onLibraryAdded(JsonValue params) {
			List<String> folders = DownloadedChartValidator.addedFolders(params, bmsroot.get());
			if (!folders.isEmpty()) {
				events.add(new LibraryAdded(folders));
			}
		}

		@Override
		public void onTerminated(DownloaderProcess source, String reason) {
			handleTermination(source, reason);
		}
	}
}
