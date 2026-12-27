# chick-pkg

## English

Open **External Tools → chick-pkg → Publish** in the launcher to edit metadata and publish a package. Scripts can use `--cli meta-get`, `--cli meta-save` and `--cli publish`. See the [Publishing Guide](publishing.md).

`chick-pkg` is an external song downloader plugin (`tools/chick-pkg/`) for beatoraja that fetches, incrementally updates, and pins BMS song packages through a standard local IPFS Kubo HTTP RPC node (`/api/v0/*`).

### Install & Setup
1. Extract the release ZIP into your beatoraja directory so `tools/chick-pkg/tool.json` and `tools/chick-pkg/lib/chick-pkg.jar` exist.
2. Start a local IPFS node (IPFS Desktop or Kubo v0.42+ / v0.43+).
3. Open the beatoraja launcher → **External Tools** → select `chick-pkg` as the Song Downloader and enable **Add `ipfs/` to BMS roots** under Other/Resources if needed.
4. Configure the embedded chick-pkg section:
   - **Kubo connection:** RPC URL and the *name* of an environment variable holding the RPC token (for example `CHICK_PKG_KUBO_TOKEN`). The token itself is never written to disk.
     - Blank RPC URL = auto-detect the local loopback node (`$IPFS_PATH/api`, `~/.ipfs/api`, then `http://127.0.0.1:5001`).
     - An explicit URL may point to a LAN or remote Kubo RPC node. If a token env is set for a non-loopback node, the URL must use `https`. URLs with embedded credentials (`user:pass@`) are rejected.
     - Seeding stays `none` by default, so a remote node pins nothing unless you opt in.
   - **Subscriptions / CIDs:** add a CID, DNSLink, or IPNS name per package. Packages are CID-first: a self-describing CID is always enough, and IPNS is optional.
   - **Sync / Unpin:** one-shot actions for the selected subscription.
   - **Policy:** include BGA, keep user edits as `.orig`, allow HTTP gateway fallback (independent of the Kubo RPC URL), and seeding (`none` by default).

### Settings and Data
- Settings live in `~/.chick-pkg/config.toml` (overridable via `CHICK_PKG_HOME`). The launcher never parses TOML; it exchanges JSON with the plugin (`--cli config-get` / `--cli config-set`). See [protocol.md](protocol.md).
- Package state and the update journal are stored next to it in `~/.chick-pkg/`.
- Song packages are placed under `ipfs/<package-name>/` inside the beatoraja root.

### Seeding (disk usage)
| Value | Meaning |
| --- | --- |
| `none` (default) | Files are placed under `ipfs/` and not kept as extra IPFS blocks, so a package does not use twice the disk space. |
| `installed_only` | Keeps (pins) only the files you have installed, so others can fetch them from you. |
| `full_pack` | Keeps the whole package, including files excluded by policy (for example BGA). Uses the most disk space. |

### BGA Toggle
By default only video files (`.mp4`, `.wmv`, `.mpg`, `.avi`, ...) count as BGA; static images, `#STAGEFILE`, `#BANNER`, and `#BACKBMP` are always kept. Turning **Include BGA** off removes only `MANAGED` (unmodified) BGA files and marks them `EXCLUDED_BY_POLICY`; `MODIFIED_BY_USER` files are kept. Turning it back on re-downloads only `EXCLUDED_BY_POLICY` files; `USER_DELETED` files stay deleted.

