// Checks a request before anything is stored. The admin is set at deploy time (ADMINS, as { vault id: hash of its token }),
// so nobody can become one by changing an app. Only an admin adds and removes other people. Strangers can't create
// anything. Shared notes have vaults of their own. Those come inside the request of a known person, who may also start
// new ones.
import { sha256, toHex } from '../../extension/shared/crypto.js'
import { OWN } from './store.js'

const MAX_BODY_BYTES = 8_000_000
const MAX_RECORD_CHARS = 1_500_000
const MAX_PUSH = 200
const MAX_SHARES = 40
const MAX_PEOPLE_CHANGE = 50
// A row can't be longer than 2 MB
const MAX_IMAGE_BYTES = 1_900_000

const answer = (status, body) => new Response(body === undefined ? null : JSON.stringify(body), {
  status,
  headers: { 'Content-Type': 'application/json', 'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff' }
})

// Takes the same time wherever the first difference is
function sameText(a, b) {
  if (a.length !== b.length) {
    return false
  }
  let difference = 0
  for (let i = 0; i < a.length; i++) {
    difference |= a.charCodeAt(i) ^ b.charCodeAt(i)
  }
  return difference === 0
}

async function readBody(request, max) {
  if (Number(request.headers.get('Content-Length')) > max) {
    return null
  }
  const chunks = []
  let size = 0
  for await (const chunk of request.body ?? []) {
    size += chunk.length
    if (size > max) {
      return null
    }
    chunks.push(chunk)
  }
  return new Blob(chunks)
}

const isNumber = value => Number.isSafeInteger(value) && value >= 0

const isPart = part => part !== null && typeof part === 'object' &&
  (part.epoch === null || typeof part.epoch === 'string') &&
  isNumber(part.since) &&
  Array.isArray(part.push) &&
  part.push.every(change => change !== null && typeof change === 'object' &&
    typeof change.id === 'string' && /^[0-9a-z]{20}$/.test(change.id) && isNumber(change.base) && typeof change.data === 'string') &&
  new Set(part.push.map(change => change.id)).size === part.push.length

const isShare = share => isPart(share) &&
  typeof share.vault === 'string' && /^[0-9a-f]{32}$/.test(share.vault) &&
  typeof share.token === 'string' && /^[0-9a-f]{64}$/.test(share.token)

const isSyncRequest = ({ shares, ...own }) => isPart(own) &&
  Array.isArray(shares) && shares.length <= MAX_SHARES && shares.every(isShare) &&
  new Set(shares.map(share => share.vault)).size === shares.length

const hashOf = async token => toHex(await sha256(new TextEncoder().encode(token)))

function readAdmins(env) {
  try {
    return new Map(Object.entries(JSON.parse(env.ADMINS)))
  } catch {
    return new Map()
  }
}

const isVault = vault => typeof vault === 'string' && /^[0-9a-f]{32}$/.test(vault)
const isPeopleChange = change => change !== null && typeof change === 'object' &&
  Array.isArray(change.add) && Array.isArray(change.remove) && change.add.length + change.remove.length <= MAX_PEOPLE_CHANGE &&
  change.add.every(person => isVault(person?.vault) && typeof person.tokenHash === 'string' && /^[0-9a-f]{64}$/.test(person.tokenHash)) &&
  change.remove.every(isVault)

// PUT and GET of the file of one image, in the own vault or, with the header `Share: <vault>.<token>`, in that of a shared note
async function handleImage(request, store, admins, vault, id) {
  const header = request.headers.get('Share')
  const share = header?.match(/^([0-9a-f]{32})\.([0-9a-f]{64})$/)
  if (header !== null && !share) {
    return answer(400)
  }
  if (share && admins.has(share[1])) {
    return answer(403)
  }
  let data = null
  if (request.method === 'PUT') {
    const body = await readBody(request, MAX_IMAGE_BYTES)
    if (!body || body.size === 0) {
      return answer(body ? 400 : 413)
    }
    data = await body.arrayBuffer()
  }
  const result = share ? await store.image(share[1], await hashOf(share[2]), id, data) : await store.image(vault, OWN, id, data)
  if (!result) {
    return answer(403)
  }
  if (data) {
    return answer(200, {})
  }
  return result.data
    ? new Response(result.data, { headers: { 'Content-Type': 'application/octet-stream', 'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff' } })
    : answer(404)
}

// store: find(vault) resolves to the hash of a person's token or undefined, change({ add, remove }) changes who is known,
// sync(vault, access, body) syncs, and image(vault, access, id, data) stores or, with null, reads an image.
// access is OWN for a person's own vault, which is checked here already, and the hash of the token for a shared one.
// The last two resolve to null when that is not the right one.
export async function handleRequest(request, env, store) {
  const admins = readAdmins(env)
  if (admins.size === 0) {
    return answer(503)
  }
  const [, vault, image] = new URL(request.url).pathname.match(/^\/v1\/([0-9a-f]{32})\/(?:sync|image\/([0-9a-z]{20}))$/) ?? []
  if (!vault) {
    return answer(404)
  }
  if (!(image ? ['GET', 'PUT'] : ['POST']).includes(request.method)) {
    return answer(405)
  }
  const token = request.headers.get('Authorization')?.match(/^Bearer ([0-9a-f]{64})$/)?.[1]
  if (!token) {
    return answer(401)
  }
  const isAdmin = admins.has(vault)
  const expected = isAdmin ? admins.get(vault) : await store.find(vault)
  if (!expected) {
    return answer(404)
  }
  if (!sameText(await hashOf(token), expected)) {
    return answer(401)
  }

  if (image) {
    return handleImage(request, store, admins, vault, image)
  }
  const text = await (await readBody(request, MAX_BODY_BYTES))?.text()
  if (text === undefined) {
    return answer(413)
  }
  let body
  try {
    body = JSON.parse(text)
  } catch {
    return answer(400)
  }
  if (body === null || typeof body !== 'object') {
    return answer(400)
  }
  if ('people' in body) {
    if (!isAdmin) {
      return answer(403)
    }
    // An admin is never in the list, so they can't lock themselves out
    if (!isPeopleChange(body.people) || body.people.add.some(person => admins.has(person.vault))) {
      return answer(400)
    }
    await store.change(body.people)
    return answer(200, { people: true })
  }
  const { shares = [], ...own } = body
  if (!isSyncRequest({ ...own, shares })) {
    return answer(400)
  }
  const pushed = [own, ...shares].flatMap(part => part.push)
  if (pushed.length > MAX_PUSH) {
    return answer(400)
  }
  if (pushed.some(change => change.data.length > MAX_RECORD_CHARS)) {
    return answer(413)
  }
  const [mine, ...others] = await Promise.all([
    store.sync(vault, OWN, own),
    ...shares.map(async ({ vault: shared, token: key, ...part }) =>
      (admins.has(shared) ? null : await store.sync(shared, await hashOf(key), part)) ?? { refused: true })
  ])
  // Someone used the id of this vault for a shared note before it was theirs
  if (!mine) {
    return answer(403)
  }
  return answer(200, { ...mine, shares: others, ...(isAdmin ? { admin: true } : {}) })
}
