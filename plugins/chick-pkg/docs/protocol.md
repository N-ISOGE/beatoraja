# Host Protocol v1, Settings, and Control RPC

`chick-pkg` implements beatoraja External Song Downloader Protocol v1 (`tools/chick-pkg/tool.json`, `lifecycle: "persistent"`, `capabilities: {"song.download": [1], "library.notify": [1]}`).

The launcher and the plugin split responsibilities in a mixed model:
- **Static settings** live in `config.toml`, owned and parsed only by the plugin.
- **One-shot actions** (health check, sync now, pin control) are explicit commands: `--cli` subcommands from the launcher UI, or control requests over `--stdio`.

## Protocol v1 Rules (`--stdio`)
- **Transport:** UTF-8 (no BOM) NDJSON over stdin/stdout (max 1 MiB per line). `stdout` is strictly reserved for JSON-RPC 2.0 messages; all logs go to `stderr`.
- **`initialize`:**
  - Checks `protocolVersion == 1`. An error response from `initialize` causes the host to disable the downloader without restarting.
  - Checks `params.capabilities.libraryAdded == true` before ever emitting `library/added` notifications.
  - Logs a warning to `stderr` if `params.bmsRoots` does not include the configured `ipfs/` placement directory.
  - Responds within 10 seconds with `{"maxConcurrent": 1}`.
- **Control Request Timeout:** Non-`download` requests must respond within **10 seconds**.
- **`download`:**
  - Uses `sha256`/`md5` and optional `hints` (`ipfs`, `appendIpfs`, `parentMd5`, `url`).
  - Emits optional `download/progress` notifications throttled to at least 100 ms intervals.
  - Error codes: `-32001` (not found), `-32002` (policy/limit refused), `-32003` (Kubo/network error), `-32004` (placement/validation error), `-32800` (cancelled).
- **`$/cancelRequest`:** Aborts active Kubo HTTP streams, cleans staging, and responds with `-32800`.
- **`library/added`:** Sent only when `capabilities.libraryAdded == true`, split into chunks of at most 10,000 paths and at most 1 MiB UTF-8 JSON bytes per line.
- **`shutdown` & `stdin` EOF:** On `shutdown`, cancels active work, returns `{}`, and exits within **5 seconds**. Exits immediately on `stdin` EOF.

## Control RPC (`--stdio` extension)
All control requests answer within the 10-second limit. Long work is accepted immediately and finishes asynchronously.

