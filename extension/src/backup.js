// Reads backups of this app and of Tomato Notes 1.4, and writes this app's own
import { decryptBytes, encryptBytes, fromBase64, toBase64 } from '../shared/crypto.js'
import { checkRecord, getField, newId, orderBetween, withFields } from '../shared/records.js'

const FORMAT = 'notesync'
const ID_BYTES = 20
const encoder = new TextEncoder()
const decoder = new TextDecoder()
const TOMATO_PREFIX = 'ENC3:'
const TYPES = { TYPE_TEXT: 'text', TYPE_CHECKLIST: 'checklist', TYPE_COUNTER: 'counter' }

export const needsPassword = text => text.startsWith(TOMATO_PREFIX)

// A backup is text with one line for each part, so a phone never has to hold all of it:
// 1. {"format":"notesync","version":1,"encrypted":true}
// 2. all records, as JSON   3. and on: one image each, its id (20 bytes) and then its file
// From line 2 on in base64, and encrypted with the key that notes are synced with (key = null: not encrypted).
// Without the people: their keys open all their notes, and that is not what a backup is for.
export async function makeBackup(engine, key) {
  const lines = [JSON.stringify({ format: FORMAT, version: 1, encrypted: Boolean(key) })]
  const add = async bytes => lines.push(toBase64(key ? await encryptBytes(key, `backup|${lines.length + 1}`, bytes) : bytes))
  const entries = Object.values(engine.state.entries).filter(({ record }) => record.kind !== 'person')
  await add(encoder.encode(JSON.stringify(entries.map(({ record, space }) => space ? { ...record, space } : record))))
  for (const { id } of engine.records('image')) {
    const file = await engine.images.read(id)
    if (file) {
      const part = new Uint8Array(ID_BYTES + file.length)
      part.set(encoder.encode(id))
      part.set(file, ID_BYTES)
      await add(part)
    }
  }
  return `${lines.join('\n')}\n`
}

export const LOCKED = 'locked'

async function importOwn(engine, lines, isEncrypted, key, now) {
  const read = async line => {
    const bytes = fromBase64(lines[line - 1])
    return isEncrypted ? decryptBytes(key, `backup|${line}`, bytes) : bytes
  }
  let records
  try {
    if (isEncrypted && !key) {
      return LOCKED
    }
    records = JSON.parse(decoder.decode(await read(2)))
  } catch {
    return isEncrypted ? LOCKED : null
  }
  if (!Array.isArray(records) || !records.every(isRecord)) {
    return null
  }
  try {
    // A file can come from anywhere, so the same checks as for what the server sends
    records = records.map(record => checkRecord(record, now))
  } catch {
    return null
  }
  const changed = new Set(await engine.adopt(records))
  const known = new Set(await engine.images.ids())
  const wanted = new Set(engine.records('image').map(image => image.id).filter(id => !known.has(id)))
  for (let line = 3; line <= lines.length && wanted.size > 0; line++) {
    try {
      const part = await read(line)
      const id = decoder.decode(part.subarray(0, ID_BYTES))
      if (wanted.delete(id)) {
        await engine.images.save(id, part.slice(ID_BYTES))
      }
    } catch {
      // A damaged image. The others are fine.
    }
  }
  const notes = new Set(records.filter(record => changed.has(record.id))
    .map(record => getField(engine.state.entries[record.id].record, 'note') ?? record.id))
  return engine.records('note').filter(note => notes.has(note.id)).length
}

// Tomato Notes: salt (16) | iv (12) | AES-256-GCM, key from PBKDF2-HMAC-SHA256. Returns null for a wrong password.
export async function openTomatoBackup(text, password) {
  try {
    const all = fromBase64(text.slice(TOMATO_PREFIX.length).trim())
    const material = await crypto.subtle.importKey('raw', new TextEncoder().encode(password), 'PBKDF2', false, ['deriveKey'])
    const params = { name: 'PBKDF2', hash: 'SHA-256', salt: all.subarray(0, 16), iterations: 310000 }
    const key = await crypto.subtle.deriveKey(params, material, { name: 'AES-GCM', length: 256 }, false, ['decrypt'])
    return new TextDecoder().decode(await crypto.subtle.decrypt({ name: 'AES-GCM', iv: all.subarray(16, 28) }, key, all.subarray(28)))
  } catch {
    return null
  }
}

