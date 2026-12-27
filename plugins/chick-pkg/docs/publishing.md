# Publishing Guide

## Publish from the launcher

Open **External Tools → chick-pkg → Publish**. Select the package folder, review the metadata and save any changes. Saving rewrites TOML formatting and removes comments. Check the Kubo connection and select a signing key before publishing.

## Publish from the command line

Run these commands from the installed tool folder. Replace `<dir>` with the package folder.

```sh
java -cp "lib/*" chickpkg.Main --cli meta-get --dir "<dir>"
java -cp "lib/*" chickpkg.Main --cli meta-save --dir "<dir>" < metadata.json
```

`meta-get` returns the package metadata as JSON. If the folder has no `chick-pkg.toml`, it returns `exists: false` and suggests an ID, display name and initial version without writing a file.

Edit the returned JSON and pass it to `meta-save` on standard input. Include the strings `id`, `name`, `version` and `event`, an array of strings for `authors` and a boolean for `preserve_stagefile`. Keep the JSON file outside the package. The response includes the saved TOML path.

Use an existing signing key to sign and upload the package.

```sh
java -cp "lib/*" chickpkg.Main --cli publish --dir "<dir>" --key my-key
```

The publisher streams the classified files and signature to Kubo and pins the wrapped directory. Read the root `cid` from stdout JSON. Progress goes to stderr. Keep the folder unchanged during upload.

IPNS is opt-in. Check **Publish to IPNS** or append `--ipns` (optionally `--lifetime 8760h`, the default). If needed, the publisher imports the private signing key into Kubo before publishing. Use a trusted loopback node or authenticated HTTPS with a Bearer token. Each key has one IPNS name, so use separate keys for independently updated names.

## 1. Prepare the Package Folder

1. Put your songs under one folder. Grouping folders are fine; chart folders are found from chart files at any depth.
2. Save `chick-pkg.toml` at the package root. Replace `YYYYMMDD` with the release date in this [Package Format](package-format.md) example.

   ```toml
   schema = 1
   id = "my-pack"
   name = "My Pack"
   version = "YYYYMMDD-r1"
   authors = ["Author / Team"]
   event = "Sample Event"
   preserve_stagefile = true
   ```

3. Check classification with `chickpkg.Main --cli scan-local --dir "<dir>"`. Only video files are BGA by default; add `[bga].include` / `[bga].exclude` or `[ignore].patterns` only for exceptions. A subfolder with its own `chick-pkg.toml` is a separate package unless `absorb_nested = true`.
4. A separate `chick-pkg.json` file index is optional (see [Package Format](package-format.md)).

`version` is `YYYYMMDD-<tag>` (for example `-r1`, `-hotfix`). It is only a label: clients decide what to download from content hashes, so re-publishing unchanged files costs users nothing.

## 2. Signing Keys

Ed25519 signing keys are issued in advance and kept in the plugin's own keystore at `<dataDir>/keys/`. The keystore is separate from package folders and from `chick-pkg.toml`, and it survives deleting or reinstalling Kubo.

**Crypto agility:** every keystore entry and every `chick-pkg.sig.json` records the algorithm and key encoding explicitly. The first baseline is `key_algo = "ed25519"` and `key_format = "pem-pkcs8-cleartext"`. Both fields are part of the signed payload, and an unsupported algorithm or format is rejected instead of being guessed.

Each key has a `key_scope`:
- `"publisher"` (default for `key-gen`): one key signs all packages of a publisher.
- `"package"`: one key per package.

`key_scope` in `chick-pkg.toml` is optional. When omitted, `sign` inherits the scope of the signing key. When set explicitly, it must match the key's scope; a mismatch is rejected.

| Command | Purpose |
| --- | --- |
| `--cli key-gen --name <name> [--scope publisher\|package]` | Creates a new Ed25519 key in the keystore. |
| `--cli key-list` | Lists keys as `{"ok":true,"keys":[...]}`, each with `key_algo`, `key_format`, `key_scope`, public key, and IPNS ID (`k51...`). |
| `--cli key-import-kubo --name <name>` | Imports the key into Kubo as PKCS#8 PEM (`/api/v0/key/import`, `format=pem-pkcs8-cleartext`), so Kubo publishes under the exact same `k51...` IPNS ID. Only allowed to a loopback Kubo, or to a remote Kubo over HTTPS with an auth token (`auth_token_env`); plain remote HTTP is refused to protect the private key. |
| `--cli scan-local --dir <path>` | Prints the classified file list. |
| `--cli sign --dir <path> --key <name>` | Signs the package and writes `chick-pkg.sig.json` at the package root. |
| `--cli verify-sig --dir <path> [--trusted <key\|k51...>]` | Verifies `chick-pkg.sig.json`, optionally against a trusted key or IPNS ID. |

Typical flow:

