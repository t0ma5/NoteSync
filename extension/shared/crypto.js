// Keys, encryption and the pairing code. See docs/FORMAT.md. Uses only WebCrypto, so it runs in Chrome, Workers and Node.
const encoder = new TextEncoder()
const decoder = new TextDecoder('utf-8', { fatal: true })
const SALT = encoder.encode('notesync/v1')
const IV_BYTES = 12

export function toBase64(bytes) {
  let binary = ''
  for (let i = 0; i < bytes.length; i += 0x8000) {
    binary += String.fromCharCode(...bytes.subarray(i, i + 0x8000))
  }
  return btoa(binary)
}

export function fromBase64(text) {
  return Uint8Array.from(atob(text), c => c.charCodeAt(0))
}

export const toBase64Url = bytes => toBase64(bytes).replaceAll('+', '-').replaceAll('/', '_').replaceAll('=', '')
export const fromBase64Url = text => fromBase64(text.replaceAll('-', '+').replaceAll('_', '/'))

export function toHex(bytes) {
  return Array.from(bytes, b => b.toString(16).padStart(2, '0')).join('')
}

export async function sha256(bytes) {
  return new Uint8Array(await crypto.subtle.digest('SHA-256', bytes))
}

export const newVaultKey = () => crypto.getRandomValues(new Uint8Array(32))

export async function deriveKeys(vaultKey) {
  if (vaultKey.length !== 32) {
    throw new Error('The vault key must have 32 bytes')
  }
  const master = await crypto.subtle.importKey('raw', vaultKey, 'HKDF', false, ['deriveBits'])
  const derive = async (info, bytes) =>
    new Uint8Array(await crypto.subtle.deriveBits({ name: 'HKDF', hash: 'SHA-256', salt: SALT, info: encoder.encode(info) }, master, bytes * 8))

  const encryptBytes = await derive('encrypt', 32)
  return {
    encryptKey: await crypto.subtle.importKey('raw', encryptBytes, 'AES-GCM', false, ['encrypt', 'decrypt']),
    token: toHex(await derive('auth', 32)),
    vault: toHex(await derive('vault', 16))
  }
}

// Bytes with a name: iv | encrypted | tag. They only open under the same name.
// iv is only passed by the test vectors. Never reuse one with the same key.
export async function encryptBytes(encryptKey, name, bytes, iv = crypto.getRandomValues(new Uint8Array(IV_BYTES))) {
  const encrypted = new Uint8Array(await crypto.subtle.encrypt({ name: 'AES-GCM', iv, additionalData: encoder.encode(name) }, encryptKey, bytes))
  const all = new Uint8Array(iv.length + encrypted.length)
  all.set(iv)
  all.set(encrypted, iv.length)
  return all
}

// Throws when the key is wrong, the data was changed, or it has another name
export async function decryptBytes(encryptKey, name, all) {
  const params = { name: 'AES-GCM', iv: all.subarray(0, IV_BYTES), additionalData: encoder.encode(name) }
  return new Uint8Array(await crypto.subtle.decrypt(params, encryptKey, all.subarray(IV_BYTES)))
}

export const encryptRecord = async (encryptKey, record, iv) =>
  toBase64(await encryptBytes(encryptKey, `v1|${record.id}`, encoder.encode(JSON.stringify(record)), iv))

export async function decryptRecord(encryptKey, id, data) {
  const record = JSON.parse(decoder.decode(await decryptBytes(encryptKey, `v1|${id}`, fromBase64(data))))
  if (record?.id !== id || typeof record.kind !== 'string' || typeof record.f !== 'object' || record.f === null) {
    throw new Error('Not a record')
  }
  return record
}

const check = async text => toHex((await sha256(encoder.encode(text))).subarray(0, 4))

// PAIRING: all notes of a person, for their own devices. SHARING: one shared note, for someone else.
export const PAIRING = 'TN1'
export const SHARING = 'TNS1'

export async function makeCode(kind, server, vaultKey) {
  const text = `${kind}.${toBase64Url(encoder.encode(server))}.${toBase64Url(vaultKey)}`
  return `${text}.${await check(text)}`
}

// Returns null for anything that isn't a complete, correctly copied code
export async function readCode(kind, code) {
  try {
    const text = code.trim()
    const parts = text.split('.')
    if (parts.length !== 4 || parts[0] !== kind || parts[3] !== await check(parts.slice(0, 3).join('.'))) {
      return null
    }
    const server = decoder.decode(fromBase64Url(parts[1]))
    const vaultKey = fromBase64Url(parts[2])
    const { protocol, hostname, origin } = new URL(server)
    // Without https only on this device itself, for testing
    return vaultKey.length === 32 && (protocol === 'https:' || hostname === 'localhost') ? { server: origin, vaultKey } : null
  } catch {
    return null
  }
}
