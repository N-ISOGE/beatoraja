package chickpkg.crypto;

import chickpkg.json.MiniJson;
import chickpkg.pkg.BgaClassifier;
import chickpkg.pkg.ChickPkgConfig;
import chickpkg.pkg.ChickPkgManifest;
import chickpkg.pkg.ChickPkgToml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/**
 * Self-describing package signature creation, length-prefixed canonical digest computation,
 * crypto-agility metadata (key_algo / key_format), chained subpackage verification, and
 * Layer 3 authoring state evaluation (DRAFT / INDEXED / PUBLISHED / DIRTY).
 */
public final class PackageSigner {
    public static final String SIG_FILE_NAME = "chick-pkg.sig.json";
    public static final int SIG_SCHEMA = 1;

    public enum AuthoringState { DRAFT, INDEXED, PUBLISHED, DIRTY }

    public record SignedEnvelope(
            int schema,
            String id,
            String version,
            String keyAlgo,
            String keyFormat,
            ChickPkgToml.KeyScope keyScope,
            String publicKeyB64,
            String ipnsId,
            String filesDigest,
            List<ChickPkgToml.SubpackageRef> subpackages,
            long signedAtEpochMs,
            String signatureB64
    ) {
        public SignedEnvelope(
                int schema,
                String id,
                String version,
                ChickPkgToml.KeyScope keyScope,
                String publicKeyB64,
                String ipnsId,
                String filesDigest,
                List<ChickPkgToml.SubpackageRef> subpackages,
                long signedAtEpochMs,
                String signatureB64
        ) {
            this(schema, id, version, ChickPkgKeyStore.DEFAULT_KEY_ALGO, ChickPkgKeyStore.DEFAULT_KEY_FORMAT,
                    keyScope, publicKeyB64, ipnsId, filesDigest, subpackages, signedAtEpochMs, signatureB64);
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("schema", schema);
            m.put("id", id);
            m.put("version", version);
            m.put("key_algo", keyAlgo);
            m.put("key_format", keyFormat);
            m.put("key_scope", keyScope.wireValue());
            m.put("public_key", publicKeyB64);
            m.put("ipns_id", ipnsId);
            m.put("files_digest", filesDigest);
            List<Map<String, Object>> subs = new ArrayList<>();
            for (ChickPkgToml.SubpackageRef ref : subpackages) {
                Map<String, Object> sm = new LinkedHashMap<>();
                sm.put("id", ref.id());
                sm.put("path", ref.path());
                sm.put("mode", ref.isPinned() ? "pinned" : (ref.isDynamic() ? "dynamic" : "unresolved"));
                if (!ref.cid().isEmpty()) sm.put("cid", ref.cid());
                if (!ref.ipns().isEmpty()) sm.put("ipns", ref.ipns());
                if (!ref.publicKey().isEmpty()) sm.put("public_key", ref.publicKey());
                subs.add(sm);
            }
            m.put("subpackages", subs);
            m.put("signed_at_epoch_ms", signedAtEpochMs);
            m.put("signature", signatureB64);
            return m;
        }
    }

    public record VerificationResult(
            boolean valid,
            String reason,
            String ipnsId,
            String publicKeyB64,
            ChickPkgToml.KeyScope keyScope,
            AuthoringState authoringState
    ) {}

    private PackageSigner() {}

    /** Computes deterministic SHA-256 digest over all indexed package files (excluding chick-pkg.sig.json). */
    public static String computeFilesDigest(Map<String, ChickPkgManifest.FileEntry> files) {
        MessageDigest md = sha256();
        List<String> sortedPaths = new ArrayList<>(files.keySet());
        Collections.sort(sortedPaths);
        for (String path : sortedPaths) {
            if (SIG_FILE_NAME.equalsIgnoreCase(path)) continue;
            ChickPkgManifest.FileEntry f = files.get(path);
            String line = f.path() + "\0" + f.fileSize() + "\0" + f.sha256().toLowerCase(Locale.ROOT)
                    + "\0" + f.category().wireValue() + "\0" + f.preserve() + "\n";
            md.update(line.getBytes(StandardCharsets.UTF_8));
        }
        return HexFormat.of().formatHex(md.digest());
    }

