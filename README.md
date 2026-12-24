# Tomato Notes Sync

Notes and checklists that sync, encrypted, between an Android app and a browser extension.

| Folder | What |
|---|---|
| `shared/` | Encryption, merging and the sync engine, used by the extension and the tests |
| `worker/` | The Cloudflare Worker. A Durable Object keeps the encrypted records in its own SQLite database |
| `docs/FORMAT.md` | The sync format, also for the Android app |
| `test/` | `npm test`. `vectors.json` holds fixed values the Android app must reproduce |
| `tools/runtime-check.mjs` | Syncs two devices through the Worker in Cloudflare's runtime, on this PC only |

On Windows ARM the runtime has no version of its own. Get the x64 one with `npm pack @cloudflare/workerd-windows-64@<version of
node_modules/workerd>`, unpack it and set `MINIFLARE_WORKERD_PATH` to its `workerd.exe`.

Still to do: extension, Android app, deploy to notes.boxtaiwan.com.
