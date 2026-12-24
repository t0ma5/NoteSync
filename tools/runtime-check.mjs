// Runs the Worker in Cloudflare's own runtime on this PC and syncs two devices through it: node tools/runtime-check.mjs
// Nothing is sent to Cloudflare. On Windows ARM set MINIFLARE_WORKERD_PATH to the x64 workerd.exe.
import assert from 'node:assert/strict'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { convertV4MiniflareOptions, Miniflare } from 'miniflare'
import { deriveKeys, newVaultKey, sha256, toHex } from '../extension/shared/crypto.js'
import { Engine } from '../extension/shared/engine.js'
import { Clock, getField, newDeviceId } from '../extension/shared/records.js'
import { contents } from '../test/helpers.js'

const root = join(import.meta.dirname, '..')
const data = mkdtempSync(join(tmpdir(), 'tomato-sync-'))
const keys = await deriveKeys(newVaultKey())
const tokenHash = toHex(await sha256(new TextEncoder().encode(keys.token)))
let url
let requests = 0

const post = (body, token = keys.token) => fetch(url, { method: 'POST', headers: { Authorization: `Bearer ${token}` }, body: JSON.stringify(body), signal: AbortSignal.timeout(20_000) })

const start = async () => {
  const runtime = new Miniflare(convertV4MiniflareOptions({
    modulesRoot: root,
    // The entry point first, then everything it imports
    modules: ['worker/src/index.js', 'worker/src/handler.js', 'worker/src/store.js', 'extension/shared/crypto.js']
      .map(file => ({ type: 'ESModule', path: join(root, file) })),
    compatibilityDate: '2026-12-01',
    host: '127.0.0.1',
    // 0 = any free port: a fixed one may belong to another project's server
    port: 0,
    durableObjects: { VAULT: { className: 'Vault', useSQLite: true } },
    resourcePersistencePath: data,
    bindings: { VAULT_ID: keys.vault, TOKEN_HASH: tokenHash }
  }))
  url = new URL(`/v1/${keys.vault}/sync`, await runtime.ready)
  return runtime
}

const device = () => new Engine({
  clock: new Clock(newDeviceId()),
  encryptKey: keys.encryptKey,
  send: async body => {
    requests++
    const response = await post(body)
    assert.equal(response.status, 200)
    return response.json()
  }
})

let server = await start()
try {
  const pc = device()
  const phone = device()
  const note = await pc.create('note', { type: 'text', title: 'Plan', body: 'start' })
  for (let i = 0; i < 700; i++) {
    await pc.create('item', { note: note.id, text: `row ${i}`, done: false, order: 'V' })
  }
  const started = Date.now()
  await pc.sync()
  await phone.sync()
  assert.deepEqual(contents(phone), contents(pc))
  console.log(`701 records there and back: ${Date.now() - started} ms, ${requests} requests`)

  await pc.update(note.id, { body: 'from the PC' })
  await phone.update(note.id, { body: 'from the phone' })
  await Promise.all([pc.sync(), phone.sync()])
  await pc.sync()
  await phone.sync()
  assert.deepEqual(contents(phone), contents(pc))
  assert.equal(pc.records('note').length, 2)
  console.log('both devices at the same moment: ok, both texts kept')

  assert.equal((await post({ epoch: null, since: 0, push: [] }, '0'.repeat(64))).status, 401)
  assert.equal((await post({ epoch: null })).status, 400)
  console.log('wrong token and wrong request: refused')

  await server.dispose()
  server = await start()
  const third = device()
  await third.sync()
  assert.deepEqual(contents(third), contents(pc))
  assert.equal(getField(third.get(note.id), 'title'), 'Plan')
  console.log('after a restart of the server: everything still there')
} finally {
  await server.dispose()
  rmSync(data, { recursive: true, force: true, maxRetries: 5, retryDelay: 500 })
}
