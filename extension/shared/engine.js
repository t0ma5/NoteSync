// Keeps the local copy and syncs it. The caller provides `send(request)`, which posts to the server and returns its
// answer or throws, and `save(ids)`, which writes those entries away (null = all). Everything works without a
// connection; sync() catches up.
//
// A shared note and its rows lie in a vault of their own, their "space": the id of the `share` record that holds its key.
// That record is one of the person's own, so all their devices get it. It also holds what each person decides for
// themselves about the note, such as the pin.
import { decryptRecord, deriveKeys, encryptRecord, fromBase64Url, newVaultKey, sha256, toBase64Url, toHex } from './crypto.js'
import {
  checkRecord, compareOrder, getField, isGone, linkName, mergeRecords, mergeText, newId, nextTime, orderBetween, rowsIn, sameRecord, stampDevice, withFields
} from './records.js'
import { readContents } from './versions.js'

const MAX_PUSH = 100
const MAX_PUSH_CHARS = 1_500_000
// The server takes no bigger record. One like that waits here and must not hold up the others.
const MAX_RECORD_CHARS = 1_500_000
const MAX_ROUNDS = 200
const MAX_SHARES = 40
const OWN_FIELDS = ['pinned', 'order', 'tags', 'trashed', 'readOnly', 'remind', 'repeat']
const LINK = /\[\[([^[\]\n]+)\]\]/g

const BIN_DAYS = 30
// The server takes this many people at once
const MAX_PEOPLE = 50

// restarted: the spaces that turned out to be new on the server and don't have their images there yet, see images.js.
// '' is the own one, which also needs its people again.
export const emptyState = () => ({ epoch: null, cursor: 0, shares: {}, restarted: [], entries: {} })

const valuesOf = record => Object.fromEntries(Object.entries(record.f).map(([name, [value]]) => [name, value]))
// The same key gives the same id on every device, so joining twice is joining once
const shareIdOf = async key => (await deriveKeys(key)).vault.slice(0, 20)
const isOwnField = name => OWN_FIELDS.includes(name)
const split = values => [
  Object.fromEntries(Object.entries(values).filter(([name]) => isOwnField(name))),
  Object.fromEntries(Object.entries(values).filter(([name]) => !isOwnField(name)))
]
const isAnswer = answer => typeof answer?.epoch === 'string' && Number.isSafeInteger(answer.cursor) &&
  Array.isArray(answer.changed) && Array.isArray(answer.accepted)

// The version of a note that lost, as a note of its own. Of a shared note too: only the one who gets it sees it.
function secondVersion(noteId, loser, clock) {
  return withFields({ id: newId(), kind: 'note', f: {} }, { ...valuesOf(loser), conflictOf: noteId }, clock)
}

// Both texts of a note, when they can't be put together: the merged record, and the text that lost as a second note. A
// list has no text to show, so when one side made a list of the note, the text of the other side goes into the second one.
function keepBoth(merged, loser, clock) {
  const text = merged.f.body[0]
  if ((getField(merged, 'type') ?? 'text') === 'text' || !text) {
    return [merged, secondVersion(merged.id, loser, clock)]
  }
  const second = withFields(loser, { type: 'text', body: [loser.f.body[0], text].filter(Boolean).join('\n\n') }, clock)
  return [withFields(merged, { body: '' }, clock), secondVersion(merged.id, second, clock)]
}

// The same record from two places on one device: an open window, and what is stored. seen = the stored body this
// place read last. Returns the merged record, and a second one when a text had to be kept twice.
export function mergeCopies(mine, stored, seen, clock) {
  // Before the merged text gets its stamp: a lower one than the stored text has would lose against it on the other devices
  clock.observe(stored)
  const record = mergeRecords(mine, stored)
  const [a, b] = [mine.f.body, stored.f.body]
  if (isGone(record) || !a || !b || a[0] === b[0] || a[1] === seen?.[1] || b[1] === seen?.[1]) {
    return { record, copy: null }
  }
  const text = mergeText(seen?.[0] ?? '', a[0], b[0])
  if (text !== null) {
    return { record: withFields(record, { body: text }, clock), copy: null }
  }
  const [kept, copy] = keepBoth(record, record.f.body[1] === a[1] ? stored : mine, clock)
  return { record: kept, copy }
}

