import assert from 'node:assert/strict'
import nodeCrypto from 'node:crypto'
import { writeFileSync } from 'node:fs'
import { test } from 'node:test'
import zlib from 'node:zlib'
import { importBackup, LOCKED, makeBackup, needsPassword, openTomatoBackup } from '../extension/src/backup.js'
import { makeMarkdownFiles, makeZip } from '../extension/src/export.js'
import { parseMarkdown, setTask } from '../extension/src/markdown.js'
import { clipToNote, saveClip } from '../extension/src/clip.js'
import { mergeCopies } from '../extension/shared/engine.js'
import { keepVersion, PAUSE, readContents } from '../extension/shared/versions.js'
import { Clock, compareOrder, getField, mergeRecords, nextTime, tagsIn, withFields } from '../extension/shared/records.js'
import { contents, makeDevice, makeServer } from './helpers.js'

const TOMATO = JSON.stringify({
  notes: [
    { id: 5, title: 'Second', value: '# Hi\nthere', type: 'TYPE_TEXT', path: '', protectionType: -1, protectionHash: '', sortOrder: 2, tags: 'home, work' },
    {
      id: 4, title: 'Shopping', type: 'TYPE_CHECKLIST', path: '', protectionType: -1, protectionHash: '', sortOrder: 1, pinned: 1,
      value: '[{"id":0,"dateCreated":10,"title":"Milk","isDone":true},{"id":1,"dateCreated":20,"title":"Bread","isDone":false}]'
    },
    { id: 6, title: 'Cups', value: '[{"id":0,"title":"Coffee","count":3}]', type: 'TYPE_COUNTER', path: '', protectionType: -1, protectionHash: '', sortOrder: 3 },
    { id: 7, title: 'Broken', value: '[{oops', type: 'TYPE_CHECKLIST', path: '', protectionType: -1, protectionHash: '', sortOrder: 4 }
  ],
  checklistSorting: [null, 0, null, null]
})

test('a Tomato Notes backup is imported once', async () => {
  const device = makeDevice(await makeServer())
  assert.equal(await importBackup(device, TOMATO), 4)
  const notes = device.records('note').sort(compareOrder)
  assert.deepEqual(notes.map(note => [getField(note, 'title'), getField(note, 'type')]),
    [['Shopping', 'checklist'], ['Second', 'text'], ['Cups', 'counter'], ['Broken', 'text']])
  assert.equal(getField(notes[0], 'pinned'), true)
  assert.deepEqual(getField(notes[1], 'tags'), ['home', 'work'])
  assert.equal(getField(notes[3], 'body'), '[{oops')
  const rows = device.records('item').filter(item => getField(item, 'note') === notes[0].id).sort(compareOrder)
  assert.deepEqual(rows.map(row => [getField(row, 'text'), getField(row, 'done')]), [['Milk', true], ['Bread', false]])
  assert.equal(await importBackup(device, TOMATO), 0)
})

test('a backup is encrypted with the pairing code, and brings images back', async () => {
  const server = await makeServer()
  const device = makeDevice(server)
  const { id } = await device.addNote('text', { title: 'Secret' })
  await device.create('image', { note: id, type: 'image/png' }, 'a'.repeat(20))
  await device.images.save('a'.repeat(20), Uint8Array.of(1, 2, 3))
  const { encryptKey } = server.keys
  const backup = await makeBackup(device, encryptKey)
  assert.ok(!backup.includes('Secret') && !backup.includes(Buffer.from('Secret').toString('base64').slice(0, 7)))

  const other = makeDevice(await makeServer())
  assert.equal(await importBackup(other, backup), LOCKED)
  assert.equal(await importBackup(other, backup, other.encryptKey), LOCKED)
  assert.equal(other.records('note').length, 0)
  assert.equal(await importBackup(other, backup, encryptKey), 1)
  assert.deepEqual(contents(other), contents(device))
  assert.deepEqual([...await other.images.read('a'.repeat(20))], [1, 2, 3])
  assert.deepEqual(await other.images.unsent(), ['a'.repeat(20)])
  assert.equal(await importBackup(other, backup, encryptKey), 0)
  // Cut off in the middle of the image: the notes are still there
  const third = makeDevice(server)
  assert.equal(await importBackup(third, backup.slice(0, -10), encryptKey), 1)
  assert.equal(await third.images.read('a'.repeat(20)), undefined)
})

