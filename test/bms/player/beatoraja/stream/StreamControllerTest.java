package bms.player.beatoraja.stream;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import bms.player.beatoraja.stream.command.StreamCommand;

/** Stream pipe input is untrusted: bounded lines, prefix dispatch and a well-formed log preview. */
public class StreamControllerTest {

    public static void main(String[] args) throws Exception {
        boundedLines();
        logPreview();
        pipeLoop();
        System.out.println("StreamControllerTest passed (bounded lines, overlong skip, dispatch, log preview)");
    }

    private static void boundedLines() throws IOException {
        var in = stream("a\r\nb\n\nlast");
        check("a".equals(StreamController.readLineBounded(in, 8)), "CRLF line");
        check("b".equals(StreamController.readLineBounded(in, 8)), "LF line");
        check("".equals(StreamController.readLineBounded(in, 8)), "empty line");
        check("last".equals(StreamController.readLineBounded(in, 8)), "unterminated last line");
        check(StreamController.readLineBounded(in, 8) == null, "EOF");

        var overlong = stream("123456789\nok\n");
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
        check("🎵".equals(StreamController.logPreview("🎵")), "surrogate pair kept");
        check("?".equals(StreamController.logPreview("￿")), "noncharacter replaced");
        String longLine = "z".repeat(StreamController.MAX_LOG_CHARS + 10);
        String preview = StreamController.logPreview(longLine);
        check(preview.startsWith("z".repeat(StreamController.MAX_LOG_CHARS) + "..."), "long line truncated");
        check(preview.endsWith("(" + longLine.length() + " chars)"), "original length reported");
    }

    private static void pipeLoop() throws Exception {
        List<String> received = new CopyOnWriteArrayList<>();
        StreamCommand command = new StreamCommand() {
            @Override public void run(String data) { received.add(data); }
            @Override public void dispose() { }
        };
        command.COMMAND_STRING = "!!req";
        var bytes = new ByteArrayOutputStream();
        bytes.writeBytes("!!req abc\n".getBytes(StandardCharsets.UTF_8));
        bytes.writeBytes("x".repeat(StreamController.MAX_LINE_BYTES + 1).getBytes(StandardCharsets.UTF_8));
        bytes.writeBytes("\n!!req def\r\nother\n!!reqx nope\n!!req tail".getBytes(StandardCharsets.UTF_8));
        var controller = new StreamController(null, null, () -> new ByteArrayInputStream(bytes.toByteArray()), command);
        controller.run();
        Thread reader = controller.polling;
        reader.join(10_000);
        check(!reader.isAlive(), "reader finished at EOF");
        check(List.of("abc", "def", "tail").equals(received), "dispatched " + received);
        controller.dispose();
    }

    private static ByteArrayInputStream stream(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
