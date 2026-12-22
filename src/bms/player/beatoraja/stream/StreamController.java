package bms.player.beatoraja.stream;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.io.Reader;
import java.util.logging.Level;
import java.util.logging.Logger;

import bms.player.beatoraja.MessageRenderer;
import bms.player.beatoraja.select.MusicSelector;
import bms.player.beatoraja.stream.command.StreamCommand;
import bms.player.beatoraja.stream.command.StreamRequestCommand;

/**
 * beatoraja パイプで受け取った文字列処理
 */
public class StreamController {
    /** パイプの入力は信頼しない。 / Pipe input is untrusted. */
    static final int MAX_LINE_CHARS = 64 * 1024;
    static final int MAX_LOG_CHARS = 128;

    private static final class LineTooLongException extends IOException {
    }

    StreamCommand[] commands;
    BufferedReader pipeBuffer;
    Thread polling;
    boolean isActive = false;
    MusicSelector selector;
    MessageRenderer notifier;

    public StreamController(MusicSelector selector, MessageRenderer notifier) {
        this(selector, notifier, openPipe());
    }

    /** @param pipe パイプが開けなければ null */
    StreamController(MusicSelector selector, MessageRenderer notifier, BufferedReader pipe) {
        this.selector = selector;
        this.notifier = notifier;
        commands = new StreamCommand[] { new StreamRequestCommand(this.selector, this.notifier) };
        pipeBuffer = pipe;
        if (pipe != null) {
            isActive = true;
        } else {
            dispose();
        }
    }

    private static BufferedReader openPipe() {
        try {
            return new BufferedReader(new FileReader("\\\\.\\pipe\\beatoraja"));
        } catch (IOException e) {
            Logger.getGlobal().warning("リクエスト用のパイプを開けません : " + e.getMessage());
            return null;
        }
    }

    public void run() {
        if (pipeBuffer == null) {
            return;
        }
        polling = new Thread(() -> {
            try {
                while (!Thread.interrupted()) {
                    String line;
                    try {
                        line = readLineBounded(pipeBuffer, MAX_LINE_CHARS);
                    } catch (LineTooLongException e) {
                        Logger.getGlobal().warning("Stream pipe line exceeded " + MAX_LINE_CHARS + " chars; skipping line");
                        continue;
                    }
                    if (line == null) {
                        break;
                    }
                    Logger.getGlobal().info("受信:" + logPreview(line));
                    try {
                        execute(line);
                    } catch (RuntimeException e) {
                        Logger.getGlobal().log(Level.WARNING, "リクエストを処理できませんでした", e);
                    }
                }
            } catch (IOException e) {
                Logger.getGlobal().warning("リクエスト用のパイプを読めなくなりました : " + e.getMessage());
            }
        }, "stream-pipe");
        // 何も送られてこないパイプの readLine は中断できない。 / A read from a silent pipe cannot be interrupted.
        polling.setDaemon(true);
        polling.start();
    }

    public void dispose() {
        final boolean reading = polling != null && polling.isAlive();
        if (polling != null) {
            polling.interrupt();
            polling = null;
        }
        // 読み込み中の BufferedReader を閉じると、次の行が届くまで待たされる。 / Closing while a read is in progress waits for the next line.
        if (pipeBuffer != null && !reading) {
            try {
                pipeBuffer.close();
            } catch (Exception e) {
                e.printStackTrace();
            }
        }
        for(int i = 0; i < commands.length; i++) {
            commands[i].dispose();
        }
        Logger.getGlobal().info("パイプリソース破棄完了");
    }

    /** 行頭の「命令 + 空白」だけを命令とみなす。 / Only a line that starts with "command + space" runs that command. */
    void execute(String line) {
        for(int i = 0; i < commands.length; i++) {
            String prefix = commands[i].COMMAND_STRING + " ";
            if (line.startsWith(prefix)) {
                commands[i].run(line.substring(prefix.length()));
            }
        }
    }

    /** 長すぎる行は行末まで読み捨てて {@link LineTooLongException} を投げる。 / An overlong line is discarded up to its end. */
    static String readLineBounded(Reader in, int maxChars) throws IOException {
        StringBuilder out = new StringBuilder(128);
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') {
                return stripCarriageReturn(out);
            }
            if (out.length() >= maxChars) {
                while ((c = in.read()) != -1 && c != '\n') {
                    // 残りを捨てる / discard the rest of the line
                }
                throw new LineTooLongException();
            }
            out.append((char) c);
        }
        return out.length() == 0 ? null : stripCarriageReturn(out);
    }

    private static String stripCarriageReturn(StringBuilder line) {
        int length = line.length();
        return length > 0 && line.charAt(length - 1) == '\r' ? line.substring(0, length - 1) : line.toString();
    }

    /** XML ログを壊さないよう、短くして危険な文字を置き換える。 / Keeps the XML log well-formed and short. */
    static String logPreview(String line) {
        int limit = Math.min(line.length(), MAX_LOG_CHARS);
        StringBuilder out = new StringBuilder(limit + 16);
        for (int i = 0; i < limit; i++) {
            char c = line.charAt(i);
            boolean pairedSurrogate = Character.isHighSurrogate(c) ? i + 1 < limit && Character.isLowSurrogate(line.charAt(i + 1))
                    : Character.isLowSurrogate(c) && i > 0 && Character.isHighSurrogate(line.charAt(i - 1));
            boolean unsafe = Character.isISOControl(c) || c == '\uFFFE' || c == '\uFFFF'
                    || (Character.isSurrogate(c) && !pairedSurrogate);
            out.append(unsafe ? '?' : c);
        }
        if (line.length() > limit) {
            out.append("...(").append(line.length()).append(" chars)");
        }
        return out.toString();
    }

}
