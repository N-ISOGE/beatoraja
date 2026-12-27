# Package Format (`chick-pkg.toml`)

A `chick-pkg` package is a **folder**. Two boundaries define it:
- **Upper boundary:** the folder containing `./chick-pkg.toml` is the package root.
- **Leaf boundary:** chart files (`.bms`, `.bme`, `.bml`, `.pms`, `.bmson`) at any nesting depth mark chart nodes.

Authors write about 7 lines of metadata once; chart discovery, BGA classification, and the hash index are generated automatically.

## Author Metadata (`./chick-pkg.toml`)

```toml
schema = 1
id = "sample-pack"            # lowercase letters, digits, and hyphens
name = "Sample Pack"
version = "20250301-r1"       # YYYYMMDD-<tag>
authors = ["Author / Team"]
event = "Sample Event"
preserve_stagefile = true     # keep #STAGEFILE / #BANNER / #BACKBMP images
```

- `schema`: must be `1`.
- `id`: package identifier, `[a-z0-9-]`.
- `name`: display and folder name (placed under `ipfs/<name>/`); defaults to `id`.
- `version`: `YYYYMMDD-<tag>`, tag optional (for example `20250301-r1`, `20250301-hotfix`). It is a label only; whether files change is decided by content hashes.
- `authors`, `event`: optional descriptive fields.
- `preserve_stagefile`: defaults to `true`. Images referenced by `#STAGEFILE`, `#BANNER`, and `#BACKBMP` are normal files, never BGA.

### Optional Sections (only for exceptions)

```toml
absorb_nested = false             # true = absorb nested chick-pkg.toml folders into this package
key_scope = "publisher"           # publisher | package; omit to inherit the signing key's scope

[bga]
include = ["bonus/movie/*.png"]   # force files to be treated as BGA
exclude = ["song01/title.mp4"]    # force files to be treated as normal files

[ignore]
patterns = ["work/**", "*.psd"]   # extra exclusions at packaging/index time

[preserve]
paths = ["song01/custom.bms"]     # never overwrite a locally modified copy

[sabun]
org_md5 = ["fedcba9876543210fedcba9876543210"]   # base charts this package adds diffs for

[[subpackages]]
id = "extra-pack"
path = "extra"                    # defaults to id
cid = "bafy..."                   # fixed snapshot

[[subpackages]]
id = "live-pack"
ipns = "k51..."                   # dynamic tracking (or public_key = "...")
```

Globs are relative to the package root and use `/` separators. Each subpackage needs a unique `id` and `path`, and sets either `cid` or `ipns` / `public_key`, never both.

`key_scope` is optional. When omitted, signing inherits the scope recorded with the signing key in the keystore. When set, it must match that key's scope; a mismatch is rejected at signing time (see [Publishing Guide](publishing.md#2-signing-keys)).

## Folder Layout Rules

```text
my-pack/
  chick-pkg.toml
  day1/
    artist-a - song/       <- chart node (contains a chart)
      song_7key.bms
      bga.mp4
      another/             <- nested chart node, kept even if not standalone playable
        extra.bme
  docs/readme.txt          <- non-chart folder: normal file
```

| Situation | Rule |
| --- | --- |
| Package root | The folder containing `chick-pkg.toml`. |
| Chart nodes | Any folder containing a chart file, at any depth. Nested chart folders are retained as chart nodes even when they are not playable on their own. |
| Same file name in several songs (e.g. `bga.mp4`) | `#BMPxx`, `#VIDEOFILE`, and `#STAGEFILE` references resolve only relative to the referencing chart's folder. |
| Folders without charts (`docs/`, `bonus/`) | Normal files; use `[bga].include` if needed. |
| Author-bundled extras (`.bms_`, `.xxx`, `readme.txt`) | Preserved as regular files. |

### Nested packages and `[[subpackages]]`
- A subfolder with its own `chick-pkg.toml` is a **separate package** by default and is excluded from the parent. Set `absorb_nested = true` to absorb it into the parent instead.
- `[[subpackages]]` composes other packages into this one:
  - `cid`: a fixed snapshot. The parent signature covers this exact child CID.
  - `ipns` / `public_key`: dynamic tracking. The parent trusts the child's key, and the child's own signature is verified in a chain (see [Publishing Guide](publishing.md)).
  - Every declaration (id, path, mode, `cid` / `ipns` / `public_key`) is listed in the parent's `chick-pkg.sig.json` and covered by the parent signature.
- **Stage 1 (current):** local `[[subpackages]]` declarations, parent signing over them, and parent/child signature chain verification. **Stage 2 (planned):** automatic recursive remote download and sync of declared subpackages. Until then, clients subscribe to each child package separately.

