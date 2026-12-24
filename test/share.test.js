import assert from 'node:assert/strict'
import { test } from 'node:test'
import { importBackup, makeBackup } from '../extension/src/backup.js'
import { deriveKeys, newVaultKey, toBase64Url } from '../extension/shared/crypto.js'
import { getField } from '../extension/shared/records.js'
import { contents, makeDevice, makeServer } from './helpers.js'

// My PC and my phone, and a friend with their own vault on the same server
async function group() {
  const server = await makeServer()
  const friendVault = await server.person()
  const [pc, phone, friend] = [makeDevice(server), makeDevice(server), makeDevice(friendVault)]
  const syncAll = async () => {
    for (let round = 0; round < 3; round++) {
      for (const device of [pc, phone, friend]) {
        const { unreadable, refused } = await device.sync()
        assert.deepEqual([unreadable, refused], [0, 0])
      }
    }
    assert.deepEqual(contents(pc), contents(phone))
  }
  const list = await pc.create('note', { type: 'checklist', title: 'Shopping', order: 'V', tags: ['home'], pinned: true, trashed: 0 })
  await pc.create('item', { note: list.id, text: 'Milk', done: false, order: 'V' })
  await pc.create('note', { type: 'text', title: 'Private', body: 'mine', order: 'W' })
  await syncAll()
  const id = await pc.shareNote(list.id)
  const share = await friend.joinShare(pc.shareKey(id))
  await syncAll()
  return { server, friendVault, pc, phone, friend, syncAll, id, share, oldId: list.id }
}

const titles = device => device.records('note').map(note => getField(note, 'title')).sort()
const rows = device => device.records('item').map(row => [getField(row, 'text'), getField(row, 'done')]).sort()

test('a friend sees the shared note and nothing else', async () => {
  const { pc, phone, friend, id, oldId, syncAll } = await group()
  assert.deepEqual(titles(friend), ['Shopping'])
  assert.deepEqual(titles(pc), ['Private', 'Shopping'])
  assert.equal(phone.get(oldId).f.title, undefined)
  // Everything the friend's device got, not only what is shown
  assert.ok(!JSON.stringify(friend.state).includes('Private') && !JSON.stringify(friend.state).includes('home'))

  await friend.update(friend.records('item')[0].id, { done: true })
  await friend.create('item', { note: id, text: 'Eggs', done: false, order: 'W' })
  await phone.update(id, { title: 'Groceries' })
  await syncAll()
  for (const device of [pc, phone, friend]) {
    assert.deepEqual(rows(device), [['Eggs', false], ['Milk', true]])
    assert.ok(titles(device).includes('Groceries'))
    assert.ok(device.isShared(id))
  }
})

test('pin, tags and place are up to each person, on all their devices', async () => {
  const { pc, phone, friend, id, syncAll } = await group()
  assert.deepEqual([getField(pc.get(id), 'pinned'), getField(pc.get(id), 'tags')], [true, ['home']])
  assert.deepEqual([getField(friend.get(id), 'pinned'), getField(friend.get(id), 'tags')], [false, []])
  await phone.update(id, { pinned: false, tags: ['x'], title: 'New' })
  await friend.update(id, { tags: ['theirs'], order: 'A' })
  await syncAll()
  assert.deepEqual([getField(pc.get(id), 'pinned'), getField(pc.get(id), 'tags'), getField(pc.get(id), 'order')], [false, ['x'], 'V'])
  assert.deepEqual([getField(friend.get(id), 'tags'), getField(friend.get(id), 'order'), getField(friend.get(id), 'title')], [['theirs'], 'A', 'New'])
})

test('deleting a shared note only leaves it, and the code brings it back', async () => {
  const { pc, phone, friend, id, syncAll } = await group()
  const key = pc.shareKey(id)
  await pc.update(id, { trashed: 5 })
  await syncAll()
  assert.equal(getField(phone.get(id), 'trashed'), 5)
  assert.ok(!getField(friend.get(id), 'trashed'))
  await pc.delete(id)
  await pc.sync()
  await phone.sync()
  assert.ok(!JSON.stringify(phone.state).includes('Shopping'))
  await syncAll()
  assert.deepEqual([titles(pc), titles(phone), titles(friend)], [['Private'], ['Private'], ['Shopping']])
  // Nothing of it stays on my devices, after one sync
  assert.ok(!JSON.stringify(phone.state).includes('Shopping'))
  await friend.create('item', { note: id, text: 'Eggs', done: false })
  await phone.joinShare(key)
  await syncAll()
  assert.deepEqual(rows(pc), [['Eggs', false], ['Milk', false]])
  // Joining what is there already changes nothing
  const before = contents(phone)
  await phone.joinShare(key)
  await syncAll()
  assert.deepEqual(contents(phone), before)
})

