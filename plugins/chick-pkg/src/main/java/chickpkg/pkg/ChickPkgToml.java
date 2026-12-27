package chickpkg.pkg;

import chickpkg.ipfs.KuboClient;
import chickpkg.ipfs.PathSafety;
import chickpkg.toml.MiniToml;

import java.io.IOException;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Human-authored package metadata (./chick-pkg.toml, schema = 1).
 * Minimal ~7-line package root definition with optional [bga], [preserve], [sabun],
 * [ignore], and [[subpackages]] compositional extensions.
 */
public final class ChickPkgToml {
    public static final int SCHEMA_VERSION = 1;
    public static final String FILE_NAME = "chick-pkg.toml";
    private static final Pattern ID_PATTERN = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");
    private static final Pattern VERSION_PATTERN = Pattern.compile("\\d{8}(?:-[A-Za-z0-9._-]+)?");

    public enum KeyScope {
        publisher, package_scope;

        public String wireValue() {
            return this == publisher ? "publisher" : "package";
        }

        public static KeyScope parse(String raw) throws IOException {
            if (raw == null || raw.isBlank()) return publisher;
            return parseOptional(raw);
        }

        /** Returns null when omitted/blank so callers can inherit the signing key's scope. */
        public static KeyScope parseOptional(String raw) throws IOException {
            if (raw == null || raw.isBlank()) return null;
            String v = raw.trim().toLowerCase(Locale.ROOT);
            if ("publisher".equals(v)) return publisher;
            if ("package".equals(v)) return package_scope;
            throw new IOException("Invalid key_scope (expected 'publisher' or 'package'): " + raw);
        }
    }

    /**
     * Compositional subpackage reference:
     * - Fixed snapshot: cid is set (parent signature covers exact child CID)
     * - Dynamic tracking: ipns or publicKey is set (child updates verified by chained signature)
     */
    public record SubpackageRef(
            String id,
            String path,
            String cid,
            String ipns,
            String publicKey
    ) {
        public boolean isPinned() { return cid != null && !cid.isBlank(); }
        public boolean isDynamic() { return !isPinned() && ((ipns != null && !ipns.isBlank()) || (publicKey != null && !publicKey.isBlank())); }
    }

    public final int schema;
    public final String id;
    public final String name;
    public final String version;
    public final List<String> authors;
    public final String event;
    public final boolean preserveStagefile;
    public final boolean absorbNested;
    /** Nullable when omitted in chick-pkg.toml so signing inherits the selected key's scope. */
    public final KeyScope keyScope;
    public final List<String> bgaIncludeGlobs;
    public final List<String> bgaExcludeGlobs;
    public final List<String> preserveGlobs;
    public final List<String> sabunTargetOrgMd5;
    public final List<String> ignorePatterns;
    public final List<SubpackageRef> subpackages;

    public ChickPkgToml(
            int schema,
            String id,
            String name,
            String version,
            List<String> authors,
            String event,
            boolean preserveStagefile,
            List<String> bgaIncludeGlobs,
            List<String> bgaExcludeGlobs,
            List<String> preserveGlobs,
            List<String> sabunTargetOrgMd5
    ) {
        this(schema, id, name, version, authors, event, preserveStagefile, false, null,
                bgaIncludeGlobs, bgaExcludeGlobs, preserveGlobs, sabunTargetOrgMd5, List.of(), List.of());
    }

    public ChickPkgToml(
            int schema,
            String id,
            String name,
            String version,
            List<String> authors,
            String event,
            boolean preserveStagefile,
            boolean absorbNested,
            KeyScope keyScope,
            List<String> bgaIncludeGlobs,
            List<String> bgaExcludeGlobs,
            List<String> preserveGlobs,
            List<String> sabunTargetOrgMd5,
            List<String> ignorePatterns,
            List<SubpackageRef> subpackages
    ) {
        this.schema = schema;
        this.id = id;
        this.name = name;
        this.version = version;
        this.authors = List.copyOf(authors);
        this.event = event;
        this.preserveStagefile = preserveStagefile;
        this.absorbNested = absorbNested;
        this.keyScope = keyScope;
        this.bgaIncludeGlobs = List.copyOf(bgaIncludeGlobs);
        this.bgaExcludeGlobs = List.copyOf(bgaExcludeGlobs);
        this.preserveGlobs = List.copyOf(preserveGlobs);
        this.sabunTargetOrgMd5 = List.copyOf(sabunTargetOrgMd5);
        this.ignorePatterns = List.copyOf(ignorePatterns);
        this.subpackages = List.copyOf(subpackages);
    }

