# Tomato Notes Sync

Notes and checklists that sync, encrypted, between an Android app and a browser extension.

| Folder | What |
|---|---|
| `extension/` | The toolbar window for Brave and Chrome (also opens as a tab), plain JavaScript without a build step |
| `extension/shared/` | Encryption, merging and the sync engine, used by the extension and the tests |
| `android/` | The Android app, in Compose. Built on GitHub (Actions → Android), never needs a local build |
| `worker/` | The Cloudflare Worker. A Durable Object keeps the encrypted records in its own SQLite database |
| `docs/FORMAT.md` | The sync format, also for the Android app |
| `test/` | `npm test`. `shared/vectors.json` holds fixed values the Android app must reproduce |
| `tools/serve.mjs` | Shows the extension's page at a local address, for trying changes |
| `tools/runtime-check.mjs` | Syncs two devices through the Worker in Cloudflare's runtime, on this PC only |

## Install the extension

`brave://extensions` → Developer mode → Load unpacked → the `extension` folder. After changing a file, reload it there.
Notes stay in the browser until sync is set up, so removing the extension deletes them: save a backup first.

## Runtime check

`tools/runtime-check.mjs` syncs two devices through the Worker in Cloudflare's runtime on this PC, and
`tools/extension-check.mjs` two browsers with the extension (`BROWSER` = path of Brave or Chrome).

On Windows ARM the runtime has no version of its own. In `.tools/workerd`, run
`npm pack @cloudflare/workerd-windows-64@<version of node_modules/workerd>` and unpack it there.

Still to do: pairing and sync between them, Android widget, deploy of the server.
