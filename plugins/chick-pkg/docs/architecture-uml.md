# chick-pkg Architecture & UML Design Reference

This document presents the current implemented architecture of `chick-pkg` (Stage 1) and its integration with `beatoraja` using modular boundaries and standard Mermaid UML views.

---

## 0. Module Map & Ownership Boundaries

The codebase is organized into **6 cohesive modules** across two strictly separated processes (the `beatoraja` host keeps zero TOML dependency and talks to `chick-pkg` strictly over JSON):

| Module | Location | Responsibility | Public Interface / Boundary |
| --- | --- | --- | --- |
| **M1. Host Launcher & Select UI** | `src/bms/player/beatoraja/launcher/` (`ExternalToolsView`, `ChickPkgLauncherBridge`), `select/` (`MusicSelector` notices) | 5-section integrated `chick-pkg` panel (Kubo + Save folder, Subscriptions, Sync/Unpin, Policy, Publish) & music-select download unavailability notices. | JSON-only CLI calls (`--cli ...`) and Kubo health probes (`/api/v0/version`, `/diag/healthy`). Zero TOML parsing. |
| **M2. Protocol & Entrypoint** | `plugins/chick-pkg/.../chickpkg/Main.java`, `rpc/StdioDaemon.java`, `json/MiniJson.java` | Process entrypoint (`--stdio` persistent NDJSON daemon + `--cli` one-shot JSON commands), `song.download` v1, chunked `library/added`, async job cancellation. | JSON-RPC 2.0 on stdin/stdout (`--stdio`) and single-line JSON on stdout (`--cli`). |
| **M3. Package Metadata & Classifier** | `plugins/chick-pkg/.../toml/MiniToml.java`, `pkg/ChickPkgToml.java`, `pkg/ChickPkgManifest.java`, `pkg/BgaClassifier.java` | `./chick-pkg.toml` parsing, leaf chart reverse-tracing, video-only BGA classification, 2-tier ignore rules, nested package boundaries, CP932 warnings. | `BgaClassifier.scanLocalPackage(...)`, `ChickPkgToml.parse(...)`, `ChickPkgManifest.parse(...)`. |
| **M4. Identity & Trust (Crypto)** | `plugins/chick-pkg/.../crypto/ChickPkgKeyStore.java`, `crypto/PackageSigner.java` | Plugin-owned Ed25519 keystore (`<dataDir>/keys/`), `k51...` CIDv1 derivation, `chick-pkg.sig.json` v2 length-prefixed signing, rollback & subpackage chain verification. | `ChickPkgKeyStore`, `PackageSigner.signLocalPackage`, `PackageSigner.verifyEnvelope`. |
| **M5. Sync, Diff, WAL & Publishing Engine** | `plugins/chick-pkg/.../pkg/ChickPkgConfig.java`, `pkg/PackageService.java`, `pkg/PackagePublisher.java`, `pkg/ThreeWayDiff.java`, `pkg/WalUpdater.java` | Config/state persistence & file locking, 3-way SHA-256 diff (`.orig` preservation), 4-stage atomic WAL sync, on-demand `appendIpfs`, and end-to-end package publishing. | `PackageService` (consumer side) & `PackagePublisher` (author side). |
| **M6. IPFS / Kubo Transport & Path Safety** | `plugins/chick-pkg/.../ipfs/KuboClient.java`, `ipfs/PathSafety.java` | POST-only Kubo RPC v0 client (loopback discovery, streaming `addDirectory`, `mfsLink` under `/chick-pkg/<name>`, `namePublish`, pin/key RPCs, watchdog) and containment/filename guards. | `KuboClient`, `PathSafety`. |

```mermaid
flowchart TB
    M1["M1. Host Launcher & Select UI<br/>(ExternalToolsView · ChickPkgLauncherBridge)"]
    M2["M2. Protocol & Entrypoint<br/>(Main · StdioDaemon · MiniJson)"]
    M3["M3. Metadata & Classifier<br/>(MiniToml · ChickPkgToml · BgaClassifier · Manifest)"]
    M4["M4. Identity & Trust<br/>(ChickPkgKeyStore · PackageSigner)"]
    M5["M5. Sync / WAL / Publish Engine<br/>(Config · PackageService · PackagePublisher · ThreeWayDiff · WalUpdater)"]
    M6["M6. Kubo Transport & Path Safety<br/>(KuboClient · PathSafety)"]

    M1 -->|"JSON CLI / --stdio NDJSON"| M2
    M2 --> M5
    M5 --> M3
    M5 --> M4
    M5 --> M6
    M4 --> M3
    M3 --> M6
```

