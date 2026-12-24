import assert from 'node:assert/strict'
import { test } from 'node:test'
import { encryptRecord } from '../extension/shared/crypto.js'
import { Engine } from '../extension/shared/engine.js'
import { Clock, getField, newId, orderBetween } from '../extension/shared/records.js'
import { contents, makeDevice, makeServer } from './helpers.js'

async function pair() {
  const server = await makeServer()
  const pc = makeDevice(server)
  const phone = makeDevice(server)
  const syncAll = async () => {
    await pc.sync()
    await phone.sync()
    await pc.sync()
    assert.deepEqual(contents(pc), contents(phone))
  }
  return { server, pc, phone, syncAll }
}

const body = (device, id) => getField(device.get(id), 'body')

test('a checklist arrives on the other device', async () => {
  const { pc, phone, syncAll } = await pair()
  const list = await pc.create('note', { type: 'checklist', title: 'Shopping', order: 'V' })
  await pc.create('item', { note: list.id, text: 'Milk \u{1F95B}', done: false, order: 'V' })
  await syncAll()
  assert.equal(getField(phone.get(list.id), 'title'), 'Shopping')
  assert.equal(getField(phone.records('item')[0], 'text'), 'Milk \u{1F95B}')
})

test('ticking and renaming the same row offline both survive', async () => {
  const { server, pc, phone, syncAll } = await pair()
  const row = await pc.create('item', { note: 'x', text: 'Milk', done: false, order: 'V' })
  await syncAll()
  server.online = false
  await phone.update(row.id, { done: true })
  await pc.update(row.id, { text: 'Oat milk' })
  await assert.rejects(phone.sync())
  server.online = true
  await syncAll()
  assert.equal(getField(phone.get(row.id), 'text'), 'Oat milk')
  assert.equal(getField(pc.get(row.id), 'done'), true)
})

test('the later change of the same field wins on both', async () => {
  const { pc, phone, syncAll } = await pair()
  const note = await pc.create('note', { title: 'a' })
  await syncAll()
  await pc.update(note.id, { title: 'first' })
  await new Promise(resolve => setTimeout(resolve, 5))
  await phone.update(note.id, { title: 'second' })
  await phone.sync()
  await syncAll()
  assert.equal(getField(pc.get(note.id), 'title'), 'second')
})

test('changes to different lines of a text are put together', async () => {
  const { pc, phone, syncAll } = await pair()
  const note = await pc.create('note', { type: 'text', body: 'one\ntwo\nthree\nfour' })
  await syncAll()
  await pc.update(note.id, { body: 'ONE\ntwo\nthree\nfour' })
  await phone.update(note.id, { body: 'one\ntwo\nthree\nfour\nfive' })
  await syncAll()
  assert.equal(body(pc, note.id), 'ONE\ntwo\nthree\nfour\nfive')
  assert.equal(pc.records('note').length, 1)
})

test('changes to the same line keep both texts', async () => {
  const { pc, phone, syncAll } = await pair()
  const note = await pc.create('note', { type: 'text', title: 'Plan', body: 'start' })
  await syncAll()
  await pc.update(note.id, { body: 'from the PC' })
  await phone.update(note.id, { body: 'from the phone' })
  await syncAll()
  const notes = pc.records('note')
  assert.equal(notes.length, 2)
  assert.deepEqual(notes.map(n => getField(n, 'body')).sort(), ['from the PC', 'from the phone'])
  assert.equal(notes.filter(n => getField(n, 'conflictOf') === note.id).length, 1)
})

test('an answer that gets lost leaves no duplicate', async () => {
  const { server, pc, phone, syncAll } = await pair()
  const note = await pc.create('note', { type: 'text', body: 'first' })
  await syncAll()
  await pc.update(note.id, { body: 'second' })
  server.loseAnswers = 1
  await assert.rejects(pc.sync())
  await pc.update(note.id, { body: 'third' })
  await syncAll()
  assert.equal(body(phone, note.id), 'third')
  assert.equal(phone.records('note').length, 1)
})

