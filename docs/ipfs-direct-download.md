# Getting songs by IPFS CID

The launcher can download a song folder (or a pack of folders) from IPFS by its CID.
This is separate from difficulty tables and from the external song downloader (`downloader/<id>/`).

## Use

1. Launcher → **Other** → **Get from IPFS (CID)**.
2. Paste a CID (`Qm…` or `bafy…`), `/ipfs/<cid>`, `ipfs://<cid>` or a gateway URL `https://…/ipfs/<cid>`, then press **Download**.
3. The content is saved to `ipfs/<cid>/`. `ipfs/` is added to the BMS root folders and the song database is updated for that folder.
4. Start the game; the songs appear under the `ipfs` folder in music select.

A CID that is already in `ipfs/<cid>/` is not downloaded again. Content over 1 GB is refused.

## Where the data comes from

1. **Local IPFS node (IPFS Desktop or Kubo)** – used first. The API address is read from `$IPFS_PATH/api` or `~/.ipfs/api`
   (IPFS Desktop writes it there), then `127.0.0.1:5001` is tried. Only loopback addresses are used.
   Downloading through the node also caches the blocks in it, so you can pin the content in IPFS Desktop to keep sharing it.
2. **Gateway** – used only when no local node answers, and only if **IPFS gateway** is set (empty by default).
   The content is requested as `<gateway>/ipfs/<cid>?format=tar`, so the gateway must serve tar archives,
   for example a Kubo gateway on another machine you run. The large public gateways (ipfs.io, dweb.link) no longer
   return content to programs other than browsers, so a local node is the practical way.

## With IPFS Desktop only

You can also get the files without the launcher: in IPFS Desktop open **Files → Import → From IPFS**, paste the CID,
then export the folder into one of your BMS root folders and update the song database.

## Safety

Names that would leave the target folder (`..`, absolute paths) stop the download; links and special files are skipped;
characters Windows cannot use in file names are replaced with `_`. A failed or cancelled download leaves nothing behind
(`ipfs/.partial-<cid>` is removed).
