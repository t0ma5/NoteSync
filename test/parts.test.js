import assert from 'node:assert/strict'
import { existsSync, readFileSync, writeFileSync } from 'node:fs'
import { test } from 'node:test'
import { decryptRecord, deriveKeys, encryptRecord, makeCode, newVaultKey, PAIRING, readCode, SHARING, toHex } from '../extension/shared/crypto.js'
import { checkRecord, Clock, hasWords, linesWith, marksIn, mergeText, newId, orderBetween, rowsIn, searchWords, tagsIn } from '../extension/shared/records.js'
import { makeServer } from './helpers.js'

test('a record opens only with its key and its id, and not when changed', async () => {
  const { encryptKey } = await deriveKeys(newVaultKey())
  const other = await deriveKeys(newVaultKey())
  const record = { id: newId(), kind: 'note', f: { title: ['Caf\u00e9 \u{1F345}', '0123456789abcdefghijk'] } }
  const data = await encryptRecord(encryptKey, record)
  assert.deepEqual(await decryptRecord(encryptKey, record.id, data), record)
  assert.notEqual(data, await encryptRecord(encryptKey, record))
  await assert.rejects(decryptRecord(other.encryptKey, record.id, data))
  await assert.rejects(decryptRecord(encryptKey, newId(), data))
  const changed = data.slice(0, 30) + (data[30] === 'A' ? 'B' : 'A') + data.slice(31)
  await assert.rejects(decryptRecord(encryptKey, record.id, changed))
})

test('pairing code', async () => {
  const key = newVaultKey()
  const code = await makeCode(PAIRING, 'https://notes.example.com', key)
  const read = await readCode(PAIRING, ` ${code}\n`)
  assert.equal(read.server, 'https://notes.example.com')
  assert.deepEqual(read.vaultKey, key)
  assert.equal(await readCode(PAIRING, code.slice(0, -1)), null)
  assert.equal(await readCode(PAIRING, code.replace('TN1.a', 'TN1.b')), null)
  assert.equal(await readCode(PAIRING, await makeCode(PAIRING, 'http://notes.example.com', key)), null)
  assert.equal(await readCode(PAIRING, 'hello'), null)
  assert.equal(await readCode(SHARING, code), null)
})

// The Android app must produce exactly these values too
test('fixed values', async () => {
  const vaultKey = Uint8Array.from({ length: 32 }, (_, i) => i)
  const iv = Uint8Array.from({ length: 12 }, (_, i) => 100 + i)
  const { encryptKey, token, vault } = await deriveKeys(vaultKey)
  const record = { id: '0123456789abcdefghij', kind: 'note', f: { title: ['Tomato \u{1F345}', '0mk0000000000devicea1'] } }
  const actual = {
    vaultKeyHex: toHex(vaultKey),
    token,
    vault,
    ivHex: toHex(iv),
    recordJson: JSON.stringify(record),
    data: await encryptRecord(encryptKey, record, iv),
    pairingCode: await makeCode(PAIRING, 'https://notes.example.com', vaultKey),
    sharingCode: await makeCode(SHARING, 'https://notes.example.com', vaultKey),
    orders: [['', null], ['V', null], ['z', null], ['', 'V'], ['', '1'], ['V', 'W'], ['V', 'VV']].map(([a, b]) => [a, b, orderBetween(a, b)])
  }
  const file = new URL('./shared/vectors.json', import.meta.url)
  if (!existsSync(file)) {
    writeFileSync(file, JSON.stringify(actual, null, 2) + '\n')
  }
  const { tags, rows, noteRows, search, lines, files, newer, records, ...expected } = JSON.parse(readFileSync(file, 'utf8'))
  assert.deepEqual(actual, expected)
})

// now is in the file: a stamp counts as too far ahead from 50 years after it
test('records from outside: which are refused, and which fields are dropped', () => {
  const { records } = JSON.parse(readFileSync(new URL('./shared/vectors.json', import.meta.url), 'utf8'))
  for (const [f, kept] of records.cases) {
    const check = () => checkRecord({ id: '0123456789abcdefghij', kind: 'note', f }, records.now)
    if (kept) {
      assert.deepEqual(Object.keys(check().f).sort(), kept)
    } else {
      assert.throws(check, JSON.stringify(f))
    }
  }
})

test('tags written in a text', () => {
  const { tags } = JSON.parse(readFileSync(new URL('./shared/vectors.json', import.meta.url), 'utf8'))
  for (const [text, expected] of tags) {
    assert.deepEqual(tagsIn(text), expected, text)
  }
})

