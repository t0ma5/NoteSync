// The Android code and the extension's code syncing through the Worker, all on this machine: node tools/cross-check.mjs
// Runs on GitHub, because it needs the Android tools.
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { deriveKeys, makeCode, newVaultKey, PAIRING, SHARING } from '../extension/shared/crypto.js'
import { Engine } from '../extension/shared/engine.js'
import { Clock, compareOrder, getField, newDeviceId, orderBetween } from '../extension/shared/records.js'
import { importBackup, makeBackup } from '../extension/src/backup.js'
import { syncWithImages } from '../extension/shared/images.js'
import { makeFiles } from '../test/helpers.js'
import { startServer } from './local-server.mjs'

const folder = mkdtempSync(join(tmpdir(), 'notesync-cross-'))
const vaultKey = newVaultKey()
const keys = await deriveKeys(vaultKey)
const server = await startServer([keys], folder)
const address = `http://localhost:${(await server.ready).port}`

const requestImage = async (method, id, share, bytes) => {
  const headers = { Authorization: `Bearer ${keys.token}`, ...(share ? { Share: `${share.vault}.${share.token}` } : {}) }
  const response = await fetch(`${address}/v1/${keys.vault}/image/${id}`, { method, headers, body: bytes })
  return { status: response.status, bytes: new Uint8Array(await response.arrayBuffer()) }
}
const syncAll = () => syncWithImages(pc, pc.images, requestImage)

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

pc.images = makeFiles()

try {
  const note = { tags: [], pinned: false, created: 1, trashed: 0 }
  const plan = await pc.create('note', { ...note, type: 'text', title: 'Plan', body: 'one\ntwo\nthree', order: 'V' })
  const list = await pc.create('note', { ...note, type: 'checklist', title: 'Shopping', order: 'W' })
  let order = ''
  for (let i = 0; i < 700; i++) {
    order = orderBetween(order, null)
    await pc.create('item', { note: list.id, text: `row ${i} 🍅`, done: false, order })
  }
  const party = await pc.create('note', { ...note, type: 'checklist', title: 'Party', order: 'X', tags: ['mine'] })
  await pc.create('item', { note: party.id, text: 'Cake', done: false, order: 'V' })
  const shared = await pc.shareNote(party.id)
  const picture = 'p'.repeat(20)
  await pc.images.save(picture, Uint8Array.from({ length: 2000 }, (_, i) => i * 7))
  await pc.create('image', { note: plan.id, type: 'image/png', width: 4, height: 3, order: 'V' }, picture)
  await syncAll()
  const friend = await pc.addPerson('Friend')
  await pc.sync()
  // Not sent before the phone has changed the same note
  await pc.update(plan.id, { body: 'ONE\ntwo\nthree' })

  writeFileSync(join(folder, 'pc.notesync'), await makeBackup(pc, keys.encryptKey))
  const test = spawn('./gradlew', ['testDebugUnitTest', '--tests', '*.SyncTest', '--no-daemon'], {
    cwd: join(import.meta.dirname, '../android'),
    env: {
      ...process.env,
      EXCHANGE_FOLDER: folder,
      PAIRING_CODE: await makeCode(PAIRING, address, vaultKey),
      FRIEND_CODE: await makeCode(PAIRING, address, pc.personKey(friend.id)),
      SHARING_CODE: await makeCode(SHARING, address, pc.shareKey(shared))
    },
    stdio: 'inherit'
  })
  const status = await new Promise((resolve, reject) => test.on('error', reject).on('exit', resolve))
  assert.equal(status, 0, 'The Android side failed')

  await syncAll()
  const [, fromPhone] = pc.imagesOf(plan.id)
  assert.deepEqual([...await pc.images.read(fromPhone.id)], [9, 8, 7])
  const fresh = new Engine({ clock: new Clock(newDeviceId()), encryptKey: keys.encryptKey })
  fresh.images = makeFiles()
  assert.equal(await importBackup(fresh, readFileSync(join(folder, 'phone.notesync'), 'utf8'), keys.encryptKey), 4)
  assert.equal(fresh.images.stored.size, 2)
  assert.equal(getField(pc.get(plan.id), 'body'), 'ONE\ntwo\nthree, from the phone')
  const rowsOf = id => pc.records('item').filter(row => getField(row, 'note') === id).sort(compareOrder)
  assert.deepEqual(rowsOf(shared).map(row => [getField(row, 'text'), getField(row, 'done')]), [['Cake', true], ['From the friend', false]])
  const rows = rowsOf(list.id)
  assert.equal(rows.length, 701)
  assert.equal(getField(rows[0], 'done'), true)
  assert.equal(getField(rows[700], 'text'), 'Added on the phone ğüşı')
  assert.deepEqual(pc.records('note').map(record => getField(record, 'body') ?? '').sort(), ['', '', 'New on the phone', 'ONE\ntwo\nthree, from the phone'])
  console.log('The phone, the PC and the friend agree')
} finally {
  await server.dispose()
  rmSync(folder, { recursive: true, force: true, maxRetries: 5, retryDelay: 500 })
}
