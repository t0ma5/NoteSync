// Checks a request before anything is stored. Only one vault exists: its id and the hash of its token are set at deploy
// time, so strangers can't create one, and a wrong request never wakes the Durable Object.
import { sha256, toHex } from '../../extension/shared/crypto.js'

const MAX_BODY_BYTES = 8_000_000
const MAX_RECORD_CHARS = 1_500_000
const MAX_PUSH = 200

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

function isSyncRequest(body) {
  return body !== null && typeof body === 'object' &&
    (body.epoch === null || typeof body.epoch === 'string') &&
    isNumber(body.since) &&
    Array.isArray(body.push) && body.push.length <= MAX_PUSH &&
    body.push.every(change => change !== null && typeof change === 'object' &&
      typeof change.id === 'string' && /^[0-9a-z]{20}$/.test(change.id) && isNumber(change.base) && typeof change.data === 'string') &&
    new Set(body.push.map(change => change.id)).size === body.push.length
}

export async function handleRequest(request, env, sync) {
  if (!env.VAULT_ID || !env.TOKEN_HASH) {
    return answer(503)
  }
  if (new URL(request.url).pathname !== `/v1/${env.VAULT_ID}/sync`) {
    return answer(404)
  }
  if (request.method !== 'POST') {
    return answer(405)
  }
  const token = request.headers.get('Authorization')?.match(/^Bearer ([0-9a-f]{64})$/)?.[1]
  if (!token || !sameText(toHex(await sha256(new TextEncoder().encode(token))), env.TOKEN_HASH)) {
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
  if (!isSyncRequest(body)) {
    return answer(400)
  }
  if (body.push.some(change => change.data.length > MAX_RECORD_CHARS)) {
    return answer(413)
  }
  return answer(200, await sync(body))
}