// An entry: record, seq (the server's number of the version it is built on, 0 = never sent), dirty (has unsent changes),
// base (the body both sides last agreed on, for merging texts) and, only for shared ones, space
export class Engine {
  constructor({ state = emptyState(), clock, encryptKey, send, save = async () => {} }) {
    this.state = state
    this.clock = clock
    this.encryptKey = encryptKey
    this.send = send
    this.save = save
    this.running = null
    this.imageFailures = new Map()
    // What was written here in notes that another device shared meanwhile, until their share is here
    this.unsent = []
  }

  // What an entry looks like to its user, or null when it belongs to a shared note they have left
  #view({ record, space }) {
    if (!space) {
      return record
    }
    const share = this.state.entries[space]
    if (!this.#isActive(share) || !['note', 'item', 'image'].includes(record.kind)) {
      return null
    }
    if (record.kind !== 'note' || isGone(record)) {
      return record
    }
    const f = Object.fromEntries(Object.entries(record.f).filter(([name]) => !isOwnField(name)))
    for (const name of OWN_FIELDS) {
      if (share.record.f[name]) {
        f[name] = share.record.f[name]
      }
    }
    return { ...record, f }
  }

  // An empty key = left. Not `gone`, because the same code can be used again later.
  #isActive(entry) {
    return Boolean(entry && !entry.space && entry.record.kind === 'share' && getField(entry.record, 'key'))
  }

  records(kind) {
    return Object.values(this.state.entries).filter(entry => entry.record.kind === kind)
      .map(entry => this.#view(entry)).filter(record => record && !isGone(record))
  }

  get(id) {
    const entry = this.state.entries[id]
    return (entry && this.#view(entry)) ?? undefined
  }

  isShared(id) {
    return Boolean(this.state.entries[id]?.space)
  }

  // What lies in a note: rows and images
  #contentOf(noteId) {
    return ['item', 'image'].flatMap(kind => this.records(kind)).filter(record => getField(record, 'note') === noteId)
  }

  imagesOf(noteId) {
    return this.records('image').filter(image => getField(image, 'note') === noteId).sort(compareOrder)
  }

  // Where a record lies on the server: its key, and `share` for one of a shared note
  async vaultOf(id) {
    const { space } = this.state.entries[id]
    if (!space) {
      return { encryptKey: this.encryptKey }
    }
    const { encryptKey, vault, token } = await deriveKeys(fromBase64Url(getField(this.state.entries[space].record, 'key')))
    return { encryptKey, share: { vault, token } }
  }

  async create(kind, values, id = newId()) {
    const record = withFields({ id, kind, f: {} }, values, this.clock)
    this.#add(record, values.note ? this.state.entries[values.note]?.space : undefined)
    await this.save([record.id])
    return record
  }

  // Several of one kind, saved in one go
  async createAll(kind, list) {
    const records = list.map(values => withFields({ id: newId(), kind, f: {} }, values, this.clock))
    for (const record of records) {
      this.#add(record, this.state.entries[getField(record, 'note')]?.space)
    }
    await this.save(records.map(({ id }) => id))
  }

  // A new note, above all others
  addNote(type, values = {}) {
    const orders = this.records('note').map(note => getField(note, 'order') ?? '').filter(Boolean).sort()
    return this.create('note', {
      type, title: '', ...(type === 'text' ? { body: '' } : {}), tags: [], pinned: false, order: orderBetween('', orders[0] ?? null), created: Date.now(), trashed: 0, ...values
    })
  }

  // Notes from files, above all others and in the same order: { title, type, body or rows, tags, images } each, with the
  // path as the first part of each image. Returns the new ids. One that is here already, with the same title and content
  // and as many images, is left out: null.
  async addNotes(list) {
    const keyOf = ({ title, body, rows }, images) => JSON.stringify([title, body?.trim() ?? rows.map(({ text, done, count }) => [text.trim(), count ?? done]), images])
    const counts = Map.groupBy(this.records('image'), image => getField(image, 'note'))
    const known = new Set([...readContents(this)].filter(([id]) => !getField(this.get(id), 'trashed')).map(([id, content]) => keyOf(content, counts.get(id)?.length ?? 0)))
    // Without a word only the images tell notes apart. The export names them by their id.
    const isOwn = ([path]) => Boolean(this.get(path.split('/').at(-1).split('.')[0]))
    let first = this.records('note').map(note => getField(note, 'order') ?? '').filter(Boolean).sort()[0] ?? null
    const created = Date.now()
    const saved = []
    const make = (kind, values) => {
      const record = withFields({ id: newId(), kind, f: {} }, values, this.clock)
      this.#add(record)
      saved.push(record.id)
      return record.id
    }
    const ids = []
    for (const note of list.toReversed()) {
      const { title, type, body, rows = [], tags, images = [] } = note
      const key = keyOf(note, images.length)
      if (known.has(key) && (images.length === 0 || title || body?.trim() || rows.length > 0 || images.every(isOwn))) {
        ids.unshift(null)
        continue
      }
      if (images.length === 0) {
        known.add(key)
      }
      first = orderBetween('', first)
      const id = make('note', { type, title, ...(type === 'text' ? { body } : {}), tags, pinned: false, order: first, created, trashed: 0 })
      let order = ''
      for (const row of rows) {
        order = orderBetween(order, null)
        make('item', { note: id, ...row, order, created })
      }
      ids.unshift(id)
    }
    if (saved.length > 0) {
      await this.save(saved)
    }
    return ids
  }

  // A text becomes a checklist with a row for each line, and a checklist a text with a task for each row. Everything else
  // about the note stays. Resolves to what it was, for restore().
  async convert(id) {
    const note = this.get(id)
    const [title, body] = [getField(note, 'title') ?? '', getField(note, 'body') ?? '']
    const rows = this.records('item').filter(item => getField(item, 'note') === id).sort(compareOrder)
      .map(row => ({ text: getField(row, 'text') ?? '', done: Boolean(getField(row, 'done')) }))
    if ((getField(note, 'type') ?? 'text') === 'text') {
      // Rows in a text: another device added them before it heard that this is no list anymore
      await this.restore(id, { title, rows: [...rows, ...rowsIn(body, true)] })
      return { title, body }
    }
    const tasks = rows.map(({ text, done }) => `- [${done ? 'x' : ' '}] ${text.replace(/\s*\n\s*/g, ' ')}`)
    await this.restore(id, { title, body: [body, ...tasks].filter(Boolean).join('\n') })
    return { title, rows }
  }

  // Puts an older version in the place of what is there now, see versions.js. It may be from when a list was a text.
  async restore(id, { title, body, rows }) {
    const note = this.get(id)
    if (!note || isGone(note)) {
      return
    }
    const before = getField(note, 'type') ?? 'text'
    const type = !rows ? 'text' : rows.length > 0 ? ('count' in rows[0] ? 'counter' : 'checklist') : before === 'text' ? 'checklist' : before
    const changed = this.#change(id, { title, type, ...(!rows ? { body } : getField(note, 'body') ? { body: '' } : {}) })
    if (rows || before !== 'text') {
      changed.push(...this.records('item').filter(item => getField(item, 'note') === id).flatMap(item => this.#change(item.id, { gone: true })))
    }
    if (rows) {
      let order = ''
      for (const row of rows) {
        order = orderBetween(order, null)
        const record = withFields({ id: newId(), kind: 'item', f: {} }, { note: id, ...row, order, created: Date.now() }, this.clock)
        this.#add(record, this.state.entries[id].space)
        changed.push(record.id)
      }
    }
    await this.save(changed)
  }

  #add(record, space) {
    this.state.entries[record.id] = { record, seq: 0, dirty: true, base: null, ...(space ? { space } : {}) }
  }

  // Records from a backup: new ones are added, known ones merged. Returns the ids of those that changed something.
  async adopt(records) {
    const changed = []
    for (const { space, ...record } of records) {
      this.clock.observe(record)
      const entry = this.state.entries[record.id]
      const merged = entry ? mergeRecords(entry.record, record) : record
      if (!entry) {
        this.#add(record, space)
        changed.push(record.id)
      } else if (!sameRecord(merged, entry.record)) {
        entry.record = merged
        entry.dirty = true
        changed.push(record.id)
      }
    }
    if (changed.length > 0) {
      await this.save(changed)
    }
    return changed
  }

  update(id, values) {
    return this.updateAll([id], values)
  }

  // The same change to several records, saved in one go
  updateAll(ids, values) {
    return this.updateEach(ids.map(id => [id, values]))
  }

  // [id, values] of several records, saved in one go
  async updateEach(list) {
    const changed = []
    for (const [id, values] of list) {
      const { space, record } = this.state.entries[id] ?? {}
      if (space && record.kind === 'note') {
        const [own, shared] = split(values)
        changed.push(...this.#change(space, own), ...this.#change(id, shared))
      } else {
        changed.push(...this.#change(id, values))
      }
    }
    if (changed.length > 0) {
      await this.save(changed)
    }
  }

  // Adds tags to several notes. Those that are read only stay as they are.
  addTags(ids, tags) {
    return this.updateEach(ids.map(id => this.get(id)).filter(note => note && !getField(note, 'readOnly')).map(note => {
      // The first way it is written counts
      const all = Map.groupBy([...getField(note, 'tags') ?? [], ...tags], tag => tag.toLowerCase())
      return [note.id, { tags: [...all.values()].map(([tag]) => tag) }]
    }))
  }

  // Moves rows to another note of the same type. rows: { id, order } each; without an order they go to the end. Resolves
  // to the same for the way back, without those that could not be moved: a list may be changed, in the bin or gone by now.
  async moveRows(rows, noteId) {
    const target = this.get(noteId)
    if (!target || isGone(target) || getField(target, 'trashed') || getField(target, 'readOnly') || getField(target, 'type') === 'text') {
      return []
    }
    const { space } = this.state.entries[noteId]
    let last = this.records('item').filter(item => getField(item, 'note') === noteId).map(item => getField(item, 'order') ?? '').sort().at(-1) ?? ''
    const [changed, back] = [[], []]
    for (const { id, order } of rows) {
      const entry = this.state.entries[id]
      if (!entry || isGone(entry.record) || getField(this.get(getField(entry.record, 'note')) ?? { f: {} }, 'readOnly')) {
        continue
      }
      last = order === undefined ? orderBetween(last, null) : last
      const place = { note: noteId, order: order ?? last }
      const before = getField(entry.record, 'order') ?? ''
      if (entry.space === space) {
        changed.push(...this.#change(id, place))
        back.push({ id, order: before })
      } else {
        // A shared note lies in another vault, so there it is a new row
        const copy = withFields({ id: newId(), kind: 'item', f: {} }, { ...valuesOf(entry.record), ...place }, this.clock)
        this.#add(copy, space)
        changed.push(copy.id, ...this.#change(id, { gone: true }))
        back.push({ id: copy.id, order: before })
      }
    }
    if (changed.length > 0) {
      await this.save(changed)
    }
    return back
  }

  // Returns the ids that need saving
  #change(id, values) {
    const entry = this.state.entries[id]
    if (!entry || isGone(entry.record)) {
      return []
    }
    const record = withFields(entry.record, values, this.clock)
    if (record === entry.record) {
      return []
    }
    entry.record = record
    entry.dirty = true
    return [id]
  }

  // For good, with the rows of the note. The recycle bin is the `trashed` field instead.
  // A shared note is only left: the others keep it.
  async delete(id) {
    const { space } = this.state.entries[id] ?? {}
    if (space) {
      await this.update(space, { key: '' })
      return
    }
    await this.updateAll([...this.#contentOf(id).map(record => record.id), id], { gone: true })
  }

  // A note that was left empty is not worth keeping. One that was never sent goes for good. One that the server has may
  // have been written into on another device by now, so it goes to the bin, where that would still be found.
  // Returns whether it was empty.
  async discardEmpty(id, now = Date.now()) {
    const entry = this.state.entries[id]
    const note = this.get(id)
    if (!note || entry.space || note.kind !== 'note' || isGone(note) || getField(note, 'title') || getField(note, 'body') || this.#contentOf(id).length > 0) {
      return false
    }
    if (entry.seq === 0) {
      await this.delete(id)
    } else if (!getField(note, 'trashed')) {
      await this.update(id, { trashed: now })
    }
    return true
  }

  // A reminder is done. One that repeats comes back, and a checklist starts anew with it. Returns when it is back, or 0.
  async finishReminder(id, now = Date.now()) {
    const note = this.get(id)
    const next = nextTime(getField(note, 'remind'), getField(note, 'repeat') ?? '', now)
    await this.update(id, { remind: next })
    if (next > 0 && !getField(note, 'readOnly')) {
      const done = this.records('item').filter(row => getField(row, 'note') === id && getField(row, 'done'))
      await this.updateAll(done.map(row => row.id), { done: false })
    }
    return next
  }

  // The note that [[name]] links to
  findByTitle(name) {
    const wanted = linkName(name).toLowerCase()
    return this.records('note').filter(note => !getField(note, 'trashed') && linkName(getField(note, 'title') ?? '').toLowerCase() === wanted)
      .sort(compareOrder)[0]
  }

  // The notes with a link to this one. name: its title, as the links have it.
  linksTo(id, name) {
    const wanted = linkName(name).toLowerCase()
    const target = wanted && this.findByTitle(name)
    // Of several notes with one title, links open the first
    if (!wanted || (target && target.id !== id)) {
      return []
    }
    return this.records('note').filter(note => note.id !== id && !getField(note, 'trashed') && (getField(note, 'type') ?? 'text') === 'text' &&
      getField(note, 'body')?.includes('[[') && [...getField(note, 'body').matchAll(LINK)].some(([, link]) => linkName(link).toLowerCase() === wanted)).sort(compareOrder)
  }

  // Links follow a note that got a new title. Not in shared notes: there they may mean a note of someone else.
  async renameLinks(oldTitle, newTitle) {
    const [from, to] = [linkName(oldTitle), linkName(newTitle)]
    if (!from || !to || from === to || this.findByTitle(from)) {
      return
    }
    // No await before the save: an edit can't slip in between
    const ids = []
    for (const note of this.records('note')) {
      const body = getField(note, 'body') ?? ''
      const changed = body.replace(LINK, (link, name) => linkName(name).toLowerCase() === from.toLowerCase() ? `[[${to}]]` : link)
      if (changed !== body && !this.isShared(note.id)) {
        ids.push(...this.#change(note.id, { body: changed }))
      }
    }
    if (ids.length > 0) {
      await this.save(ids)
    }
  }

  // Sharing. Whoever has the key of a shared note can read and change it.

  shareKey(id) {
    return fromBase64Url(getField(this.state.entries[this.state.entries[id].space].record, 'key'))
  }

  // Moves a note, its rows and images into a new space. They get new ids there. Returns the new id of the note.
  // newIds: old -> new, for images, whose files have to be copied first.
  async shareNote(id, newIds = new Map()) {
    const key = newVaultKey()
    const share = await shareIdOf(key)
    // No await from here to the save: an edit can't slip in between
    const rows = this.#contentOf(id)
    const { conflictOf, ...values } = valuesOf(this.get(id))
    // was: for what points to the note, such as a widget
    const [own, shared] = [{ ...split(values)[0], was: id }, split(values)[1]]
    const make = (kind, recordId, fields) => withFields({ id: recordId, kind, f: {} }, fields, this.clock)
    const note = make('note', newId(), shared)
    const copies = rows.map(row => make(row.kind, newIds.get(row.id) ?? newId(), { ...valuesOf(row), note: note.id }))
    this.#add(make('share', share, { ...own, key: toBase64Url(key) }))
    for (const record of [note, ...copies]) {
      this.#add(record, share)
    }
    const old = [...rows.map(row => row.id), id].flatMap(oldId => this.#change(oldId, { gone: true }))
    await this.save([share, note.id, ...copies.map(copy => copy.id), ...old])
    return note.id
  }

  // The note itself arrives with the next sync. Returns the id of its share.
  async joinShare(key) {
    const id = await shareIdOf(key)
    const orders = this.records('note').map(note => getField(note, 'order')).filter(Boolean).sort()
    const values = this.#isActive(this.state.entries[id])
      ? { trashed: 0 }
      : { key: toBase64Url(key), pinned: false, tags: [], trashed: 0, readOnly: false, order: orderBetween('', orders[0] ?? null) }
    if (!this.state.entries[id]) {
      this.#add({ id, kind: 'share', f: {} })
    }
    this.#change(id, values)
    await this.save([id])
    return id
  }

  // The notes of a share that have arrived
  sharedNotes(share) {
    return this.records('note').filter(note => this.state.entries[note.id].space === share)
  }

  // People. Only the server decides who is an admin; these just fail for everyone else. The `person` records hold the
  // keys, so the admin can show a code again, on all their devices.

  async addPerson(name) {
    const key = newVaultKey()
    const { vault, token } = await deriveKeys(key)
    const tokenHash = toHex(await sha256(new TextEncoder().encode(token)))
    await this.#changePeople({ add: [{ vault, tokenHash }], remove: [] })
    return this.create('person', { name, key: toBase64Url(key), created: Date.now() })
  }

  async removePerson(id) {
    const { vault } = await deriveKeys(this.personKey(id))
    await this.#changePeople({ add: [], remove: [vault] })
    await this.update(id, { gone: true })
  }

  // A server that lost its database doesn't know them any more
  async sendPeople() {
    const add = await Promise.all(this.records('person').map(async ({ id }) => {
      const { vault, token } = await deriveKeys(this.personKey(id))
      return { vault, tokenHash: toHex(await sha256(new TextEncoder().encode(token))) }
    }))
    for (let i = 0; i < add.length; i += MAX_PEOPLE) {
      await this.#changePeople({ add: add.slice(i, i + MAX_PEOPLE), remove: [] })
    }
  }

  personKey(id) {
    return fromBase64Url(getField(this.get(id), 'key'))
  }

  async #changePeople(people) {
    const answer = await this.send({ people })
    if (answer?.people !== true) {
      throw new Error('Not an answer of the server')
    }
  }

  // Removes what belongs to shared notes that were left, from this device only
  async #forgetLeft() {
    const isLeft = space => this.state.entries[space] && !this.#isActive(this.state.entries[space])
    const removed = Object.keys(this.state.entries).filter(id => isLeft(this.state.entries[id].space))
    for (const id of removed) {
      delete this.state.entries[id]
    }
    const states = Object.keys(this.state.shares).filter(isLeft)
    for (const space of states) {
      delete this.state.shares[space]
    }
    if (removed.length + states.length > 0) {
      await this.save([], removed)
    }
  }

  // With a server only right after a sync: the note may have been taken out of the bin on another device
  async emptyOldBin(now = Date.now()) {
    const limit = now - BIN_DAYS * 86400_000
    for (const note of this.records('note').filter(note => getField(note, 'trashed') && getField(note, 'trashed') < limit)) {
      await this.delete(note.id)
    }
  }

  // Rows that were added on one device while their note was deleted for good on another. Nothing shows them.
  async deleteLostRows() {
    const isLost = item => isGone(this.get(getField(item, 'note')) ?? { f: {} })
    await this.updateAll(['item', 'image'].flatMap(kind => this.records(kind)).filter(isLost).map(record => record.id), { gone: true })
  }

  // Rows that another device added to a list before it heard that the list had become a text. A text doesn't show them, so
  // they become tasks in it. Only after a sync: in the middle of one the text can be there before its old rows are gone.
  async showHiddenRows() {
    for (const [id, rows] of Map.groupBy(this.records('item').sort(compareOrder), item => getField(item, 'note'))) {
      const note = this.get(id)
      if (!note || isGone(note) || (getField(note, 'type') ?? 'text') !== 'text') {
        continue
      }
      const body = getField(note, 'body') ?? ''
      const there = new Set(rowsIn(body, true).map(({ text }) => text))
      const missing = rows.filter(row => getField(row, 'text')?.trim() && !there.has(getField(row, 'text').trim()))
        .map(row => `- [${getField(row, 'done') ? 'x' : ' '}] ${getField(row, 'text').trim()}`)
      // No await between the two changes and the save: an edit can't slip in between
      await this.save([...this.#change(id, { body: [body, ...missing].filter(Boolean).join('\n') }), ...rows.flatMap(row => this.#change(row.id, { gone: true }))])
    }
  }

  // Both devices may have imported the same backup before they were connected. Of notes that are exactly the same, the
  // ones in noteIds go when there is another one.
  async deleteDoubles(noteIds) {
    const [rows, images] = ['item', 'image'].map(kind => Map.groupBy(this.records(kind).sort(compareOrder), record => getField(record, 'note')))
    const looks = note => JSON.stringify([
      ...['type', 'title', 'body'].map(name => getField(note, name) ?? ''),
      ...(rows.get(note.id) ?? []).map(row => ['text', 'done', 'count'].map(name => getField(row, name) ?? null)),
      (images.get(note.id) ?? []).map(image => image.id)
    ])
    const notes = this.records('note').filter(note => !getField(note, 'trashed') && !this.isShared(note.id))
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

  // The own vault and all shared ones go into the same request, so many shared notes don't mean many requests
  async #syncAll() {
    const result = { received: 0, sent: 0, conflicts: 0, unreadable: 0, tooLong: 0, refused: 0, admin: false }
    // Too long to be sent: id -> that version of the record
    const tooLong = new Map()
    const settled = new Set()
    const broken = new Set()
    await this.#forgetLeft()
    let blank = this.#blankNotes()

    for (let round = 0; round < MAX_ROUNDS; round++) {
      const parts = [{ space: '', encryptKey: this.encryptKey }]
      for (const { id, f } of this.#openShares(settled, broken, tooLong).slice(0, MAX_SHARES)) {
        try {
          parts.push({ space: id, ...await deriveKeys(fromBase64Url(f.key[0])) })
        } catch {
          broken.add(id)
          result.unreadable++
        }
      }
      await this.#encryptChanges(parts, tooLong, blank)

      const [own, ...shares] = parts.map(({ space, vault, token, pushed }) => {
        const { epoch, cursor } = this.#stateOf(space)
        return { ...(space ? { vault, token } : {}), epoch, since: cursor, push: pushed.map(({ id, base, data, drop }) => ({ id, base, data, ...(drop ? { drop } : {}) })) }
      })
      const { shares: shared = [], ...mine } = await this.send(shares.length > 0 ? { ...own, shares } : own) ?? {}
      const answers = [mine, ...shared]
      // For example the login page of a hotel
      if (answers.length !== parts.length || !answers.every((answer, i) => isAnswer(answer) || (i > 0 && answer?.refused === true))) {
        throw new Error('Not an answer of the server')
      }

      for (const [i, part] of parts.entries()) {
        const { epoch, changed = [] } = answers[i]
        part.answer = answers[i]
        part.received = []
        part.unreadable = []
        if (epoch !== this.#stateOf(part.space).epoch) {
          continue
        }
        for (const { id, seq, data } of changed) {
          try {
            part.received.push({ seq, record: checkRecord(await decryptRecord(part.encryptKey, id, data), this.clock.time()) })
          } catch {
            result.unreadable++
            part.unreadable.push({ id, seq })
          }
        }
      }

      // No await from here to the save: an edit can't slip in between
      let changed = new Set()
      for (const { space, answer, pushed, received, unreadable } of parts) {
        if (answer.refused) {
          broken.add(space)
          result.refused++
          continue
        }
        if (answer.epoch !== this.#stateOf(space).epoch) {
          this.startOver(answer.epoch, space)
          settled.delete(space)
          changed = null
          continue
        }
        if (!space) {
          this.unsent.push(...this.#unsentIn(received))
        }
        // A version that can't be read can't be merged either. The record here counts as built on it from now on, so a
        // change to it replaces that version on the server, instead of being rejected in every round without end.
        for (const { id, seq } of unreadable) {
          const entry = this.state.entries[id]
          if (entry && (entry.space ?? '') === space && entry.seq < seq) {
            entry.seq = seq
            changed?.add(id)
          }
        }
        for (const { seq, record } of received) {
          const copy = this.#receive(space, record, seq)
          changed?.add(record.id)
          if (copy) {
            changed?.add(copy)
            result.conflicts++
          }
        }
        for (const { id, seq } of answer.accepted) {
          const entry = this.state.entries[id]
          const sent = pushed.find(change => change.id === id).record
          entry.seq = seq
          entry.base = sent.f.body ?? null
          entry.dirty = !sameRecord(entry.record, sent)
          changed?.add(id)
        }
        this.#stateOf(space).cursor = answer.cursor
        result.received += received.length
        result.sent += answer.accepted.length
        answer.more ? settled.delete(space) : settled.add(space)
      }
      for (const id of this.#keepUnsent()) {
        changed?.add(id)
      }
      await this.save(changed && [...changed].filter(id => this.state.entries[id]))

      // Read again: one of them may have been written into during this round
      blank = this.#blankNotes()
      if (settled.has('') && !this.#hasUnsent('', tooLong, blank) && this.#openShares(settled, broken, tooLong).length === 0) {
        // Left on another device, as this sync just told
        await this.#forgetLeft()
        result.tooLong = tooLong.size
        result.admin = mine.admin === true
        return result
      }
    }
    throw new Error('Sync did not settle')
  }

  #stateOf(space) {
    return space ? this.state.shares[space] ??= { epoch: null, cursor: 0 } : this.state
  }

  // blank: see #blankNotes. They are all in the own vault.
  #hasUnsent(space, tooLong, blank) {
    return Object.entries(this.state.entries).some(([id, entry]) =>
      entry.dirty && (entry.space ?? '') === space && tooLong.get(id) !== entry.record && !blank?.has(id))
  }

  // New notes with nothing in them yet. They are not sent and don't count as unsent: one that is closed like that is
  // deleted, and the other devices never need to hear of it. Rows and images are only looked at when there is such a note.
  #blankNotes() {
    const blank = new Set()
    for (const [id, { record, seq, dirty, space }] of Object.entries(this.state.entries)) {
      if (dirty && seq === 0 && !space && record.kind === 'note' && !isGone(record) && !getField(record, 'title') && !getField(record, 'body')) {
        blank.add(id)
      }
    }
    if (blank.size > 0) {
      for (const record of ['item', 'image'].flatMap(kind => this.records(kind))) {
        blank.delete(getField(record, 'note'))
      }
    }
    return blank
  }

  #openShares(settled, broken, tooLong) {
    return Object.values(this.state.entries).filter(entry => this.#isActive(entry)).map(entry => entry.record)
      .filter(({ id }) => !broken.has(id) && (!settled.has(id) || this.#hasUnsent(id, tooLong)))
  }

  // Gives each part its `pushed`. The limits are for the whole request.
  async #encryptChanges(parts, tooLong, blank) {
    let [chars, count] = [0, 0]
    // The `share` records first, so the server gives them lower numbers than the old records of the notes they are about,
    // which are `gone` now. A device that learns of those then knows the share too, see #unsentIn.
    const entries = Object.entries(this.state.entries)
    const isShare = ([, entry]) => entry.record.kind === 'share'
    const inOrder = [...entries.filter(isShare), ...entries.filter(entry => !isShare(entry))]
    for (const part of parts) {
      part.pushed = []
      for (const [id, entry] of inOrder) {
        const { record, seq } = entry
        if (!entry.dirty || (entry.space ?? '') !== part.space || tooLong.get(id) === record || blank.has(id)) {
          continue
        }
        if (count === MAX_PUSH) {
          return void parts.forEach(other => { other.pushed ??= [] })
        }
        const data = await encryptRecord(part.encryptKey, record)
        if (data.length > MAX_RECORD_CHARS) {
          tooLong.set(id, record)
          continue
        }
        tooLong.delete(id)
        if (count > 0 && chars + data.length > MAX_PUSH_CHARS) {
          return void parts.forEach(other => { other.pushed ??= [] })
        }
        // drop: the server can delete the file of this image
        part.pushed.push({ id, base: seq, data, record, drop: record.kind === 'image' && isGone(record) })
        chars += data.length
        count++
      }
    }
  }

  // For another server, or one with a new, empty database: everything here counts as unsent. The base of the texts stays:
  // it still tells which ones were not changed here.
  startOver(epoch, space = '') {
    Object.assign(this.#stateOf(space), { epoch, cursor: 0 })
    this.state.restarted = [...new Set([...this.state.restarted, space])]
    for (const entry of Object.values(this.state.entries)) {
      if ((entry.space ?? '') === space) {
        entry.seq = 0
        entry.dirty = true
      }
    }
  }

  // Sharing gives a note a new id and deletes the old one. What was written into the old one here and not sent yet would
  // go with it. Called before that is received.
  #unsentIn(received) {
    return received.filter(({ record }) => isGone(record)).map(({ record }) => this.state.entries[record.id]).filter(entry => {
      if (!entry || entry.space || entry.record.kind !== 'note' || isGone(entry.record)) {
        return false
      }
      const { body } = entry.record.f
      return (entry.dirty && body && body[1] !== entry.base?.[1]) || this.#contentOf(entry.record.id).some(({ id }) => this.state.entries[id].dirty)
    }).map(({ record }) => ({ note: record, content: this.#contentOf(record.id) }))
  }

  // Keeps it as a note of its own once it is clear that the note was shared. One that was deleted stays deleted.
  // Returns the ids that need saving.
  #keepUnsent() {
    const shared = new Set(Object.values(this.state.entries).filter(entry => this.#isActive(entry)).map(({ record }) => getField(record, 'was')))
    const ids = []
    for (const { note, content } of this.unsent.filter(({ note }) => shared.has(note.id))) {
      const second = secondVersion(note.id, note, this.clock)
      this.#add(second)
      ids.push(second.id)
      for (const record of content) {
        if (!isGone(this.state.entries[record.id].record)) {
          // New here, so the other device has not moved it
          ids.push(...this.#change(record.id, { note: second.id }))
        } else if (record.kind === 'item') {
          const row = withFields({ id: newId(), kind: 'item', f: {} }, { ...valuesOf(record), note: second.id }, this.clock)
          this.#add(row)
          ids.push(row.id)
        }
      }
    }
    this.unsent = this.unsent.filter(({ note }) => !shared.has(note.id))
    return ids
  }

  // Returns the id of the second note when a text had to be kept twice
  #receive(space, remote, seq) {
    const entry = this.state.entries[remote.id]
    // Someone in a shared note can't reach the others
    if (entry && (entry.space ?? '') !== space) {
      return null
    }
    this.clock.observe(remote)
    if (!entry) {
      this.state.entries[remote.id] = { record: remote, seq, dirty: false, base: remote.f.body ?? null, ...(space ? { space } : {}) }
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
        const [kept, second] = keepBoth(merged, merged.f.body[1] === mine[1] ? remote : entry.record, this.clock)
        merged = kept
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