    public static ChickPkgToml parse(String tomlText) throws IOException {
        Map<String, Object> root = MiniToml.parse(tomlText);
        Long schema = MiniToml.asLong(root, "schema");
        if (schema == null || schema.intValue() != SCHEMA_VERSION) {
            throw new IOException("Unsupported chick-pkg.toml schema: " + schema);
        }
        String id = MiniToml.asString(root, "id");
        if (id == null || !ID_PATTERN.matcher(id).matches()) {
            throw new IOException("Invalid chick-pkg.toml id (expected lowercase [a-z0-9-]): " + id);
        }
        String rawName = MiniToml.asString(root, "name");
        String name = PathSafety.validatePackageName(rawName == null || rawName.isBlank() ? id : rawName);

        String version = Optional.ofNullable(MiniToml.asString(root, "version")).orElse("").trim();
        if (!version.isEmpty() && !VERSION_PATTERN.matcher(version).matches()) {
            throw new IOException("Invalid chick-pkg.toml version (expected YYYYMMDD or YYYYMMDD-<tag>): " + version);
        }

        Map<String, Object> meta = MiniToml.asTable(root, "meta");
        List<String> authors = !MiniToml.asStringList(root, "authors").isEmpty()
                ? MiniToml.asStringList(root, "authors")
                : MiniToml.asStringList(meta, "authors");
        String event = Optional.ofNullable(MiniToml.asString(root, "event"))
                .orElse(Optional.ofNullable(MiniToml.asString(meta, "event")).orElse(""));

        Boolean presStage = MiniToml.asBoolean(root, "preserve_stagefile");
        boolean preserveStagefile = presStage == null || presStage;

        Boolean absorb = MiniToml.asBoolean(root, "absorb_nested");
        boolean absorbNested = Boolean.TRUE.equals(absorb);

        KeyScope keyScope = KeyScope.parseOptional(MiniToml.asString(root, "key_scope"));

        Map<String, Object> bga = MiniToml.asTable(root, "bga");
        List<String> bgaInclude = MiniToml.asStringList(bga, "include");
        List<String> bgaExclude = MiniToml.asStringList(bga, "exclude");

        Map<String, Object> preserve = MiniToml.asTable(root, "preserve");
        List<String> preservePaths = MiniToml.asStringList(preserve, "paths");

        Map<String, Object> sabun = MiniToml.asTable(root, "sabun");
        List<String> orgMd5 = MiniToml.asStringList(sabun, "org_md5");

        Map<String, Object> ignore = MiniToml.asTable(root, "ignore");
        List<String> ignorePatterns = !MiniToml.asStringList(ignore, "patterns").isEmpty()
                ? MiniToml.asStringList(ignore, "patterns")
                : MiniToml.asStringList(ignore, "paths");

        List<SubpackageRef> subpackages = new ArrayList<>();
        Object rawSubs = root.get("subpackages");
        if (rawSubs instanceof List<?> list) {
            Set<String> seenIds = new HashSet<>();
            Set<String> seenPaths = new HashSet<>();
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> m)) {
                    throw new IOException("Invalid [[subpackages]] entry");
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> sm = (Map<String, Object>) m;
                String subId = Optional.ofNullable(MiniToml.asString(sm, "id")).orElse("").trim();
                if (!ID_PATTERN.matcher(subId).matches()) {
                    throw new IOException("Invalid subpackage id: " + subId);
                }
                String rawPath = Optional.ofNullable(MiniToml.asString(sm, "path")).orElse(subId).trim();
                String subPath = PathSafety.normalizeRelativePath(rawPath);
                String subCid = Optional.ofNullable(MiniToml.asString(sm, "cid")).orElse("").trim();
                String subIpns = Optional.ofNullable(MiniToml.asString(sm, "ipns")).orElse("").trim();
                String subPub = Optional.ofNullable(MiniToml.asString(sm, "public_key")).orElse("").trim();
                if (!subCid.isEmpty() && (!subIpns.isEmpty() || !subPub.isEmpty())) {
                    throw new IOException("Subpackage '" + subId + "' must specify either fixed cid or dynamic ipns/public_key, not both");
                }
                if (!subCid.isEmpty() && !KuboClient.isValidCid(subCid)) {
                    throw new IOException("Invalid subpackage cid: " + subCid);
                }
                if (!subIpns.isEmpty()) {
                    validateNoControlOrPipe(subIpns, "subpackage ipns");
                    if (!subIpns.startsWith("k51")) {
                        throw new IOException("Subpackage ipns must be a k51... libp2p-key CIDv1: " + subIpns);
                    }
                }
                if (!subPub.isEmpty()) {
                    validateNoControlOrPipe(subPub, "subpackage public_key");
                    byte[] decoded;
                    try {
                        decoded = Base64.getDecoder().decode(subPub);
                    } catch (IllegalArgumentException e) {
                        throw new IOException("Invalid base64 subpackage public_key", e);
                    }
                    if (decoded.length != 32) {
                        throw new IOException("Subpackage public_key must decode to 32 bytes");
                    }
                }
                if (!seenIds.add(subId) || !seenPaths.add(subPath.toLowerCase(Locale.ROOT))) {
                    throw new IOException("Duplicate subpackage id or path: " + subId + " (" + subPath + ")");
                }
                subpackages.add(new SubpackageRef(subId, subPath, subCid, subIpns, subPub));
            }
        }

        return new ChickPkgToml(
                SCHEMA_VERSION, id, name, version, authors, event,
                preserveStagefile, absorbNested, keyScope,
                bgaInclude, bgaExclude, preservePaths, orgMd5, ignorePatterns, subpackages
        );
    }

    private static void validateNoControlOrPipe(String value, String label) throws IOException {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || Character.isWhitespace(c)) {
                throw new IOException("Invalid whitespace or control character in " + label);
            }
        }
    }
}
