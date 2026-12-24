import { DurableObject } from 'cloudflare:workers'
import { handleRequest } from './handler.js'
import { changePeople, createTables, isAllowed, readImage, readPeople, saveImage, syncRecords } from './store.js'

// Not the id of a vault, those are 32 hex digits
const LIST = 'people'
// How long a removed person can still get in, and how soon after the last look an unknown one is looked up again
const KEEP_MS = 60_000
const LOOK_AGAIN_MS = 3000

// One for each person and one for each shared note, with its encrypted records in a SQLite database of its own. One more
// holds the list of people.
export class Vault extends DurableObject {
  sync(access, body) {
    const { sql } = this.ctx.storage
    return this.ctx.storage.transactionSync(() => {
      createTables(sql)
      return isAllowed(sql, access) ? syncRecords(sql, body) : null
    })
  }

  // data: null to read it. Resolves to { data }, or null when the token is wrong.
  image(access, id, data) {
    const { sql } = this.ctx.storage
    return this.ctx.storage.transactionSync(() => {
      if (!isAllowed(sql, access)) {
        return null
      }
      return { data: data ? saveImage(sql, id, data) ?? data.byteLength : readImage(sql, id) }
    })
  }

  people() {
    return readPeople(this.ctx.storage.sql)
  }

  changePeople(change) {
    this.ctx.storage.transactionSync(() => changePeople(this.ctx.storage.sql, change))
  }
}

// Kept in memory, so most requests need no second object, and strangers can't wake one with every request
let known = { time: 0, people: new Map() }

const makeStore = ({ VAULT }) => ({
  sync: (vault, access, body) => VAULT.getByName(vault).sync(access, body),
  image: (vault, access, id, data) => VAULT.getByName(vault).image(access, id, data),
  async find(vault) {
    const age = Date.now() - known.time
    if (age > KEEP_MS || (age > LOOK_AGAIN_MS && !known.people.has(vault))) {
      known = { time: Date.now(), people: new Map(await VAULT.getByName(LIST).people()) }
    }
    return known.people.get(vault)
  },
  async change(change) {
    await VAULT.getByName(LIST).changePeople(change)
    known.time = 0
  }
})

export default {
  fetch: (request, env) => handleRequest(request, env, makeStore(env))
}
