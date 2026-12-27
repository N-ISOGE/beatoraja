# Legacy Difficulty-Table IPFS Rules

Prior to beatoraja 0.9.0, the built-in `MusicDownloadProcessor` read `ipfs`, `ipfs_diff`, and `org_md5` from difficulty tables without a formal specification:
- Only 11 hardcoded table domains were permitted.
- Downloads requested `api/v0/get` as `tar.gz` from a default public gateway (`https://gateway.ipfs.io/`), which no longer serves RPC APIs.
- Tar entries were unpacked directly into `ipfs/[Artist]Title` without path-traversal checks and overwrote colliding folders.
- Single-file `ipfs_diff` payloads were saved as `<CID>.bms`, breaking `.bmson` diffs.

## How `chick-pkg` Handles Legacy Hints

When beatoraja sends a protocol v1 `download` request with `hints.ipfs`, `hints.appendIpfs`, and `hints.parentMd5`:
1. **Subscribed Hash Index First:** `chick-pkg` checks already-installed subscribed packages by requested `sha256` or `md5`.
2. **Package or Tree Resolution:** If `hints.ipfs` resolves to a directory with `chick-pkg.toml` at its root, it is handled as a regular package (chart folders traced from chart files, video-only BGA by default, signature verified when present; see [Package Format](package-format.md)). Otherwise a `chick-pkg.json` index is used when present. A plain legacy tree is traversed via `POST /api/v0/ls?arg=<cid>&size=false&resolve-type=true` and fetched via `POST /api/v0/cat` with strict path validation, size verification via `files/stat` when available, and SHA-256 recording for later 3-way updates. Without an index, non-chart files cannot be verified against author-provided hashes before download.
3. **Safe Diff Placement (`hints.appendIpfs`):** Diff-only requests require an existing local base folder matching `hints.parentMd5` (refused with `-32002` if absent, preventing unsafe overwrites). Single-file diff payloads are inspected to preserve `.bmson` vs `.bms` extensions.
4. **Node Policy:** Requests go only to the configured Kubo RPC node (blank `rpc_url` auto-discovers a loopback Kubo; explicit `rpc_url` may point to a LAN/remote Kubo, requiring HTTPS whenever `auth_token_env` is set). With `gateway_fallback = false` (default), no public HTTP gateway is contacted. Fetched content is not pinned unless `seeding` is `installed_only` or `full_pack` (see [Protocol](protocol.md)).
5. **File State:** Legacy-tree files fetched this way are recorded as `MANAGED` with their SHA-256, so later updates follow the same 3-way tracking (`MODIFIED_BY_USER`, `USER_DELETED`, `UNTRACKED`) as regular packages. With **Include BGA** off, only video files are skipped as `EXCLUDED_BY_POLICY`; static images are always fetched (see [Protocol](protocol.md#state-model)).
6. **Host Verification:** `chick-pkg` verifies the requested chart hash locally and returns absolute paths under `ipfs/`; beatoraja independently re-verifies the hash before registering the chart in `songdata.db`.

See also: [Protocol Contract](protocol.md), [Package Format](package-format.md), [README](README.md).
