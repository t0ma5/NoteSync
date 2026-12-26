// What a window shows about the sync: connect, status, the QR code for the phone
import { deriveKeys, makeCode, PAIRING, readCode, SHARING } from '../shared/crypto.js'
import { getField } from '../shared/records.js'
import { ask, h, labelled, showBox, showMessage } from './dom.js'
import { showTime } from './time.js'
import { getMeta, tellBackground } from './storage.js'

const EVERY = 60_000

let link
let status
let onState
// Fills the open box again when the status changes
let redraw = null

async function read() {
  [link, status] = [await getMeta('link'), await getMeta('status')]
  onState(!link ? '' : { offline: 'Offline', refused: 'Not synced', unreadable: 'Not synced', tooLong: 'Not synced', shareRefused: 'Not synced' }[status?.problem] ?? '')
  redraw?.()
}

const syncIfShown = () => link && document.visibilityState === 'visible' && tellBackground('sync')

// Returns a function that tells whether this browser is connected
export async function startSync(channel, showState) {
  onState = showState
  await read()
  channel.addEventListener('message', event => event.data === 'status' && read())
  syncIfShown()
  setInterval(syncIfShown, EVERY)
  document.addEventListener('visibilitychange', syncIfShown)
  return () => Boolean(link)
}

const button = (text, onclick, extra = '') => h('button', { type: 'button', className: `text-button ${extra}`, onclick }, text)

function describe() {
  const time = status?.time ? showTime(status.time) : null
  const last = time ? ` Last synced ${time}.` : ''
  switch (status?.problem) {
    case 'offline': return `The server can’t be reached. Changes wait here.${last}`
    case 'refused': return `The server refused this code.${last}`
    case 'unreadable': return 'Some notes on the server can’t be read with this code.'
    case 'tooLong': return 'A note is too long to sync (about 1 MB is the most). Everything else is synced.'
    case 'shareRefused': return 'The server refused a shared note. Everything else is synced.'
    default: return time ? `Synced ${time}.` : 'Syncing…'
  }
}

// For the settings
export const syncText = () => link ? describe() : 'Not connected. The notes are only in this browser.'

export function showSync() {
  redraw = null
  if (!link) {
    showConnect()
    return
  }
  let close
  const leave = () => {
    redraw = null
    close()
  }
  const draw = () => {
    if (redraw && !document.getElementById('question').open) {
      return
    }
    close = showBox(
      h('h2', {}, 'Sync'),
      h('p', {}, describe()),
      h('div', { className: 'actions' },
        button('Disconnect', async () => {
          leave()
          if (await ask({ title: 'Disconnect?', text: 'Your notes stay in this browser, but no longer sync.', action: 'Disconnect' })) {
            await tellBackground({ link: null })
          }
        }),
        button('Add phone', () => {
          redraw = null
          showCode('Add phone', 'In the app: menu, Settings, Sync, Scan. For your own devices only: whoever has this code can read all your notes.', link.code)
        }),
        button('Sync now', () => tellBackground('sync')),
        button('Close', leave, 'primary')))
  }
  draw()
  redraw = draw
  document.getElementById('question').addEventListener('close', () => { redraw = null }, { once: true })
}

function showConnect() {
  if (document.documentElement.classList.contains('popup')) {
    // The browser's question about the server would close the toolbar window
    window.open('app.html?sync')
    window.close()
    return
  }
  const field = h('input', { type: 'text', className: 'mono', autocomplete: 'off', spellcheck: false, placeholder: 'TN1.…' })
  const error = h('p', { className: 'error', role: 'alert', hidden: true })
  const tell = (text, isError = false) => {
    error.textContent = text
    error.className = isError ? 'error' : ''
    error.hidden = false
  }
  const fail = text => tell(text, true)
  const close = showBox(h('form', {
    onsubmit: async event => {
      event.preventDefault()
      const code = await readCode(PAIRING, field.value)
      if (!code) {
        fail('This code is not complete.')
        return
      }
      tell('If the browser asks for permission, allow it.')
      try {
        if (!await chrome.permissions.request({ origins: [`${code.server}/*`] })) {
          fail('Without this permission the server can’t be reached.')
          return
        }
        tell('Connecting…')
        await tellBackground({ link: field.value.trim() })
      } catch {
        // After an update the page is new at once, the permissions and the background script only after a reload
        fail('The extension was updated. Press its reload button in brave://extensions, then try again.')
        return
      }
      close()
      await read()
      showMessage(status?.problem ? describe() : 'Connected')
    }
  },
  h('h2', {}, 'Sync'),
  h('p', {}, 'Paste the pairing code. Notes that are already here are added to the synced ones.'),
  labelled('Pairing code', field),
  error,
  h('div', { className: 'actions' }, button('Cancel', () => close()), h('button', { className: 'text-button primary' }, 'Connect'))))
}

function loadQrMaker() {
  return globalThis.qrcode ? Promise.resolve() : new Promise((resolve, reject) => {
    document.head.append(h('script', { src: 'vendor/qrcode.js', onload: resolve, onerror: reject }))
  })
}

