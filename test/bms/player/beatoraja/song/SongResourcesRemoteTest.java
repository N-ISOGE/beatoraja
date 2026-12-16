package bms.player.beatoraja.song;

import java.net.URI;

/** Remote song resources stay on the chart's origin. No network access is made. */
public final class SongResourcesRemoteTest {

    public static void main(String[] args) {
        SongResource chart = SongResources.remote(URI.create("https://songs.example/pack/chart.bms"));

        check(chart.resolve("kick.wav").displayPath().equals("https://songs.example/pack/kick.wav"), "relative name");
        check(chart.resolve("sub/bg.png").displayPath().equals("https://songs.example/pack/sub/bg.png"), "sub folder");
        check(chart.resolve("../common/a.wav").displayPath().equals("https://songs.example/common/a.wav"),
                "parent on same origin is allowed");

        for (String name : new String[] {"http://other.example/x.wav", "//other.example/x.wav",
                "https://songs.example:8443/x.wav", "file:///C:/Windows/win.ini", "ftp://songs.example/x.wav"}) {
            expectIllegalArgument(() -> chart.resolve(name), "resolve " + name);
        }
        for (String uri : new String[] {"file:///C:/x.bms", "relative/x.bms", "jar:file:/x.jar!/a.bms"}) {
            expectIllegalArgument(() -> SongResources.remote(URI.create(uri)), "remote " + uri);
        }
        System.out.println("SongResourcesRemoteTest passed");
    }

    private static void expectIllegalArgument(Runnable action, String label) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError(label + ": expected IllegalArgumentException");
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError(label);
        }
    }
}