test('an edit made while a sync is running is not lost', async () => {
  const { server, pc, phone, syncAll } = await pair()
  const note = await pc.create('note', { type: 'text', body: 'a' })
  await syncAll()
  await pc.update(note.id, { body: 'b' })
  const send = server.send.bind(server)
  server.send = async request => {
    const answer = await send(request)
    server.send = send
    await pc.update(note.id, { body: 'c' })
    return answer
  }
  await syncAll()
  assert.equal(body(phone, note.id), 'c')
  assert.equal(phone.records('note').length, 1)
})

test('deleting for good wins over an edit and removes the content', async () => {
  const { pc, phone, syncAll } = await pair()
  const note = await pc.create('note', { type: 'checklist', title: 'Secret' })
  const row = await pc.create('item', { note: note.id, text: 'private' })
  await syncAll()
  await pc.delete(note.id)
  await phone.update(row.id, { text: 'edited' })
  await syncAll()
  assert.equal(phone.records('note').length + phone.records('item').length, 0)
  assert.deepEqual(Object.keys(phone.get(row.id).f), ['gone'])
})

test('a push built on an old version is refused and changes nothing', async () => {
  const { server, pc, phone, syncAll } = await pair()
  const note = await pc.create('note', { title: 'a' })
  await syncAll()
  await phone.update(note.id, { title: 'b' })
  await phone.sync()
  const stored = () => server.sql.exec('SELECT id, seq, data FROM records').toArray().map(row => ({ ...row }))
  const before = stored()
  const { epoch, cursor } = pc.state
  const answer = await server.send({ epoch, since: cursor, push: [{ id: note.id, base: 1, data: 'AAAA' }] })
  assert.deepEqual(answer.rejected, [note.id])
  assert.deepEqual(answer.accepted, [])
  assert.deepEqual(answer.changed.map(change => change.id), [note.id])
  assert.deepEqual(stored(), before)
})

test('both texts survive when the answer to the later push gets lost', async () => {
  const { server, pc, phone, syncAll } = await pair()
  const note = await pc.create('note', { type: 'text', body: 'start' })
  await syncAll()
  await phone.update(note.id, { body: 'from the phone' })
  await phone.sync()
  await pc.update(note.id, { body: 'from the PC' })
  server.loseAnswers = 1
  await assert.rejects(pc.sync())
  await phone.sync()
  await syncAll()
  assert.deepEqual(phone.records('note').map(n => getField(n, 'body')).sort(), ['from the PC', 'from the phone'])
})

test('a new server database gets everything back', async () => {
  const { server, pc, phone, syncAll } = await pair()
  const note = await pc.create('note', { type: 'text', body: 'kept' })
  await syncAll()
  server.reset()
  await phone.create('note', { type: 'text', body: 'new' })
  await syncAll()
  assert.equal(pc.records('note').length, 2)
  assert.equal(body(phone, note.id), 'kept')
  const third = makeDevice(server)
  await third.sync()
  assert.deepEqual(contents(third), contents(pc))
})

test('a device whose clock is a year behind can still edit', async () => {
  const server = await makeServer()
  const pc = makeDevice(server)
  const phone = makeDevice(server, { time: () => Date.now() - 365 * 86400_000 })
  const note = await pc.create('note', { title: 'pc' })
  await pc.sync()
  await phone.sync()
  await phone.update(note.id, { title: 'phone' })
  await phone.sync()
  await pc.sync()
  assert.equal(getField(pc.get(note.id), 'title'), 'phone')
})

test('1,200 rows arrive complete, in few requests', async () => {
  const { server, pc, phone } = await pair()
  let order = ''
  for (let i = 0; i < 1200; i++) {
    order = orderBetween(order, null)
    await pc.create('item', { note: 'x', text: `row ${i}`, order })
  }
  await pc.sync()
  const before = server.requests
  await phone.sync()
  assert.deepEqual(contents(phone), contents(pc))
  assert.ok(server.requests - before <= 4, `${server.requests - before} requests`)
})

