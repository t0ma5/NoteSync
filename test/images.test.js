import assert from 'node:assert/strict'
import { test } from 'node:test'
import { deriveKeys, newVaultKey } from '../extension/shared/crypto.js'
import { syncWithImages } from '../extension/shared/images.js'
import { getField, newId } from '../extension/shared/records.js'
import { makeDevice, makeServer } from './helpers.js'

const syncTo = (server, who) => device => syncWithImages(device, device.images, server.image(who))
const stored = (server, vault) => server.database(vault).exec("SELECT name FROM sqlite_master WHERE name = 'images'").toArray().length === 0
  ? [] : server.database(vault).exec('SELECT id FROM images').toArray().map(({ id }) => id)

async function addImage(device, note, bytes) {
  const id = newId()
  await device.images.save(id, bytes)
  await device.create('image', { note, type: 'image/png' }, id)
  return id
}

test('images reach the other devices, encrypted, and are gone everywhere after deleting', async () => {
  const server = await makeServer()
  const [pc, phone] = [makeDevice(server), makeDevice(server)]
  const sync = syncTo(server)
  const { id: note } = await pc.addNote('text', { title: 'Screens' })
  const bytes = new TextEncoder().encode('a picture of something')
  const image = await addImage(pc, note, bytes)
  await sync(pc)
  await sync(phone)
  assert.deepEqual(phone.images.stored.get(image), bytes)
  assert.deepEqual(phone.imagesOf(note).map(({ id }) => id), [image])
  assert.deepEqual([await pc.images.unsent(), await phone.images.unsent()], [[], []])
  const onServer = server.sql.exec('SELECT data FROM images').toArray()[0].data
  assert.ok(!Buffer.from(onServer).includes('picture'))

  // Along with its note
  await phone.delete(note)
  await sync(phone)
  await sync(pc)
  assert.deepEqual([stored(server, server.keys.vault), pc.images.stored.size, phone.images.stored.size], [[], 0, 0])
})

test('many images come a few at a time, and a new server gets them again', async () => {
  const server = await makeServer()
  const [pc, phone] = [makeDevice(server), makeDevice(server)]
  const sync = syncTo(server)
  const { id: note } = await pc.addNote('checklist')
  for (let i = 0; i < 15; i++) {
    await addImage(pc, note, Uint8Array.of(i))
  }
  const all = async device => {
    let rounds = 0
    while ((await sync(device)).imagesLeft) {
      assert.ok(++rounds < 5)
    }
    return rounds
  }
  assert.equal(await all(pc), 2)
  assert.equal(await all(phone), 2)
  assert.equal(phone.images.stored.size, 15)
  server.reset()
  // The first sync with the new one is cut off after it was recognized
  const { send } = phone
  let calls = 0
  phone.send = body => ++calls === 2 ? Promise.reject(new Error('connection lost')) : send(body)
  await assert.rejects(sync(phone))
  await all(phone)
  assert.equal(stored(server, server.keys.vault).length, 15)
})

test('images of a shared note reach its people and nobody else', async () => {
  const server = await makeServer()
  const friendVault = await server.person()
  const [pc, friend] = [makeDevice(server), makeDevice(friendVault)]
  const { id: note } = await pc.addNote('text', { title: 'Trip' })
  const old = await addImage(pc, note, Uint8Array.of(7))
  await syncTo(server)(pc)
  const moved = new Map([[old, newId()]])
  await pc.images.save(moved.get(old), await pc.images.read(old))
  const shared = await pc.shareNote(note, moved)
  await syncTo(server)(pc)
  assert.deepEqual(stored(server, server.keys.vault), [])
  await friend.joinShare(pc.shareKey(shared))
  await syncTo(server, friendVault.keys)(friend)
  const image = friend.imagesOf(shared)[0].id
  assert.equal(image, moved.get(old))
  assert.deepEqual([...friend.images.stored.get(image)], [7])

  // Not without the right keys
  const { share } = await pc.vaultOf(image)
  const get = async (who, part) => (await server.image(who)('GET', image, part)).status
  const stranger = await deriveKeys(newVaultKey())
  assert.deepEqual(await Promise.all([
    get(friendVault.keys, share), get(friendVault.keys), get(friendVault.keys, { ...share, token: '0'.repeat(64) }),
    get(friendVault.keys, { vault: server.keys.vault, token: server.keys.token }), get(stranger, share), get(friendVault.keys, { vault: 'x', token: 'y' })
  ]), [200, 404, 403, 403, 404, 400])
  const put = async bytes => (await server.image()('PUT', image, undefined, bytes)).status
  assert.deepEqual([await put(new Uint8Array(1_900_001)), await put(new Uint8Array(0))], [413, 400])
  assert.equal((await server.fetch(`/v1/${server.keys.vault}/image/${image}`, { method: 'DELETE', headers: { Authorization: `Bearer ${server.keys.token}` } })).status, 405)
  assert.equal(getField(friend.get(shared), 'title'), 'Trip')
})

test('an image that can\'t be sent does not hold up the notes, and a new server knows the people again', async () => {
  const server = await makeServer()
  const [pc, phone] = [makeDevice(server), makeDevice(server)]
  await syncTo(server)(pc)
  const { id: note } = await pc.addNote('text', { title: 'a' })
  await addImage(pc, note, Uint8Array.of(1))
  const person = await pc.addPerson('Friend')
  const slow = async () => { throw new Error('timeout') }
  await syncWithImages(pc, pc.images, slow)
  await syncTo(server)(phone)
  assert.equal(getField(phone.get(note), 'title'), 'a')
  assert.equal(pc.imageFailures.size, 1)
  pc.imageFailures.clear()

  server.reset()
  server.forgetPeople()
  const friend = await deriveKeys(pc.personKey(person.id))
  const ask = () => server.send({ epoch: null, since: 0, push: [] }, friend).then(() => true, () => false)
  assert.equal(await ask(), false)
  await syncTo(server)(pc)
  assert.equal(await ask(), true)
})

test('an image that is missing on the server is not asked for all the time', async () => {
  const server = await makeServer()
  const [pc, phone] = [makeDevice(server), makeDevice(server)]
  const { id: note } = await pc.addNote('text')
  for (let i = 0; i < 7; i++) {
    await pc.images.markSent(await addImage(pc, note, Uint8Array.of(i)))
  }
  await syncTo(server)(pc)
  let asked = 0
  const request = (...args) => {
    asked++
    return server.image()(...args)
  }
  await syncWithImages(phone, phone.images, request)
  assert.equal(asked, 6)
  assert.equal((await syncWithImages(phone, phone.images, request)).imagesLeft, false)
  await syncWithImages(phone, phone.images, request)
  assert.equal(asked, 7)
})