---

## 1. Component & Deployment Architecture

```mermaid
flowchart LR
    subgraph Host["beatoraja Host (Java 17, Zero TOML Dependency)"]
        ETV["ExternalToolsView (JavaFX 5-Section UI)"]
        BR["ChickPkgLauncherBridge (JSON CLI + Health)"]
        TR["ToolRegistry (tools/*/tool.json)"]
        SDS["SongDownloadService (JSON-RPC v1 Client)"]
        SDB["SQLiteSongDatabaseAccessor (songdata.db)"]
    end

    subgraph Plugin["plugins/chick-pkg (Pure Java 17, 0 External Deps)"]
        MAIN["Main (--stdio / --cli)"]
        STDIO["StdioDaemon (NDJSON + Async Jobs)"]
        SVC["PackageService (Sync, On-Demand, Verify)"]
        PUB["PackagePublisher (Meta, Sign, Upload, MFS, IPNS)"]
        BGA["BgaClassifier + ChickPkgToml + MiniToml"]
        CRYPTO["ChickPkgKeyStore + PackageSigner (Ed25519)"]
        DIFF["ThreeWayDiff (3-Way SHA-256)"]
        WAL["WalUpdater (4-Stage Atomic WAL)"]
        KUBO_C["KuboClient (POST /api/v0/* + Streaming Add + MFS)"]
    end

    subgraph Storage["Local Filesystem (Isolated Data & Save Roots)"]
        DATA["~/.chick-pkg/ (config.toml, state.json, keys/, pending-added.jsonl)"]
        GAME["<ipfs_root>/<pack>/ (Songs, Charts, Stagefiles, Optional Video BGA)"]
    end

    subgraph IPFS["IPFS Network (Kubo v0.43+)"]
        LOCAL["Local Kubo RPC (127.0.0.1:5001/5002 via ~/.ipfs/api + MFS /chick-pkg)"]
        REMOTE["Remote Kubo RPC (LAN HTTP / Authenticated HTTPS)"]
        SWARM["P2P Bitswap Swarm (Publisher <-> Subscriber)"]
    end

    ETV --> BR
    BR -->|"--cli config/sync/unpin/meta/key/publish (JSON)"| MAIN
    BR -->|"POST /api/v0/version + /diag/healthy"| LOCAL
    BR -->|"POST /api/v0/version + /diag/healthy"| REMOTE
    TR -->|"discovers tool.json"| SDS
    SDS <-->|"--stdio NDJSON (song.download, library/added)"| STDIO
    SDS -->|"re-verifies chart hash"| SDB

    MAIN --> STDIO
    MAIN --> SVC
    MAIN --> PUB
    STDIO --> SVC
    SVC --> BGA
    SVC --> CRYPTO
    SVC --> DIFF
    SVC --> WAL
    SVC --> KUBO_C
    PUB --> BGA
    PUB --> CRYPTO
    PUB --> KUBO_C
    WAL --> GAME
    SVC --> DATA
    CRYPTO --> DATA

    KUBO_C -->|"blank rpc_url (loopback-only)"| LOCAL
    KUBO_C -->|"explicit rpc_url (key-import: loopback or HTTPS+token)"| REMOTE
    LOCAL <-->|"libp2p Bitswap"| SWARM
    REMOTE <-->|"libp2p Bitswap"| SWARM
```

---

## 2. Core Domain Class Diagram

