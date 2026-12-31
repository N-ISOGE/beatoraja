package bms.player.beatoraja.launcher;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import com.badlogic.gdx.utils.JsonReader;
import com.badlogic.gdx.utils.JsonValue;

import bms.player.beatoraja.Config;
import bms.player.beatoraja.IRConfig;
import bms.player.beatoraja.MainController;
import bms.player.beatoraja.PlayerConfig;
import bms.player.beatoraja.ir.IRConnection;
import bms.player.beatoraja.ir.IRConnectionManager;
import bms.player.beatoraja.ir.IRResponse;
import bms.player.beatoraja.ir.IRVersionInfo;

/** ランチャーに表示する最新版の情報の取得元 / Where the launcher gets the latest version from. */
public final class VersionCheckers {

	private static VersionChecker version;

	private VersionCheckers() {
	}

	public static VersionChecker get() {
		if(version == null) {
			version = new CompositeVersionChecker();
		}
		return version;
	}

	public static void set(VersionChecker version) {
		if(version != null) {
			VersionCheckers.version = version;
		}
	}

	private static class CompositeVersionChecker implements VersionChecker {

		private String dlurl;
		private String message;

		public String getMessage() {
			if(message == null) {
				getInformation();
			}
			return message;
		}

		public String getDownloadURL() {
			if(message == null) {
				getInformation();
			}
			return dlurl;
		}

		private void getInformation() {
			VersionChecker github = new GithubVersionChecker();
			message = github.getMessage();
			dlurl = github.getDownloadURL();

			IRVersionInfo irVersion = getIRVersionInfo();
			if(irVersion != null) {
				message = getIRVersionMessage(irVersion);
				dlurl = irVersion.downloadURL;
			}
		}

		private IRVersionInfo getIRVersionInfo() {
			Config config = Config.read();
			PlayerConfig player = PlayerConfig.readPlayerConfig(config.getPlayerpath(), config.getPlayername());
			for(IRConfig irconfig : player.getIrconfig()) {
				if(irconfig == null || irconfig.getIrname() == null || irconfig.getIrname().length() == 0) {
					continue;
				}
				IRConnection ir = IRConnectionManager.getIRConnection(irconfig.getIrname());
				if(ir == null) {
					continue;
				}
				try {
					IRResponse<IRVersionInfo> response = ir.getVersionInfo(MainController.getVersion());
					if(response.isSucceeded() && response.getData() != null) {
						return response.getData();
					}
					if(response.getMessage() != null && response.getMessage().length() > 0
							&& !"Not supported".equals(response.getMessage())) {
						Logger.getGlobal().warning("IR version取得失敗 - " + irconfig.getIrname() + " : "
								+ response.getMessage());
					}
				} finally {
					IRConnectionManager.close(ir);
				}
			}
			return null;
		}

		private String getIRVersionMessage(IRVersionInfo version) {
			if(version.message != null && version.message.length() > 0) {
				return version.message;
			}
			if(version.version != null && version.version.length() > 0
					&& !MainController.getVersion().contains(version.version)) {
				return String.format("最新版[%s]を利用可能です。", version.version);
			}
			return "最新版を利用中です";
		}
	}

	static class GithubVersionChecker implements VersionChecker {
		private static final String DEFAULT_RELEASE_URL = "https://api.github.com/repos/exch-bms2/beatoraja/releases/latest";
		private static final int MAX_RELEASE_RESPONSE_BYTES = 1024 * 1024;
		private static final Pattern SAFE_VERSION = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._+-]{0,63}$");

		private final String releaseUrl;
		private String dlurl;
		private String message;

		GithubVersionChecker() {
			this(DEFAULT_RELEASE_URL);
		}

		GithubVersionChecker(String releaseUrl) {
			this.releaseUrl = releaseUrl;
		}

		public String getMessage() {
			if(message == null) {
				getInformation();
			}
			return message;
		}

		public String getDownloadURL() {
			if(message == null) {
				getInformation();
			}
			return dlurl;
		}

		private void getInformation() {
			try {
				URL url = new URL(releaseUrl);
				URLConnection connection = url.openConnection();
				connection.setConnectTimeout(5000);
				connection.setReadTimeout(5000);
				connection.setRequestProperty("Accept", "application/vnd.github+json");
				connection.setRequestProperty("User-Agent", "beatoraja-version-checker");
				final String name = normalizeVersion(getReleaseName(connection));
				if (MainController.getVersion().contains(name)) {
					message = "最新版を利用中です";
				} else {
					message = String.format("最新版[%s]を利用可能です。", name);
					dlurl = "https://mocha-repository.info/download/beatoraja" + name + ".zip";
				}
			} catch (Exception | LinkageError e) {
				Logger.getGlobal().warning("最新版URL取得時例外:" + e.getMessage());
				message = "バージョン情報を取得できませんでした";
			}
		}

		private String getReleaseName(URLConnection connection) throws IOException {
			byte[] bytes;
			try (InputStream input = connection.getInputStream()) {
				bytes = input.readNBytes(MAX_RELEASE_RESPONSE_BYTES + 1);
			}
			if (bytes.length > MAX_RELEASE_RESPONSE_BYTES) {
				throw new IOException("GitHub release response exceeds " + MAX_RELEASE_RESPONSE_BYTES + " bytes");
			}
			return parseReleaseName(new String(bytes, StandardCharsets.UTF_8));
		}

		static String parseReleaseName(String body) throws IOException {
			JsonValue root;
			try {
				root = new JsonReader().parse(body);
			} catch (RuntimeException e) {
				throw new IOException("Malformed GitHub release JSON", e);
			}
			if (root == null || !root.isObject()) {
				throw new IOException("GitHub release response is not a JSON object");
			}
			String rawName = rootString(root, "name");
			if (rawName != null && !rawName.isBlank()) {
				String trimmedName = rawName.trim();
				if (isSafeVersion(trimmedName)) {
					return normalizeVersion(trimmedName);
				}
			}
			String rawTag = rootString(root, "tag_name");
			if (rawTag != null && !rawTag.isBlank()) {
				String trimmedTag = rawTag.trim();
				if (isSafeVersion(trimmedTag)) {
					return normalizeVersion(trimmedTag);
				}
			}
			throw new IOException("GitHub release version failed validation");
		}

		static String normalizeVersion(String version) {
			if (version == null) {
				return null;
			}
			String trimmed = version.trim();
			if (trimmed.length() > 1 && (trimmed.charAt(0) == 'v' || trimmed.charAt(0) == 'V')) {
				return trimmed.substring(1);
			}
			return trimmed;
		}

		private static String rootString(JsonValue root, String key) {
			JsonValue value = root.get(key);
			return value != null && value.isString() ? value.asString() : null;
		}

		static boolean isSafeVersion(String version) {
			return version != null && !version.contains("..") && SAFE_VERSION.matcher(version).matches();
		}
	}
}
