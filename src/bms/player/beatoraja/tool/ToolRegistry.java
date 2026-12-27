package bms.player.beatoraja.tool;

import com.fasterxml.jackson.databind.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/** Reads metadata only. Discovery never launches commands or grants approval. */
public final class ToolRegistry {
    private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9._-]{0,63}");
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    public enum Lifecycle { PERSISTENT, ON_DEMAND }
    public static final String DIRECTORY = "tools";
    public static final String MANIFEST = "tool.json";

    private static final Pattern CLASS_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+");
    private static final long PANEL_JAR_LIMIT = 64L*1024*1024;

    /** Embedded launcher panel. Paths are absolute and inside the tool directory; nothing is loaded here. */
    public record PanelSpec(Set<Integer> apiVersions, String className, List<Path> classpath) {
        public boolean supportsApi(int version) { return apiVersions.contains(version); }
    }

    public record Tool(String id, String name, String version, Path directory,
                       Lifecycle lifecycle, Set<Integer> protocols, Map<String, Set<Integer>> capabilities,
                       List<String> command, Optional<List<String>> gui, Optional<PanelSpec> panel) {
        public Tool(String id, String name, String version, Path directory,
                    Lifecycle lifecycle, Set<Integer> protocols, Map<String, Set<Integer>> capabilities,
                    List<String> command, Optional<List<String>> gui) {
            this(id,name,version,directory,lifecycle,protocols,capabilities,command,gui,Optional.empty());
        }

        public int selectProtocol(int... supported) {
            return Arrays.stream(supported).filter(protocols::contains).max().orElse(-1);
        }

        public boolean supports(String capability, int version) {
            return capabilities.getOrDefault(capability, Set.of()).contains(version);
        }
    }

    public record Entry(String id, Tool tool, String error) {}

    public static boolean validId(String id) {
        return id != null && ID.matcher(id).matches();
    }

    public static String currentOs() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.startsWith("win")) return "windows";
        if (os.contains("mac") || os.contains("darwin")) return "macos";
        return "linux";
    }

    public static List<String> resolve(Path dir, JsonNode value, Path javaHome) {
        if (!value.isArray() || value.isEmpty() || value.size()>64)
            throw new IllegalArgumentException("Invalid command array");
        List<String> args = new ArrayList<>();
        for (JsonNode v : value) {
            if (!v.isTextual() || v.textValue().length()>4096 || v.textValue().indexOf(0)>=0)
                throw new IllegalArgumentException("Invalid command argument");
            args.add(v.textValue());
        }
        String exe = args.get(0);
        if (exe.isBlank()) throw new IllegalArgumentException("Missing executable");
        if (exe.equals("${java}") || exe.equals("java")) {
            Path java = javaHome.resolve("bin").resolve(currentOs().equals("windows") ? "java.exe" : "java");
            if (!Files.isRegularFile(java)) throw new IllegalArgumentException("Java executable not found: "+java);
            args.set(0, java.toString());
        } else if (!Path.of(exe).isAbsolute()) {
            Path local = dir.resolve(exe).normalize();
            if (!local.startsWith(dir)) throw new IllegalArgumentException("Executable outside tool directory");
            if (exe.contains("/") || exe.contains("\\") || Files.isRegularFile(local))
                args.set(0,local.toString());
        }
        return List.copyOf(args);
    }

    private static String text(JsonNode node, String key, int max) {
        String value = node.path(key).textValue();
        if (value==null || value.isBlank() || value.length()>max)
            throw new IllegalArgumentException("Invalid "+key);
        return value;
    }

    private static Set<Integer> versions(JsonNode list) {
        if (!list.isArray() || list.isEmpty() || list.size()>16)
            throw new IllegalArgumentException("Missing or invalid version list");
        Set<Integer> result = new HashSet<>();
        for (JsonNode item : list) {
            if (!item.isInt() || item.intValue()<1) throw new IllegalArgumentException("Invalid version");
            result.add(item.intValue());
        }
        return Set.copyOf(result);
    }

    // Only inspect host libraries declared by this provider. Never execute probing commands.
    private static void checkHostLibraries(Path directory, JsonNode libraries) throws IOException {
        if (!libraries.isObject() || libraries.isEmpty() || libraries.size()>8)
            throw new IOException("Invalid hostLibraries");
        Path lib = directory.resolve("../../lib").normalize();
        for (var fields = libraries.fields(); fields.hasNext();) {
            var field = fields.next();
            String name = field.getKey();
            if (!name.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,100}\\.jar")
                    || !field.getValue().asText().matches("[0-9a-f]{64}"))
                throw new IOException("Invalid host library declaration");
            Path file = lib.resolve(name);
            if (!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing lib/"+name);
            try (var input = Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)) {
                var digest = java.security.MessageDigest.getInstance("SHA-256");
                byte[] buffer = new byte[32768];
                long length = 0;
                for (int n; (n=input.read(buffer))!=-1;) {
                    if ((length+=n)>16L*1024*1024) throw new IOException("Oversized lib/"+name);
                    digest.update(buffer,0,n);
                }
                if (!HexFormat.of().formatHex(digest.digest()).equals(field.getValue().asText()))
                    throw new IOException("Unsupported lib/"+name+" (SHA-256)");
            } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
        }
    }

    /** Metadata check for a panel JAR: regular file under dir, no link on the way, bounded size. */
    static Path checkPanelJar(Path dir, Path jar) throws IOException {
        Path base = dir.toAbsolutePath().normalize(), file = jar.toAbsolutePath().normalize();
        if (!file.startsWith(base) || file.equals(base)
                || !file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
            throw new IOException("Panel classpath outside tool directory: "+jar);
        if (Files.isSymbolicLink(base)) throw new IOException("Linked tool directory: "+base);
        Path current = base;
        for (Path part : base.relativize(file)) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) throw new IOException("Linked panel classpath: "+jar);
        }
        var attributes = Files.readAttributes(file,java.nio.file.attribute.BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || attributes.size()>PANEL_JAR_LIMIT)
            throw new IOException("Missing or oversized panel JAR: "+jar);
        return file;
    }

    private static PanelSpec panel(Path dir, JsonNode node) throws IOException {
        if (!node.isObject()) throw new IllegalArgumentException("Invalid panel");
        Set<Integer> api = versions(node.path("api"));
        String type = text(node,"class",256);
        if (!CLASS_NAME.matcher(type).matches()) throw new IllegalArgumentException("Invalid panel class");
        JsonNode entries = node.path("classpath");
        if (!entries.isArray() || entries.isEmpty() || entries.size()>16)
            throw new IllegalArgumentException("Invalid panel classpath");
        List<Path> classpath = new ArrayList<>();
        for (JsonNode entry : entries) {
            String value = entry.textValue();
            if (value==null || value.isBlank() || value.length()>1024 || value.indexOf(0)>=0)
                throw new IllegalArgumentException("Invalid panel classpath entry");
            Path relative;
            try { relative = Path.of(value); }
            catch (InvalidPathException ex) { throw new IllegalArgumentException("Invalid panel classpath entry"); }
            if (relative.isAbsolute() || relative.getRoot()!=null) throw new IllegalArgumentException("Absolute panel classpath");
            for (Path part : relative)
                if (part.toString().equals("..")) throw new IllegalArgumentException("Panel classpath escapes tool directory");
            classpath.add(checkPanelJar(dir,dir.resolve(relative)));
        }
        return new PanelSpec(api,type,List.copyOf(classpath));
    }

    public static Tool load(Path directory) throws IOException {
        return load(directory,false);
    }

    private static Tool load(Path directory, boolean inspectLibraries) throws IOException {
        Path dir = directory.toAbsolutePath().normalize();
        if (dir.getParent() == null || !dir.getParent().endsWith(DIRECTORY))
            throw new IOException("Expected tools/<id>: " + dir);
        if (Files.isSymbolicLink(dir) || Files.isSymbolicLink(dir.getParent()))
            throw new IOException("Linked tool directory: "+dir);
        String id = dir.getFileName().toString();
        if (!validId(id)) throw new IllegalArgumentException("Invalid tool id: "+id);
        Path file = dir.resolve(MANIFEST);
        int limit = 1<<20;
        if (!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS) || Files.size(file)>limit)
            throw new IOException("Missing or oversized manifest: "+file);
        JsonNode root;
        try (InputStream input = Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(limit+1);
            if (bytes.length>limit) throw new IOException("Oversized manifest");
            root = JSON.readTree(bytes);
        }
        if (!root.path("manifestVersion").isInt() || root.path("manifestVersion").intValue()!=1)
            throw new IllegalArgumentException("Unsupported manifestVersion");
        String name = text(root,"name",256), version = text(root,"version",64);
        Map<String, Set<Integer>> caps = new TreeMap<>();
        // Discovery supplies launcher diagnostics. The child rechecks before class loading.
        if (inspectLibraries && root.has("hostLibraries")) checkHostLibraries(dir,root.get("hostLibraries"));
        JsonNode declared = root.path("capabilities");
        if (!declared.isObject() || declared.isEmpty()) throw new IllegalArgumentException("Missing capabilities");
        declared.fieldNames().forEachRemaining(key -> caps.put(key, versions(declared.get(key))));
        boolean oldBrewer = id.equals("bmsbrewer") && name.equals("BMSBrewer")
                && !root.has("id") && !root.has("lifecycle")
                && caps.getOrDefault("preview.generate",Set.of()).contains(1);
        if (!oldBrewer && !id.equals(text(root,"id",64))) throw new IllegalArgumentException("Tool id mismatch");
        Lifecycle lifecycle = oldBrewer ? Lifecycle.ON_DEMAND : switch (text(root,"lifecycle",32)) {
            case "persistent" -> Lifecycle.PERSISTENT;
            case "on-demand" -> Lifecycle.ON_DEMAND;
            default -> throw new IllegalArgumentException("Unknown lifecycle");
        };
        JsonNode rpc = root.path("rpc");
        Set<Integer> protocols = versions(rpc.path("protocol"));
        Path home = Path.of(System.getProperty("java.home"));
        List<String> command = resolve(dir,rpc.path("command").path(currentOs()),home);
        Optional<List<String>> gui = Optional.empty();
        if (root.path("gui").has(currentOs())) {
            try {
                gui = Optional.of(resolve(dir,root.get("gui").get(currentOs()),home));
            } catch (IllegalArgumentException ex) {
                Logger.getGlobal().warning(id+" GUI: "+ex.getMessage());
            }
        }
        Optional<PanelSpec> panel = Optional.empty();
        if (root.has("panel")) {
            try {
                panel = Optional.of(panel(dir,root.get("panel")));
            } catch (IOException | IllegalArgumentException ex) {
                Logger.getGlobal().warning(id+" panel: "+ex.getMessage());
            }
        }
        return new Tool(id,name,version,dir,lifecycle,protocols,Map.copyOf(caps),command,gui,panel);
    }

    public List<Entry> discover(Path root) throws IOException {
        Path base = root.resolve(DIRECTORY);
        if (!Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) return List.of();
        List<Entry> entries = new ArrayList<>();
        try (DirectoryStream<Path> dirs = Files.newDirectoryStream(base)) {
            for (Path dir : dirs) {
                String id = dir.getFileName().toString();
                if (!validId(id) || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)
                        || !Files.exists(dir.resolve(MANIFEST), LinkOption.NOFOLLOW_LINKS)) continue;
                try {
                    entries.add(new Entry(id, load(dir,true), null));
                } catch (IOException | IllegalArgumentException ex) {
                    entries.add(new Entry(id, null, ex.getMessage()));
                }
            }
        }
        entries.sort(Comparator.comparing(Entry::id));
        return List.copyOf(entries);
    }
}