```mermaid
classDiagram
    class ChickPkgLauncherBridge {
        +load(tool, gameRoot, dataDir) Settings
        +save(tool, gameRoot, dataDir, settings) void
        +checkKuboHealth(rpcUrl, authTokenEnv, gatewayFallback) String
        +runPluginCli(tool, gameRoot, dataDir, action, targetId) String
        +isLoopbackEndpoint(uri) boolean
    }

    class StdioDaemon {
        -PackageService service
        -ExecutorService workers
        +run(in, out) void
        -handleInitialize() Map
        -handleDownload() Map
        -handleHealthCheck() Map
        -handleSyncNowAsync() Map
        -handlePinControl() Map
    }

    class PackageService {
        -Path dataDir
        -Path gameBaseDir
        +openKubo(cfg) KuboClient
        +syncSubscriptions(id, cancel, progress) List~SyncSummary~
        +unpinSubscription(id) void
        +downloadByRequest(sha256, md5, ipfs, appendIpfs, parentMd5) DownloadOutcome
        -verifyRemote(kubo, cid, rec, manifest) void
    }

    class ChickPkgToml {
        +int schema
        +String id
        +String name
        +String version
        +boolean preserveStagefile
        +boolean absorbNested
        +KeyScope keyScope
        +List~String~ bgaIncludeGlobs
        +List~String~ bgaExcludeGlobs
        +List~String~ ignorePatterns
        +List~SubpackageRef~ subpackages
        +parse(tomlText) ChickPkgToml
    }

    class SubpackageRef {
        +String id
        +String path
        +String cid
        +String ipns
        +String publicKey
        +isPinned() boolean
        +isDynamic() boolean
    }

    class BgaClassifier {
        +Set~String~ VIDEO_EXTENSIONS
        +Set~String~ PICTURE_EXTENSIONS
        +isDefaultIgnoredPath(rel) boolean
        +scanLocalPackage(root) ClassifiedPackage
        +classify(meta, paths, excluded, ignored, root, charts) ClassifiedPackage
    }

    class ChickPkgKeyStore {
        +String DEFAULT_KEY_ALGO
        +String DEFAULT_KEY_FORMAT
        +generateKey(dataDir, name, scope) KeyRecord
        +loadKey(dataDir, name) KeyRecord
        +listKeys(dataDir) List~KeyRecord~
        +toPkcs8Pem(rec) String
        +ipnsIdFromRawPublicKey(rawPub) String
        +rawPublicKeyFromIpnsId(ipnsId) byte[]
        +sign(rec, msg) byte[]
        +verify(rawPub, msg, sig) boolean
    }

    class PackageSigner {
        +computeFilesDigest(files) String
        +canonicalSigningPayload(...) byte[]
        +signLocalPackage(dir, key) SignedEnvelope
        +verifyLocalPackage(dir, trusted) VerificationResult
        +verifyEnvelope(env, id, digest, subs, trusted) VerificationResult
        +verifySubpackageChain(parent, subId, childCid, childEnv, childDigest) VerificationResult
    }

    class ThreeWayDiff {
        +compute(prevFiles, nextFiles, pkgDir, includeBga, preserveOrig) DiffPlan
        +sha256OfFile(path) String
    }

    class WalUpdater {
        +recoverIfNeeded() void
        +apply(state, rec, cid, manifest, plan, seeding, includeBga) ApplyResult
        +reconcilePins(kubo, state, rec, root, direct) void
    }

    class KuboClient {
        +version() VersionInfo
        +healthCheck() HealthInfo
        +resolveName(name) String
        +listDirectory(cid) List~LsLink~
        +catToFile(path, dest, maxBytes, expectedSize, expectedSha) CatResult
        +pinAdd(cid) void
        +pinAddFile(cidPath) void
        +pinRemove(cid) void
        +keyImportPkcs8Pem(name, pem) String
        +keyRemove(name) void
        +keyList() Map
    }

    ChickPkgLauncherBridge ..> StdioDaemon : CLI config-get/set & sync
    StdioDaemon --> PackageService
    PackageService --> BgaClassifier
    PackageService --> PackageSigner
    PackageService --> ThreeWayDiff
    PackageService --> WalUpdater
    PackageService --> KuboClient
    ChickPkgToml *-- SubpackageRef
    BgaClassifier --> ChickPkgToml
    PackageSigner --> ChickPkgKeyStore
    PackageSigner --> BgaClassifier
    WalUpdater --> KuboClient
    WalUpdater --> ThreeWayDiff
```

---

## 3. Sequence Diagrams

### 3.1 Launcher Configuration, Signed Sync & Library Notification

