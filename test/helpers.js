// A server and devices in memory: the real request checks and the real queries, on Node's own SQLite
import { DatabaseSync } from 'node:sqlite'
import { deriveKeys, newVaultKey, sha256, toHex } from '../extension/shared/crypto.js'
import { Engine, emptyState } from '../extension/shared/engine.js'
import { Clock, getField, newDeviceId } from '../extension/shared/records.js'
import { handleRequest } from '../worker/src/handler.js'
import { createTables, isAllowed, syncRecords } from '../worker/src/store.js'

export function memorySql() {
  const db = new DatabaseSync(':memory:')
  return {
    exec(query, ...values) {
      const rows = db.prepare(query).all(...values)
      return { toArray: () => rows }
    }
  }
}

// One server. person() adds someone with their own vault; the server itself stands for the first one.
export async function makeServer(vaultKey = newVaultKey()) {
  const keys = await deriveKeys(vaultKey)
  const people = {}
  const allow = async ({ vault, token }) => { people[vault] = toHex(await sha256(new TextEncoder().encode(token))) }
  await allow(keys)
  const server = {
    keys,
    get env() {
      return { VAULTS: JSON.stringify(people) }
    },
    databases: new Map(),
    requests: 0,
    online: true,
    loseAnswers: 0,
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
      await allow(theirs)
      return { keys: theirs, send: (body, who) => this.send(body, who ?? theirs) }
    },
    fetch(path, init) {
      return handleRequest(new Request(`https://sync.test${path}`, init), this.env, async (vault, tokenHash, body) => {
        const sql = this.database(vault)
        return tokenHash === null || isAllowed(sql, tokenHash) ? syncRecords(sql, body) : null
      })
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
  return new Engine({
    state: emptyState(),
    clock: new Clock(newDeviceId(), '', time),
    encryptKey: server.keys.encryptKey,
    send: body => server.send(body)
  })
}

// What the user would see, without stamps
export function contents(device) {
  return Object.values(device.state.entries)
    .map(({ record }) => [record.id, record.kind, Object.fromEntries(Object.keys(record.f).sort().map(name => [name, getField(record, name)]))])
    .sort((a, b) => (a[0] < b[0] ? -1 : 1))
}
