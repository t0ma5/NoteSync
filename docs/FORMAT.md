# Sync format, version 1

The extension and the Android app both follow this file. The code in `extension/shared/` is the reference, and
`test/shared/vectors.json` holds fixed values both must reproduce.

## Keys

One random 32-byte vault key, made on the PC, copied to the phone as a pairing code (QR or paste).
From it, with HKDF-SHA256 (salt `notesync/v1`):

| info | bytes | use |
|---|---|---|
| `encrypt` | 32 | AES-256-GCM key, never leaves the device |
| `auth` | 32 | bearer token, hex. The server knows only its SHA-256 |
| `vault` | 16 | vault id, hex, part of the address |

The vault key itself is never sent. Whoever has it can read everything; without it nobody can.

Pairing code: `TN1.<server address, base64url>.<vault key, base64url>.<check>`, where check is the first 4 bytes
of SHA-256 over the text before it, in hex.

## Records

Every note and every checklist or counter row is a record of its own:

```json
{"id": "k3v9...", "kind": "note", "f": {"title": ["Shopping", "<stamp>"], "pinned": [true, "<stamp>"]}}
```

`id`: 20 random characters from `0-9a-z`. Each field holds its value and the stamp of its last change.
Unknown fields and kinds are kept and sent on unchanged, so an older app can't damage newer data.

| kind | fields |
|---|---|
| `note` | `type` (`text`, `checklist`, `counter`), `title`, `body` (Markdown, text notes only), `tags` (list), `pinned`, `order`, `created`, `trashed` (time in ms, 0 = not in the bin), `readOnly`, `remind` (time in ms of a reminder, 0 = none), `repeat` (`day`, `week`, `year`, `month:<day>` or empty: when the reminder comes back after it is done), `conflictOf` (id of the note this is a second version of) |
| `item` | `note` (id of its note), `text`, `done`, `count`, `order`, `created` |
| `image` | `note` (id of its note), `type` (such as `image/webp`), `width`, `height`, `size` (bytes), `order`, `created` |
| `share` | `key` (key of a shared note, base64url, empty = left), and the person's own `pinned`, `order`, `tags`, `trashed`, `readOnly`, `remind`, `repeat` for it; `was` (id the note had before it was shared) |
| any | `gone` (`true` = deleted for good; every other field is dropped) |

`order` is a text key compared by character code, ties by `id`. Moving a row changes only that row.
A row moves to another note of the same vault with a new `note` and `order`. Into or out of a shared note it is a new row
there, and the old one is `gone`: what another device changed in it before it heard of that is lost.

## Shared notes

Everyone has a vault of their own. A shared note lies in one more vault, with its rows and nothing else, and with a key of
its own. Its code is like a pairing code, but starts with `TNS1`.

- Each person keeps the key in a `share` record in their own vault, so all their devices get it. The id of that record is
  the first 20 characters of the shared vault's id: whoever joins twice, or on two devices, joins once.
- `pinned`, `order`, `tags`, `trashed`, `readOnly`, `remind` and `repeat` of the note are not in the shared vault. Each person has them in
  their `share` record.
- Sharing moves a note: the note, its rows and images get new ids in the shared vault, the old ones become `gone`.
  A device that has unsent changes in the old note keeps its version as a note of its own once it has the `share` record with
  that `was`. So a device pushes its `share` records before everything else of its own vault: they get lower numbers on the
  server than the `gone` records, and no device learns of those without the share.
- Deleting a shared note empties `key` in the own `share` record, and the devices forget the note. The others keep it.
- When both sides changed the same lines of a text, the version that loses becomes a note in the own vault of whoever
  finds out.
- Of a shared vault, only `note`, `item` and `image` records count, and never one with the id of a record from another vault.

## Stamps

21 characters, compared as text: time in ms (base 36, 9 characters), counter (base 36, 4), device id (8).
A device never makes a stamp lower than one it has already seen.

A stamp whose time is more than 50 years (of 365 days) ahead of the device's own clock is not taken, from the server or
from a backup: after the highest stamp there is no next one, so a single one from a changed app would stop every device
that has seen it. A clock that is wrong by days or years is fine.

## Merging

- For each field the higher stamp wins. The order in which changes arrive doesn't matter.
- `gone` always wins.
- A note is deleted for good after 30 days in the bin, by a device with a server only right after a sync: another one may have
  taken it out.
- A note of the own vault that was never sent and has no title, no text, no rows and no images is not sent. Closed like
  that, it is deleted for good. An empty note that the server has goes to the bin instead: another device may have
  written into it.