test('a reminder that repeats comes back', async () => {
  const at = (...parts) => new Date(...parts).getTime()
  const start = at(2026, 0, 31, 9)
  assert.equal(nextTime(start, 'day', start), at(2026, 1, 1, 9))
  assert.equal(nextTime(start, 'week', at(2026, 1, 8)), at(2026, 1, 14, 9))
  assert.equal(nextTime(start, 'month:31', start), at(2026, 1, 28, 9))
  assert.equal(nextTime(at(2026, 1, 28, 9), 'month:31', at(2026, 1, 28, 10)), at(2026, 2, 31, 9))
  assert.equal(nextTime(at(2028, 1, 29, 9), 'year', at(2028, 1, 29, 9)), at(2029, 1, 28, 9))
  assert.deepEqual(['', 'month:0', 'hour', 'month'].map(repeat => nextTime(start, repeat, start)), [0, 0, 0, 0])

  const device = makeDevice(await makeServer())
  const { id } = await device.addNote('checklist', { title: 'Water the plants' })
  await device.create('item', { note: id, text: 'Kitchen', done: true })
  await device.update(id, { remind: start, repeat: 'week' })
  assert.equal(await device.finishReminder(id, start + 1), at(2026, 1, 7, 9))
  assert.equal(getField(device.records('item')[0], 'done'), false)
  await device.update(id, { repeat: '' })
  assert.equal(await device.finishReminder(id), 0)
  assert.equal(getField(device.get(id), 'remind'), 0)
})

test('links between notes find them by title and follow a new one', async () => {
  assert.deepEqual(parseMarkdown('see [[Plan B]].')[0], ['p', {}, 'see ', ['a', { href: '#', class: 'note-link', 'data-note': 'Plan B' }, 'Plan B'], '.'])
  const device = makeDevice(await makeServer())
  const plan = await device.addNote('text', { title: 'Plan [B]' })
  const other = await device.addNote('text', { title: 'Other', body: 'a [[plan b]] b [[Else]] `x`' })
  assert.equal(device.findByTitle('PLAN B').id, plan.id)
  assert.equal(device.findByTitle('Plan'), undefined)
  await device.update(plan.id, { title: 'Final' })
  await device.renameLinks('Plan [B]', 'Final')
  assert.equal(getField(device.get(other.id), 'body'), 'a [[Final]] b [[Else]] `x`')
  // Still another one with the old title: the links stay with that
  await device.addNote('text', { title: 'Final' })
  await device.update(plan.id, { title: 'New' })
  await device.renameLinks('Final', 'New')
  assert.equal(getField(device.get(other.id), 'body'), 'a [[Final]] b [[Else]] `x`')
})

test('an encrypted Tomato Notes backup opens with its password', async () => {
  // Written the way NotesEncryptionHelper.kt does it
  const [salt, iv] = [nodeCrypto.randomBytes(16), nodeCrypto.randomBytes(12)]
  const cipher = nodeCrypto.createCipheriv('aes-256-gcm', nodeCrypto.pbkdf2Sync('p\u00e4ss', salt, 310000, 32, 'sha256'), iv)
  const file = 'ENC3:' + Buffer.concat([salt, iv, cipher.update(TOMATO, 'utf8'), cipher.final(), cipher.getAuthTag()]).toString('base64')
  assert.equal(needsPassword(file), true)
  assert.equal(await openTomatoBackup(file, 'p\u00e4ss'), TOMATO)
  assert.equal(await openTomatoBackup(file, 'wrong'), null)
})