```bash
chickpkg.Main --cli key-gen --name my-publisher
chickpkg.Main --cli key-import-kubo --name my-publisher
chickpkg.Main --cli scan-local --dir "<dir>"
chickpkg.Main --cli sign --dir "<dir>" --key my-publisher
chickpkg.Main --cli verify-sig --dir "<dir>"
```

Every command prints one JSON object: `{"ok":true,...}` on success, `{"ok":false,"error":"..."}` with a non-zero exit code on failure.

Back up `<dataDir>/keys/`. Losing a key means subscribers cannot verify further updates from it. Private keys are stored as cleartext PKCS#8 PEM (`pem-pkcs8-cleartext`), so protect the keystore directory like any other secret.

### Signed timestamp and rollback protection
`sign` records `signed_at_epoch_ms` in `chick-pkg.sig.json`, covered by the signature. Clients reject an update whose signed timestamp is older than the installed one, so a previously published (older) signed release cannot be replayed as an update. Clients also remember the authenticated package `id` per subscription and reject a signed package with a different `id`. Always sign on a machine with a correct clock.

### Subpackages and chained signatures
- **Fixed snapshot (`cid`):** the parent signature covers the exact child CID. Any child change requires re-signing the parent.
- **Dynamic (`ipns` / `public_key`):** the parent signature trusts the child's key. Each child update is verified with the child's own signature, chained to the parent.
- **Stage 1 (current):** local subpackage declarations, parent signing over them, and chain verification (`verifySubpackageChain`). **Stage 2 (planned):** automatic recursive remote download and sync of `[[subpackages]]`. Until then, publish each child as its own package and ask subscribers to add it separately.

## 3. Add to IPFS with a Deterministic Profile (`unixfs-v1-2025`)

When publishing through the launcher's External Tools panel or `--cli publish`, `chick-pkg` streams files directly to Kubo's `/api/v0/add` with `cid-version=1`, `raw-leaves=true`, `chunker=size-1048576`, `wrap-with-directory=true`, and `pin=true`, then links the resulting root CID under Kubo MFS at `/chick-pkg/<package name>` (best-effort, zero extra disk blocks) so the published pack is immediately visible in IPFS Desktop's **Files** tab.

Use the IPIP-0499 `unixfs-v1-2025` profile (CIDv1, 1 MiB fixed chunks, raw leaves, balanced width 1024, HAMT sharding > 256 KiB) when running `ipfs` directly so unchanged assets keep identical CIDs across revisions:

```bash
ipfs add -r --profile=unixfs-v1-2025 "<dir>"
```

Avoid variable chunkers (`rabin`, `buzhash`); they break deterministic CID matching across tools.

> **Large packs (> 1 GiB):** Singularity `balanced-packed` layouts can produce CIDs that differ from standard `ipfs add --profile=unixfs-v1-2025`.

## 4. Subscription Addressing

Addressing is **CID-first**. The package root CID is self-describing: `chick-pkg.toml`, the index, and `chick-pkg.sig.json` are inside it, so a CID alone is enough to fetch and verify a package. DNSLink and IPNS are optional pointers to the latest CID.

1. **CID (always works):** share the root CID directly. Best for fixed releases and as a fallback when name resolution fails.
2. **DNSLink (recommended for curated packs):**
   - Publish a `_dnslink.<domain>` TXT record (`dnslink=/ipfs/<cid>`) with a **60-second TTL**.
   - Delegate `_dnslink.<domain>` via `CNAME` to an automated CI zone to keep credentials away from your apex zone.
3. **IPNS (`k51...`, optional):**
   - Publish with the key imported by `key-import-kubo`; clients use IPNS continuity to accept only updates from the same key.
   - Kubo's default IPNS record lifetime is 48 hours. If the publisher stays offline longer, the record expires and resolution fails. Publish with a long lifetime (for example `ipfs name publish --key=<name> --lifetime=8760h /ipfs/<cid>`), republish regularly, and/or use Delegated Routing V1 (`/routing/v1/ipns/{name}`). Clients keep the last known good CID on resolution failures.

## 5. Updating a Package
1. Change files and bump `version`. Regenerate `chick-pkg.json` if you ship one.
2. Re-sign: `chickpkg.Main --cli sign --dir "<dir>" --key <name>`.
3. Run `ipfs add -r --profile=unixfs-v1-2025 "<dir>"` to get the new root CID.
4. Share the new CID, update the `_dnslink.` TXT record, or republish IPNS. Unchanged files reuse existing blocks and are skipped by the client's 3-way SHA-256 diff. Because of rollback protection, always publish the newest signature; re-pointing a name to an older signed CID is rejected by clients that already installed a newer one.

## Seeding and Availability
Clients default to `seeding = "none"`. Keep at least one node of your own (or a pinning service) providing the current root CID. Users who choose `installed_only` or `full_pack` also help provide the content.

See also: [Package Format](package-format.md), [Protocol](protocol.md), [README](README.md).