- A record from the server or from a backup is skipped when `id` or `kind` is no text, or when a field is not a list of
  exactly `[value, stamp]` with a stamp as described above. In a record that is taken, a known field that holds something
  else than it should is dropped, on both sides alike:

  | holds | fields |
  |---|---|
  | text | `type`, `title`, `body`, `text`, `note`, `order`, `repeat`, `conflictOf`, `key`, `name`, `was` |
  | number | `created`, `trashed`, `remind`, `count`, `width`, `height`, `size` |
  | `true` or `false` | `pinned`, `readOnly`, `done`, `gone` |
  | list of texts | `tags` |

- When the version on the server can't be read, a device counts its own copy as built on that version. Its next change
  is then stored and replaces it, instead of being rejected again and again.
- `body` is special, so no text gets lost. When two devices changed it since they last agreed, the device that finds out
  merges line by line. If both changed the same lines, the later version stays and the earlier one becomes a note
  of its own with `conflictOf`.
- `type` can change: a text becomes a checklist, with `body` empty and new rows, or the other way around, with the rows
  `gone`. When `body` was changed elsewhere meanwhile, the list stays empty of text and the note with `conflictOf` gets it.

## Encryption

A record is JSON, encrypted with AES-256-GCM: base64 of `iv (12 bytes, random) | ciphertext | tag (16)`.
Additional data: `v1|<id>`, so the server can't swap two records.

The server sees: record ids, sizes, the time of changes, and how many there are.

## Server

`POST /v1/<vault>/sync` with `Authorization: Bearer <token>`:

```json
{"epoch": "...", "since": 41, "push": [{"id": "...", "base": 17, "data": "<base64>"}]}
```

- `since`: the last number the device has seen. `base`: the number of the version this change is built on, 0 if new.
- A push is stored only if `base` is still the current version. Otherwise it is listed in `rejected`; the newer version
  is in `changed`, the device merges and sends it again.

```json
{"epoch": "...", "cursor": 45, "more": false, "accepted": [{"id": "...", "seq": 45}], "rejected": [], "changed": [{"id": "...", "seq": 42, "data": "..."}]}
```

A record has at most 1,500,000 characters of base64 (about 1 MB of text); a device keeps a longer one to itself and
sends the others. A request has at most 200 records and 8 MB.

Shared vaults go into the same request, as `"shares": [{"vault": "...", "token": "...", "epoch": ..., "since": ..., "push": [...]}]`,
at most 40; the limits count for the whole request. The answer has `shares` in the same order, each like an answer of its
own, or `{"refused": true}`. Any known person can start a shared vault by
using it; its first token stays the right one.

The server knows the admin from its secret `ADMINS`, `{"<vault>": "<SHA-256 of the token, hex>"}`. The admin's answers have
`"admin": true`, and only the admin may send this to the same address, which is answered with `{"people": true}`:

```json
{"people": {"add": [{"vault": "...", "tokenHash": "..."}], "remove": ["<vault>"]}}
```

Whoever is added can sync at once, whoever is removed is refused within a minute. Their records stay on the server. The
admin's devices keep a record of kind `person` for each: `name`, `key` (base64url) and `created`. Backups leave those out.

## Images

The file of an image is not in its record. It is sent on its own, once, and never changes: `iv | ciphertext | tag` with the key
of the vault its record is in, additional data `image|<id>`.

`PUT` and `GET /v1/<vault>/image/<id>` with the same `Authorization`, at most 1,900,000 bytes. For one in a shared vault there
is also `Share: <shared vault>.<its token>`. `404`: not there (yet). A push of an image that is `gone` has `"drop": true`, and
the server deletes the file.

A device sends its files before the records, at most 6 files in one sync, and gets the ones it is missing after it. With a
new `epoch` it sends all files again, and the admin adds the people again.

A file that could not be sent or got is tried again after 20 seconds, then after twice as long each time, up to an hour.
A device remembers that between starts, and forgets it with a new pairing code or a new `epoch`.

## Backup files

Text with one line for each part, so a device never has to hold all of it:

1. `{"format":"notesync","version":1,"encrypted":true}`
2. all records as a JSON list; those of shared notes also have `space`, the id of their `share` record
3. and on: one image each, its id (20 bytes) followed by the file

From line 2 on in base64. When `encrypted`, each is `iv | ciphertext | tag` with the `encrypt` key of the pairing code, additional
data `backup|<number of the line>`.

`epoch` identifies the server's database. If it differs from the one the device knows, nothing was stored: the database is a new
one, and the device sends everything again.
