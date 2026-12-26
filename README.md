# NoteSync

Notes and checklists that sync, encrypted, between an Android app and a browser extension.

Both work on their own, without an account. To sync them you need a server of your own: a Cloudflare Worker, which fits
the free plan (see [Deploy the server](#deploy-the-server)), or a pairing code from someone who has one.

![The same notes in the toolbar window of the browser and in the Android app](docs/pictures/sync.png)

![Three phones: a checklist, a text note with Markdown, and the widget on the home screen](docs/pictures/phone.png)

| Folder | What |
|---|---|
| `extension/` | The toolbar window for Brave and Chrome (also opens as a tab), plain JavaScript without a build step |
| `extension/shared/` | Encryption, merging and the sync engine, used by the extension and the tests |
| `android/` | The Android app, in Compose. Built on GitHub (Actions → Android), never needs a local build |
| `worker/` | The Cloudflare Worker. A Durable Object keeps the encrypted records in its own SQLite database |
| `docs/FORMAT.md` | The sync format, also for the Android app |
| `test/` | `npm test`. `shared/vectors.json` holds fixed values the Android app must reproduce |
| `tools/serve.mjs` | Shows the extension's page at a local address, for trying changes |
| `tools/readme-pictures.mjs` | Makes the pictures above from the real app and extension, with made-up notes |
| `tools/runtime-check.mjs` | Syncs two devices through the Worker in Cloudflare's runtime, on this PC only |

## Install the extension

For Brave, Chrome and other browsers built on Chromium 125 or later.

1. Download `NoteSync-extension_<version>.zip` from the [newest release](https://github.com/t0ma5/NoteSync/releases/latest)
   and unpack it into a folder that stays where it is.
2. `brave://extensions` or `chrome://extensions` → Developer mode → Load unpacked → that folder.

To update, replace the files in the same folder and press reload there. Don't remove the extension: notes stay in the
browser until sync is set up, so that deletes them. Save a backup first. With the code from this repository, load the
`extension` folder instead.

## Install the Android app

Download `NoteSync_<version>.apk` from the [newest release](https://github.com/t0ma5/NoteSync/releases/latest) and open it on
the phone. It needs Android 8 or later, and works without Google Play services. A newer version installs over the old one
and keeps the notes. Every build in between is under Actions → Android (needs a login).

## Publish a release

1. Write what is new into `docs/RELEASE.md`. `VERSION` and `EXTENSION` are filled in by GitHub. Raise the version in
   `extension/manifest.json` if the extension has changed.
2. `gh workflow run android.yml --ref main -f release=true`, or Actions → Android → Run workflow, with the box ticked.

GitHub runs all tests, builds and signs the app, packs the extension and publishes both. If a test fails or the text is
missing, nothing is published. From another branch it only makes a draft.

## How the server works

```
Android app ─┐                               ┌─ one object per person (their encrypted notes)
             ├─ HTTPS ─ Cloudflare Worker ───┼─ one object per shared note
Extension  ──┘                               └─ one object with the list of people
```

- **Worker** (`worker/src/handler.js`): checks every request before anything is read or stored. Strangers are refused.
- **Storage** (`worker/src/store.js`): Durable Objects, each with a SQLite database of its own. No D1, KV or R2. A record
  is a number, an id and encrypted data, and images are encrypted files next to them; the server can't read the notes, because the key is only in the pairing code.
- **Syncing**: a device sends its changes and gets what is new since its last visit, all in one request. It does so when
  it is opened, 2 seconds after a change, and every minute while it is on screen. Merging happens on the devices, so they
  work without the server too.
- **Cost**: fits the free plan. A sync is one Worker request plus one for each object it needs. An image is one request to
  send, and one for each device that gets it. The free plan stores 5 GB, thousands of images.
- **Firewall**: a rule on the domain should block every path that doesn't start with `/v1/`. Scanners then don't use up
  Worker requests: `(http.host eq "<address>" and not starts_with(http.request.uri.path, "/v1/"))` → Block.

The exact format is in `docs/FORMAT.md`.

## Deploy the server

1. `node tools/new-vault.mjs https://<address>` makes the pairing code of the admin, and the secret that tells the
   server who that is. Both are in `.tools/`, which is not in git.
2. In `worker/`: `npx wrangler deploy --domain <address without https://> --secrets-file ../.tools/secrets.json`.
   The address is not in `wrangler.jsonc`, because this repository is public.
3. In the extension: menu → Settings → Sync, paste the code. Then Add phone, and scan it with the app.

## Other people

Menu → Settings → People, only there for the admin: add someone by name and give them their code. They have notes of their own, and
can sync until they are removed. The apps can't make anyone an admin; the server only takes the code it was deployed with.
The admin made the codes, so the admin could read those notes.

To share one note, choose Share in its menu and give the other person that code. A pairing code is for your own
devices only.

Keep the pairing code somewhere safe: whoever has it can read the notes, and without it a new device can't join.

## Runtime check

`tools/runtime-check.mjs` syncs two devices through the Worker in Cloudflare's runtime on this PC, and
`tools/extension-check.mjs` two browsers with the extension (`BROWSER` = path of Brave or Chrome).

On Windows ARM the runtime has no version of its own. In `.tools/workerd`, run
`npm pack @cloudflare/workerd-windows-64@<version of node_modules/workerd>` and unpack it there.

On GitHub, `tools/cross-check.mjs` syncs the Android code with the extension's code through the same Worker.

## Extras

- **Three kinds of notes:** texts with Markdown, checklists and counters. A list pasted into a checklist becomes one row for
  each line. Tasks in a text, written `- [ ] Milk`, can be ticked in View.
- **Images:** paste a screenshot into a note in the browser (Ctrl+V), drop a file, or choose Add image in the menu. Without
  an open note it makes a new one. In Android: note menu → Add image or Paste image, or share it from another app. Large
  ones are made smaller first (2000 pixels, about 1.5 MB at most), so this is not a place for original photos. They show
  above the text, are encrypted like notes, and are kept on every device.
- **Backups** are encrypted with the pairing code: Import opens them on a device with the same code, and otherwise asks
  for it. Without that code nobody can open them. Before sync is set up there is no code, and backups are not encrypted.
- **Saving from the web:** in the browser, right-click a marked text, a link, an image or a page → Save to NoteSync.
  Everything from one page goes into one note, with its address and the tag `saved`, so the filter shows all of it. In
  Android, share text, a link or an image from any app to NoteSync and choose a note, or a new one. Nothing is read from
  a page before you choose Save there or press the keys for it. Marked text keeps its links, headings and lists. On the phone, marked text can also
  be saved from the menu that Android shows for it → NoteSync.
- **Beside the page** (browser): menu → Open beside the page, or Alt+B. The toolbar window closes with every click outside of
  it; the notes in the side panel stay.
- **Keys** (browser): Alt+N opens the notes on any page, Alt+B shows them beside it, and Alt+S saves the marked text, or the
  whole page when nothing is marked. Settings → Keyboard shortcuts changes them. In the list, Alt+Up and Alt+Down move the note
  that has the focus, and in a checklist the row.
- **Several notes at once:** menu → Select notes, or a click with Ctrl in the browser. Then pin them, add tags or delete them.
- **Rows to another list:** menu of a checklist or counter → Move rows.
- **Search:** finds notes that have all the words, in any order and place. Capitals and accents make no difference, so
  `aakkoset` finds `Ääkköset`. The places are marked in the list.
- **From a text to a checklist and back:** note menu → Make it a checklist, or Make it a note. Each line becomes a row, and
  each row a task. Pin, tags, images, reminder and sharing stay.
- **Tags:** write `#work` anywhere in a note, or use the field for tags under it. The filter above the list shows them.
  Tags in quotes and code don't count.
- **Shortcuts** (Android): long press on the app icon → New note, New checklist or Search.
- **Pairing code in the password manager** (Android): offered after connecting, and later in Settings → Sync → Save code
  (Android 14 or later). Whoever loses all devices needs this code: nobody can open the notes or backups without it.
- **Reminders:** note menu → Remind me. A due one stays on top of the list until it is done. They only show while the
  notes are open; there are no system notifications.
- **Reminders that repeat:** every day, week, month or year. After Done it comes back at the next time, and a checklist is
  unchecked then.
- **Links between notes:** type `[[` in a text note and choose one, or note menu → Link to a note. It is written `[[Title]]` and
  can be tapped in View. When the other note gets a new title, links to it follow, except those in shared notes. Under a note,
  Linked from shows the notes that have a link to it.
- **App lock** (Android, in Settings): asks for the fingerprint, face or PIN of the phone, at the start and after a minute in the
  background. Widgets still show their note.
- **Older versions:** note menu → Older versions. One is kept when a note is changed again after 10 minutes, or when a
  lot is deleted at once; up to 20 for each note. Every device keeps its own, they are not synced.
- **Export as Markdown:** a zip with one file for each note, and the images, to be read without this app. It is not
  encrypted.
- **Import** takes backups, and Markdown: single `.md` files, or a zip such as that of the export or of an Obsidian vault. In
  the browser they can also be dropped on the window. The first heading or the name of the file becomes the title, a file
  with nothing but tasks a checklist. Of the fields at the start of a file, `tags` and `title` are kept. Images are
  only found in a zip. A note that is here already is not added again.
- **Updates:** Settings → Check for updates asks GitHub for the newest release, only when it is pressed. Nothing is
  installed by itself.
- **Weekly backup:** a file in the folder for downloads, under `NoteSync`. It can be turned off in Settings. It runs
  when the notes are opened, and needs Android 10 or later on the phone. Older files are not deleted.

## Android widget

Long press on the home screen → Widgets → Note. It shows a note or a list, and scrolls when it is longer. In a
list the square ticks a row; a tap on the text or the title opens the note. Long press → Reconfigure changes the note or the background (clear, glass, dark). It syncs every
30 minutes, and after every tick.

## Licence

Copyright (C) 2026 t0ma5. NoteSync is free software under the [GNU Affero General Public License, version 3](LICENSE): you
may use, change and share it. What you publish of it has to stay under the same licence, with its source code, and whoever
runs a changed server for others has to offer them its code too. It comes without any warranty.

Parts by others keep their own licences: the font Montserrat (SIL Open Font License 1.1, `extension/fonts/OFL.txt`) and the
QR code generator by Kazuhiko Arase (MIT, `extension/vendor/qrcode.js`).