async function drawQr(code) {
  await loadQrMaker()
  const qr = globalThis.qrcode(0, 'M')
  qr.addData(code)
  qr.make()
  const size = qr.getModuleCount()
  let path = ''
  for (let y = 0; y < size; y++) {
    for (let x = 0; x < size; x++) {
      if (qr.isDark(y, x)) {
        path += `M${x} ${y}h1v1h-1z`
      }
    }
  }
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg')
  svg.setAttribute('class', 'qr')
  svg.setAttribute('viewBox', `-4 -4 ${size + 8} ${size + 8}`)
  svg.setAttribute('shape-rendering', 'crispEdges')
  svg.setAttribute('role', 'img')
  svg.setAttribute('aria-label', 'QR code')
  const squares = document.createElementNS('http://www.w3.org/2000/svg', 'path')
  squares.setAttribute('d', path)
  svg.append(squares)
  return svg
}

async function showCode(title, text, code) {
  const qr = await drawQr(code)
  const close = showBox(
    h('h2', {}, title),
    h('p', {}, text),
    qr,
    h('div', { className: 'actions' },
      button('Copy code', async () => {
        await navigator.clipboard.writeText(code)
        showMessage('Copied')
      }),
      button('Close', () => close(), 'primary')))
}

// Sharing one note with someone else

// Resolves to whether the note is to be shared
export async function askToShare() {
  if (!link) {
    if (await ask({ title: 'Share', text: 'Shared notes go through your server. Set up sync first.', action: 'Set up' })) {
      showConnect()
    }
    return false
  }
  const text = 'Whoever gets the code can read and change this note, but no other. Pin, tags and bin stay your own. They also need the app or the extension, with a pairing code of their own.'
  return await ask({ title: 'Share this note?', text, action: 'Share' }) !== null
}

// What backups are encrypted with, or null without a pairing code
export const backupKey = async (code = link?.code) => {
  const pairing = code && await readCode(PAIRING, code)
  return pairing ? (await deriveKeys(pairing.vaultKey)).encryptKey : null
}

export async function showShareCode(engine, id) {
  if (!link) {
    showConnect()
    return
  }
  const { server } = await readCode(PAIRING, link.code)
  await showCode('Share', 'The other person chooses “Add shared note” in the menu and pastes or scans this.', await makeCode(SHARING, server, engine.shareKey(id)))
}

export async function addShared(engine) {
  if (!link) {
    showConnect()
    return
  }
  const text = await ask({ title: 'Add shared note', text: 'Paste the code you got.', action: 'Add', input: 'text', label: 'Code' })
  if (text === null) {
    return
  }
  const code = await readCode(SHARING, text)
  if (!code) {
    showMessage(await readCode(PAIRING, text) ? 'This is a pairing code, not the code of a shared note' : 'This code is not complete')
    return
  }
  if (code.server !== (await readCode(PAIRING, link.code)).server) {
    showMessage('This note is on another server')
    return
  }
  const share = await engine.joinShare(code.vaultKey)
  await tellBackground('sync')
  await engine.load()
  await read()
  showMessage(engine.sharedNotes(share).length > 0 ? 'Shared note added' : status?.problem ? describe() : 'Nothing has arrived for this code yet')
}

// Syncs now and reads what came. Resolves to 'offline' or 'refused' when the server gave no answer, else to null.
export async function syncNow(engine) {
  const asked = await tellBackground('sync').catch(() => false)
  await engine.load()
  await read()
  return status?.problem === 'refused' ? 'refused' : !asked || status?.problem === 'offline' ? 'offline' : null
}

// People who may sync on this server. Only the admin sees this.

export const isAdmin = () => Boolean(link && status?.admin)

export function showPeople(engine) {
  const people = engine.records('person').sort((a, b) => getField(a, 'created') - getField(b, 'created'))
  const nameOf = person => getField(person, 'name')
  const change = async (message, done) => {
    const worked = await tellBackground(message)
    await engine.load()
    showMessage(worked ? done : 'The server can’t be reached. Nothing was changed.')
    return worked
  }
  const showPerson = async person => {
    const { server } = await readCode(PAIRING, link.code)
    await showCode(nameOf(person), `For ${nameOf(person)} only: whoever has this code can read all their notes. They paste it in menu, Settings, Sync.`, await makeCode(PAIRING, server, engine.personKey(person.id)))
  }
  const add = async () => {
    const name = (await ask({ title: 'Add person', text: 'They get notes of their own and can’t see yours. The name is only for you.', action: 'Add', input: 'text', label: 'Name' }))?.trim()
    if (!name) {
      showPeople(engine)
      return
    }
    const before = new Set(engine.records('person').map(person => person.id))
    if (await change({ addPerson: name }, `${name} can sync now`)) {
      await showPerson(engine.records('person').find(person => !before.has(person.id)))
    }
  }
  const remove = async person => {
    if (await ask({ title: `Remove ${nameOf(person)}?`, text: 'They can no longer sync, also not shared notes. Their notes stay on their devices.', action: 'Remove', danger: true })) {
      await change({ removePerson: person.id }, `${nameOf(person)} was removed`)
    }
    showPeople(engine)
  }
  const close = showBox(
    h('h2', {}, 'People'),
    h('p', {}, people.length > 0 ? 'Everyone has notes of their own on your server.' : 'Nobody but you yet. Add someone and give them their code.'),
    h('ul', { className: 'people' }, ...people.map(person => h('li', {},
      h('span', {}, nameOf(person)),
      button('Code', () => showPerson(person)),
      button('Remove', () => remove(person), 'danger')))),
    h('div', { className: 'actions' }, button('Close', () => close()), button('Add person', add, 'primary')))
}
