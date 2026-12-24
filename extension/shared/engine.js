// Keeps the local copy and syncs it. The caller provides `send(request)`, which posts to the server and returns its
// answer or throws, and `save(ids)`, which writes those entries away (null = all). Everything works without a
// connection; sync() catches up.
import { decryptRecord, encryptRecord } from './crypto.js'
import { compareOrder, getField, isGone, mergeRecords, mergeText, newId, sameRecord, stampDevice, withFields } from './records.js'

const MAX_PUSH = 100
const MAX_PUSH_CHARS = 1_500_000
// The server takes no bigger record. One like that waits here and must not hold up the others.
const MAX_RECORD_CHARS = 1_500_000
const MAX_ROUNDS = 200

export const emptyState = () => ({ epoch: null, cursor: 0, entries: {} })

// The version of a note that lost, as a note of its own
function secondVersion(noteId, loser, clock) {
  const values = Object.fromEntries(Object.entries(loser.f).map(([name, [value]]) => [name, value]))
  return withFields({ id: newId(), kind: 'note', f: {} }, { ...values, conflictOf: noteId }, clock)
}

// The same record from two places on one device: an open window, and what is stored. seen = the stored body this
// place read last. Returns the merged record, and a second one when a text had to be kept twice.
export function mergeCopies(mine, stored, seen, clock) {
  const record = mergeRecords(mine, stored)
  const [a, b] = [mine.f.body, stored.f.body]
  if (isGone(record) || !a || !b || a[0] === b[0] || a[1] === seen?.[1] || b[1] === seen?.[1]) {
    return { record, copy: null }
  }
  const text = mergeText(seen?.[0] ?? '', a[0], b[0])
  return text === null
    ? { record, copy: secondVersion(record.id, record.f.body[1] === a[1] ? stored : mine, clock) }
    : { record: withFields(record, { body: text }, clock), copy: null }
}

// An entry: record, seq (the server's number of the version it is built on, 0 = never sent), dirty (has unsent changes)
// and base (the body both sides last agreed on, for merging texts)
export class Engine {
  constructor({ state = emptyState(), clock, encryptKey, send, save = async () => {} }) {
    this.state = state
    this.clock = clock
    this.encryptKey = encryptKey
    this.send = send
    this.save = save
    this.running = null
  }

  records(kind) {
    return Object.values(this.state.entries).map(entry => entry.record).filter(record => record.kind === kind && !isGone(record))
  }

  get(id) {
    return this.state.entries[id]?.record
  }

  async create(kind, values) {
    const record = withFields({ id: newId(), kind, f: {} }, values, this.clock)
    this.state.entries[record.id] = { record, seq: 0, dirty: true, base: null }
    await this.save([record.id])
    return record
  }

  // Records from a backup: new ones are added, known ones merged. Returns how many changed something.
  async adopt(records) {
    const changed = []
    for (const record of records) {
      this.clock.observe(record)
      const entry = this.state.entries[record.id]
      const merged = entry ? mergeRecords(entry.record, record) : record
      if (!entry || !sameRecord(merged, entry.record)) {
        this.state.entries[record.id] = { seq: 0, base: null, ...entry, record: merged, dirty: true }
        changed.push(record.id)
      }
    }
    if (changed.length > 0) {
      await this.save(changed)
    }
    return changed.length
  }

  update(id, values) {
    return this.updateAll([id], values)
  }

  // The same change to several records, saved in one go
  async updateAll(ids, values) {
    const changed = []
    for (const id of ids) {
      const entry = this.state.entries[id]
      if (!entry || isGone(entry.record)) {
        continue
      }
      const record = withFields(entry.record, values, this.clock)
      if (record !== entry.record) {
        entry.record = record
        entry.dirty = true
        changed.push(id)
      }
    }
    if (changed.length > 0) {
      await this.save(changed)
    }
  }

  // For good, with the rows of the note. The recycle bin is the `trashed` field instead.
  async delete(id) {
    const items = this.records('item').filter(item => getField(item, 'note') === id)
    await this.updateAll([...items.map(item => item.id), id], { gone: true })
  }

  // Rows that were added on one device while their note was deleted for good on another. Nothing shows them.
  async deleteLostRows() {
    const isLost = item => isGone(this.get(getField(item, 'note')) ?? { f: {} })
    await this.updateAll(this.records('item').filter(isLost).map(item => item.id), { gone: true })
  }

  // Both devices may have imported the same backup before they were connected. Of notes that are exactly the same, the
  // ones in noteIds go when there is another one.
  async deleteDoubles(noteIds) {
    const rows = Map.groupBy(this.records('item').sort(compareOrder), item => getField(item, 'note'))
    const looks = note => JSON.stringify([
      ...['type', 'title', 'body'].map(name => getField(note, name) ?? ''),
      ...(rows.get(note.id) ?? []).map(row => ['text', 'done', 'count'].map(name => getField(row, name) ?? null))
    ])
    const notes = this.records('note').filter(note => !getField(note, 'trashed'))
    const mine = new Set(noteIds)
    const others = new Set(notes.filter(note => !mine.has(note.id)).map(looks))
    for (const note of notes) {
      if (mine.has(note.id) && others.has(looks(note))) {
        await this.delete(note.id)
      }
    }
  }