test('rows of a pasted list', () => {
  const { rows } = JSON.parse(readFileSync(new URL('./shared/vectors.json', import.meta.url), 'utf8'))
  for (const [text, expected] of rows) {
    assert.deepEqual(rowsIn(text).map(({ text, done }) => [text, done]), expected, text)
  }
})

const vectors = JSON.parse(readFileSync(new URL('./shared/vectors.json', import.meta.url), 'utf8'))

test('the rows a text note becomes', () => {
  for (const [text, expected] of vectors.noteRows) {
    assert.deepEqual(rowsIn(text, true).map(({ text, done }) => [text, done]), expected, text)
  }
})

test('searching: words in any order, without accents', () => {
  for (const [texts, typed, isFound, marks] of vectors.search) {
    assert.equal(hasWords(texts, searchWords(typed)), isFound, typed)
    assert.deepEqual(marksIn(texts[0], searchWords(typed)), marks, typed)
  }
  for (const [lines, typed, shown] of vectors.lines) {
    assert.deepEqual(linesWith(lines, searchWords(typed)), shown, typed)
  }
  assert.ok(hasWords(['x'], searchWords(' ')))
})

test('order keys stay sorted and short', () => {
  const keys = []
  for (let i = 0; i < 300; i++) {
    keys.push(orderBetween(keys.at(-1) ?? '', null))
  }
  for (let i = 0; i < 300; i++) {
    keys.unshift(orderBetween('', keys[0]))
  }
  for (let i = 0; i < 2000; i++) {
    const at = (i * 7919) % (keys.length - 1)
    keys.splice(at + 1, 0, orderBetween(keys[at], keys[at + 1]))
  }
  for (let i = 1; i < keys.length; i++) {
    assert.ok(keys[i - 1] < keys[i], `${keys[i - 1]} < ${keys[i]}`)
  }
  assert.equal(new Set(keys).size, keys.length)
  assert.ok(Math.max(...keys.map(key => key.length)) <= 20)
})

test('stamps go up when the clock goes back', () => {
  const times = [1000, 1000, 500, 2000]
  const clock = new Clock('device01', '', () => times.shift())
  const stamps = [1, 2, 3, 4].map(() => clock.now())
  assert.deepEqual([...stamps].sort(), stamps)
  assert.equal(new Set(stamps).size, 4)
  assert.ok(stamps.every(stamp => stamp.length === 21))
})

test('merging texts', () => {
  assert.equal(mergeText('a\nb\nc', 'a\nb\nc', 'x\nb\nc'), 'x\nb\nc')
  assert.equal(mergeText('a\nb\nc', 'a\nc', 'a\nb\nc\nd'), 'a\nc\nd')
  assert.equal(mergeText('a\nb\nc', 'a\nX\nc', 'a\nX\nc'), 'a\nX\nc')
  assert.equal(mergeText('a\nb\nc', 'a\nX\nc', 'a\nY\nc'), null)
  assert.equal(mergeText('a\nb', 'a', 'a\nB'), null)
  assert.equal(mergeText('', 'one', 'two'), null)
})

test('the server refuses everything that is not a correct request', async () => {
  const server = await makeServer()
  const path = `/v1/${server.keys.vault}/sync`
  const headers = { Authorization: `Bearer ${server.keys.token}` }
  const valid = { epoch: null, since: 0, push: [] }
  const status = async (address, init) => (await server.fetch(address, { method: 'POST', headers, body: JSON.stringify(valid), ...init })).status
  const send = body => status(path, { body: JSON.stringify(body) })
  const change = { id: newId(), base: 0, data: 'AAAA' }

  assert.equal(await status(path), 200)
  assert.equal(await status('/'), 404)
  assert.equal(await status(`/v1/${'0'.repeat(32)}/sync`), 404)
  assert.equal(await status(path, { method: 'GET', body: undefined }), 405)
  assert.equal(await status(path, { headers: {} }), 401)
  assert.equal(await status(path, { headers: { Authorization: `Bearer ${'0'.repeat(64)}` } }), 401)
  assert.equal(await status(path, { body: 'not json' }), 400)
  assert.equal(await send(null), 400)
  assert.equal(await send({ ...valid, since: -1 }), 400)
  assert.equal(await send({ ...valid, push: [null] }), 400)
  assert.equal(await send({ ...valid, push: [{ ...change, id: "'; DROP TABLE" }] }), 400)
  assert.equal(await send({ ...valid, push: [change, change] }), 400)
  assert.equal(await send({ ...valid, push: Array.from({ length: 201 }, () => ({ ...change, id: newId() })) }), 400)
  assert.equal(await send({ ...valid, push: [{ ...change, data: 'A'.repeat(1_500_001) }] }), 413)
  assert.equal(await status(path, { body: 'A'.repeat(8_000_001) }), 413)
})
