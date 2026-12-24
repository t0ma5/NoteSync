// A server and devices in memory: the real request checks and the real queries, on Node's own SQLite
import { DatabaseSync } from 'node:sqlite'
import { deriveKeys, newVaultKey, sha256, toHex } from '../extension/shared/crypto.js'
import { Engine, emptyState } from '../extension/shared/engine.js'
import { Clock, getField, newDeviceId } from '../extension/shared/records.js'
import { handleRequest } from '../worker/src/handler.js'
import { createTables, syncRecords } from '../worker/src/store.js'

export function memorySql() {
  const db = new DatabaseSync(':memory:')
  return {
    exec(query, ...values) {
      const rows = db.prepare(query).all(...values)
      return { toArray: () => rows }
    }
  }
}

export async function makeServer(vaultKey = newVaultKey()) {
  const keys = await deriveKeys(vaultKey)
  const server = {
    keys,
    env: { VAULT_ID: keys.vault, TOKEN_HASH: toHex(await sha256(new TextEncoder().encode(keys.token))) },
    requests: 0,
    online: true,
    loseAnswers: 0,
    reset() {
      this.sql = memorySql()
      createTables(this.sql)
    },
    fetch(path, init) {
      return handleRequest(new Request(`https://sync.test${path}`, init), this.env, body => syncRecords(this.sql, body))
    },
    async send(body) {
      if (!this.online) {
        throw new Error('offline')
      }
      this.requests++
      const response = await this.fetch(`/v1/${keys.vault}/sync`, {
        method: 'POST',
        headers: { Authorization: `Bearer ${keys.token}` },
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