test('edits on both sides of a shared text', async () => {
  const { pc, friend, syncAll } = await group()
  const text = await pc.create('note', { type: 'text', title: 'Plan', body: 'one\ntwo\nthree' })
  const id = await pc.shareNote(text.id)
  await friend.joinShare(pc.shareKey(id))
  await syncAll()
  await pc.update(id, { body: 'ONE\ntwo\nthree' })
  await friend.update(id, { body: 'one\ntwo\nthree\nfour' })
  await syncAll()
  assert.equal(getField(pc.get(id), 'body'), 'ONE\ntwo\nthree\nfour')
  assert.equal(getField(friend.get(id), 'body'), 'ONE\ntwo\nthree\nfour')
  // The same line: one text stays in the shared note, the other becomes a private one of whoever noticed
  await pc.update(id, { body: 'mine' })
  await friend.update(id, { body: 'theirs' })
  await syncAll()
  assert.equal(getField(pc.get(id), 'body'), getField(friend.get(id), 'body'))
  const all = [...pc.records('note'), ...friend.records('note')].map(note => getField(note, 'body'))
  assert.ok(all.includes('mine') && all.includes('theirs'))
})

test('only the admin adds and removes people', async () => {
  const { server, friendVault, pc, phone, friend, id, syncAll } = await group()
  assert.equal((await pc.sync()).admin, true)
  assert.equal((await friend.sync()).admin, false)

  const person = await pc.addPerson('Anna')
  await syncAll()
  // On all of the admin's devices, and never in a backup
  assert.equal(getField(phone.records('person')[0], 'name'), 'Anna')
  assert.ok(!(await makeBackup(pc)).includes('Anna'))
  const keys = await deriveKeys(phone.personKey(person.id))
  const anna = makeDevice({ keys, send: body => server.send(body, keys) })
  await anna.create('note', { title: 'hers' })
  await anna.joinShare(pc.shareKey(id))
  assert.equal((await anna.sync()).refused, 0)
  assert.deepEqual(titles(anna), ['Shopping', 'hers'])

  // Nobody else can: not a friend, not a stranger, and not with the admin's address
  await assert.rejects(friend.addPerson('Eve'), /403/)
  assert.equal(friend.records('person').length, 0)
  const stranger = await deriveKeys(newVaultKey())
  const people = { add: [{ vault: stranger.vault, tokenHash: '0'.repeat(64) }], remove: [] }
  await assert.rejects(server.send({ people }, stranger), /404/)
  await assert.rejects(server.send({ people }, { vault: server.keys.vault, token: friendVault.keys.token }), /401/)
  // The admin can't be replaced, and wrong lists change nothing
  await assert.rejects(server.send({ people: { add: [{ vault: server.keys.vault, tokenHash: '0'.repeat(64) }], remove: [] } }), /400/)
  for (const wrong of [null, {}, { add: [], remove: ['x'] }, { add: [{}], remove: [] }]) {
    await assert.rejects(server.send({ people: wrong }), /400/)
  }

  await phone.removePerson(person.id)
  await syncAll()
  await assert.rejects(anna.sync(), /404/)
  assert.equal(pc.records('person').length, 0)
  assert.deepEqual(titles(friend), ['Shopping'])
})

test('strangers and people who were removed get nothing', async () => {
  const { server, friendVault, pc, id } = await group()
  const { vault, token } = await deriveKeys(pc.shareKey(id))
  const part = { epoch: null, since: 0, push: [] }
  const ask = async (who, shares) => (await friendVault.send({ ...part, shares }, who)).shares
  assert.equal(typeof (await ask(null, [{ ...part, vault, token }]))[0].epoch, 'string')
  assert.deepEqual(await ask(null, [{ ...part, vault, token: '0'.repeat(64) }]), [{ refused: true }])
  // The vault of a person can't be opened as a shared one
  assert.deepEqual(await ask(null, [{ ...part, vault: server.keys.vault, token: server.keys.token }]), [{ refused: true }])
  const other = await server.person()
  await other.send(part)
  assert.deepEqual(await ask(null, [{ ...part, vault: other.keys.vault, token: other.keys.token }]), [{ refused: true }])
  const stranger = await deriveKeys(newVaultKey())
  await assert.rejects(server.send({ ...part, shares: [{ ...part, vault, token }] }, stranger), /404/)
  await assert.rejects(server.send({ ...part, shares: [{ ...part, vault, token }, { ...part, vault, token }] }), /400/)
  await assert.rejects(server.send({ ...part, shares: [{ ...part, vault: 'x', token }] }), /400/)
})

