package bms.player.beatoraja.tool;

import bms.player.beatoraja.tool.ToolRegistry.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.jar.*;
import javax.tools.JavaCompiler;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

/** Embedded panel manifest checks and class loader lifetime. The fake provider is compiled at run time. */
public final class ToolPanelHostTest {
    private static final String LOADED = "beatoraja.test.toolPanelLoaded";
    private static final String SOURCE = """
        package fake.panel;
        import bms.player.beatoraja.tool.*;
        public class %s implements ToolPanelProvider {
            static { System.setProperty("%s","1"); }
            private ToolPanelContext context;
            public javafx.scene.Node createPanel(ToolPanelContext context) {
                this.context = context;
                context.reportStatus("create "+(Thread.currentThread().getContextClassLoader()==getClass().getClassLoader()));
                %s
            }
            public void commit() { %s }
            public void dispose() { context.reportStatus("dispose"); }
        }
        """;
    private static final String COMMIT = "context.reportStatus(\"commit\");";
    private static final String SLOW_COMMIT = """
        context.reportStatus("commit-start");
        context.reportStatus("commit-end");""";

    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }

    private static String manifest(String panel) {
        return """
            {"manifestVersion":1,"id":"fake-panel","name":"Fake","version":"1.0.0","lifecycle":"persistent",
             "capabilities":{"song.download":[1]},
             "rpc":{"protocol":[1],"command":{"%s":["${java}","-version"]}},
             "panel":%s}
            """.formatted(ToolRegistry.currentOs(),panel);
    }

    private static String panel(String api, String type, String classpath) {
        return "{\"api\":"+api+",\"class\":\""+type+"\",\"classpath\":["+classpath+"]}";
    }

    private static Tool load(Path dir, String panel) throws IOException {
        Files.writeString(dir.resolve("tool.json"),manifest(panel));
        return ToolRegistry.load(dir);
    }

    private static void compile(Path sources, Path classes) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        check(compiler!=null,"JDK compiler available");
        Files.createDirectories(classes);
        Path pkg = Files.createDirectories(sources.resolve("fake/panel"));
        String group = "return new javafx.scene.Group();";
        Files.writeString(pkg.resolve("Provider.java"),SOURCE.formatted("Provider",LOADED,group,COMMIT));
        Files.writeString(pkg.resolve("Broken.java"),SOURCE.formatted("Broken",LOADED,"throw new IllegalStateException(\"broken\");",COMMIT));
        Files.writeString(pkg.resolve("Slow.java"),SOURCE.formatted("Slow",LOADED,group,SLOW_COMMIT));
        try (StandardJavaFileManager files = compiler.getStandardFileManager(null,null,null)) {
            var units = files.getJavaFileObjects(pkg.resolve("Provider.java").toFile(),pkg.resolve("Broken.java").toFile(),
                    pkg.resolve("Slow.java").toFile());
            var options = List.of("-classpath",System.getProperty("java.class.path"),"-d",classes.toString());
            check(compiler.getTask(null,files,null,options,null,units).call(),"compile fake provider");
        }
    }

    private static void jar(Path classes, Path jar) throws IOException {
        Files.createDirectories(jar.getParent());
        try (var out = new JarOutputStream(Files.newOutputStream(jar)); var paths = Files.walk(classes)) {
            for (Path file : paths.filter(Files::isRegularFile).sorted().toList()) {
                out.putNextEntry(new JarEntry(classes.relativize(file).toString().replace('\\','/')));
                Files.copy(file,out);
                out.closeEntry();
            }
        }
    }

    private static final class Context implements ToolPanelContext {
        final Tool tool;
        final List<String> events = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch commitStarted = new CountDownLatch(1);
        final CountDownLatch allowCommitFinish;
        volatile Runnable onCommitStart;
        Context(Tool tool) { this(tool,null); }
        Context(Tool tool, CountDownLatch allowCommitFinish) {
            this.tool = tool;
            this.allowCommitFinish = allowCommitFinish;
        }
        public String toolId() { return tool.id(); }
        public Path toolDirectory() { return tool.directory(); }
        public Path gameRoot() { return tool.directory().getParent().getParent(); }
        public Locale locale() { return Locale.ROOT; }
        public void reportStatus(String message) {
            events.add(message);
            if (message.equals("commit-start")) {
                commitStarted.countDown();
                Runnable hook = onCommitStart;
                if (hook!=null) hook.run();
                if (allowCommitFinish!=null) {
                    try {
                        if (!allowCommitFinish.await(5,TimeUnit.SECONDS))
                            throw new IllegalStateException("commit release timeout");
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(ex);
                    }
                }
            }
        }
        List<String> snapshot() { synchronized (events) { return List.copyOf(events); } }
    }

    // P2: close() waits for a running commit(), defers re-entrant close, and blocks post-close commits.
    private static void concurrentCommitAndClose(Tool slow) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // Commit first (deterministic overlap): close() blocks until commit is released.
            CountDownLatch release = new CountDownLatch(1);
            Context context = new Context(slow,release);
            ToolPanelLoader.MountedPanel mounted = ToolPanelLoader.mount(slow,context);
            Future<?> commit = pool.submit(() -> { mounted.commit(); return null; });
            check(context.commitStarted.await(5,TimeUnit.SECONDS),"commit started");
            Future<?> closing = pool.submit(mounted::close);
            // Give close() a chance to block on the monitor; dispose must not run yet.
            try {
                closing.get(50,TimeUnit.MILLISECONDS);
                throw new AssertionError("close returned while commit still held monitor");
            } catch (TimeoutException expectedBlocked) { /* blocked as required */ }
            check(!context.snapshot().contains("dispose"),"dispose waited while commit blocked");
            release.countDown();
            commit.get(5,TimeUnit.SECONDS);
            closing.get(5,TimeUnit.SECONDS);
            check(context.snapshot().equals(List.of("create true","commit-start","commit-end","dispose")),
                    "close waits for commit: "+context.snapshot());

            // Same-thread re-entrant close() inside commit() defers disposal until commit() exits.
            Context reentrant = new Context(slow);
            ToolPanelLoader.MountedPanel reentrantPanel = ToolPanelLoader.mount(slow,reentrant);
            reentrant.onCommitStart = reentrantPanel::close;
            reentrantPanel.commit();
            check(reentrant.snapshot().equals(List.of("create true","commit-start","commit-end","dispose")),
                    "re-entrant close deferred until commit ends: "+reentrant.snapshot());
            try {
                reentrantPanel.commit();
                throw new AssertionError("committed after deferred close");
            } catch (IOException expected) { /* closed */ }

            // Close first: commit is rejected without reaching the provider.
            context = new Context(slow);
            ToolPanelLoader.MountedPanel closed = ToolPanelLoader.mount(slow,context);
            pool.submit(closed::close).get(5,TimeUnit.SECONDS);
            Future<?> late = pool.submit(() -> { closed.commit(); return null; });
            try {
                late.get(5,TimeUnit.SECONDS);
                throw new AssertionError("committed after close");
            } catch (ExecutionException expected) {
                check(expected.getCause() instanceof IOException,"post-close commit throws IOException");
            }
            check(context.snapshot().equals(List.of("create true","dispose")),"no commit after close: "+context.snapshot());

            // Racing start: either the whole commit precedes dispose, or the commit is rejected.
            for (int i=0; i<20; i++) {
                Context race = new Context(slow);
                ToolPanelLoader.MountedPanel panel = ToolPanelLoader.mount(slow,race);
                CyclicBarrier start = new CyclicBarrier(2);
                Future<Boolean> racing = pool.submit(() -> {
                    start.await(5,TimeUnit.SECONDS);
                    try { panel.commit(); return true; } catch (IOException closedPanel) { return false; }
                });
                Future<?> closer = pool.submit(() -> {
                    start.await(5,TimeUnit.SECONDS);
                    panel.close();
                    return null;
                });
                closer.get(5,TimeUnit.SECONDS);
                List<String> expected = racing.get(5,TimeUnit.SECONDS)
                        ? List.of("create true","commit-start","commit-end","dispose")
                        : List.of("create true","dispose");
                check(race.snapshot().equals(expected),"race "+i+": "+race.snapshot());
                try {
                    panel.commit();
                    throw new AssertionError("committed after close");
                } catch (IOException expectedClosed) { /* closed */ }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("tool panel ");
        try {
            Path dir = Files.createDirectories(root.resolve("tools/fake-panel"));
            Path jar = dir.resolve("lib/fake.jar");
            Path classes = root.resolve("classes");
            compile(root.resolve("src"),classes);
            jar(classes,jar);
            Files.writeString(root.resolve("tools/escape.jar"),"outside");
            Files.writeString(dir.resolve("lib/fake.txt"),"not a jar");

            String good = panel("[1]","fake.panel.Provider","\"lib/fake.jar\"");
            Tool tool = load(dir,good);
            PanelSpec spec = tool.panel().orElseThrow();
            check(spec.supportsApi(ToolPanelProvider.API_VERSION) && spec.className().equals("fake.panel.Provider")
                    && spec.classpath().equals(List.of(jar.toAbsolutePath().normalize())),"valid panel");
            var entries = new ToolRegistry().discover(root);
            check(entries.size()==1 && entries.get(0).tool()!=null && entries.get(0).tool().panel().isPresent(),"discover panel");
            check(System.getProperty(LOADED)==null,"discovery never loads panel classes");
            check(new Tool(tool.id(),tool.name(),tool.version(),tool.directory(),tool.lifecycle(),tool.protocols(),
                    tool.capabilities(),tool.command(),tool.gui()).panel().isEmpty(),"compatible constructor");

            for (String bad : List.of(
                    panel("[1]","fake.panel.Provider","\"../escape.jar\""),
                    panel("[1]","fake.panel.Provider","\"lib/../../escape.jar\""),
                    panel("[1]","fake.panel.Provider","\"lib/fake.txt\""),
                    panel("[1]","fake.panel.Provider","\"lib/missing.jar\""),
                    panel("[1]","fake.panel.Provider",new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(jar.toAbsolutePath().toString())),
                    panel("[1]","fake.panel.Provider",""),
                    panel("[1]","Provider","\"lib/fake.jar\""),
                    panel("[1]","1fake.Provider","\"lib/fake.jar\""),
                    panel("[1]","fake..Provider","\"lib/fake.jar\""),
                    panel("[]","fake.panel.Provider","\"lib/fake.jar\""),
                    panel("[0]","fake.panel.Provider","\"lib/fake.jar\""),
                    "\"lib/fake.jar\"")) {
                Tool rejected = load(dir,bad);
                check(rejected.panel().isEmpty(),"rejected "+bad);
            }

            Tool future = load(dir,panel("[99]","fake.panel.Provider","\"lib/fake.jar\""));
            check(!future.panel().orElseThrow().supportsApi(ToolPanelProvider.API_VERSION),"api 99 parsed");
            try {
                ToolPanelLoader.mount(future,new Context(future));
                throw new AssertionError("mounted unsupported API");
            } catch (IOException expected) {
                check(expected.getMessage().contains("API"),"unsupported API rejected");
            }
            check(System.getProperty(LOADED)==null,"unsupported API never loads classes");

            Context context = new Context(tool);
            ToolPanelLoader.MountedPanel mounted = ToolPanelLoader.mount(tool,context);
            check(mounted.node()!=null && mounted.tool()==tool,"panel node");
            check(context.events.equals(List.of("create true")),"created with plugin context loader");
            mounted.commit();
            mounted.close();
            mounted.close();
            check(context.events.equals(List.of("create true","commit","dispose")),"commit and dispose once");
            try {
                mounted.commit();
                throw new AssertionError("committed closed panel");
            } catch (IOException expected) { /* closed */ }
            Files.delete(jar);
            check(!Files.exists(jar),"JAR released after close");

            jar(classes,jar);
            concurrentCommitAndClose(load(dir,panel("[1]","fake.panel.Slow","\"lib/fake.jar\"")));
            Files.delete(jar);
            check(!Files.exists(jar),"JAR released after concurrent commit and close");

            jar(classes,jar);
            Tool broken = load(dir,panel("[1]","fake.panel.Broken","\"lib/fake.jar\""));
            Context failed = new Context(broken);
            try {
                ToolPanelLoader.mount(broken,failed);
                throw new AssertionError("mounted throwing provider");
            } catch (IOException expected) {
                check(expected.getMessage().contains("broken"),"provider failure reported");
            }
            check(failed.events.equals(List.of("create true","dispose")),"failed provider disposed");
            Files.delete(jar);
            check(!Files.exists(jar),"JAR released after failure");

            jar(classes,jar);
            Tool wrong = load(dir,panel("[1]","java.lang.String","\"lib/fake.jar\""));
            try {
                ToolPanelLoader.mount(wrong,new Context(wrong));
                throw new AssertionError("mounted non-provider");
            } catch (IOException expected) { /* not a provider */ }
            Files.delete(jar);
            try {
                ToolPanelLoader.mount(tool,new Context(tool));
                throw new AssertionError("mounted removed JAR");
            } catch (IOException expected) { /* rechecked before loading */ }
        } finally {
            System.clearProperty(LOADED);
            try (var paths = Files.walk(root)) {
                for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
        System.out.println("ToolPanelHostTest passed");
    }
}
