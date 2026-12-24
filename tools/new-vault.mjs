// Lets someone sync: node tools/new-vault.mjs <https://address of the server> <name>
// Makes their pairing code, and the secret of the server with everyone in it, for the next deploy. Everything stays on
// this PC, in .tools/ (not in git). Nothing secret is printed.
import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { deriveKeys, makeCode, newVaultKey, PAIRING, readCode, sha256, toHex } from '../extension/shared/crypto.js'

const [address, name] = process.argv.slice(2)
const folder = join(import.meta.dirname, '../.tools')
const peopleFile = join(folder, 'people.json')
const codeFile = join(folder, `pairing-code-${name}.txt`)
const stop = text => {
  console.error(text)
  process.exit(1)
}

if (!address || !/^[a-z0-9-]+$/.test(name ?? '')) {
  stop('node tools/new-vault.mjs <https://address> <name, small letters>')
}
const people = existsSync(peopleFile) ? JSON.parse(readFileSync(peopleFile, 'utf8')) : {}
// A new code would lock out the devices that have the old one
if (people[name] || existsSync(codeFile)) {
  stop(`${name} has a code already: ${codeFile}`)
}

const vaultKey = newVaultKey()
const code = await makeCode(PAIRING, new URL(address).origin, vaultKey)
if (!await readCode(PAIRING, code)) {
  stop('The address must start with https://')
}
const { token, vault } = await deriveKeys(vaultKey)
people[name] = { vault, tokenHash: toHex(await sha256(new TextEncoder().encode(token))) }
mkdirSync(folder, { recursive: true })
writeFileSync(codeFile, `${code}\n`)
writeFileSync(peopleFile, JSON.stringify(people, null, 2))
const vaults = Object.fromEntries(Object.values(people).map(person => [person.vault, person.tokenHash]))
writeFileSync(join(folder, 'secrets.json'), JSON.stringify({ VAULTS: JSON.stringify(vaults) }))
console.log(`Written: ${codeFile}. It works after the next deploy, for: ${Object.keys(people).join(', ')}`)
