import { DurableObject } from 'cloudflare:workers'
import { handleRequest } from './handler.js'
import { createTables, syncRecords } from './store.js'

// Holds the encrypted records of the one vault in its own SQLite database
export class Vault extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env)
    createTables(ctx.storage.sql)
  }

  sync(body) {
    return this.ctx.storage.transactionSync(() => syncRecords(this.ctx.storage.sql, body))
  }
}

export default {
  fetch(request, env) {
    return handleRequest(request, env, body => env.VAULT.getByName(env.VAULT_ID).sync(body))
  }
}