test('a backup of this app comes back complete', async () => {
  const server = await makeServer()
  const device = makeDevice(server)
  await importBackup(device, TOMATO)
  const backup = await makeBackup(device)
  const other = makeDevice(server)
  assert.equal(await importBackup(other, backup), 4)
  assert.deepEqual(contents(other), contents(device))
  assert.equal(await importBackup(other, backup), 0)
  for (const wrong of ['', 'hello', '{}', '[1]', '{"format":"notesync"}', '{"format":"notesync","encrypted":false}\nW10x']) {
    assert.equal(await importBackup(other, wrong), null, wrong)
  }
})

test('two windows with different copies lose nothing', async () => {
  const { clock } = makeDevice(await makeServer())
  const make = body => withFields({ id: '0123456789abcdefghij', kind: 'note', f: {} }, { title: 'a', body }, clock)
  const start = make('one\ntwo\nthree')
  const seen = start.f.body
  const merge = (mine, stored) => mergeCopies(mine, stored, seen, clock)
  const typed = withFields(start, { body: 'one\ntwo\nthree!' }, clock)
  const other = withFields(start, { title: 'b', body: 'ONE\ntwo\nthree' }, clock)

  // Only one of them changed the text
  assert.deepEqual(merge(typed, start), { record: typed, copy: null })
  assert.equal(getField(merge(start, other).record, 'body'), 'ONE\ntwo\nthree')
  // Both did, on different lines
  const both = merge(typed, other)
  assert.deepEqual([getField(both.record, 'title'), getField(both.record, 'body'), both.copy], ['b', 'ONE\ntwo\nthree!', null])
  // Both did, on the same line: the later one stays, the other becomes a note of its own
  const same = merge(typed, withFields(start, { body: 'one\ntwo\n3' }, clock))
  assert.equal(getField(same.record, 'body'), 'one\ntwo\n3')
  assert.deepEqual([getField(same.copy, 'body'), getField(same.copy, 'conflictOf')], ['one\ntwo\nthree!', start.id])
})

test('a window that merges with a stored text from a device whose clock is ahead keeps the merged text', async () => {
  const now = Date.now()
  const [here, phone] = [new Clock('aaaaaaaa', '', () => now), new Clock('bbbbbbbb', '', () => now + 300_000)]
  const start = withFields({ id: '0123456789abcdefghij', kind: 'note', f: {} }, { body: 'one\ntwo\nthree' }, here)
  const stored = withFields(start, { body: 'one\ntwo\nthree\nfrom the phone' }, phone)
  const typed = withFields(start, { body: 'typed here\ntwo\nthree' }, here)
  const { record } = mergeCopies(typed, stored, start.f.body, here)
  assert.equal(getField(record, 'body'), 'typed here\ntwo\nthree\nfrom the phone')
  // On the phone, and on every other device, it wins over what the phone wrote
  assert.equal(getField(mergeRecords(stored, record), 'body'), 'typed here\ntwo\nthree\nfrom the phone')
})

test('a backup with stamps from too far ahead, or with fields that hold something else, changes no clock', async () => {
  const now = 1_800_000_000_000
  const device = makeDevice(await makeServer(), { time: () => now })
  const file = f => `{"format":"notesync","version":1,"encrypted":false}\n${Buffer.from(JSON.stringify([{ id: '0123456789abcdefghij', kind: 'note', f }])).toString('base64')}\n`
  for (const stamp of ['173a3j7k10000devicea1', 'z'.repeat(21)]) {
    assert.equal(await importBackup(device, file({ title: ['a', stamp] }), null, now), null)
  }
  assert.equal(device.clock.last, '')
  assert.equal(await importBackup(device, file({ title: ['a', '173a3j7k00000devicea1'], body: [5, '0mywpiww00000devicea1'], gone: ['true', '0mywpiww00000devicea1'] }), null, now), 1)
  assert.deepEqual(Object.keys(device.records('note')[0].f), ['title'])
})

