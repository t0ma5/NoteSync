// Keeps the records in IndexedDB. Used by every open window and by the background script. Windows only write records;
// what belongs to the sync (seq, base, dirty = false, the cursor) is written by the background script alone.
import { Engine, mergeCopies } from '../shared/engine.js'
import { Clock, newDeviceId, sameRecord } from '../shared/records.js'
import { keepVersion, readContents, sameWords } from '../shared/versions.js'

const done = request => new Promise((resolve, reject) => {
  request.onsuccess = () => resolve(request.result)
  request.onerror = () => reject(request.error)
})

const finished = transaction => new Promise((resolve, reject) => {
  transaction.oncomplete = () => resolve()
  transaction.onabort = () => reject(transaction.error)
})

let database
function openDatabase() {
  database ??= new Promise((resolve, reject) => {
    const request = indexedDB.open('tomato-notes', 1)
    request.onupgradeneeded = () => {
      request.result.createObjectStore('entries')
      request.result.createObjectStore('meta')
    }
    request.onsuccess = () => resolve(request.result)
    request.onerror = () => reject(request.error)
  })
  return database
}

export async function getMeta(name) {
  return done((await openDatabase()).transaction('meta').objectStore('meta').get(name))
}

// undefined removes it
export async function setMeta(name, value) {
  const transaction = (await openDatabase()).transaction('meta', 'readwrite')
  const store = transaction.objectStore('meta')
  value === undefined ? store.delete(name) : store.put(value, name)
  await finished(transaction)
}

async function deviceId(db) {
  const transaction = db.transaction('meta', 'readwrite')
  const store = transaction.objectStore('meta')
  let device = await done(store.get('device'))
  if (!device) {
    device = newDeviceId()
    store.put(device, 'device')
  }
  await finished(transaction)
  return device
}

// onChange runs after something was changed elsewhere and read here. isBackground: this is the one that syncs.
export async function openNotes(onChange, { isBackground = false } = {}) {
  const db = await openDatabase()
  const channel = new BroadcastChannel('tomato-notes')
  const engine = new Engine({ clock: new Clock(await deviceId(db)), encryptKey: null, send: null, save })
  engine.channel = channel
  // The body of each note as it was last read from or written to the database here
  const seen = new Map()
  // The words of all notes after the last save or load here
  let contents = new Map()

  // Merges with what is stored, in one step, so a window with an older copy can't undo what was saved elsewhere
  async function save(ids, removed = []) {
    if (!isBackground) {
      // Before anything else: the toolbar window can be gone a moment later. The background script waits a little.
      tellBackground('changed')
    }
    const before = contents
    contents = readContents(engine)
    const transaction = db.transaction(['entries', 'meta'], 'readwrite')
    const store = transaction.objectStore('entries')
    keepVersions(transaction.objectStore('meta'), before, contents)
    const put = (id, entry) => {
      engine.state.entries[id] = entry
      seen.set(id, entry.record.f.body)
      store.put(entry, id)
    }
    for (const id of ids ?? Object.keys(engine.state.entries)) {
      const request = store.get(id)
      request.onsuccess = () => {
        const mine = engine.state.entries[id]
        const stored = request.result
        if (!stored) {
          put(id, mine)
          return
        }
        const { record, copy } = mergeCopies(mine.record, stored.record, seen.get(id), engine.clock)
        const owner = isBackground ? mine : stored
        put(id, { ...owner, record, dirty: owner.dirty || !sameRecord(record, owner.record) })
        if (copy) {
          put(copy.id, { record: copy, seq: 0, dirty: true, base: null })
        }
      }
    }
    for (const id of removed) {
      store.delete(id)
      seen.delete(id)
    }
    if (isBackground) {
      const { epoch, cursor, shares } = engine.state
      transaction.objectStore('meta').put({ epoch, cursor, shares }, 'sync')
    }
    await finished(transaction)
    channel.postMessage('changed')
  }

  function keepVersions(meta, before, after) {
    for (const [id, old] of before) {
      const now = after.get(id)
      const key = `versions-${id}`
      if (!now) {
        meta.delete(key)
      } else if (!sameWords(old, now)) {
        const request = meta.get(key)
        request.onsuccess = () => meta.put(keepVersion(request.result, old, now, Date.now()), key)
      }
    }
  }

  async function load() {
    const transaction = db.transaction(['entries', 'meta'])
    const [ids, entries, sync] = await Promise.all([
      done(transaction.objectStore('entries').getAllKeys()),
      done(transaction.objectStore('entries').getAll()),
      done(transaction.objectStore('meta').get('sync'))
    ])
    Object.assign(engine.state, { epoch: null, cursor: 0, shares: {} }, sync)
    entries.forEach((stored, i) => {
      const id = ids[i]
      const mine = engine.state.entries[id]
      engine.clock.observe(stored.record)
      if (mine && mine.record.f.body?.[1] !== seen.get(id)?.[1]) {
        // Typed here, and its save is still on the way: that one merges
        return
      }
      const record = mine ? mergeCopies(mine.record, stored.record, seen.get(id), engine.clock).record : stored.record
      engine.state.entries[id] = { ...stored, record }
      seen.set(id, stored.record.f.body)
    })
    contents = readContents(engine)
  }

  engine.load = load
  await load()
  if (isBackground) {
    return engine
  }

  const reload = async () => {
    await load()
    onChange()
  }
  channel.addEventListener('message', event => event.data === 'changed' && reload())
  // A window in the background can be frozen and miss messages
  document.addEventListener('visibilitychange', () => document.visibilityState === 'visible' && reload())
  return engine
}

// Resolves to its answer, or undefined when the page is only shown for testing, outside of the extension
export const tellBackground = message => globalThis.chrome?.runtime?.id
  ? chrome.runtime.sendMessage(message)
  : Promise.resolve()