    /** Length-prefixed unambiguous canonical payload bytes signed by Ed25519 (covers key_algo and key_format). */
    public static byte[] canonicalSigningPayload(
            String id,
            String version,
            String keyAlgo,
            String keyFormat,
            ChickPkgToml.KeyScope keyScope,
            String publicKeyB64,
            String ipnsId,
            String filesDigest,
            List<ChickPkgToml.SubpackageRef> subpackages,
            long signedAtEpochMs
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("chick-pkg-sig-v2\n");
        appendField(sb, "id", id);
        appendField(sb, "version", version == null ? "" : version);
        appendField(sb, "key_algo", keyAlgo);
        appendField(sb, "key_format", keyFormat);
        appendField(sb, "key_scope", keyScope.wireValue());
        appendField(sb, "public_key", publicKeyB64);
        appendField(sb, "ipns_id", ipnsId);
        appendField(sb, "files_digest", filesDigest);
        appendField(sb, "signed_at", Long.toString(signedAtEpochMs));
        List<ChickPkgToml.SubpackageRef> sorted = new ArrayList<>(subpackages);
        sorted.sort(Comparator.comparing(ChickPkgToml.SubpackageRef::id));
        appendField(sb, "sub_count", Integer.toString(sorted.size()));
        for (ChickPkgToml.SubpackageRef ref : sorted) {
            appendField(sb, "sub.id", ref.id());
            appendField(sb, "sub.path", ref.path());
            appendField(sb, "sub.cid", ref.cid());
            appendField(sb, "sub.ipns", ref.ipns());
            appendField(sb, "sub.public_key", ref.publicKey());
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void appendField(StringBuilder sb, String name, String value) {
        String v = value == null ? "" : value;
        byte[] utf8 = v.getBytes(StandardCharsets.UTF_8);
        sb.append(name).append('=').append(utf8.length).append(':').append(v).append('\n');
    }

    /**
     * Scans a local package directory, resolves key_scope (inheriting key's scope when omitted in chick-pkg.toml,
     * rejecting explicit mismatch), signs canonical digest, and writes chick-pkg.sig.json.
     */
    public static SignedEnvelope signLocalPackage(Path packageDir, ChickPkgKeyStore.KeyRecord key) throws IOException {
        BgaClassifier.ClassifiedPackage scanned = BgaClassifier.scanLocalPackage(packageDir);
        ChickPkgToml meta = scanned.metadata();
        ChickPkgToml.KeyScope effectiveScope;
        if (meta.keyScope == null) {
            effectiveScope = key.keyScope();
        } else if (meta.keyScope != key.keyScope()) {
            throw new IOException("key_scope mismatch: chick-pkg.toml declares '" + meta.keyScope.wireValue()
                    + "' but key '" + key.name() + "' has scope '" + key.keyScope().wireValue() + "'");
        } else {
            effectiveScope = meta.keyScope;
        }
        String filesDigest = computeFilesDigest(scanned.files());
        long now = System.currentTimeMillis();
        byte[] payload = canonicalSigningPayload(
                meta.id, meta.version, key.keyAlgo(), key.keyFormat(), effectiveScope,
                key.publicKeyB64(), key.ipnsId(), filesDigest, meta.subpackages, now);
        byte[] sigBytes = ChickPkgKeyStore.sign(key, payload);
        SignedEnvelope env = new SignedEnvelope(
                SIG_SCHEMA, meta.id, meta.version, key.keyAlgo(), key.keyFormat(), effectiveScope,
                key.publicKeyB64(), key.ipnsId(), filesDigest, meta.subpackages,
                now, Base64.getEncoder().encodeToString(sigBytes));
        ChickPkgConfig.writeAtomicDurable(packageDir.toAbsolutePath().normalize().resolve(SIG_FILE_NAME),
                MiniJson.stringifyPretty(env.toMap()));
        return env;
    }

    public static SignedEnvelope parseEnvelope(String jsonText) throws IOException {
        Map<String, Object> m = MiniJson.parseObject(jsonText);
        Long schema = MiniJson.asLong(m, "schema");
        if (schema == null || schema.intValue() != SIG_SCHEMA) {
            throw new IOException("Unsupported signature schema: " + schema);
        }
        String id = requireText(m, "id");
        String version = Optional.ofNullable(MiniJson.asString(m, "version")).orElse("");
        String keyAlgo = Optional.ofNullable(MiniJson.asString(m, "key_algo"))
                .orElse(ChickPkgKeyStore.DEFAULT_KEY_ALGO).trim().toLowerCase(Locale.ROOT);
        String keyFormat = Optional.ofNullable(MiniJson.asString(m, "key_format"))
                .orElse(ChickPkgKeyStore.DEFAULT_KEY_FORMAT).trim();
        ChickPkgToml.KeyScope scope = ChickPkgToml.KeyScope.parse(MiniJson.asString(m, "key_scope"));
        String pubB64 = requireText(m, "public_key");
        String ipnsId = requireText(m, "ipns_id");
        String filesDigest = requireText(m, "files_digest");
        Long signedAt = MiniJson.asLong(m, "signed_at_epoch_ms");
        String sigB64 = requireText(m, "signature");
        List<ChickPkgToml.SubpackageRef> subs = new ArrayList<>();
        List<Object> rawSubs = MiniJson.asList(m, "subpackages");
        if (rawSubs != null) {
            for (Object item : rawSubs) {
                if (!(item instanceof Map<?, ?> raw)) continue;
                @SuppressWarnings("unchecked")
                Map<String, Object> sm = (Map<String, Object>) raw;
                subs.add(new ChickPkgToml.SubpackageRef(
                        Optional.ofNullable(MiniJson.asString(sm, "id")).orElse(""),
                        Optional.ofNullable(MiniJson.asString(sm, "path")).orElse(""),
                        Optional.ofNullable(MiniJson.asString(sm, "cid")).orElse(""),
                        Optional.ofNullable(MiniJson.asString(sm, "ipns")).orElse(""),
                        Optional.ofNullable(MiniJson.asString(sm, "public_key")).orElse("")
                ));
            }
        }
        return new SignedEnvelope(SIG_SCHEMA, id, version, keyAlgo, keyFormat, scope, pubB64, ipnsId, filesDigest, subs,
                signedAt == null ? 0L : signedAt, sigB64);
    }

    /** Verifies a local package directory against its chick-pkg.sig.json and optional trusted key/IPNS ID. */
    public static VerificationResult verifyLocalPackage(Path packageDir, String trustedKeyOrIpns) throws IOException {
        Path root = packageDir.toAbsolutePath().normalize();
        BgaClassifier.ClassifiedPackage scanned = BgaClassifier.scanLocalPackage(root);
        Path sigFile = root.resolve(SIG_FILE_NAME);
        if (!Files.isRegularFile(sigFile, LinkOption.NOFOLLOW_LINKS)) {
            ChickPkgToml.KeyScope sc = scanned.metadata().keyScope == null ? ChickPkgToml.KeyScope.publisher : scanned.metadata().keyScope;
            return new VerificationResult(false, "Unsigned package (no " + SIG_FILE_NAME + ")",
                    "", "", sc, AuthoringState.INDEXED);
        }
        SignedEnvelope env = parseEnvelope(Files.readString(sigFile, StandardCharsets.UTF_8));
        String currentDigest = computeFilesDigest(scanned.files());
        return verifyEnvelope(env, scanned.metadata().id, currentDigest, scanned.metadata().subpackages, trustedKeyOrIpns);
    }

    /** Verifies a parsed signature envelope against expected id, files digest, subpackages, and optional trusted key. */
    public static VerificationResult verifyEnvelope(
            SignedEnvelope env,
            String expectedId,
            String currentFilesDigest,
            List<ChickPkgToml.SubpackageRef> currentSubpackages,
            String trustedKeyOrIpns
    ) throws IOException {
        if (!ChickPkgKeyStore.DEFAULT_KEY_ALGO.equalsIgnoreCase(env.keyAlgo())) {
            return new VerificationResult(false, "Unsupported key_algo: " + env.keyAlgo(),
                    env.ipnsId(), env.publicKeyB64(), env.keyScope(), AuthoringState.DIRTY);
        }
        byte[] rawPub;
        byte[] sigBytes;
        try {
            rawPub = Base64.getDecoder().decode(env.publicKeyB64());
            sigBytes = Base64.getDecoder().decode(env.signatureB64());
        } catch (IllegalArgumentException e) {
            throw new IOException("Malformed base64 in signature envelope", e);
        }
        String derivedIpns = ChickPkgKeyStore.ipnsIdFromRawPublicKey(rawPub);
        if (!derivedIpns.equals(env.ipnsId())) {
            return new VerificationResult(false, "Envelope ipns_id does not match public_key",
                    env.ipnsId(), env.publicKeyB64(), env.keyScope(), AuthoringState.DIRTY);
        }
        if (trustedKeyOrIpns != null && !trustedKeyOrIpns.isBlank()) {
            byte[] trusted = ChickPkgKeyStore.resolveTrustedPublicKey(trustedKeyOrIpns);
            if (!Arrays.equals(rawPub, trusted)) {
                return new VerificationResult(false, "Signer public key does not match trusted key/IPNS",
                        env.ipnsId(), env.publicKeyB64(), env.keyScope(), AuthoringState.DIRTY);
            }
        }
        byte[] payload = canonicalSigningPayload(
                env.id(), env.version(), env.keyAlgo(), env.keyFormat(), env.keyScope(),
                env.publicKeyB64(), env.ipnsId(), env.filesDigest(), env.subpackages(), env.signedAtEpochMs());
        if (!ChickPkgKeyStore.verify(rawPub, payload, sigBytes)) {
            return new VerificationResult(false, "Invalid Ed25519 signature",
                    env.ipnsId(), env.publicKeyB64(), env.keyScope(), AuthoringState.DIRTY);
        }
        if (expectedId != null && !expectedId.equals(env.id())) {
            return new VerificationResult(false, "Package id mismatch: expected " + expectedId + ", signed " + env.id(),
                    env.ipnsId(), env.publicKeyB64(), env.keyScope(), AuthoringState.DIRTY);
        }
        if (currentFilesDigest != null && !currentFilesDigest.equalsIgnoreCase(env.filesDigest())) {
            return new VerificationResult(false, "Package files modified after signing (DIRTY)",
                    env.ipnsId(), env.publicKeyB64(), env.keyScope(), AuthoringState.DIRTY);
        }
        if (currentSubpackages != null && !sameSubpackages(env.subpackages(), currentSubpackages)) {
            return new VerificationResult(false, "Subpackage references modified after signing (DIRTY)",
                    env.ipnsId(), env.publicKeyB64(), env.keyScope(), AuthoringState.DIRTY);
        }
        return new VerificationResult(true, "OK", env.ipnsId(), env.publicKeyB64(), env.keyScope(), AuthoringState.PUBLISHED);
    }

    /**
     * Chained subpackage verification:
     * 1. Fixed snapshot (pinned CID): verifies childActualCid matches parent's signed subpackage ref CID.
     * 2. Dynamic update tracking (ipns / public_key): requires non-blank childFilesDigest and verifies
     *    childEnvelope is validly signed by the child public_key/ipns trusted in the parent's signed manifest.
     */
    public static VerificationResult verifySubpackageChain(
            SignedEnvelope parentEnvelope,
            String subpackageId,
            String childActualCid,
            SignedEnvelope childEnvelopeOrNull,
            String childFilesDigest
    ) throws IOException {
        ChickPkgToml.SubpackageRef ref = parentEnvelope.subpackages().stream()
                .filter(s -> s.id().equals(subpackageId))
                .findFirst()
                .orElse(null);
        if (ref == null) {
            return new VerificationResult(false, "Subpackage not declared in signed parent manifest: " + subpackageId,
                    "", "", ChickPkgToml.KeyScope.publisher, AuthoringState.DIRTY);
        }
        if (ref.isPinned()) {
            if (childActualCid == null || !ref.cid().equals(childActualCid)) {
                return new VerificationResult(false,
                        "Pinned subpackage CID mismatch: expected " + ref.cid() + ", got " + childActualCid,
                        parentEnvelope.ipnsId(), parentEnvelope.publicKeyB64(), parentEnvelope.keyScope(), AuthoringState.DIRTY);
            }
            return new VerificationResult(true, "Pinned subpackage CID verified by parent signature",
                    parentEnvelope.ipnsId(), parentEnvelope.publicKeyB64(), parentEnvelope.keyScope(), AuthoringState.PUBLISHED);
        }
        if (ref.isDynamic()) {
            if (childEnvelopeOrNull == null) {
                return new VerificationResult(false, "Dynamic subpackage requires signed child manifest",
                        "", "", ChickPkgToml.KeyScope.publisher, AuthoringState.DIRTY);
            }
            if (childFilesDigest == null || childFilesDigest.isBlank()) {
                return new VerificationResult(false, "Dynamic subpackage verification requires actual child files_digest",
                        "", "", ChickPkgToml.KeyScope.publisher, AuthoringState.DIRTY);
            }
            if (!ref.publicKey().isEmpty() && !ref.ipns().isEmpty()) {
                byte[] pk1 = ChickPkgKeyStore.resolveTrustedPublicKey(ref.publicKey());
                byte[] pk2 = ChickPkgKeyStore.resolveTrustedPublicKey(ref.ipns());
                if (!Arrays.equals(pk1, pk2)) {
                    return new VerificationResult(false, "Dynamic subpackage public_key and ipns refer to different keys",
                            "", "", ChickPkgToml.KeyScope.publisher, AuthoringState.DIRTY);
                }
            }
            String trusted = !ref.publicKey().isEmpty() ? ref.publicKey() : ref.ipns();
            return verifyEnvelope(childEnvelopeOrNull, subpackageId, childFilesDigest, null, trusted);
        }
        return new VerificationResult(false, "Subpackage has neither pinned cid nor dynamic ipns/public_key",
                "", "", ChickPkgToml.KeyScope.publisher, AuthoringState.DRAFT);
    }

    /** Evaluates Layer 3 authoring state for a local package directory. */
    public static AuthoringState evaluateAuthoringState(Path packageDir) throws IOException {
        Path root = packageDir.toAbsolutePath().normalize();
        if (!Files.isRegularFile(root.resolve(ChickPkgToml.FILE_NAME), LinkOption.NOFOLLOW_LINKS)) {
            return AuthoringState.DRAFT;
        }
        Path sigFile = root.resolve(SIG_FILE_NAME);
        if (!Files.isRegularFile(sigFile, LinkOption.NOFOLLOW_LINKS)) {
            return AuthoringState.INDEXED;
        }
        VerificationResult res = verifyLocalPackage(root, null);
        return res.valid() ? AuthoringState.PUBLISHED : AuthoringState.DIRTY;
    }

    private static boolean sameSubpackages(List<ChickPkgToml.SubpackageRef> a, List<ChickPkgToml.SubpackageRef> b) {
        if (a.size() != b.size()) return false;
        List<ChickPkgToml.SubpackageRef> sa = new ArrayList<>(a);
        List<ChickPkgToml.SubpackageRef> sb = new ArrayList<>(b);
        sa.sort(Comparator.comparing(ChickPkgToml.SubpackageRef::id));
        sb.sort(Comparator.comparing(ChickPkgToml.SubpackageRef::id));
        return sa.equals(sb);
    }

    private static String requireText(Map<String, Object> m, String key) throws IOException {
        String v = MiniJson.asString(m, key);
        if (v == null || v.isBlank()) throw new IOException("Missing required signature field: " + key);
        return v;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }
}
