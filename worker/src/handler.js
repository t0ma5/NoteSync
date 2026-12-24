// Checks a request before anything is stored. The people who may sync are set at deploy time, as { vault id: hash of its
// token }, so strangers can't create anything, and a wrong request never wakes a Durable Object. Shared notes have vaults
// of their own. Those come inside the request of a known person, who may also start new ones.
import { sha256, toHex } from '../../extension/shared/crypto.js'

const MAX_BODY_BYTES = 8_000_000
const MAX_RECORD_CHARS = 1_500_000
const MAX_PUSH = 200
const MAX_SHARES = 40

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

async function readBody(request) {
  if (Number(request.headers.get('Content-Length')) > MAX_BODY_BYTES) {
    return null
  }
  const chunks = []
  let size = 0
  for await (const chunk of request.body ?? []) {
    size += chunk.length
    if (size > MAX_BODY_BYTES) {
      return null
    }
    chunks.push(chunk)
  }
  return new Blob(chunks).text()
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

function readPeople(env) {
  try {
    return new Map(Object.entries(JSON.parse(env.VAULTS)))
  } catch {
    return new Map()
  }
}

// sync(vault, tokenHash, body): tokenHash is null for a person's own vault, which is checked here already. For a shared
// one it resolves to null when the token is wrong.
export async function handleRequest(request, env, sync) {
  const people = readPeople(env)
  if (people.size === 0) {
    return answer(503)
  }
  const vault = new URL(request.url).pathname.match(/^\/v1\/([0-9a-f]{32})\/sync$/)?.[1]
  if (!people.has(vault)) {
    return answer(404)
  }
  if (request.method !== 'POST') {
    return answer(405)
  }
  const token = request.headers.get('Authorization')?.match(/^Bearer ([0-9a-f]{64})$/)?.[1]
  if (!token || !sameText(await hashOf(token), people.get(vault))) {
    return answer(401)
  }

  const text = await readBody(request)
  if (text === null) {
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
    sync(vault, null, own),
    ...shares.map(async ({ vault: shared, token: key, ...part }) =>
      (people.has(shared) ? null : await sync(shared, await hashOf(key), part)) ?? { refused: true })
  ])
  return answer(200, { ...mine, shares: others })
}
