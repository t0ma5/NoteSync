// Keeps the local copy and syncs it. The caller provides `send(request)`, which posts to the server and returns its
// answer or throws, and `save(state)`, which writes the state away. Everything works without a connection; sync() catches up.
import { decryptRecord, encryptRecord } from './crypto.js'
import { getField, isGone, mergeRecords, mergeText, newId, sameRecord, stampDevice, withFields } from './records.js'

const MAX_PUSH = 100
const MAX_PUSH_CHARS = 1_500_000
const MAX_ROUNDS = 200

export const emptyState = () => ({ epoch: null, cursor: 0, entries: {} })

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
    await this.save(this.state)
    return record
  }

  async update(id, values) {
    const entry = this.state.entries[id]
    if (!entry || isGone(entry.record)) {
      return
    }
    const record = withFields(entry.record, values, this.clock)
    if (record !== entry.record) {
      entry.record = record
      entry.dirty = true
      await this.save(this.state)
    }
  }

  // For good, with the rows of the note. The recycle bin is the `trashed` field instead.
  async delete(id) {
    for (const item of this.records('item')) {
      if (getField(item, 'note') === id) {
        await this.update(item.id, { gone: true })
      }
    }
    await this.update(id, { gone: true })
  }

  // Calls during a running sync wait for that one
  sync() {
    this.running ??= this.#syncAll().finally(() => { this.running = null })
    return this.running
  }

  async #syncAll() {
    const result = { received: 0, sent: 0, conflicts: 0, unreadable: 0 }
    for (let round = 0; round < MAX_ROUNDS; round++) {
      const pushed = await this.#encryptChanges()
      const answer = await this.send({
        epoch: this.state.epoch,
        since: this.state.cursor,
        push: pushed.map(({ id, base, data }) => ({ id, base, data }))
      })

      if (answer.epoch !== this.state.epoch) {
        this.#startOver(answer.epoch)
        await this.save(this.state)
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
      for (const { seq, record } of received) {
        result.conflicts += this.#receive(record, seq)
      }
      for (const { id, seq } of answer.accepted) {
        const entry = this.state.entries[id]
        const sent = pushed.find(change => change.id === id).record
        entry.seq = seq
        entry.base = sent.f.body ?? null
        entry.dirty = !sameRecord(entry.record, sent)
      }
      this.state.cursor = answer.cursor
      result.received += received.length
      result.sent += answer.accepted.length
      await this.save(this.state)

      if (!answer.more && !Object.values(this.state.entries).some(entry => entry.dirty)) {
        return result
      }
    }
    throw new Error('Sync did not settle')
  }

  async #encryptChanges() {
    const pushed = []
    let chars = 0
    for (const [id, entry] of Object.entries(this.state.entries)) {
      if (!entry.dirty) {
        continue
      }
      const { record, seq } = entry
      const data = await encryptRecord(this.encryptKey, record)
      if (pushed.length > 0 && chars + data.length > MAX_PUSH_CHARS) {
        break
      }
      pushed.push({ id, base: seq, data, record })
      chars += data.length
      if (pushed.length === MAX_PUSH) {
        break
      }
    }
    return pushed
  }

  // The server has a new, empty database: everything here counts as unsent
  #startOver(epoch) {
    this.state.epoch = epoch
    this.state.cursor = 0
    for (const entry of Object.values(this.state.entries)) {
      entry.seq = 0
      entry.dirty = true
    }
  }

  // Returns 1 when a text had to be kept twice
  #receive(remote, seq) {
    this.clock.observe(remote)
    const entry = this.state.entries[remote.id]
    if (!entry) {
      this.state.entries[remote.id] = { record: remote, seq, dirty: false, base: remote.f.body ?? null }
      return 0
    }

    let conflicts = 0
    let merged = mergeRecords(entry.record, remote)
    const mine = entry.record.f.body
    const theirs = remote.f.body
    if (!isGone(merged) && this.#bothChangedText(entry, mine, theirs)) {
      const text = mergeText(entry.base?.[0] ?? '', mine[0], theirs[0])
      if (text !== null) {
        merged = withFields(merged, { body: text }, this.clock)
      } else {
        this.#keepSecondVersion(entry.record, remote, merged)
        conflicts = 1
      }
    }
    entry.record = merged
    entry.seq = seq
    entry.base = theirs ?? null
    entry.dirty = !sameRecord(merged, remote)
    return conflicts
  }

  #bothChangedText(entry, mine, theirs) {
    return entry.dirty && mine && theirs && mine[0] !== theirs[0] &&
      mine[1] !== entry.base?.[1] && theirs[1] !== entry.base?.[1] &&
      // My own earlier version, stored although its answer never arrived
      stampDevice(mine[1]) !== stampDevice(theirs[1])
  }

  #keepSecondVersion(local, remote, merged) {
    const loser = merged.f.body[1] === local.f.body[1] ? remote : local
    const values = Object.fromEntries(Object.entries(loser.f).map(([name, [value]]) => [name, value]))
    const copy = withFields({ id: newId(), kind: 'note', f: {} }, { ...values, conflictOf: local.id }, this.clock)
    this.state.entries[copy.id] = { record: copy, seq: 0, dirty: true, base: null }
  }
}
