// Reads backups of this app and of Tomato Notes 1.4, and writes this app's own
import { fromBase64 } from '../shared/crypto.js'
import { getField, newId, orderBetween, withFields } from '../shared/records.js'

const FORMAT = 'tomato-notes-sync'
const TOMATO_PREFIX = 'ENC3:'
const TYPES = { TYPE_TEXT: 'text', TYPE_CHECKLIST: 'checklist', TYPE_COUNTER: 'counter' }

export const needsPassword = text => text.startsWith(TOMATO_PREFIX)

// Without the people: their keys open all their notes, and a backup is a readable file
export function makeBackup(engine) {
  const entries = Object.values(engine.state.entries).filter(({ record }) => record.kind !== 'person')
  return JSON.stringify({ format: FORMAT, version: 1, records: entries.map(({ record, space }) => space ? { ...record, space } : record) })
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
  record.f !== null && typeof record.f === 'object' &&
  Object.values(record.f).every(field => Array.isArray(field) && typeof field[1] === 'string' && /^[0-9a-z]{21}$/.test(field[1]))

// Returns the number of notes added or changed, or null when the text is not a backup
export async function importBackup(engine, text) {
  let data
  try {
    data = JSON.parse(text)
  } catch {
    return null
  }
  if (data?.format === FORMAT) {
    if (!Array.isArray(data.records) || !data.records.every(isRecord)) {
      return null
    }
    const changed = new Set(await engine.adopt(data.records))
    const notes = new Set(data.records.filter(record => changed.has(record.id))
      .map(record => record.kind === 'item' ? getField(record, 'note') : record.id))
    return engine.records('note').filter(note => notes.has(note.id)).length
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