test('a note that is too long stays here and holds nothing up', async () => {
  const { pc, phone } = await pair()
  const long = await pc.create('note', { type: 'text', body: 'x'.repeat(1_200_000) })
  await pc.create('note', { type: 'text', body: 'short' })
  assert.equal((await pc.sync()).tooLong, 1)
  await phone.sync()
  assert.deepEqual(phone.records('note').map(n => getField(n, 'body')), ['short'])
  await pc.update(long.id, { body: 'shorter' })
  assert.equal((await pc.sync()).tooLong, 0)
  await phone.sync()
  assert.deepEqual(contents(phone), contents(pc))
})

test('an answer that is not from the server changes nothing', async () => {
  const { pc, syncAll } = await pair()
  await pc.create('note', { title: 'a' })
  await syncAll()
  const before = structuredClone(pc.state)
  for (const answer of [null, {}, [], { epoch: null }, { epoch: 'x' }]) {
    pc.send = async () => answer
    await assert.rejects(pc.sync())
  }
  assert.deepEqual(pc.state, before)
})

test('rows added to a note that was deleted for good go too', async () => {
  const { pc, phone, syncAll } = await pair()
  const note = await pc.create('note', { type: 'checklist', title: 'a' })
  await syncAll()
  await pc.delete(note.id)
  const row = await phone.create('item', { note: note.id, text: 'late' })
  const other = await phone.create('item', { note: 'not here yet', text: 'kept' })
  await syncAll()
  await pc.deleteLostRows()
  await syncAll()
  assert.deepEqual(Object.keys(phone.get(row.id).f), ['gone'])
  assert.equal(getField(phone.get(other.id), 'text'), 'kept')
})

test('what was written into a note that another device shared meanwhile stays', async () => {
  const { pc, phone, syncAll } = await pair()
  const text = await pc.addNote('text', { title: 'Trip', body: 'old' })
  const list = await pc.addNote('checklist', { title: 'Shopping' })
  await pc.createAll('item', [{ note: list.id, text: 'Milk', order: 'V' }])
  const quiet = await pc.addNote('text', { title: 'Quiet', body: 'same' })
  const deleted = await pc.addNote('text', { title: 'Deleted', body: 'x' })
  await syncAll()
  await phone.update(text.id, { body: 'written on the train' })
  await phone.createAll('item', [{ note: list.id, text: 'Bread', order: 'W' }])
  await phone.update(deleted.id, { body: 'y' })
  for (const { id } of [text, list, quiet]) {
    await pc.shareNote(id)
  }
  await pc.delete(deleted.id)
  await syncAll()
  await syncAll()
  for (const device of [pc, phone]) {
    const seen = device.records('note').map(note => [getField(note, 'title'), getField(note, 'body'), device.isShared(note.id),
      device.records('item').filter(row => getField(row, 'note') === note.id).map(row => getField(row, 'text')).sort().join()])
    assert.deepEqual(seen.map(note => note.join('|')).sort(), ['Quiet|same|true|', 'Shopping||false|Bread,Milk', 'Shopping||true|Milk', 'Trip|old|true|', 'Trip|written on the train|false|'])
  }
})

test('a note that was taken out of the bin elsewhere is not deleted', async () => {
  const { pc, phone, syncAll } = await pair()
  const day = 86400_000
  const { id } = await pc.addNote('text', { title: 'a', trashed: Date.now() - 31 * day })
  const { id: other } = await pc.addNote('text', { title: 'b', trashed: Date.now() - 31 * day })
  await syncAll()
  await phone.update(id, { trashed: 0 })
  await syncAll()
  await pc.emptyOldBin()
  await syncAll()
  assert.deepEqual(phone.records('note').map(note => note.id), [id])
  assert.ok(!phone.records('note').some(note => note.id === other))
})

