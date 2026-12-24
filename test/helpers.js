// A server and devices in memory: the real request checks and the real queries, on Node's own SQLite
import { DatabaseSync } from 'node:sqlite'
import { deriveKeys, newVaultKey, sha256, toHex } from '../extension/shared/crypto.js'
import { Engine, emptyState } from '../extension/shared/engine.js'
import { Clock, getField, newDeviceId } from '../extension/shared/records.js'
import { handleRequest } from '../worker/src/handler.js'
import { changePeople, createTables, isAllowed, readImage, readPeople, saveImage, syncRecords } from '../worker/src/store.js'

export function memorySql() {
  const db = new DatabaseSync(':memory:')
  return {
    exec(query, ...values) {
      const rows = db.prepare(query).all(...values.map(value => value instanceof ArrayBuffer ? new Uint8Array(value) : value))
      return { toArray: () => rows }
    }
  }
}

// One server. person() adds someone with their own vault; the server itself stands for the admin.
export async function makeServer(vaultKey = newVaultKey()) {
  const keys = await deriveKeys(vaultKey)
  const hash = async ({ token }) => toHex(await sha256(new TextEncoder().encode(token)))
  const list = memorySql()
  const server = {
    keys,
    env: { ADMINS: JSON.stringify({ [keys.vault]: await hash(keys) }) },
    databases: new Map(),
    requests: 0,
    online: true,
    loseAnswers: 0,
    forgetPeople() {
      list.exec('DELETE FROM people')
    },
    reset() {
      this.databases.clear()
    },
    get sql() {
      return this.database(keys.vault)
    },
    database(vault) {
      if (!this.databases.has(vault)) {
        this.databases.set(vault, memorySql())
        createTables(this.databases.get(vault))
      }
      return this.databases.get(vault)
    },
    async person() {
      const theirs = await deriveKeys(newVaultKey())
      changePeople(list, { add: [{ vault: theirs.vault, tokenHash: await hash(theirs) }], remove: [] })
      return { keys: theirs, send: (body, who) => this.send(body, who ?? theirs) }
    },
    fetch(path, init) {
      return handleRequest(new Request(`https://sync.test${path}`, init), this.env, {
        sync: async (vault, access, body) => {
          const sql = this.database(vault)
          return isAllowed(sql, access) ? syncRecords(sql, body) : null
        },
        image: async (vault, access, id, data) => {
          const sql = this.database(vault)
          return isAllowed(sql, access) ? { data: data ? saveImage(sql, id, data) : readImage(sql, id) } : null
        },
        find: async vault => new Map(readPeople(list)).get(vault),
        change: async change => changePeople(list, change)
      })
    },
    // request() for syncWithImages
    image: (who = keys) => async (method, id, share, bytes) => {
      const headers = { Authorization: `Bearer ${who.token}`, ...(share ? { Share: `${share.vault}.${share.token}` } : {}) }
      const response = await server.fetch(`/v1/${who.vault}/image/${id}`, { method, headers, body: bytes })
      return { status: response.status, bytes: new Uint8Array(await response.arrayBuffer()) }
    },
    async send(body, who = keys) {
      if (!this.online) {
        throw new Error('offline')
      }
      this.requests++
      const response = await this.fetch(`/v1/${who.vault}/sync`, {
        method: 'POST',
        headers: { Authorization: `Bearer ${who.token}` },
        body: JSON.stringify(body)
      })
      if (response.status !== 200) {
        throw new Error(`status ${response.status}`)
      }
      if (this.loseAnswers > 0) {
        this.loseAnswers--
        throw new Error('connection lost')
      }
      return response.json()
    }
  }
  server.reset()
  return server
}

export function makeDevice(server, { time } = {}) {
  const engine = new Engine({
    state: emptyState(),
    clock: new Clock(newDeviceId(), '', time),
    encryptKey: server.keys.encryptKey,
    send: body => server.send(body)
  })
  engine.images = makeFiles()
  return engine
}

// Files of images, like in storage.js
export function makeFiles() {
  const [stored, unsent] = [new Map(), new Set()]
  return {
    stored,
    ids: async () => [...stored.keys()],
    unsent: async () => [...unsent],
    read: async id => stored.get(id),
    save: async (id, bytes, sent = false) => { stored.set(id, bytes); sent || unsent.add(id) },
    markSent: async id => { unsent.delete(id) },
    markUnsent: async id => { unsent.add(id) },
    remove: async id => { stored.delete(id); unsent.delete(id) }
  }
}

// What the user would see, without stamps
export function contents(device) {
  return Object.values(device.state.entries)
    .map(({ record }) => [record.id, record.kind, Object.fromEntries(Object.keys(record.f).sort().map(name => [name, getField(record, name)]))])
    .sort((a, b) => (a[0] < b[0] ? -1 : 1))
}