### State Model
State is tracked in four layers (details in [protocol.md](protocol.md#state-model)):
- **Package:** `UNINSTALLED`, `SYNCING`, `APPLYING`, `INSTALLED`, `UPDATE_AVAILABLE`, `CLEANUP_PENDING`, `RECOVERY_PENDING`, `DISABLED`.
- **File:** `MANAGED`, `MODIFIED_BY_USER`, `EXCLUDED_BY_POLICY`, `USER_DELETED`, `UNTRACKED`. Files ignored at packaging time are never indexed.
- **Authoring:** `DRAFT`, `INDEXED`, `PUBLISHED`, `DIRTY`.
- **Runtime:** jobs (`ACCEPTED` → `RUNNING` → `SUCCEEDED` / `FAILED` / `CANCELLED`), Kubo node (`ONLINE` / `OFFLINE` / `DEGRADED`), seeding (`UNPINNED` / `PINNED_INSTALLED` / `PINNED_FULL`).

### Signatures
Packages are signed with Ed25519 (`chick-pkg.sig.json`). The key algorithm and key encoding are recorded explicitly (`key_algo = "ed25519"`, `key_format = "pem-pkcs8-cleartext"`) in both the keystore and the signature file, so new algorithms can be added later without breaking existing packages. On sync the signature is verified before any local file changes:
- trust on first use, then key continuity (and IPNS name continuity for IPNS subscriptions);
- the signed package `id` must stay the same for a subscription;
- the signed timestamp (`signed_at_epoch_ms`) must not go backwards, so an older signed release cannot be replayed as an update.

A tampered, mismatched, or rolled-back package is rejected. See [publishing.md](publishing.md).

### Removal
Deselect `chick-pkg` in External Tools and delete `tools/chick-pkg/` (and optionally `~/.chick-pkg/`).

### Known Limitations
- Song Downloader Protocol v1 has no removal notification (`library/removed`). When a package update removes charts, run **Song DB Update** in the launcher on the affected `ipfs/<package-name>/` folder.
- `chick-pkg` is a lightweight IPFS protocol adapter and does not manage play logs, `.bmt` table caches, or global audio deduplication.
- `[[subpackages]]`: Stage 1 supports local declarations, covering them in the parent signature, and verifying the parent/child signature chain. Automatic recursive remote download and sync of subpackages is planned for Stage 2; until then, subscribe to each child package separately.

### Documentation
- [Architecture & UML diagrams (component, class, sequence, state, WAL)](architecture-uml.md)
- [Package format (`chick-pkg.toml`)](package-format.md)
- [Publishing guide (signing keys, `unixfs-v1-2025`, DNSLink/IPNS)](publishing.md)
- [Legacy difficulty-table IPFS rules](legacy-table-ipfs.md)
- [Host protocol v1, `config.toml`, control RPC, and state model](protocol.md)

---

## 日本語

ランチャーの **External Tools → chick-pkg → Publish** でメタデータを編集して公開できます。`--cli meta-get`、`--cli meta-save`、`--cli publish` の使い方は[公開ガイド](publishing.md)を参照してください。

`chick-pkg` は、ローカルの標準 IPFS Kubo HTTP RPC ノード（`/api/v0/*`）を通じて BMS 楽曲パッケージを取得・差分更新・ピン管理する beatoraja 外部ダウンローダープラグイン（`tools/chick-pkg/`）です。

### 導入手順
1. 配布 ZIP を beatoraja フォルダへ展開し、`tools/chick-pkg/tool.json` と `tools/chick-pkg/lib/chick-pkg.jar` を配置します。
2. ローカル IPFS ノード（IPFS Desktop または Kubo v0.42+ / v0.43+）を起動します。
3. ランチャーの「外部ツール」で楽曲ダウンローダーに `chick-pkg` を選択し、内蔵 UI の設定（Kubo 接続・購読/CID 一覧・今すぐ更新/ピン解除・ポリシー）を設定します。
4. Kubo のトークンは値ではなく**環境変数名**（例: `CHICK_PKG_KUBO_TOKEN`）を入力します。トークン自体は保存されません。
5. 設定は `~/.chick-pkg/config.toml`、楽曲は `ipfs/<パッケージ名>/` に配置されます。シーディングの既定値は `none`（追加容量なし）です。削除された譜面の DB 項目を消すにはランチャーで楽曲 DB 更新を実行してください。
6. 購読先は CID が基本で、IPNS は任意です。パッケージは Ed25519 署名（`key_algo`・`key_format` を明記）で検証され、改ざん・別パッケージ・古い署名版への巻き戻しは適用前に拒否されます。`[[subpackages]]` の自動再帰ダウンロードは Stage 2 で予定しています。

---

## 한국어

런처의 **External Tools → chick-pkg → Publish** 패널에서 메타데이터를 편집하고 패키지를 게시할 수 있습니다. `--cli meta-get`, `--cli meta-save`, `--cli publish` 사용법은 [게시 가이드](publishing.md)를 참고하세요.

`chick-pkg`는 로컬 표준 IPFS Kubo HTTP RPC 노드(`/api/v0/*`)를 통해 BMS 악보 패키지를 취득·증분 갱신·핀 관리하는 beatoraja 외부 곡 다운로더 플러그인(`tools/chick-pkg/`)입니다.

### 설치 및 사용
1. 배포 ZIP을 beatoraja 폴더에 풀어 `tools/chick-pkg/tool.json`과 `tools/chick-pkg/lib/chick-pkg.jar`가 위치하도록 합니다.
2. 로컬 IPFS 노드(IPFS Desktop 또는 Kubo v0.42+ / v0.43+)를 실행합니다.
3. 런처의 **외부 도구** 탭에서 곡 다운로더로 `chick-pkg`를 선택하고, 내장 UI(Kubo 연결·구독/CID 목록·지금 갱신/핀 해제·정책 토글)을 설정합니다.
4. Kubo 토큰은 값이 아니라 **환경 변수 이름**(예: `CHICK_PKG_KUBO_TOKEN`)을 입력합니다. 토큰 자체는 저장하지 않습니다.
5. 설정은 `~/.chick-pkg/config.toml`에, 곡은 `ipfs/<패키지 이름>/`에 배치됩니다. 시딩 기본값은 `none`(추가 용량 없음)이며 `installed_only`·`full_pack`을 고를 수 있습니다. 패키지 갱신으로 차트가 삭제되면 런처에서 곡 DB 갱신을 실행해 옛 항목을 정리하세요.
6. 구독 주소는 CID가 기본이고 IPNS는 선택입니다. 패키지는 Ed25519 서명(`key_algo`·`key_format` 명시)으로 검증하며, 변조·다른 패키지·이전 서명판으로의 되돌리기는 적용 전에 거부합니다. `[[subpackages]]`의 자동 재귀 다운로드는 Stage 2에서 지원할 예정입니다.