### Original file names
File names are kept exactly as authored. Only the following are rejected:
- `..` path components
- Windows reserved names (`CON`, `PRN`, `AUX`, `NUL`, `COM0-9`, `LPT0-9`)
- Forbidden characters `< > : " / \ | ? *` and control characters
- Trailing dot or space
- Case-insensitive (NTFS) name collisions

Other NTFS-legal special characters and mojibake file names are kept intact and never renamed.

### Default ignore
At packaging and index time these are always skipped: `.beatoraja-*` (for example `.beatoraja-archives/`), `.DS_Store`, `Thumbs.db`, `desktop.ini`, `._*`. Add more with `[ignore].patterns`. Ignored files never enter the index (they are not tracked on the client either).

## BGA Classification (3 layers)

| Layer | Who | What |
| --- | --- | --- |
| Level 0 (automatic) | Plugin / packer | Only **video** files are BGA: `.mp4`, `.m4v`, `.wmv`, `.webm`, `.mpg`, `.mpeg`, `.m1v`, `.m2v`, `.avi`. Same-stem videos in one song folder (e.g. `BGA.mp4` + `BGA.mpg`) are grouped as one BGA. Static `#BMPxx` images (`.bmp`, `.png`, `.jpg`, ...) and `#STAGEFILE` / `#BANNER` / `#BACKBMP` images (in every `#RANDOM` branch) stay as normal files. |
| Level 1 (exceptions) | Package author | `[bga].include` / `[bga].exclude` globs. |
| Level 2 (index) | Generated | Per-file role (`bga`, `chart`, `audio`, `other`) and SHA-256. Do not edit. |

On the client, an excluded BGA file is tracked as `EXCLUDED_BY_POLICY` (see [Protocol](protocol.md#state-model)).

## How Clients Read a Published Package

A package is addressed CID-first: the root CID is self-describing (its `chick-pkg.toml`, `chick-pkg.sig.json`, and index travel inside it), so a CID alone is enough to fetch and verify it. DNSLink and IPNS only point to the latest CID and are optional.

The client looks at the package root CID in this order:
1. **`chick-pkg.toml`** — scanned with the rules above. This is the normal case.
2. **`chick-pkg.json`** — an explicit file index (below), used when there is no `chick-pkg.toml`.
3. **Plain tree** — files are listed and fetched as-is (see [Legacy Table Rules](legacy-table-ipfs.md)).

`chick-pkg --cli scan-local --dir <package-root>` prints the classified file list (path, role, size, SHA-256, preserve) before publishing.

## Explicit File Index (`chick-pkg.json`)

`chick-pkg.json` (`schemaVersion: 1`) is a machine-generated index of every file's size, SHA-256, and role. Do not edit it by hand.

```json
{
  "schemaVersion": 1,
  "id": "sample-pack",
  "name": "Sample Pack",
  "version": "20250301-r1",
  "charts": [
    {
      "path": "song01/another.bms",
      "md5": "0123456789abcdef0123456789abcdef",
      "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
      "org_md5": ["fedcba9876543210fedcba9876543210"]
    }
  ],
  "files": [
    { "path": "song01/another.bms", "fileSize": 48120, "sha256": "0123…", "category": "chart", "preserve": false },
    { "path": "song01/bga.mp4", "fileSize": 12451840, "sha256": "aaaa…", "category": "bga", "preserve": false }
  ]
}
```

- `charts[]`: `md5` / `sha256` in lowercase hex (at least one). `org_md5` (string or array) and `org_sha256` identify base charts for diff charts.
- `files[]`: `path` (safe relative path), `fileSize` (`>= 0`), `sha256` (64-char lowercase hex), `category` (`chart`, `audio`, `bga`, `other`), `preserve`.

## Default Safety Limits
- Maximum package download: **8 GiB**
- Maximum total extraction size: **16 GiB**
- Maximum single file size: **4 GiB**
- Maximum file entries: **100,000**

## Updates: 3-Way SHA-256 Diff and Journaled Replacement
Updates compare the previous index, the new index, and the local file's SHA-256:
- `MANAGED` files are updated automatically.
- `MODIFIED_BY_USER` files are backed up to `<file>.orig` before replacement (or skipped when `preserve` is set or `.orig` backups are off).
- `USER_DELETED` files are not restored automatically.
- `UNTRACKED` user files are never deleted.
- New files are staged on the **same volume** as `ipfs/`, flushed, and moved into place under a journal (`STAGING -> BACKUP_OLD -> MOVED_NEW -> COMMITTED`). If retries for lock or sharing violations run out, originals are restored, or the package is left in `RECOVERY_PENDING` / `CLEANUP_PENDING` and resumed on the next run.

See also: [README](README.md), [Publishing Guide](publishing.md).