test('damaged records from someone else change nothing', async () => {
  const { server, pc, phone, syncAll } = await pair()
  const { id } = await pc.addNote('text', { title: 'a', body: 'b' })
  await syncAll()
  const stamp = pc.clock.now()
  for (const f of [{ title: null }, { title: ['x'] }, { title: ['x', '~'] }, { title: ['x', stamp, 1] }]) {
    const broken = { id: newId(), kind: 'note', f }
    await server.send({ epoch: pc.state.epoch, since: 0, push: [{ id: broken.id, base: 0, data: await encryptRecord(server.keys.encryptKey, broken) }] })
  }
  const odd = { id: newId(), kind: 'note', f: { title: [5, stamp], body: [{}, stamp], tags: ['x', stamp], trashed: ['0', stamp], extra: [1, stamp] } }
  await server.send({ epoch: pc.state.epoch, since: 0, push: [{ id: odd.id, base: 0, data: await encryptRecord(server.keys.encryptKey, odd) }] })
  assert.equal((await phone.sync()).unreadable, 4)
  assert.deepEqual(Object.keys(phone.get(odd.id).f), ['extra'])
  await phone.update(id, { title: 'c' })
  await syncAll()
  assert.equal(getField(pc.get(id), 'title'), 'c')
})

test('a sync without changes is one request', async () => {
  const { server, pc, syncAll } = await pair()
  await pc.create('note', { title: 'a' })
  await syncAll()
  const before = server.requests
  await pc.sync()
  assert.equal(server.requests - before, 1)
})

test('a new note with nothing in it is not sent, and goes for good when it is closed', async () => {
  const { server, pc, phone, syncAll } = await pair()
  const empty = await pc.addNote('text')
  const list = await pc.addNote('checklist', { tags: ['home'], pinned: true })
  const text = await pc.addNote('text')
  await pc.sync()
  const before = server.requests
  assert.equal((await pc.sync()).sent, 0)
  assert.equal(server.requests - before, 1)
  await phone.sync()
  assert.equal(phone.records('note').length, 0)

  assert.equal(await pc.discardEmpty(empty.id), true)
  assert.deepEqual(Object.keys(pc.state.entries[empty.id].record.f), ['gone'])
  // One row is enough, and so is a text that is typed while a sync runs
  await pc.create('item', { note: list.id, text: 'Milk' })
  assert.equal(await pc.discardEmpty(list.id), false)
  const send = server.send.bind(server)
  server.send = async request => {
    const answer = await send(request)
    server.send = send
    await pc.update(text.id, { body: 'typed meanwhile' })
    return answer
  }
  await pc.sync()
  await phone.sync()
  assert.deepEqual(phone.records('note').map(note => note.id).sort(), [list.id, text.id].sort())
  assert.equal(body(phone, text.id), 'typed meanwhile')
  await syncAll()
})

test('a note that was left empty goes to the bin when the server has it: another device may have written into it', async () => {
  const { pc, phone, syncAll } = await pair()
  const note = await pc.addNote('text', { title: 'x' })
  await syncAll()
  await pc.update(note.id, { title: '' })
  await syncAll()
  await phone.update(note.id, { body: 'written on the phone' })
  await phone.sync()
  // The PC has not heard of that when its window with the note is closed
  assert.equal(await pc.discardEmpty(note.id, 5), true)
  assert.equal(await pc.discardEmpty(note.id, 6), true)
  await syncAll()
  for (const device of [pc, phone]) {
    assert.deepEqual([body(device, note.id), getField(device.get(note.id), 'trashed')], ['written on the phone', 5])
  }
  // Not for one with something in it, a shared one or one that is gone
  assert.equal(await phone.discardEmpty(note.id), false)
  const shared = await pc.shareNote((await pc.addNote('text', { title: 'a' })).id)
  await pc.update(shared, { title: '' })
  assert.equal(await pc.discardEmpty(shared), false)
  await pc.delete(note.id)
  assert.equal(await pc.discardEmpty(note.id), false)
  assert.equal(await pc.discardEmpty('missing'), false)
})

