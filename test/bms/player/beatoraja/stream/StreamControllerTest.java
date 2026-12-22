package bms.player.beatoraja.stream;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PipedReader;
import java.io.PipedWriter;
import java.io.StringReader;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import bms.player.beatoraja.MainController;
import bms.player.beatoraja.MainState;
import bms.player.beatoraja.PlayerConfig;
import bms.player.beatoraja.input.KeyboardQueueTestSupport;
import bms.player.beatoraja.select.MusicSelector;
import bms.player.beatoraja.stream.command.StreamCommand;

/** A request pipe that stays silent must hold neither the start nor the end of the game. */
public final class StreamControllerTest {

	public static void main(String[] args) throws Exception {
		var main = KeyboardQueueTestSupport.allocate(MainController.class);
		KeyboardQueueTestSupport.set(main, MainController.class, "player", new PlayerConfig());
		var select = KeyboardQueueTestSupport.allocate(MusicSelector.class);
		KeyboardQueueTestSupport.set(select, MainState.class, "main", main);

		var writer = new PipedWriter();
		var controller = new StreamController(select, null, new BufferedReader(new PipedReader(writer)));
		within("Starts while nothing is sent", controller::run);
		var received = new CountDownLatch(2);
		controller.commands = new StreamCommand[] { new StreamCommand() {
			{ COMMAND_STRING = "!!req"; }
			@Override public void run(String data) { received.countDown(); throw new IllegalStateException("Synthetic command failure"); }
			@Override public void dispose() { }
		} };
		writer.write("!!req a\n!!req b\n");
		writer.flush();
		check(received.await(5, TimeUnit.SECONDS), "A failed command does not stop the next one");
		within("Ends while nothing is sent", controller::dispose);

		within("Without a pipe", () -> {
			var none = new StreamController(select, null, null);
			none.run();
			none.dispose();
		});
		boundedLines();
		logPreview();
		prefixDispatch(select);
		System.out.println("StreamControllerTest passed");
		System.exit(0);
	}

	/** 信頼しないパイプの行は長さで区切り、長すぎる行だけを捨てる。 / Untrusted pipe lines are bounded; only an overlong line is dropped. */
	private static void boundedLines() throws IOException {
		var in = new StringReader("a\r\nb\n\nlast");
		check("a".equals(StreamController.readLineBounded(in, 8)), "CRLF line");
		check("b".equals(StreamController.readLineBounded(in, 8)), "LF line");
		check("".equals(StreamController.readLineBounded(in, 8)), "empty line");
		check("last".equals(StreamController.readLineBounded(in, 8)), "unterminated last line");
		check(StreamController.readLineBounded(in, 8) == null, "EOF");

		var overlong = new StringReader("123456789\nok\n");
		try {
			StreamController.readLineBounded(overlong, 8);
			throw new AssertionError("overlong line accepted");
		} catch (IOException expected) {
		}
		check("ok".equals(StreamController.readLineBounded(overlong, 8)), "line after overlong line");
	}

	private static void logPreview() {
		check("!!req abc".equals(StreamController.logPreview("!!req abc")), "plain text kept");
		check("a?b?c".equals(StreamController.logPreview("a\u0001b\rc")), "controls replaced");
		check("x?y".equals(StreamController.logPreview("x\uD800y")), "lone surrogate replaced");
		check("\uD83C\uDFB5".equals(StreamController.logPreview("\uD83C\uDFB5")), "surrogate pair kept");
		check("?".equals(StreamController.logPreview("\uFFFF")), "noncharacter replaced");
		String longLine = "z".repeat(StreamController.MAX_LOG_CHARS + 10);
		String preview = StreamController.logPreview(longLine);
		check(preview.startsWith("z".repeat(StreamController.MAX_LOG_CHARS) + "..."), "long line truncated");
		check(preview.endsWith("(" + longLine.length() + " chars)"), "original length reported");
	}

	/** 行頭が「!!req 」の行だけが命令になる。 / Only a line starting with "!!req " runs the command. */
	private static void prefixDispatch(MusicSelector select) throws Exception {
		List<String> received = new ArrayList<>();
		var controller = new StreamController(select, null, null);
		controller.commands = new StreamCommand[] { new StreamCommand() {
			{ COMMAND_STRING = "!!req"; }
			@Override public void run(String data) { received.add(data); }
			@Override public void dispose() { }
		} };
		for (String line : new String[] { "!!req abc", "other", "x !!req nope", "!!reqx nope", "!!req tail" }) {
			controller.execute(line);
		}
		check(List.of("abc", "tail").equals(received), "dispatched " + received);
	}

	private static void within(String name, Runnable action) throws Exception {
		var thread = new Thread(action);
		thread.setDaemon(true);
		thread.start();
		thread.join(Duration.ofSeconds(5).toMillis());
		check(!thread.isAlive(), name);
	}

	private static void check(boolean condition, String message) {
		if (!condition) throw new AssertionError(message);
	}
}
