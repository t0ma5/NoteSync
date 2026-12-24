// The Android code and the extension's code syncing through the Worker, all on this machine: node tools/cross-check.mjs
// Runs on GitHub, because it needs the Android tools.
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { deriveKeys, makeCode, newVaultKey, PAIRING } from '../extension/shared/crypto.js'
import { Engine } from '../extension/shared/engine.js'
import { Clock, compareOrder, getField, newDeviceId, orderBetween } from '../extension/shared/records.js'
import { startServer } from './local-server.mjs'

const folder = mkdtempSync(join(tmpdir(), 'tomato-cross-'))
const vaultKey = newVaultKey()
const keys = await deriveKeys(vaultKey)
const server = await startServer([keys], folder)
const address = `http://localhost:${(await server.ready).port}`

const pc = new Engine({
  clock: new Clock(newDeviceId()),
  encryptKey: keys.encryptKey,
  send: async body => {
    const response = await fetch(`${address}/v1/${keys.vault}/sync`, {
      method: 'POST',
      headers: { Authorization: `Bearer ${keys.token}` },
      body: JSON.stringify(body)
    })
    assert.equal(response.status, 200)
    return response.json()
  }
})

try {
  const note = { tags: [], pinned: false, created: 1, trashed: 0 }
  const plan = await pc.create('note', { ...note, type: 'text', title: 'Plan', body: 'one\ntwo\nthree', order: 'V' })
  const list = await pc.create('note', { ...note, type: 'checklist', title: 'Shopping', order: 'W' })
  let order = ''
  for (let i = 0; i < 700; i++) {
    order = orderBetween(order, null)
    await pc.create('item', { note: list.id, text: `row ${i} 🍅`, done: false, order })
  }
  await pc.sync()
  // Not sent before the phone has changed the same note
  await pc.update(plan.id, { body: 'ONE\ntwo\nthree' })

  const test = spawn('./gradlew', ['testDebugUnitTest', '--tests', '*.SyncTest', '--no-daemon'], {
    cwd: join(import.meta.dirname, '../android'),
    env: { ...process.env, PAIRING_CODE: await makeCode(PAIRING, address, vaultKey) },
    stdio: 'inherit'
  })
  const status = await new Promise((resolve, reject) => test.on('error', reject).on('exit', resolve))
  assert.equal(status, 0, 'The Android side failed')

  await pc.sync()
  assert.equal(getField(pc.get(plan.id), 'body'), 'ONE\ntwo\nthree, from the phone')
  const rows = pc.records('item').sort(compareOrder)
  assert.equal(rows.length, 701)
  assert.equal(getField(rows[0], 'done'), true)
  assert.equal(getField(rows[700], 'text'), 'Added on the phone ğüşı')
  assert.deepEqual(pc.records('note').map(record => getField(record, 'body') ?? '').sort(), ['', 'New on the phone', 'ONE\ntwo\nthree, from the phone'])
  console.log('The phone and the PC agree')
} finally {
  await server.dispose()
  rmSync(folder, { recursive: true, force: true, maxRetries: 5, retryDelay: 500 })
}
