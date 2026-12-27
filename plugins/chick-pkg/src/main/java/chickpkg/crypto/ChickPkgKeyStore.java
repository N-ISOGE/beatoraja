package chickpkg.crypto;

import chickpkg.ipfs.PathSafety;
import chickpkg.json.MiniJson;
import chickpkg.pkg.ChickPkgConfig;
import chickpkg.pkg.ChickPkgToml;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermission;
import java.security.*;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Plugin-owned cryptographic keystore:
 * - Pre-issues signing keypairs prior to package completion/publishing with explicit key_algo and key_format
 *   metadata for crypto agility (first baseline: ed25519 + pem-pkcs8-cleartext).
 * - Stores private keys isolated under <dataDir>/keys/<name>.json (outside package directories and chick-pkg.toml)
 *   so keys survive Kubo deletion/reinstallation.
 * - Uses atomic no-overwrite creation under data lock, restricts permissions prior to publish, and redacts private
 *   material from toString().
 * - Derives exact libp2p-key CIDv1 IPNS IDs (k51...) and exports PKCS#8 PEM for Kubo /api/v0/key/import.
 */
public final class ChickPkgKeyStore {
    public static final String DEFAULT_KEY_ALGO = "ed25519";
    public static final String DEFAULT_KEY_FORMAT = "pem-pkcs8-cleartext";
    private static final Pattern KEY_NAME_PATTERN = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}");
    /** ASN.1 X.509 SubjectPublicKeyInfo prefix for 32-byte raw Ed25519 public key */
    private static final byte[] ED25519_X509_PREFIX = new byte[]{
            0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00
    };

    public record KeyRecord(
            String name,
            String keyAlgo,
            String keyFormat,
            ChickPkgToml.KeyScope keyScope,
            String publicKeyB64,
            String ipnsId,
            String privateKeyPkcs8B64,
            long createdAtEpochMs
    ) {
        public KeyRecord(
                String name,
                ChickPkgToml.KeyScope keyScope,
                String publicKeyB64,
                String ipnsId,
                String privateKeyPkcs8B64,
                long createdAtEpochMs
        ) {
            this(name, DEFAULT_KEY_ALGO, DEFAULT_KEY_FORMAT, keyScope, publicKeyB64, ipnsId, privateKeyPkcs8B64, createdAtEpochMs);
        }

        /** Public metadata only (safe for CLI/RPC output — never includes private key). */
        public Map<String, Object> toPublicMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", name);
            m.put("key_algo", keyAlgo);
            m.put("key_format", keyFormat);
            m.put("key_scope", keyScope.wireValue());
            m.put("public_key", publicKeyB64);
            m.put("ipns_id", ipnsId);
            m.put("created_at_epoch_ms", createdAtEpochMs);
            return m;
        }

        @Override
        public String toString() {
            return "KeyRecord[name=" + name + ", keyAlgo=" + keyAlgo + ", keyFormat=" + keyFormat
                    + ", keyScope=" + keyScope.wireValue() + ", ipnsId=" + ipnsId + ", privateKey=<redacted>]";
        }
    }

    private ChickPkgKeyStore() {}

    public static Path keysDir(Path dataDir) {
        return dataDir.toAbsolutePath().normalize().resolve("keys");
    }

    public static String validateKeyName(String name) throws IOException {
        if (name == null || !KEY_NAME_PATTERN.matcher(name.trim()).matches()) {
            throw new IOException("Invalid key name (expected [A-Za-z0-9][A-Za-z0-9._-]{0,63}): " + name);
        }
        return name.trim();
    }

    /** Generates and persists a new Ed25519 keypair in the plugin's isolated keystore without ever overwriting an existing key. */
    public static KeyRecord generateKey(Path dataDir, String name, ChickPkgToml.KeyScope scope) throws IOException {
        String cleanName = validateKeyName(name);
        ChickPkgToml.KeyScope effectiveScope = scope == null ? ChickPkgToml.KeyScope.publisher : scope;
        try (AutoCloseable ignored = ChickPkgConfig.acquireDataLock(dataDir)) {
            Path dir = keysDir(dataDir);
            PathSafety.rejectSymlinkOrReparsePoint(dir);
            Files.createDirectories(dir);
            Path file = PathSafety.resolveContained(dir, cleanName + ".json");
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Key already exists: " + cleanName);
            }
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("Ed25519");
            KeyPair kp = kpg.generateKeyPair();
            byte[] pkcs8 = kp.getPrivate().getEncoded();
            byte[] x509 = kp.getPublic().getEncoded();
            byte[] rawPub = extractRawEd25519PublicKey(x509);
            String pubB64 = Base64.getEncoder().encodeToString(rawPub);
            String privB64 = Base64.getEncoder().encodeToString(pkcs8);
            String ipnsId = ipnsIdFromRawPublicKey(rawPub);
            long now = System.currentTimeMillis();

            Map<String, Object> stored = new LinkedHashMap<>();
            stored.put("schema", 1);
            stored.put("key_algo", DEFAULT_KEY_ALGO);
            stored.put("key_format", DEFAULT_KEY_FORMAT);
            stored.put("name", cleanName);
            stored.put("key_scope", effectiveScope.wireValue());
            stored.put("public_key", pubB64);
            stored.put("ipns_id", ipnsId);
            stored.put("private_key_pkcs8", privB64);
            stored.put("created_at_epoch_ms", now);

            writeNewKeyAtomically(file, MiniJson.stringifyPretty(stored));
            return new KeyRecord(cleanName, DEFAULT_KEY_ALGO, DEFAULT_KEY_FORMAT, effectiveScope, pubB64, ipnsId, privB64, now);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Failed to generate Ed25519 key: " + e.getMessage(), e);
        }
    }

    /** Writes key bytes into a restrictive temp file first, then moves without REPLACE_EXISTING so existing keys cannot be clobbered. */
    private static void writeNewKeyAtomically(Path target, String content) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp." + UUID.randomUUID());
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        boolean moved = false;
        try {
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                restrictPermissionsBestEffort(tmp);
                ByteBuffer bb = ByteBuffer.wrap(bytes);
                while (bb.hasRemaining()) ch.write(bb);
                ch.force(true);
            }
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new FileAlreadyExistsException(target.toString());
            }
            Files.move(tmp, target); // deliberately NO REPLACE_EXISTING
            moved = true;
        } finally {
            if (!moved) {
                try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
            }
        }
    }

    public static KeyRecord loadKey(Path dataDir, String name) throws IOException {
        String cleanName = validateKeyName(name);
        Path dir = keysDir(dataDir);
        PathSafety.rejectSymlinkOrReparsePoint(dir);
        Path file = PathSafety.resolveContained(dir, cleanName + ".json");
        PathSafety.rejectSymlinkOrReparsePoint(file);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Key not found in keystore: " + cleanName);
        }
        Map<String, Object> m = MiniJson.parseObject(Files.readString(file, StandardCharsets.UTF_8));
        String algo = Optional.ofNullable(MiniJson.asString(m, "key_algo"))
                .orElse(Optional.ofNullable(MiniJson.asString(m, "algorithm")).orElse(DEFAULT_KEY_ALGO))
                .trim().toLowerCase(Locale.ROOT);
        if (!DEFAULT_KEY_ALGO.equals(algo)) {
            throw new IOException("Unsupported key_algo '" + algo + "' in keystore entry: " + cleanName);
        }
        String format = Optional.ofNullable(MiniJson.asString(m, "key_format")).orElse(DEFAULT_KEY_FORMAT).trim();
        String pubB64 = MiniJson.asString(m, "public_key");
        String privB64 = MiniJson.asString(m, "private_key_pkcs8");
        String ipnsId = MiniJson.asString(m, "ipns_id");
        ChickPkgToml.KeyScope scope = ChickPkgToml.KeyScope.parse(MiniJson.asString(m, "key_scope"));
        Long created = MiniJson.asLong(m, "created_at_epoch_ms");
        if (pubB64 == null || privB64 == null || ipnsId == null) {
            throw new IOException("Corrupt keystore entry: " + cleanName);
        }
        byte[] rawPub;
        try {
            rawPub = Base64.getDecoder().decode(pubB64);
        } catch (IllegalArgumentException e) {
            throw new IOException("Corrupt base64 public_key in keystore entry: " + cleanName, e);
        }
        String recomputed = ipnsIdFromRawPublicKey(rawPub);
        if (!recomputed.equals(ipnsId)) {
            throw new IOException("Keystore IPNS ID mismatch for key: " + cleanName);
        }
        return new KeyRecord(cleanName, algo, format, scope, pubB64, ipnsId, privB64, created == null ? 0L : created);
    }

    public static List<KeyRecord> listKeys(Path dataDir) throws IOException {
        Path dir = keysDir(dataDir);
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return List.of();
        PathSafety.rejectSymlinkOrReparsePoint(dir);
        List<KeyRecord> out = new ArrayList<>();
        try (var stream = Files.list(dir)) {
            for (Path p : stream.sorted().toList()) {
                if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) continue;
                String fn = p.getFileName().toString();
                if (!fn.endsWith(".json")) continue;
                out.add(loadKey(dataDir, fn.substring(0, fn.length() - 5)));
            }
        }
        return out;
    }

    /** Formats a stored PKCS#8 Ed25519 private key as PEM for Kubo /api/v0/key/import?format=pem-pkcs8-cleartext. */
    public static String toPkcs8Pem(KeyRecord rec) {
        byte[] der = Base64.getDecoder().decode(rec.privateKeyPkcs8B64());
        String body = Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(der);
        return "-----BEGIN PRIVATE KEY-----\n" + body + "\n-----END PRIVATE KEY-----\n";
    }

    public static byte[] sign(KeyRecord rec, byte[] message) throws IOException {
        if (!DEFAULT_KEY_ALGO.equalsIgnoreCase(rec.keyAlgo())) {
            throw new IOException("Unsupported signing key_algo: " + rec.keyAlgo());
        }
        try {
            byte[] der = Base64.getDecoder().decode(rec.privateKeyPkcs8B64());
            PrivateKey priv = KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(der));
            Signature sig = Signature.getInstance("Ed25519");
            sig.initSign(priv);
            sig.update(message);
            return sig.sign();
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IOException("Ed25519 signing failed: " + e.getMessage(), e);
        }
    }

    public static boolean verify(byte[] rawPublicKey, byte[] message, byte[] signatureBytes) throws IOException {
        if (rawPublicKey == null || rawPublicKey.length != 32 || signatureBytes == null || signatureBytes.length != 64) {
            return false;
        }
        try {
            byte[] x509 = new byte[ED25519_X509_PREFIX.length + 32];
            System.arraycopy(ED25519_X509_PREFIX, 0, x509, 0, ED25519_X509_PREFIX.length);
            System.arraycopy(rawPublicKey, 0, x509, ED25519_X509_PREFIX.length, 32);
            PublicKey pub = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(x509));
            Signature sig = Signature.getInstance("Ed25519");
            sig.initVerify(pub);
            sig.update(message);
            return sig.verify(signatureBytes);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    /**
     * Derives the exact Kubo libp2p-key CIDv1 (base36 'k' prefix) from a 32-byte raw Ed25519 public key:
     * CIDv1(0x01) + libp2p-key(0x72) + identity-multihash(0x00, 0x24) + protobuf PublicKey(0x08,0x01,0x12,0x20,pub32).
     */
    public static String ipnsIdFromRawPublicKey(byte[] rawPub) throws IOException {
        if (rawPub == null || rawPub.length != 32) {
            throw new IOException("Ed25519 raw public key must be 32 bytes");
        }
        byte[] cid = new byte[40];
        cid[0] = 0x01; // CIDv1
        cid[1] = 0x72; // libp2p-key multicodec
        cid[2] = 0x00; // identity multihash
        cid[3] = 0x24; // length 36
        cid[4] = 0x08; // field 1 (Type), varint
        cid[5] = 0x01; // Ed25519 = 1
        cid[6] = 0x12; // field 2 (Data), length-delimited
        cid[7] = 0x20; // length 32
        System.arraycopy(rawPub, 0, cid, 8, 32);
        return "k" + new BigInteger(1, cid).toString(36);
    }

    /** Extracts the 32-byte raw Ed25519 public key directly from a k51... libp2p-key CIDv1 IPNS ID. */
    public static byte[] rawPublicKeyFromIpnsId(String ipnsId) throws IOException {
        if (ipnsId == null || !ipnsId.startsWith("k") || ipnsId.length() < 50) {
            throw new IOException("Unsupported IPNS CIDv1 key format: " + ipnsId);
        }
        byte[] raw;
        try {
            raw = new BigInteger(ipnsId.substring(1), 36).toByteArray();
        } catch (NumberFormatException e) {
            throw new IOException("Invalid base36 IPNS ID: " + ipnsId, e);
        }
        int off = (raw.length == 41 && raw[0] == 0) ? 1 : 0;
        if (raw.length - off != 40) {
            throw new IOException("Unexpected IPNS CIDv1 byte length: " + (raw.length - off));
        }
        if (raw[off] != 0x01 || raw[off + 1] != 0x72 || raw[off + 2] != 0x00 || raw[off + 3] != 0x24
                || raw[off + 4] != 0x08 || raw[off + 5] != 0x01 || raw[off + 6] != 0x12 || raw[off + 7] != 0x20) {
            throw new IOException("IPNS ID is not an Ed25519 libp2p-key CIDv1: " + ipnsId);
        }
        return Arrays.copyOfRange(raw, off + 8, off + 40);
    }

    /** Resolves either a base64 raw Ed25519 public key or a k51... IPNS ID into 32 raw bytes. */
    public static byte[] resolveTrustedPublicKey(String keyOrIpns) throws IOException {
        if (keyOrIpns == null || keyOrIpns.isBlank()) {
            throw new IOException("Empty trusted public key / IPNS ID");
        }
        String s = keyOrIpns.trim();
        if (s.startsWith("ipns://")) s = s.substring(7);
        if (s.startsWith("/ipns/")) s = s.substring(6);
        if (s.startsWith("k51")) {
            return rawPublicKeyFromIpnsId(s);
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(s);
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid base64 public key: " + s, e);
        }
        if (decoded.length != 32) {
            throw new IOException("Expected 32-byte Ed25519 public key, got " + decoded.length);
        }
        return decoded;
    }

    private static byte[] extractRawEd25519PublicKey(byte[] x509) throws IOException {
        if (x509 == null || x509.length < 32) throw new IOException("Unexpected Ed25519 X.509 encoding");
        return Arrays.copyOfRange(x509, x509.length - 32, x509.length);
    }

    private static void restrictPermissionsBestEffort(Path file) throws IOException {
        try {
            Files.setPosixFilePermissions(file, EnumSet.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX filesystem (Windows); keystore resides under user-profile dataDir
        }
    }
}
