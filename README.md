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

## Deploy the server

1. `node tools/new-vault.mjs https://<address>` makes the pairing code and the server's secrets, in `.tools/`.
2. Put the address into `worker/wrangler.jsonc` as `"routes": [{ "pattern": "<address>", "custom_domain": true }]`.
3. In `worker/`: `npx wrangler deploy --secrets-file ../.tools/secrets.json`
4. In the extension: menu → Sync, paste the code. Then Add phone, and scan it with the app.

Keep the pairing code somewhere safe: whoever has it can read the notes, and without it a new device can't join.

## Runtime check

`tools/runtime-check.mjs` syncs two devices through the Worker in Cloudflare's runtime on this PC, and
`tools/extension-check.mjs` two browsers with the extension (`BROWSER` = path of Brave or Chrome).

On Windows ARM the runtime has no version of its own. In `.tools/workerd`, run
`npm pack @cloudflare/workerd-windows-64@<version of node_modules/workerd>` and unpack it there.

On GitHub, `tools/cross-check.mjs` syncs the Android code with the extension's code through the same Worker.

Still to do: deploy of the server, Android widget.