test('the share goes out before the old note is deleted, so unsent rows survive a restart in between', async () => {
  const { server, pc, phone } = await pair()
  const list = await pc.addNote('checklist', { title: 'Big' })
  await pc.createAll('item', Array.from({ length: 120 }, (_, i) => ({ note: list.id, text: `row ${i}`, order: `V${String(i).padStart(3, '0')}` })))
  await pc.sync()
  await phone.sync()
  await phone.create('item', { note: list.id, text: 'written on the phone', order: 'W' })
  await pc.shareNote(list.id)
  // Too much for one request, and only the first one gets through
  const send = pc.send
  let requests = 0
  pc.send = request => ++requests > 1 ? Promise.reject(new Error('connection lost')) : send(request)
  await assert.rejects(pc.sync())
  await phone.sync()
  // The browser stops the background script, or Android the app
  const restarted = new Engine({ state: structuredClone(phone.state), clock: new Clock(phone.clock.device, phone.clock.last), encryptKey: phone.encryptKey, send: phone.send })
  pc.send = send
  await pc.sync()
  await restarted.sync()
  await restarted.deleteLostRows()
  await restarted.sync()
  const row = restarted.records('item').find(item => getField(item, 'text') === 'written on the phone')
  assert.ok(row && restarted.records('note').some(note => note.id === getField(row, 'note')))
})

test('a stamp from too far ahead is not taken', async () => {
  const now = 1_800_000_000_000
  const server = await makeServer()
  const [pc, phone] = [makeDevice(server, { time: () => now }), makeDevice(server, { time: () => now })]
  const { id } = await pc.addNote('text', { title: 'a' })
  await pc.sync()
  const push = async stamp => {
    const record = { id: newId(), kind: 'note', f: { title: ['from a changed app', stamp] } }
    await server.send({ epoch: pc.state.epoch, since: 0, push: [{ id: record.id, base: 0, data: await encryptRecord(server.keys.encryptKey, record) }] })
    return record.id
  }
  // 50 years and one millisecond ahead, and the highest there is: after that one no device could make a higher one
  const refused = [await push('173a3j7k10000devicea1'), await push('z'.repeat(21))]
  const taken = await push('173a3j7k00000devicea1')
  assert.equal((await phone.sync()).unreadable, 2)
  assert.deepEqual(refused.map(recordId => phone.get(recordId)), [undefined, undefined])
  assert.equal(getField(phone.get(taken), 'title'), 'from a changed app')
  await phone.update(id, { title: 'b' })
  const stamp = phone.get(id).f.title[1]
  assert.ok(stamp.length === 21 && stamp.startsWith('173a3j7k00001'), stamp)
  await phone.sync()
  await pc.sync()
  assert.equal(getField(pc.get(id), 'title'), 'b')
})

// Three devices edit, tick, move and delete at random, are offline half of the time and lose answers.
// At the end all must agree.
test('random edits on three devices always end up the same', async () => {
  for (let seed = 1; seed <= 40; seed++) {
    let state = seed
    const random = limit => {
      state = (Math.imul(state, 1103515245) + 12345) >>> 0
      return Math.floor((state / 2 ** 32) * limit)
    }
    const server = await makeServer()
    const devices = [0, 1, 2].map(() => makeDevice(server))
    for (let step = 0; step < 60; step++) {
      const device = devices[random(3)]
      const all = [...device.records('note'), ...device.records('item')]
      const target = all[random(all.length || 1)]
      const action = random(8)
      if (!target || action === 0) {
        await device.create('note', { type: 'text', title: `n${step}`, body: `line ${step}\nend` })
      } else if (action === 1) {
        await device.create('item', { note: target.id, text: `i${step}`, done: false, order: 'V' })
      } else if (action === 2 && random(3) === 0) {
        await device.delete(target.id)
      } else if (action <= 4) {
        await device.update(target.id, target.kind === 'note' ? { body: `${getField(target, 'body')}\nstep ${step}` } : { done: random(2) === 0 })
      } else {
        if (random(6) === 0) {
          server.loseAnswers = 1
        }
        await device.sync().catch(() => {})
        server.loseAnswers = 0
      }
    }
    for (let round = 0; round < 3; round++) {
      for (const device of devices) {
        await device.sync()
      }
    }
    assert.deepEqual(contents(devices[0]), contents(devices[1]), `seed ${seed}`)
    assert.deepEqual(contents(devices[1]), contents(devices[2]), `seed ${seed}`)
  }
})