  // Calls during a running sync wait for that one
  sync() {
    this.running ??= this.#syncAll().finally(() => { this.running = null })
    return this.running
  }

  async #syncAll() {
    const result = { received: 0, sent: 0, conflicts: 0, unreadable: 0, tooLong: 0 }
    for (let round = 0; round < MAX_ROUNDS; round++) {
      const { pushed, tooLong } = await this.#encryptChanges()
      const answer = await this.send({
        epoch: this.state.epoch,
        since: this.state.cursor,
        push: pushed.map(({ id, base, data }) => ({ id, base, data }))
      })

      // For example the login page of a hotel
      if (typeof answer?.epoch !== 'string' || !Number.isSafeInteger(answer.cursor) || !Array.isArray(answer.changed) || !Array.isArray(answer.accepted)) {
        throw new Error('Not an answer of the server')
      }
      if (answer.epoch !== this.state.epoch) {
        this.startOver(answer.epoch)
        await this.save(null)
        continue
      }

      const received = []
      for (const { id, seq, data } of answer.changed) {
        try {
          received.push({ seq, record: await decryptRecord(this.encryptKey, id, data) })
        } catch {
          result.unreadable++
        }
      }

      // No await from here to the save: an edit can't slip in between
      const changed = new Set()
      for (const { seq, record } of received) {
        const copy = this.#receive(record, seq)
        changed.add(record.id)
        if (copy) {
          changed.add(copy)
          result.conflicts++
        }
      }
      for (const { id, seq } of answer.accepted) {
        const entry = this.state.entries[id]
        const sent = pushed.find(change => change.id === id).record
        entry.seq = seq
        entry.base = sent.f.body ?? null
        entry.dirty = !sameRecord(entry.record, sent)
        changed.add(id)
      }
      this.state.cursor = answer.cursor
      result.received += received.length
      result.sent += answer.accepted.length
      await this.save([...changed])

      if (!answer.more && !Object.entries(this.state.entries).some(([id, entry]) => entry.dirty && tooLong.get(id) !== entry.record)) {
        result.tooLong = tooLong.size
        return result
      }
    }
    throw new Error('Sync did not settle')
  }

  async #encryptChanges() {
    const pushed = []
    const tooLong = new Map()
    let chars = 0
    for (const [id, entry] of Object.entries(this.state.entries)) {
      if (!entry.dirty) {
        continue
      }
      const { record, seq } = entry
      const data = await encryptRecord(this.encryptKey, record)
      if (data.length > MAX_RECORD_CHARS) {
        tooLong.set(id, record)
        continue
      }
      if (pushed.length > 0 && chars + data.length > MAX_PUSH_CHARS) {
        break
      }
      pushed.push({ id, base: seq, data, record })
      chars += data.length
      if (pushed.length === MAX_PUSH) {
        break
      }
    }
    return { pushed, tooLong }
  }

  // For another server, or one with a new, empty database: everything here counts as unsent. The base of the texts stays:
  // it still tells which ones were not changed here.
  startOver(epoch) {
    this.state.epoch = epoch
    this.state.cursor = 0
    for (const entry of Object.values(this.state.entries)) {
      entry.seq = 0
      entry.dirty = true
    }
  }

  // Returns the id of the second note when a text had to be kept twice
  #receive(remote, seq) {
    this.clock.observe(remote)
    const entry = this.state.entries[remote.id]
    if (!entry) {
      this.state.entries[remote.id] = { record: remote, seq, dirty: false, base: remote.f.body ?? null }
      return null
    }

    let copy = null
    let merged = mergeRecords(entry.record, remote)
    const mine = entry.record.f.body
    const theirs = remote.f.body
    if (!isGone(merged) && this.#bothChangedText(entry, mine, theirs)) {
      const text = mergeText(entry.base?.[0] ?? '', mine[0], theirs[0])
      if (text !== null) {
        merged = withFields(merged, { body: text }, this.clock)
      } else {
        const second = secondVersion(remote.id, merged.f.body[1] === mine[1] ? remote : entry.record, this.clock)
        this.state.entries[second.id] = { record: second, seq: 0, dirty: true, base: null }
        copy = second.id
      }
    }
    entry.record = merged
    entry.seq = seq
    entry.base = theirs ?? null
    entry.dirty = !sameRecord(merged, remote)
    return copy
  }

  #bothChangedText(entry, mine, theirs) {
    return entry.dirty && mine && theirs && mine[0] !== theirs[0] &&
      mine[1] !== entry.base?.[1] && theirs[1] !== entry.base?.[1] &&
      // My own earlier version, stored although its answer never arrived
      stampDevice(mine[1]) !== stampDevice(theirs[1])
  }
}
