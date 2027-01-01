package bms.player.beatoraja.download;

import java.text.MessageFormat;
import java.util.ResourceBundle;

/** ダウンロードに関する画面の文言。ランチャーと同じ {@code UIResources} の行を使う */
public final class DownloadText {

	private DownloadText() {
	}

	/** @param key {@code UIResources} のキー */
	public static String get(String key, Object... args) {
		return MessageFormat.format(ResourceBundle.getBundle("resources.UIResources").getString(key), args);
	}
}
