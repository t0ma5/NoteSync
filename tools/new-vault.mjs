// Makes the pairing code and the two secrets of the server: node tools/new-vault.mjs https://notes.example.com
// Both files stay on this PC, in .tools/ (not in git). Nothing secret is printed.
import { existsSync, mkdirSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { deriveKeys, makePairingCode, newVaultKey, readPairingCode, sha256, toHex } from '../extension/shared/crypto.js'

const folder = join(import.meta.dirname, '../.tools')
const codeFile = join(folder, 'pairing-code.txt')
// A new code would lock out the devices that have the old one
if (existsSync(codeFile)) {
  console.error(`There is one already: ${codeFile}`)
  process.exit(1)
}

const vaultKey = newVaultKey()
const code = await makePairingCode(new URL(process.argv[2]).origin, vaultKey)
if (!await readPairingCode(code)) {
  console.error('The address must start with https://')
  process.exit(1)
}
const { token, vault } = await deriveKeys(vaultKey)
mkdirSync(folder, { recursive: true })
writeFileSync(codeFile, `${code}\n`)
writeFileSync(join(folder, 'secrets.json'), JSON.stringify({ VAULT_ID: vault, TOKEN_HASH: toHex(await sha256(new TextEncoder().encode(token))) }))
console.log(`Written: ${codeFile} and secrets.json next to it`)
