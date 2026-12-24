// The Worker in Cloudflare's own runtime, on this device only. Nothing is sent to Cloudflare.
import { existsSync } from 'node:fs'
import { join } from 'node:path'
import { convertV4MiniflareOptions, Miniflare } from 'miniflare'
import { sha256, toHex } from '../extension/shared/crypto.js'

const root = join(import.meta.dirname, '..')

// Cloudflare has no version for Windows on ARM, the x64 one works too. See README.md.
if (process.platform === 'win32' && process.arch === 'arm64') {
  process.env.MINIFLARE_WORKERD_PATH ??= join(root, '.tools/workerd/package/bin/workerd.exe')
}
if (process.env.MINIFLARE_WORKERD_PATH && !existsSync(process.env.MINIFLARE_WORKERD_PATH)) {
  throw new Error(`Not found: ${process.env.MINIFLARE_WORKERD_PATH}. See README.md, "Runtime check".`)
}

// admins: the keys of those who may sync and add others. folder: where it keeps its databases. port: 0 = any free one, a fixed one may belong to another project.
export async function startServer(admins, folder, port = 0) {
  const vaults = {}
  for (const { vault, token } of admins) {
    vaults[vault] = toHex(await sha256(new TextEncoder().encode(token)))
  }
  const runtime = new Miniflare(convertV4MiniflareOptions({
    modulesRoot: root,
    // The entry point first, then everything it imports
    modules: ['worker/src/index.js', 'worker/src/handler.js', 'worker/src/store.js', 'extension/shared/crypto.js']
      .map(file => ({ type: 'ESModule', path: join(root, file) })),
    compatibilityDate: '2026-12-01',
    host: '127.0.0.1',
    port,
    durableObjects: { VAULT: { className: 'Vault', useSQLite: true } },
    resourcePersistencePath: folder,
    bindings: { ADMINS: JSON.stringify(vaults) }
  }))
  await runtime.ready
  return runtime
}
