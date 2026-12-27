package bms.player.beatoraja.tool;

import bms.player.beatoraja.tool.ToolRegistry.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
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
            public void commit() { context.reportStatus("commit"); }
            public void dispose() { context.reportStatus("dispose"); }
        }
        """;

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
        Files.writeString(pkg.resolve("Provider.java"),SOURCE.formatted("Provider",LOADED,"return new javafx.scene.Group();"));
        Files.writeString(pkg.resolve("Broken.java"),SOURCE.formatted("Broken",LOADED,"throw new IllegalStateException(\"broken\");"));
        try (StandardJavaFileManager files = compiler.getStandardFileManager(null,null,null)) {
            var units = files.getJavaFileObjects(pkg.resolve("Provider.java").toFile(),pkg.resolve("Broken.java").toFile());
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
        final List<String> events = new ArrayList<>();
        Context(Tool tool) { this.tool = tool; }
        public String toolId() { return tool.id(); }
        public Path toolDirectory() { return tool.directory(); }
        public Path gameRoot() { return tool.directory().getParent().getParent(); }
        public Locale locale() { return Locale.ROOT; }
        public void reportStatus(String message) { events.add(message); }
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
