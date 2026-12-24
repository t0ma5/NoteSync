// The server's side of a sync, on any SQLite that offers exec(query, ...values).toArray(). It never sees anything readable.
const PAGE_RECORDS = 500
const PAGE_CHARS = 4_000_000

export function createTables(sql) {
  sql.exec('CREATE TABLE IF NOT EXISTS records (id TEXT PRIMARY KEY, seq INTEGER NOT NULL, data TEXT NOT NULL)')
  sql.exec('CREATE UNIQUE INDEX IF NOT EXISTS records_seq ON records (seq)')
  sql.exec('CREATE TABLE IF NOT EXISTS vault (id INTEGER PRIMARY KEY CHECK (id = 1), epoch TEXT NOT NULL, seq INTEGER NOT NULL)')
  sql.exec('INSERT OR IGNORE INTO vault (id, epoch, seq) VALUES (1, ?, 0)', crypto.randomUUID())
}

// A vault is either a person's own or a shared one, from its first use on. So nobody can open the vault of a person as a
// shared note. The first one who uses a shared vault sets its token.
export const OWN = 'own'
export function isAllowed(sql, access) {
  sql.exec('CREATE TABLE IF NOT EXISTS access (id INTEGER PRIMARY KEY CHECK (id = 1), token_hash TEXT NOT NULL)')
  sql.exec('INSERT OR IGNORE INTO access (id, token_hash) VALUES (1, ?)', access)
  return sql.exec('SELECT token_hash FROM access').toArray()[0].token_hash === access
}

// The people an admin added: vault id and hash of the token
export function readPeople(sql) {
  sql.exec('CREATE TABLE IF NOT EXISTS people (vault TEXT PRIMARY KEY, token_hash TEXT NOT NULL)')
  return sql.exec('SELECT vault, token_hash FROM people').toArray().map(({ vault, token_hash }) => [vault, token_hash])
}

export function changePeople(sql, { add, remove }) {
  readPeople(sql)
  for (const { vault, tokenHash } of add) {
    sql.exec('INSERT OR REPLACE INTO people (vault, token_hash) VALUES (?, ?)', vault, tokenHash)
  }
  for (const vault of remove) {
    sql.exec('DELETE FROM people WHERE vault = ?', vault)
  }
}

// Images. They are written once and never changed.

function createImages(sql) {
  sql.exec('CREATE TABLE IF NOT EXISTS images (id TEXT PRIMARY KEY, data BLOB NOT NULL)')
}

export function saveImage(sql, id, data) {
  createImages(sql)
  sql.exec('INSERT OR REPLACE INTO images (id, data) VALUES (?, ?)', id, data)
}

export function readImage(sql, id) {
  createImages(sql)
  return sql.exec('SELECT data FROM images WHERE id = ?', id).toArray()[0]?.data ?? null
}

// Runs without a pause, so two devices can never mix. The changes are read before the push is stored: they then hold
// only what others wrote, and the numbers of the push follow directly after them.
export function syncRecords(sql, { epoch, since, push }) {
  const vault = sql.exec('SELECT epoch, seq FROM vault').toArray()[0]
  if (epoch !== vault.epoch) {
    return { epoch: vault.epoch, cursor: 0, more: false, accepted: [], rejected: [], changed: [] }
  }

  const changed = []
  let more = false
  let chars = 0
  // Sizes first, so a big page isn't loaded only to be thrown away
  const sizes = sql.exec('SELECT seq, length(data) AS size FROM records WHERE seq > ? ORDER BY seq LIMIT ?', since, PAGE_RECORDS + 1).toArray()
  let last = since
  for (const [index, { seq, size }] of sizes.entries()) {
    if (index === PAGE_RECORDS || (index > 0 && chars + size > PAGE_CHARS)) {
      more = true
      break
    }
    chars += size
    last = seq
  }
  if (last > since) {
    changed.push(...sql.exec('SELECT id, seq, data FROM records WHERE seq > ? AND seq <= ? ORDER BY seq', since, last).toArray())
  }

  const accepted = []
  const rejected = []
  let seq = vault.seq
  for (const { id, base, data, drop } of push) {
    const current = sql.exec('SELECT seq FROM records WHERE id = ?', id).toArray()[0]?.seq ?? 0
    if (current !== base) {
      rejected.push(id)
      continue
    }
    seq++
    sql.exec('INSERT INTO records (id, seq, data) VALUES (?, ?, ?) ON CONFLICT (id) DO UPDATE SET seq = excluded.seq, data = excluded.data', id, seq, data)
    accepted.push({ id, seq })
    if (drop) {
      createImages(sql)
      sql.exec('DELETE FROM images WHERE id = ?', id)
    }
  }
  if (seq !== vault.seq) {
    sql.exec('UPDATE vault SET seq = ?', seq)
  }

  return { epoch: vault.epoch, cursor: more ? last : seq, more, accepted, rejected, changed }
}