test('a share that does not work holds nothing up', async () => {
  const { server, pc, phone, id, share } = await group()
  const { vault } = await deriveKeys(pc.shareKey(id))
  server.database(vault).exec('UPDATE access SET token_hash = ?', 'x')
  await pc.update(id, { title: 'waits' })
  await pc.create('note', { title: 'goes out' })
  assert.equal((await pc.sync()).refused, 1)
  await phone.sync()
  assert.ok(titles(phone).includes('goes out') && !titles(phone).includes('waits'))
  await pc.update(share, { key: 'no key' })
  assert.equal((await pc.sync()).unreadable, 1)
})

test('someone in a shared note can not reach other notes', async () => {
  const { pc, friend, id, share } = await group()
  const mine = pc.records('note').find(note => getField(note, 'title') === 'Private')
  // A changed app that puts records with my ids, or keys of its own, into the shared note
  // Later than anything of mine, but not so far ahead that it is refused for that alone
  const stamp = `${(Date.now() + 86400_000).toString(36).padStart(9, '0')}0000evilevil`
  for (const [recordId, kind] of [[mine.id, 'note'], [share.replace(/^./, c => c === 'a' ? 'b' : 'a'), 'share']]) {
    friend.state.entries[recordId] = {
      record: { id: recordId, kind, f: { title: ['changed', stamp], body: ['changed', stamp], key: [toBase64Url(newVaultKey()), stamp] } },
      seq: 0, dirty: true, base: null, space: share
    }
  }
  await friend.sync()
  await pc.sync()
  assert.equal(getField(pc.get(mine.id), 'body'), 'mine')
  assert.equal(pc.records('share').length, 1)
  await pc.update(id, { title: 'still works' })
  await pc.sync()
  await friend.sync()
  assert.equal(getField(friend.get(id), 'title'), 'still works')
})

test('someone in a shared note can not push the clocks of the others to the end', async () => {
  const { pc, phone, friend, id, syncAll } = await group()
  const mine = pc.records('note').find(note => getField(note, 'title') === 'Private')
  // A changed app that gives a field the highest stamp there is
  const entry = friend.state.entries[id]
  entry.record = { ...entry.record, f: { ...entry.record.f, title: ['frozen', 'z'.repeat(21)] } }
  entry.dirty = true
  await friend.sync()
  assert.equal((await pc.sync()).unreadable, 1)
  assert.ok(pc.clock.last < '2')
  // My own notes go on as before, and so does the shared one
  await pc.update(mine.id, { body: 'edited after that' })
  await pc.update(id, { title: 'Still mine to rename' })
  assert.equal(pc.state.entries[mine.id].record.f.body[1].length, 21)
  // My change replaces the version that nobody can read, so my phone never sees that one
  await pc.sync()
  assert.equal((await phone.sync()).unreadable, 0)
  assert.equal(getField(phone.get(mine.id), 'body'), 'edited after that')
  assert.equal(getField(phone.get(id), 'title'), 'Still mine to rename')
})

test('many shared notes stay one request, and the server can lose everything', async () => {
  const { server, pc, phone, friend, syncAll } = await group()
  for (let i = 0; i < 45; i++) {
    const note = await pc.create('note', { type: 'text', title: `n${i}`, body: 'x', order: 'V' })
    const id = await pc.shareNote(note.id)
    if (i < 3) {
      await friend.joinShare(pc.shareKey(id))
    }
  }
  await syncAll()
  assert.equal(phone.records('note').length, 47)
  const before = server.requests
  await friend.sync()
  assert.equal(server.requests - before, 1)
  server.reset()
  await syncAll()
  assert.equal(phone.records('note').length, 47)
  assert.equal(friend.records('note').length, 4)
})

test('a backup holds shared notes, and they stay shared', async () => {
  const { server, pc, phone, id } = await group()
  const backup = await makeBackup(pc)
  assert.equal(await importBackup(pc, backup), 0)
  const fresh = makeDevice(server)
  assert.equal(await importBackup(fresh, backup), 2)
  assert.deepEqual(titles(fresh), ['Private', 'Shopping'])
  await fresh.update(id, { title: 'From the backup' })
  await fresh.sync()
  await phone.sync()
  assert.equal(getField(phone.get(id), 'title'), 'From the backup')
  assert.equal(phone.records('note').length, 2)
})