const isRecord = record => typeof record?.id === 'string' && /^[0-9a-z]{20}$/.test(record.id) && typeof record.kind === 'string' &&
  (record.space === undefined || (typeof record.space === 'string' && /^[0-9a-z]{20}$/.test(record.space))) &&
  record.f !== null && typeof record.f === 'object'

function readHeader(line) {
  try {
    const header = JSON.parse(line)
    return header?.format === FORMAT ? header : null
  } catch {
    return null
  }
}

// Returns the number of notes added or changed, null when the text is not a backup, or LOCKED when it needs another key
export async function importBackup(engine, text, key = null, now = Date.now()) {
  const lines = text.trim().split('\n')
  const header = readHeader(lines[0])
  if (header) {
    return importOwn(engine, lines, header.encrypted === true, key, now)
  }
  let data
  try {
    data = JSON.parse(text)
  } catch {
    return null
  }
  const notes = Array.isArray(data) ? data : data?.notes
  if (!Array.isArray(notes) || !notes.every(note => typeof note?.title === 'string' && typeof note.value === 'string' && note.type in TYPES)) {
    return null
  }
  return importTomatoNotes(engine, notes)
}

function readRows(value) {
  try {
    const rows = JSON.parse(value || '[]')
    return Array.isArray(rows) ? rows.filter(row => typeof row?.title === 'string') : null
  } catch {
    return null
  }
}

// What makes two notes the same note, so importing a backup twice adds nothing
const signature = (type, title, body, rows) => JSON.stringify([type, title, body, rows])

async function importTomatoNotes(engine, notes) {
  const itemsOf = Map.groupBy(engine.records('item'), item => getField(item, 'note'))
  const known = new Set(engine.records('note').map(note => signature(
    getField(note, 'type'), getField(note, 'title'), getField(note, 'body') ?? '', (itemsOf.get(note.id) ?? []).map(item => getField(item, 'text')).sort()
  )))

  const records = []
  const add = (kind, values) => {
    const record = withFields({ id: newId(), kind, f: {} }, values, engine.clock)
    records.push(record)
    return record
  }
  // Imported notes go below the ones already here
  let order = engine.records('note').map(note => getField(note, 'order') ?? '').sort().at(-1) ?? ''
  let count = 0
  for (const note of notes.toSorted((a, b) => (a.sortOrder ?? 0) - (b.sortOrder ?? 0))) {
    const rows = note.type === 'TYPE_TEXT' ? [] : readRows(note.value)
    // A checklist that can't be read keeps its raw text
    const type = rows ? TYPES[note.type] : 'text'
    const body = type === 'text' ? note.value : ''
    const key = signature(type, note.title, body, (rows ?? []).map(row => row.title).sort())
    if (known.has(key)) {
      continue
    }
    known.add(key)
    order = orderBetween(order, null)
    const created = add('note', {
      type,
      title: note.title,
      ...(type === 'text' ? { body } : {}),
      tags: (note.tags ?? '').split(',').map(tag => tag.trim()).filter(Boolean),
      pinned: Boolean(note.pinned),
      readOnly: Boolean(note.isReadOnly),
      order,
      created: Date.now(),
      trashed: 0
    })
    let rowOrder = ''
    for (const row of rows ?? []) {
      rowOrder = orderBetween(rowOrder, null)
      add('item', {
        note: created.id,
        text: row.title,
        ...(type === 'counter' ? { count: Number(row.count) || 0 } : { done: Boolean(row.isDone) }),
        order: rowOrder,
        created: Number(row.dateCreated) || Date.now()
      })
    }
    count++
  }
  await engine.adopt(records)
  return count
}
