# Ripple synced folder: design (not implemented)

Checklist item R4. A folder that stays the same on the phone and on every paired computer, usable offline on the phone, with the
phone carrying changes between computers when it reconnects. This is a proposal for the owner to approve before any code is written.

## What the owner gets

- One opt-in folder per device, named **Ripple Sync** by default (phone: `Documents/Ripple Sync`; computer: `~/Ripple Sync`).
  The existing per-computer Ripple folder (`shared_dir`) is untouched and keeps working as it does today.
- Turning it on is explicit on each device: Ripple settings → Synced folder → Turn on → pick the folder. A computer only joins
  when its owner turns it on there too, so pairing a computer never starts copying files by itself.
- A status screen per device: Up to date / Syncing 12 files (340 MB, about 2 min) / Waiting for Wi-Fi / Conflict in 2 files /
  Last synced with *Desktop* 5 min ago, *Laptop* yesterday.
- Choices: whole folder or chosen subfolders per device; largest file to sync (default 2 GB); sync on mobile data (default off);
  pause syncing.

## Topology

- **Hub and spoke through the phone.** The phone is the only device paired with every computer, so it is the hub: each computer
  syncs with the phone, and the phone relays. That is the behaviour the request asks for ("the phone brings changes across
  when it reconnects"), and it needs no new trust between the computers.
- Optional later: computers that are both online may sync directly if the owner pairs them. Not in the first version.
- Because the phone is the hub, a change on computer A reaches computer B only after the phone has seen both. The status
  screen says so ("Laptop has changes the phone hasn't collected yet").

## State on each device

Each device keeps a small database in its config folder (never inside the synced folder):

- `device_id`: random, per device.
- **Manifest**: for every path: size, modification time, SHA-256 of the content, a **version vector** (map of device_id → counter),
  and a deleted flag (tombstone) with the time it was deleted.
- **Peers**: for each peer, the version vector this device last received from it.

Version vectors, not clocks, decide what is newer: a change on a device increments that device's counter. If one vector
dominates the other, the newer wins; if neither does, the two edits happened independently and it is a **conflict**. Wall clock
times are only shown to the owner, never used to choose.

## Detecting changes

- Computer: `inotify` watch on the folder (debounced 2 s) plus a full rescan every 30 min and at start, comparing size and
  mtime, then hashing only what changed. Files still being written (mtime changing) are retried later.
- Phone: Android cannot watch a folder reliably in the background, so the phone rescans when Ripple comes to the front, when it
  connects to a computer, and every 30 min while connected (WorkManager when not). A MediaStore/DocumentsProvider path is used
  so it works with scoped storage.
- Ignored: `.ripple-sync/`, temporary files (`*.part`, `~$*`, `.~lock.*`), and anything the owner lists in an ignore file.

## Exchanging changes

1. When connected, each side sends the version vector it has for the other. Each replies with the manifest entries the other
   hasn't seen (small JSON, a few KB for thousands of files).
2. For each newer entry, the receiver fetches the content with the existing authenticated `get` stream, in 4 MB chunks with a
   SHA-256 per chunk, so an interrupted transfer resumes from the last good chunk.
3. Content is written to `.ripple-sync/incoming/<hash>` and checked against the whole-file hash, then moved into place
   (same staged-replace approach as Packrat: the old file is kept until the new one is complete).
4. Identical content already present anywhere in the folder (same hash) is copied locally instead of transferred.
5. Deletes travel as tombstones and are applied only if the deleted version is the one the receiver has; a delete of an older
   version than the receiver's is a conflict (edit wins, see below). Tombstones are kept 90 days.
6. Renames: detected as delete + add of the same hash within one scan and sent as a move, so big files are not re-sent.

All traffic uses the existing paired QUIC connection (TLS with pinned certificates), so files are encrypted in transit and only
paired devices can take part. Nothing goes through a server.

## Conflicts

- Both sides edited: both versions are kept. The one from the device with the lower id keeps the name; the other becomes
  `Report (conflict from Laptop 2026-12-04 14.03).docx`. The status screen lists conflicts with Keep this / Keep that / Keep both.
- Edit vs delete: the edit wins and the file comes back, with a note in the status screen.
- Never silent last-writer-wins, and conflict copies are never synced back as new conflicts of their own.

## Limits and safety

- Paths are always relative to the synced folder; `..`, absolute paths and symlinks pointing outside are refused.
- Free-space check before every download (keep 1 GB spare on computers, 512 MB on the phone).
- Phone storage: the phone holds the full folder by default (needed to be the hub). If space is short the owner can mark
  subfolders "computers only": the phone then keeps only the manifest and relays those files the next time both computers
  are reachable, which is slower and is shown as such.
- Bandwidth: transfers pause on mobile data unless allowed, and in Battery Saver; at most one file transfer per peer at a time.
- Removing a device ("Stop syncing with Laptop") forgets it as a peer and leaves its files where they are.

## Protocol additions (daemon)

`sync_hello {device_id, vector}`, `sync_changes {since_vector} → entries`, `sync_get {path, hash, offset}` (wraps `get`),
`sync_ack {vector}`. Versioned (`sync_v: 1`) so a phone and computer on different releases refuse cleanly instead of
corrupting state.

## Tests before release

Scripted with three isolated daemons (two "computers" plus a fake phone peer):
offline edits on each in every order; the same file edited on two devices; edit vs delete; rename of a 1 GB file;
interrupted transfer then resume; disk full during download; duplicate content; a device removed mid-sync; clock set wrong on one
device; 10,000 small files. Pass = every device ends with the same manifest, no data lost, conflicts visible.

## Rough size

Daemon: manifest store, scanner and watcher, sync protocol (~1,500 lines of Rust with tests). Android: scanner, sync worker,
status/conflict screens (~1,200 lines). About two focused sessions plus testing on the owner's phone and both computers.

## Decisions needed from the owner

1. Phone as the hub (proposed) or also direct computer-to-computer sync?
2. Default folder names and whether the phone keeps the full folder.
3. Largest file and mobile-data defaults.
