import { DurableObject } from 'cloudflare:workers'
import { handleRequest } from './handler.js'
import { createTables, isAllowed, syncRecords } from './store.js'

// One for each person and one for each shared note, with its encrypted records in a SQLite database of its own
export class Vault extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env)
    createTables(ctx.storage.sql)
  }

  // tokenHash: null when it was checked already
  sync(tokenHash, body) {
    const { sql } = this.ctx.storage
    return this.ctx.storage.transactionSync(() => tokenHash === null || isAllowed(sql, tokenHash) ? syncRecords(sql, body) : null)
  }
}

export default {
  fetch(request, env) {
    return handleRequest(request, env, (vault, tokenHash, body) => env.VAULT.getByName(vault).sync(tokenHash, body))
  }
}
