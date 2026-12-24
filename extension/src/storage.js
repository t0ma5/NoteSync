// Keeps the records in IndexedDB and tells the other open tabs about changes
import { Engine, mergeEntries } from '../shared/engine.js'
import { Clock, newDeviceId } from '../shared/records.js'

const done = request => new Promise((resolve, reject) => {
  request.onsuccess = () => resolve(request.result)
  request.onerror = () => reject(request.error)
})

const finished = transaction => new Promise((resolve, reject) => {
  transaction.oncomplete = () => resolve()
  transaction.onabort = () => reject(transaction.error)
})

function openDatabase() {
  const request = indexedDB.open('tomato-notes', 1)
  request.onupgradeneeded = () => {
    request.result.createObjectStore('entries')
    request.result.createObjectStore('meta')
  }
  return done(request)
}

// onChange runs when another tab changed something, after this tab's copy was updated
export async function openNotes(onChange) {
  const db = await openDatabase()
  const channel = new BroadcastChannel('tomato-notes')

  const setup = db.transaction('meta', 'readwrite')
  let device = await done(setup.objectStore('meta').get('device'))
  if (!device) {
    device = newDeviceId()
    setup.objectStore('meta').put(device, 'device')
  }
  await finished(setup)

  const engine = new Engine({ clock: new Clock(device), encryptKey: null, send: null, save })

  // Merges with what is stored, in one step, so a tab with an older copy can't undo what another one saved
  async function save(ids) {
    const transaction = db.transaction(['entries', 'meta'], 'readwrite')
    const store = transaction.objectStore('entries')
    for (const id of ids ?? Object.keys(engine.state.entries)) {
      const request = store.get(id)
      request.onsuccess = () => {
        const mine = engine.state.entries[id]
        const stored = request.result
        if (stored) {
          const merged = mergeEntries(mine, stored)
          engine.state.entries[id] = ids === null ? { ...mine, record: merged.record } : merged
        }
        store.put(engine.state.entries[id], id)
      }
    }
    transaction.objectStore('meta').put({ epoch: engine.state.epoch, cursor: engine.state.cursor }, 'sync')
    await finished(transaction)
    channel.postMessage('changed')
  }

  async function load() {
    const transaction = db.transaction(['entries', 'meta'])
    const [ids, entries, sync] = await Promise.all([
      done(transaction.objectStore('entries').getAllKeys()),
      done(transaction.objectStore('entries').getAll()),
      done(transaction.objectStore('meta').get('sync'))
    ])
    Object.assign(engine.state, sync)
    entries.forEach((stored, i) => {
      const mine = engine.state.entries[ids[i]]
      engine.state.entries[ids[i]] = mine ? mergeEntries(mine, stored) : stored
      engine.clock.observe(stored.record)
    })
  }

  await load()

  const reload = async () => {
    await load()
    onChange()
  }
  channel.onmessage = reload
  // A tab in the background can be frozen and miss messages
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'visible') {
      reload()
    }
  })
  return engine
}