test('the same backup imported on both devices gives each note once', async () => {
  const server = await makeServer()
  const [pc, phone] = [makeDevice(server), makeDevice(server)]
  await importBackup(pc, TOMATO)
  await pc.sync()
  await importBackup(phone, TOMATO)
  const cups = phone.records('note').find(note => getField(note, 'title') === 'Cups')
  await phone.update(cups.id, { title: 'My cups' })
  const joined = phone.records('note').map(note => note.id)
  await phone.sync()
  await phone.deleteDoubles(joined)
  await phone.sync()
  await pc.sync()
  assert.deepEqual(contents(pc), contents(phone))
  assert.deepEqual(pc.records('note').map(note => getField(note, 'title')).sort(), ['Broken', 'Cups', 'My cups', 'Second', 'Shopping'])
})

test('after a reset of the server an older text makes no second note', async () => {
  const server = await makeServer()
  const [pc, phone] = [makeDevice(server), makeDevice(server)]
  const { id } = await pc.create('note', { type: 'text', title: 't', body: 'old' })
  await pc.sync()
  await phone.sync()
  await pc.update(id, { body: 'new' })
  server.reset()
  await pc.sync()
  await phone.sync()
  await pc.sync()
  assert.deepEqual(contents(phone), contents(pc))
  assert.deepEqual(pc.records('note').map(note => getField(note, 'body')), ['new'])
})

test('connecting to another server sends everything there', async () => {
  const [first, second] = [await makeServer(), await makeServer()]
  const device = makeDevice(first)
  await importBackup(device, TOMATO)
  await device.sync()
  device.startOver(null)
  device.encryptKey = second.keys.encryptKey
  device.send = body => second.send(body)
  await device.sync()
  const other = makeDevice(second)
  await other.sync()
  assert.deepEqual(contents(other), contents(device))
})

test('deleting takes the rows along, and nothing deleted can be changed again', async () => {
  const device = makeDevice(await makeServer())
  const [note, other] = [await device.create('note', { title: 'a' }), await device.create('note', { title: 'b' })]
  const row = await device.create('item', { note: note.id, text: 'x' })
  const kept = await device.create('item', { note: other.id, text: 'y' })
  await device.delete(note.id)
  assert.deepEqual([device.records('note').map(({ id }) => id), device.records('item').map(({ id }) => id)], [[other.id], [kept.id]])
  await device.updateAll([row.id, note.id, 'missing', kept.id], { text: 'z' })
  assert.deepEqual([row, note].map(({ id }) => Object.keys(device.state.entries[id].record.f)), [['gone'], ['gone']])
  assert.equal(getField(device.get(kept.id), 'text'), 'z')
})

test('older versions: one for each round of editing, and before a big loss', () => {
  const text = body => ({ title: 't', body })
  const start = 10 * PAUSE
  let kept = keepVersion(undefined, text('one'), text('one t'), start)
  kept = keepVersion(kept, text('one t'), text('one two'), start + 1000)
  assert.deepEqual(kept, { edited: start + 1000, list: [{ until: start, ...text('one') }] })
  // Much at once is gone: kept although the pause was short
  const long = 'x'.repeat(200)
  kept = keepVersion(kept, text(long), text(''), start + 2000)
  assert.deepEqual(kept.list.map(version => version.body), [long, 'one'])
  // Something empty, or the same again, is not worth keeping
  assert.equal(keepVersion(kept, { title: '', body: '' }, text('a'), start + 5 * PAUSE).list.length, 2)
  assert.equal(keepVersion(kept, text(long), text('a'), start + 5 * PAUSE).list.length, 2)
  // Not without end
  for (let i = 1; i < 50; i++) {
    kept = keepVersion(kept, text(`${i}`), text(`${i + 1}`), start + 5 * i * PAUSE)
  }
  assert.equal(kept.list.length, 20)
  const huge = keepVersion(kept, text('y'.repeat(399_990)), text('z'), start + 900 * PAUSE)
  assert.ok(huge.list.length < 20 && huge.list[0].body.length === 399_990)
})