```mermaid
sequenceDiagram
    actor User
    participant ETV as ExternalToolsView (FX)
    participant Bridge as ChickPkgLauncherBridge
    participant CLI as chick-pkg (--cli / --stdio)
    participant Svc as PackageService
    participant Kubo as Kubo RPC (Local or Remote)
    participant Signer as PackageSigner
    participant WAL as WalUpdater (4-Stage)

    User->>ETV: Edit Kubo URL / Policy / Subscriptions
    ETV->>Bridge: save(tool, gameRoot, dataDir, snapshot)
    Bridge->>CLI: --cli config-set (JSON on stdin)
    CLI-->>Bridge: {"ok":true} (atomic config.toml write)

    User->>ETV: Click "Sync Now"
    ETV->>Bridge: runPluginCli("sync", subId)
    Bridge->>CLI: --cli sync --id <subId>
    CLI->>Svc: syncSubscriptions(subId)
    Svc->>WAL: recoverIfNeeded()
    Svc->>Kubo: POST /api/v0/ls?size=false&resolve-type=true
    Kubo-->>Svc: Directory links & chick-pkg.toml / chick-pkg.sig.json
    Svc->>Signer: verifyEnvelope(sig, id, filesDigest, trustedIpnsId)
    alt Signature invalid / rollback / signer mismatch
        Signer-->>Svc: VerificationResult(valid=false)
        Svc-->>CLI: Abort BEFORE WAL (local INSTALLED state untouched)
    else Verified (or legacy unsigned allowed)
        Signer-->>Svc: VerificationResult(valid=true)
        Svc->>WAL: apply(3-way DiffPlan, seeding policy)
        WAL->>Kubo: POST /api/v0/cat (bounded + idle watchdog + SHA-256)
        WAL->>WAL: STAGING -> BACKUP_OLD -> MOVED_NEW -> COMMITTED
        WAL->>Kubo: reconcilePins (none=0 / installed_only / full_pack)
        WAL-->>Svc: addedCharts[] -> pending-added.jsonl
        Svc-->>CLI: {"ok":true, results:[...]}
        CLI-->>ETV: Refresh status
    end
```

### 3.2 Key Pre-Issuance, Kubo Reinstall Recovery & Chained Subpackage Verification

```mermaid
sequenceDiagram
    actor Author
    participant CLI as chick-pkg CLI
    participant KS as ChickPkgKeyStore (~/.chick-pkg/keys/)
    participant Signer as PackageSigner
    participant Kubo as Kubo Node (Loopback or Auth HTTPS)
    participant Sub as Subscriber PackageService

    Author->>CLI: --cli key-gen --name pub1 --scope publisher
    CLI->>KS: generateKey (Ed25519, key_algo, key_format, lock + no-overwrite)
    KS-->>CLI: {"ok":true, "ipns_id":"k51...", "public_key":"..."}

    Author->>CLI: --cli sign --dir ./my-pack --key pub1
    CLI->>Signer: scanLocalPackage + canonicalSigningPayload (v2 length-prefixed)
    Signer->>KS: sign(Ed25519)
    Signer-->>CLI: Writes chick-pkg.sig.json (self-describing CID-first)

    Note over Author,Kubo: Optional IPNS pointer or recovery after Kubo reinstall
    Author->>CLI: --cli key-import-kubo --name pub1
    CLI->>Kubo: POST /api/v0/key/import?format=pem-pkcs8-cleartext
    Note right of Kubo: Refused unless loopback OR (https + bearer token)
    Kubo-->>CLI: {"Id":"k51..."} (exact match with keystore ipns_id)

    Sub->>Signer: verifySubpackageChain(parentEnv, subId, childCid, childEnv, childDigest)
    alt Fixed Snapshot (Pinned CID)
        Signer-->>Sub: Verify childCid == parent signed ref.cid
    else Dynamic Tracking (ipns / public_key)
        Signer-->>Sub: Verify childEnv signature + childDigest under parent trusted key
    end
```

---

## 4. Four-Layer State Model (`stateDiagram-v2`)

### 4.1 Layer 1 — Package Lifecycle State

```mermaid
stateDiagram-v2
    [*] --> UNINSTALLED
    UNINSTALLED --> SYNCING : sync requested
    INSTALLED --> UPDATE_AVAILABLE : remote CID changed
    UPDATE_AVAILABLE --> SYNCING : sync requested
    SYNCING --> APPLYING : manifest & signature verified
    SYNCING --> INSTALLED : download/verify failed (Job.FAILED, local intact)
    SYNCING --> UNINSTALLED : initial sync failed
    APPLYING --> INSTALLED : WAL COMMITTED + cleanup ok
    APPLYING --> CLEANUP_PENDING : COMMITTED but staging/journal locked
    APPLYING --> RECOVERY_PENDING : interrupted before COMMITTED
    CLEANUP_PENDING --> INSTALLED : next startup cleanup ok
    RECOVERY_PENDING --> INSTALLED : rollback/recovery ok
    INSTALLED --> DISABLED : subscription disabled
    DISABLED --> INSTALLED : re-enabled (same CID)
    DISABLED --> UPDATE_AVAILABLE : re-enabled (new CID)
```

