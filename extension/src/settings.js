// What is set once and then left alone, over the whole window
import { h, iconButton, showMessage } from './dom.js'
import { backupIfDue, isBackupOn, saveBackup, saveMarkdown, setBackupOn } from './extras.js'
import { isAdmin, showPeople, syncText } from './sync.js'
import { isNewer, versionIn } from './version.js'

const PROJECT = 'https://github.com/t0ma5/NoteSync'
const ADDRESS = PROJECT.replace('https://', '')
// The mark of GitHub, from its Octicons (MIT)
const GITHUB = 'M8,0C3.58,0 0,3.58 0,8c0,3.54 2.29,6.53 5.47,7.59 0.4,0.07 0.55,-0.17 0.55,-0.38 0,-0.19 -0.01,-0.82 -0.01,-1.49 -2.01,0.37 -2.53,-0.49 -2.69,-0.94 -0.09,-0.23 -0.48,-0.94 -0.82,-1.13 -0.28,-0.15 -0.68,-0.52 -0.01,-0.53 0.63,-0.01 1.08,0.58 1.23,0.82 0.72,1.21 1.87,0.87 2.33,0.66 0.07,-0.52 0.28,-0.87 0.51,-1.07 -1.78,-0.2 -3.64,-0.89 -3.64,-3.95 0,-0.87 0.31,-1.59 0.82,-2.15 -0.08,-0.2 -0.36,-1.02 0.08,-2.12 0,0 0.67,-0.21 2.2,0.82 0.64,-0.18 1.32,-0.27 2,-0.27 0.68,0 1.36,0.09 2,0.27 1.53,-1.04 2.2,-0.82 2.2,-0.82 0.44,1.1 0.16,1.92 0.08,2.12 0.51,0.56 0.82,1.27 0.82,2.15 0,3.07 -1.87,3.75 -3.65,3.95 0.29,0.25 0.54,0.73 0.54,1.48 0,1.07 -0.01,1.93 -0.01,2.2 0,0.21 0.15,0.46 0.55,0.38A8.013,8.013 0,0 0,16 8c0,-4.42 -3.58,-8 -8,-8z'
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

function githubMark() {
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg')
  svg.setAttribute('viewBox', '0 0 16 16')
  svg.setAttribute('aria-hidden', 'true')
  const path = document.createElementNS('http://www.w3.org/2000/svg', 'path')
  path.setAttribute('d', GITHUB)
  svg.append(path)
  return svg
}

// Whether there is a newer version. Nothing is asked before it is pressed.
function updates() {
  const version = globalThis.chrome?.runtime?.getManifest?.().version ?? '0'
  const state = h('p', { className: 'setting-state', role: 'status' })
  const open = address => window.open(address, '_blank', 'noreferrer')
  let asking = false
  const check = press('Check for updates', `Running version ${version}. Click to ask GitHub for a newer one.`, async () => {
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
      state.textContent = `Version ${newest} is out. Put its files into the same folder, then press reload on the page of the extensions.`
      const hadFocus = document.activeElement === check
      const download = press('Download', ADDRESS, () => open(`${PROJECT}/releases/latest`))
      check.replaceWith(download)
      if (hadFocus) {
        download.focus()
      }
    } else {
      state.textContent = newest ? 'This is the latest version.' : newest === null ? 'The latest release has no version for the extension.' : 'GitHub can’t be reached, or has no answer now.'
    }
  })
  const source = press('Source code on GitHub', ADDRESS, () => open(PROJECT))
  source.append(githubMark())
  return [check, state, source, press('License', 'AGPL-3.0. Free software, without any warranty', () => open(`${PROJECT}/blob/main/LICENSE`))]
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