test('an older version of a list is put back, also of a shared one', async () => {
  const server = await makeServer()
  const [pc, phone] = [makeDevice(server), makeDevice(server)]
  const { id } = await pc.addNote('checklist', { title: 'Shopping' })
  for (const [text, order] of [['Milk', 'a'], ['Bread', 'b']]) {
    await pc.create('item', { note: id, text, done: text === 'Milk', order })
  }
  const shared = await pc.shareNote(id)
  const old = readContents(pc).get(shared)
  assert.deepEqual(old, { title: 'Shopping', rows: [{ text: 'Milk', done: true }, { text: 'Bread', done: false }] })
  await pc.updateAll(pc.records('item').map(item => item.id), { gone: true })
  await pc.update(shared, { title: 'Oops', remind: 5 })
  await pc.sync()
  await pc.restore(shared, { until: 1, ...old })
  await pc.sync()
  await phone.sync()
  assert.deepEqual(readContents(phone).get(shared), old)
  // A reminder is the person's own, like the pin
  assert.equal(getField(phone.get(shared), 'remind'), 5)
  assert.equal(phone.state.entries[shared].record.f.remind, undefined)
})

test('what a right click saves', () => {
  const page = { title: ' A page ', url: 'https://a.fi/x' }
  assert.deepEqual(clipToNote({ selection: 'one\r\n\r\ntwo ', page }), { title: 'A page', address: 'https://a.fi/x', quote: '> one\n>\n> two' })
  assert.deepEqual(clipToNote({ link: 'https://b.fi/?a=1&utm_source=x&fbclid=y', linkText: 'Read\n more', page }), { title: 'Read more', address: 'https://b.fi/?a=1', quote: '' })
  assert.deepEqual(clipToNote({ page: { ...page, description: 'About  it' } }), { title: 'A page', address: 'https://a.fi/x', quote: '> About it' })
  assert.deepEqual(clipToNote({ link: 'javascript:alert(1)', page: {} }), { title: '', address: '', quote: '' })
})

test('what is saved from one page goes into one note', async () => {
  const pc = makeDevice(await makeServer())
  const page = { title: 'A page', url: 'https://a.fi/x' }
  const id = await saveClip(pc, clipToNote({ page }))
  const save = selection => saveClip(pc, clipToNote({ selection, page }))
  assert.deepEqual([await save('one #tag'), await save('two'), await save('two')], [id, id, id])
  assert.equal(getField(pc.get(id), 'body'), 'https://a.fi/x\n\n> one #tag\n\n> two')
  assert.deepEqual([getField(pc.get(id), 'tags'), tagsIn(getField(pc.get(id), 'body'))], [['saved'], []])
  await pc.update(id, { trashed: 1 })
  assert.notEqual(await save('three'), id)
})

test('Markdown', () => {
  const one = text => parseMarkdown(text)[0]
  assert.deepEqual(one('## Title ##'), ['h2', {}, 'Title'])
  assert.deepEqual(one('a **b** *c* ~~d~~ `e*`'), ['p', {}, 'a ', ['strong', {}, 'b'], ' ', ['em', {}, 'c'], ' ', ['s', {}, 'd'], ' ', ['code', {}, 'e*']])
  assert.deepEqual(one('one\ntwo'), ['p', {}, 'one', ['br', {}], 'two'])
  assert.deepEqual(one('- a\n  - b\n- [x] c'), ['ul', {}, ['li', {}, 'a', ['ul', {}, ['li', {}, 'b']]],
    ['li', { class: 'task' }, ['input', { type: 'checkbox', disabled: true, checked: true, 'data-line': 2 }], 'c']])
  assert.deepEqual(one('3. x\n4. y'), ['ol', { start: 3 }, ['li', {}, 'x'], ['li', {}, 'y']])
  assert.deepEqual(one('```\n<b>\n```'), ['pre', {}, ['code', {}, '<b>']])
  assert.deepEqual(one('> q'), ['blockquote', {}, ['p', {}, 'q']])
  assert.deepEqual(one('---'), ['hr', {}])
  assert.deepEqual(one('snake_case_name 2*3*4 \\*x\\*'), ['p', {}, 'snake_case_name 2', ['em', {}, '3'], '4 ', '*', 'x', '*'])
  assert.deepEqual(one('see https://a.fi/x_y_z.'), ['p', {}, 'see ', ['a', { href: 'https://a.fi/x_y_z', target: '_blank', rel: 'noreferrer' }, 'https://a.fi/x_y_z'], '.'])
  assert.deepEqual(one('[x](javascript:alert)'), ['p', {}, '[x](javascript:alert)'])
  assert.deepEqual(one('<script>x</script>'), ['p', {}, '<script>x</script>'])
})

