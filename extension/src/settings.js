// What is set once and then left alone, over the whole window
import { h, iconButton, showMessage } from './dom.js'
import { backupIfDue, isBackupOn, saveBackup, saveMarkdown, setBackupOn } from './extras.js'
import { isAdmin, showPeople, syncText } from './sync.js'
import { isNewer, versionIn } from './version.js'

const PROJECT = 'https://github.com/t0ma5/NoteSync'
const NEWEST = 'https://api.github.com/repos/t0ma5/NoteSync/releases/latest'

const page = document.getElementById('settings')
// Writes again what the sync changes, while the page is open
let update = null
export const refreshSettings = () => update?.()

const group = name => h('h2', { className: 'caps' }, name)
const label = (name, note) => h('span', { className: 'setting-text' }, h('span', { className: 'setting-name' }, name), h('span', { className: 'setting-note' }, note))

// Does something at once
const press = (name, note, onclick) => h('button', { type: 'button', className: 'setting', onclick }, label(name, note))

function toggle(name, note, isOn, onChange) {
  const button = h('button', {
    type: 'button',
    className: 'setting',
    role: 'switch',
    'aria-checked': String(isOn),
    onclick: () => {
      const on = button.getAttribute('aria-checked') !== 'true'
      button.setAttribute('aria-checked', String(on))
      onChange(on)
    }
  }, label(name, note), h('span', { className: 'switch' }))
  return button
}

// Whether there is a newer version. Nothing is asked before it is pressed.
function updates() {
  const version = globalThis.chrome?.runtime?.getManifest?.().version ?? '0'
  const state = h('p', { className: 'setting-state', role: 'status' })
  const open = address => window.open(address, '_blank', 'noreferrer')
  let asking = false
  const check = press('Check for updates', `This is version ${version}. Asks GitHub, only when you press it.`, async () => {
    if (asking) {
      return
    }
    asking = true
    state.textContent = 'Asking GitHub'
    // undefined: no answer
    const newest = await fetch(NEWEST, { credentials: 'omit', signal: AbortSignal.timeout(15_000) })
      .then(response => response.ok ? response.json().then(versionIn) : undefined).catch(() => undefined)
    asking = false
    if (newest && isNewer(newest, version)) {
      state.textContent = ''
      const hadFocus = document.activeElement === check
      const download = press('Download', `Version ${newest} is out. Put its files into the same folder, then press reload on the page of the extensions.`, () => open(`${PROJECT}/releases/latest`))
      check.replaceWith(download)
      if (hadFocus) {
        download.focus()
      }
    } else {
      state.textContent = newest ? 'This is the newest version.' : newest === null ? 'The newest release has no version of the extension.' : 'GitHub can’t be reached, or has no answer now.'
    }
  })
  return [check, state, press('Source code', 'Free software under the AGPL-3.0, without any warranty', () => open(PROJECT))]
}

// openSync: also in the toolbar window, where a new connection needs a tab
export async function showSettings({ engine, isLinked, openSync, chooseBackup }) {
  const backupOn = await isBackupOn()
  const sync = press('Sync', '', openSync)
  const people = press('People', 'Who else may sync on your server', () => showPeople(engine))
  const save = press('Save backup', '', async () => {
    await saveBackup(engine)
    showMessage('Saved in your downloads')
  })
  const write = (row, note) => {
    const place = row.querySelector('.setting-note')
    if (place.textContent !== note) {
      place.textContent = note
    }
  }
  update = () => {
    write(sync, syncText())
    write(save, isLinked() ? 'One file, encrypted with your pairing code' : 'One file. Not encrypted: that needs the pairing code of sync.')
    people.hidden = !isAdmin()
  }
  update()

  page.replaceChildren(
    h('div', { className: 'bar' }, iconButton('back', 'Back', () => page.close()), h('h1', { className: 'caps' }, 'Settings')),
    h('div', { className: 'content' },
      group('Sync'),
      sync,
      people,
      group('Look'),
      toggle('Light theme', '', document.documentElement.dataset.theme === 'light', on => {
        document.documentElement.dataset.theme = on ? 'light' : 'dark'
        localStorage.setItem('theme', on ? 'light' : 'dark')
      }),
      group('Backup'),
      toggle('Weekly backup', 'Once a week in your downloads, in “NoteSync”', backupOn, async on => {
        await setBackupOn(on)
        await backupIfDue(engine)
      }),
      save,
      press('Import', 'A backup, or Markdown files', chooseBackup),
      press('Export as Markdown', 'To read without this app. Not encrypted.', async () => {
        await saveMarkdown(engine)
        showMessage('Saved in your downloads')
      }),
      group('Keys'),
      press('Keyboard shortcuts', 'Change them on the page of the browser', () => chrome.tabs.create({ url: 'chrome://extensions/shortcuts' })),
      group('About'),
      ...updates()))
  page.showModal()
}

page.addEventListener('close', () => {
  if (!page.open) {
    update = null
    page.replaceChildren()
  }
})