| Method | Params | Response |
| --- | --- | --- |
| `ipfs.healthCheck` | none | Synchronous. Calls Kubo `POST /api/v0/version` and `POST /api/v0/diag/healthy`. |
| `pack.syncNow` | optional `id` (subscription) | Asynchronous: `{"accepted": true, "jobId": "..."}`, then `chickpkg/jobStatus` notifications carrying the job state (see [State Model](#state-model)). |
| `ipfs.pinControl` | `action`: `list` / `pin` / `unpin`; `id` (subscription) or `cid` | `list` and `unpin` are synchronous. `pin` (may fetch a large tree) is accepted asynchronously like `pack.syncNow`. |

## Settings File (`config.toml`)
Stored in `~/.chick-pkg/config.toml` (or under `CHICK_PKG_HOME`). Written atomically; the plugin reads the latest file on each operation.

```toml
[kubo]
rpc_url = ""                          # blank = auto-detect the local loopback node; or an explicit LAN/remote Kubo RPC URL
auth_token_env = "CHICK_PKG_KUBO_TOKEN"  # name of an environment variable; the token is never stored

[policy]
gateway_fallback = false              # HTTP gateway fallback only; does not restrict the Kubo RPC endpoint
seeding = "none"                      # none | installed_only | full_pack
include_bga = true
preserve_orig = true                  # back up user-edited files as <file>.orig before replacing
ipfs_root = "ipfs"

[[subscriptions]]
id = "sample-pack"
name = "Sample Pack"
source = "_dnslink.pack.example.org"  # DNSLink, IPNS name, or CID
enabled = true
```

- A bearer token is sent only when `auth_token_env` names a set environment variable, and never over plain HTTP to a non-loopback host.

### Kubo RPC endpoint policy
- **Blank `rpc_url`:** auto-discovers a loopback Kubo from `$IPFS_PATH/api`, then `~/.ipfs/api`, then `http://127.0.0.1:5001`. `api` files may contain a multiaddr (`/ip4/127.0.0.1/tcp/5001`) or the `127.0.0.1:<port>` shorthand; only loopback addresses are accepted and other entries are ignored.
- **Explicit `rpc_url`:** any `http`/`https` URL with a host, including a LAN or remote Kubo RPC node. `gateway_fallback` does not restrict this choice.
- **HTTPS with tokens:** when `auth_token_env` is set and the endpoint is not loopback, `rpc_url` must use `https`; otherwise the settings and the health check are refused.
- **No embedded credentials:** URLs with user info (`http://user:pass@host`) are rejected; use `auth_token_env` instead.
- **Seeding:** defaults to `none`, so a remote node is not asked to pin anything unless `installed_only` or `full_pack` is chosen explicitly.
- `seeding` controls what stays pinned in Kubo: `none` pins nothing extra (no doubled disk use), `installed_only` pins the installed files, `full_pack` pins the whole package root.

## Launcher Embedded UI Contract (`--cli`)
`tool.json` intentionally omits `gui`. The launcher embeds 4 minimal sections in **External Tools** (Kubo connection, subscriptions/CIDs, sync/unpin, policy toggles). The launcher never parses TOML; it calls the plugin with `${java}`:

| Command | Purpose |
| --- | --- |
| `chickpkg.Main --cli config-get` | Prints the settings as JSON (below), including `last_cid` / `pinned_cid` from package state. |
| `chickpkg.Main --cli config-set` | Reads the same JSON from stdin, validates it, and writes `config.toml` atomically. |
| `chickpkg.Main --cli version-check` | Verifies Kubo `POST /api/v0/version`. |
| `chickpkg.Main --cli status` | JSON status of subscriptions and last resolved CIDs. |
| `chickpkg.Main --cli sync [--id <id>]` | Resolves DNSLink/IPNS/CID and runs the 3-way SHA-256 diff and journaled update. |
| `chickpkg.Main --cli unpin --id <id>` | Unpins the package CID (`pin/rm`). |
| `chickpkg.Main --cli scan-local --dir <path>` | Scans a local package folder containing `chick-pkg.toml` and prints the classified file list. |

All commands accept `--data-dir <dir>` and `--game-dir <dir>` and print exactly one JSON object on stdout: `{"ok": true, ...}` on success, `{"ok": false, "error": "..."}` with a non-zero exit code on failure. This applies to every command, including the key commands (for example `key-list` returns `{"ok": true, "keys": [...]}`).

JSON exchanged by `config-get` / `config-set`:

```json
{
  "ok": true,
  "kubo": { "rpc_url": "", "auth_token_env": "CHICK_PKG_KUBO_TOKEN" },
  "policy": {
    "gateway_fallback": false,
    "seeding": "none",
    "include_bga": true,
    "preserve_orig": true,
    "ipfs_root": "ipfs"
  },
  "subscriptions": [
    {
      "id": "sample-pack",
      "name": "Sample Pack",
      "source": "_dnslink.pack.example.org",
      "enabled": true,
      "last_cid": "",
      "pinned_cid": ""
    }
  ]
}
```

`last_cid` and `pinned_cid` are read-only state; `config-set` ignores them.

Key and signing commands (`key-gen`, `key-list`, `key-import-kubo`, `sign`, `verify-sig`) are described in the [Publishing Guide](publishing.md). `key-import-kubo` sends a private key and is refused unless the Kubo RPC endpoint is loopback, or remote over HTTPS with an auth token; plain remote HTTP is never used for it.

## Addressing
Subscriptions are CID-first. A package root CID is self-describing (it contains `chick-pkg.toml`, the index, and `chick-pkg.sig.json`), so a CID alone is enough to fetch and verify it. DNSLink and IPNS are optional pointers to the latest CID; on resolution failure the client keeps the last known good CID. Kubo's default IPNS record lifetime is 48 hours, so publishers using IPNS should publish with a long lifetime and republish regularly (see [Publishing Guide](publishing.md#4-subscription-addressing)).

## Remote Signature Verification
On sync, `chick-pkg.sig.json` at the package root is checked before any file is applied:
- **Crypto agility:** `key_algo` (currently `ed25519`) and `key_format` (currently `pem-pkcs8-cleartext`) are part of the signed payload. Unsupported values are rejected.
- **TOFU:** the first verified key for a subscription is remembered; later updates must be signed by the same key.
- **IPNS continuity:** for IPNS subscriptions, the signing key must match the `k51...` name being resolved.
- **Package identity continuity:** the first authenticated package `id` is remembered per subscription (`authenticatedPackageId` in package state); a signed package with a different `id` is rejected.
- **Rollback protection:** `signed_at_epoch_ms` is covered by the signature and must not be older than that of the installed version, so an older signed release cannot be replayed.
- **Subpackages:** fixed `cid` children must match the CID covered by the parent signature; dynamic `ipns` / `public_key` children are verified with their own signature chained to the parent (`verifySubpackageChain`). Stage 1 verifies declared subpackages; automatic recursive remote download and sync of `[[subpackages]]` is planned for Stage 2.
- A missing, mismatched, rolled-back, or tampered signature is rejected **before** the journaled (WAL) apply starts, so local files are not touched.

## State Model
State is kept in four independent layers.

### 1. Package lifecycle (client, per subscription)
| State | Meaning |
| --- | --- |
| `UNINSTALLED` | Subscribed but nothing placed yet. |
| `SYNCING` | Resolving the CID, verifying the signature, fetching content. |
| `APPLYING` | Journaled replacement in progress. |
| `INSTALLED` | Placed and up to date. |
| `UPDATE_AVAILABLE` | A newer verified root CID is known. |
| `CLEANUP_PENDING` | Applied; leftover staging/backup cleanup resumes next run. |
| `RECOVERY_PENDING` | Interrupted apply; originals are restored or completed next run. |
| `DISABLED` | Subscription turned off. |

### 2. File tracking (client, 3-way SHA-256)
| State | Meaning |
| --- | --- |
| `MANAGED` | In the index and matches the package hash. Updated automatically. |
| `MODIFIED_BY_USER` | In the index but the local hash differs. Backed up to `.orig` or kept per `preserve`. |
| `EXCLUDED_BY_POLICY` | In the index but not placed because of a policy (for example **Include BGA** off). Restored when the policy changes. |
| `USER_DELETED` | In the index but deleted by the user. Not restored automatically. |
| `UNTRACKED` | Present locally but not in the index. Never touched. |

Files **ignored** at packaging time (default ignore list or `[ignore].patterns`) never enter the index, so they have no client file state. `EXCLUDED_BY_POLICY` is a client-side choice about indexed files; `UNTRACKED` is a local file the package does not know about.

### 3. Authoring (publisher side)
| State | Meaning |
| --- | --- |
| `DRAFT` | Folder has `chick-pkg.toml` but has not been scanned. |
| `INDEXED` | Scanned and classified (`scan-local`). |
| `PUBLISHED` | Signed and added to IPFS; the root CID is published. |
| `DIRTY` | Files changed after publishing; needs re-sign and re-publish. |

### 4. Runtime
| Item | States |
| --- | --- |
| Job (`chickpkg/jobStatus`) | `ACCEPTED`, `RUNNING`, `SUCCEEDED`, `FAILED`, `CANCELLED` |
| Kubo node | `ONLINE`, `OFFLINE`, `DEGRADED` |
| Seeding | `UNPINNED` (`none`), `PINNED_INSTALLED` (`installed_only`), `PINNED_FULL` (`full_pack`) |

See also: [README](README.md), [Package Format](package-format.md), [Legacy Table Rules](legacy-table-ipfs.md).