test('ticking a task in a text', () => {
  const text = '# Plan\n```\n- [ ] code\n```\n- [ ] one\n  - [x] two\n\n> text\n> 1. [ ] three\n- [ ]\n'
  const lines = JSON.stringify(parseMarkdown(text)).match(/"data-line":\d+/g).map(part => Number(part.split(':')[1]))
  assert.deepEqual(lines, [4, 5, 8])
  assert.equal(setTask(text, 4, true), text.replace('[ ] one', '[x] one'))
  assert.equal(setTask(text, 5, false), text.replace('[x] two', '[ ] two'))
  assert.equal(setTask(text, 8, true), text.replace('[ ] three', '[x] three'))
  // Changed in the meantime
  assert.equal(setTask(text, 0, true), text)
  assert.equal(setTask(text, 99, true), text)
})

test('all notes as Markdown files', async () => {
  const pc = makeDevice(await makeServer())
  pc.images = { read: async () => new Uint8Array([1, 2, 3]) }
  const add = async (type, values, rows = []) => {
    const { id } = await pc.addNote(type, values)
    for (const [i, row] of rows.entries()) {
      await pc.create('item', { note: id, order: 'ABC'[i], ...row })
    }
    return id
  }
  await add('text', { title: 'gone', trashed: 1 })
  await add('text', { body: '' })
  await add('counter', { title: 'CON' }, [{ text: 'Cups', count: 3 }])
  await add('checklist', { title: 'a/b: "c"?' }, [{ text: 'Milk', done: true }, { text: 'Bread', done: false }])
  await add('text', { body: '# Trip\nmore' })
  const trip = await add('text', { title: 'trip', body: 'text', tags: ['a', 'b"c'] })
  const image = await pc.create('image', { note: trip, type: 'image/png', order: 'V' })
  const files = await makeMarkdownFiles(pc)
  const read = bytes => new TextDecoder().decode(bytes)
  assert.deepEqual(files.filter(([name]) => name.endsWith('.md')).map(([name, bytes]) => [name, read(bytes)]), [
    ['trip.md', `---\ntags: ["a","b\\"c"]\n---\n\n# trip\n\n![](images/${image.id}.png)\n\ntext\n`],
    ['Trip 2.md', '# Trip\nmore\n'],
    ['a b c.md', '# a/b: "c"?\n\n- [x] Milk\n- [ ] Bread\n'],
    ['CON_.md', '# CON\n\n- Cups: 3\n'],
    ['Untitled.md', '\n']
  ])
  const zip = Buffer.from(await makeZip(files).arrayBuffer())
  assert.equal(zip.readUInt32LE(14), zlib.crc32(files[0][1]))
  assert.equal(zip.readUInt16LE(zip.length - 12), files.length)
  assert.equal(zip.readUInt32LE(zip.readUInt32LE(zip.length - 6)), 0x02014b50)
  if (process.env.ZIP) {
    writeFileSync(process.env.ZIP, zip)
  }
})

test('Markdown reads odd and long texts quickly', () => {
  const started = Date.now()
  for (const text of ['*'.repeat(20000), '**a'.repeat(5000), '['.repeat(20000), '- '.repeat(5000), '> '.repeat(300) + 'x', '`'.repeat(9999), 'word '.repeat(40000), '- a\n'.repeat(5000)]) {
    parseMarkdown(text)
  }
  assert.ok(Date.now() - started < 3000, `${Date.now() - started} ms`)
})