### 4.2 Layer 2 — Individual File 3-Way Tracking State

```mermaid
stateDiagram-v2
    [*] --> MANAGED : installed matching manifest SHA-256
    [*] --> EXCLUDED_BY_POLICY : video BGA skipped (include_bga=false)
    [*] --> UNTRACKED : user local file not in manifest

    MANAGED --> MODIFIED_BY_USER : local SHA-256 differs from base
    MANAGED --> EXCLUDED_BY_POLICY : include_bga toggled OFF (unmodified deleted)
    MANAGED --> USER_DELETED : user manually deleted file

    EXCLUDED_BY_POLICY --> MANAGED : include_bga toggled ON (re-downloaded)
    MODIFIED_BY_USER --> MODIFIED_BY_USER : preserved on BGA OFF or update (.orig backup)
    USER_DELETED --> USER_DELETED : skipped on BGA ON or normal update
    UNTRACKED --> UNTRACKED : never touched by package manager
```

### 4.3 Layer 3 — Authoring / Packaging State

```mermaid
stateDiagram-v2
    [*] --> DRAFT : chick-pkg.toml created (~7 lines)
    DRAFT --> INDEXED : scan-local (leaf songs, video BGA, IGNORED filtered)
    INDEXED --> PUBLISHED : sign (Ed25519 sig.json) + IPFS publish
    PUBLISHED --> DIRTY : local file or subpackage CID modified
    DIRTY --> INDEXED : re-scan / re-index
    DIRTY --> PUBLISHED : re-sign + re-publish
```

### 4.4 Layer 4 — Runtime States (Job / Kubo Node / Seeding)

```mermaid
flowchart LR
    subgraph Job["Async Control RPC Job (jobId)"]
        J1["ACCEPTED"] --> J2["RUNNING"]
        J2 --> J3["SUCCEEDED"]
        J2 --> J4["FAILED"]
        J2 --> J5["CANCELLED"]
    end

    subgraph Node["Kubo Node Health"]
        N1["ONLINE (/version + /diag/healthy 200)"]
        N2["DEGRADED (/version 200, /diag/healthy err)"]
        N3["OFFLINE (unreachable)"]
    end

    subgraph Seed["Seeding / Pin State"]
        S1["UNPINNED (default: none)"]
        S2["PINNED_INSTALLED (direct pins)"]
        S3["PINNED_FULL (recursive pin)"]
    end
```

---

## 5. WAL 4-Stage Atomic Commit & Recovery Flow

```mermaid
flowchart TD
    START["Begin Package Apply (FileLock held)"] --> S1["Stage 1: STAGING (same volume as ipfs/)"]
    S1 --> S1A["Download via /api/v0/cat + SHA-256 + Size Cap"]
    S1A --> S2["Stage 2: BACKUP_OLD"]
    S2 --> S2A["Re-verify local digest; copy targets to rollback/ + .orig backups"]
    S2A --> J2["Write tx.journal (BACKUP_OLD, RECOVERY_PENDING)"]
    J2 --> S3["Stage 3: MOVED_NEW"]
    S3 --> J3["Write tx.journal (MOVED_NEW, RECOVERY_PENDING)"]
    J3 --> S3A["NTFS backoff move payload/ -> gameRoot/ipfs/<pack>/ + delete obsolete"]
    S3A --> S3B["reconcilePins + atomic save state.json"]
    S3B --> S4["Stage 4: COMMITTED"]
    S4 --> J4["Write tx.journal (COMMITTED, CLEANUP_PENDING)"]
    J4 --> CLEAN["Delete staging/ + tx.journal"]
    CLEAN --> DONE["Package.INSTALLED"]

    S3A -. "Crash / NTFS lock exhausted (< COMMITTED)" .-> REC["Next startup: restore rollback/, delete createdTargets, restore prevRecord -> RECOVERY_PENDING cleared"]
    CLEAN -. "Cleanup locked (>= COMMITTED)" .-> CLN["Remain CLEANUP_PENDING; retry cleanup on next startup"]
```

See also: [README](README.md), [Package Format](package-format.md), [Publishing](publishing.md), [Protocol Contract](protocol.md), [Legacy Table IPFS Rules](legacy-table-ipfs.md).
