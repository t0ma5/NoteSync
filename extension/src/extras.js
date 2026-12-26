// Reminders, older versions of a note, and the weekly backup
import { makeMarkdownFiles, makeZip } from './export.js'
import { getField, hasWords, searchWords } from '../shared/records.js'
import { makeBackup } from './backup.js'
import { h, showBox, showMessage } from './dom.js'
import { getMeta, setMeta } from './storage.js'
import { backupKey } from './sync.js'
import { isNewer, versionIn } from './version.js'

const DAY = 86400_000
const BACKUP_EVERY = 7 * DAY

export const showTime = time => new Date(time).toLocaleString([], { dateStyle: 'medium', timeStyle: 'short' })
const button = (text, onclick, extra = '') => h('button', { type: 'button', className: `text-button ${extra}`, onclick }, text)

// Reminders. They show while the notes are open, not in the system.

export const remindTime = note => getField(note, 'remind') ?? 0
export const isDue = note => remindTime(note) > 0 && remindTime(note) <= Date.now()

function at(days, hour) {
  const time = new Date()
  time.setDate(time.getDate() + days)
  return time.setHours(hour, 0, 0, 0)
}

// The local time as the field wants it
const fieldTime = time => new Date(time - new Date(time).getTimezoneOffset() * 60_000).toISOString().slice(0, 16)

const REPEATS = [['', 'Once'], ['day', 'Every day'], ['week', 'Every week'], ['month', 'Every month'], ['year', 'Every year']]

// onSet(time, repeat)
export function askReminder(engine, id, onSet) {
  const now = remindTime(engine.get(id))
  const repeat = h('select', { 'aria-label': 'Repeat' }, ...REPEATS.map(([value, name]) => h('option', { value }, name)))
  repeat.value = (getField(engine.get(id), 'repeat') ?? '').split(':')[0]
  const set = async time => {
    close()
    await onSet(time, time && repeat.value === 'month' ? `month:${new Date(time).getDate()}` : time ? repeat.value : '')
    showMessage(time ? `Reminder: ${showTime(time)}` : 'Reminder removed')
  }
  const field = h('input', { type: 'datetime-local', 'aria-label': 'Date and time', value: fieldTime(now || at(1, 9)) })
  const evening = at(0, 18)
  const close = showBox(h('form', {
    onsubmit: event => {
      event.preventDefault()
      const time = new Date(field.value).getTime()
      if (time) {
        set(time)
      }
    }
  },
  h('h2', {}, 'Remind me'),
  h('p', {}, now ? `Set for ${showTime(now)}.` : 'It shows on top of your notes, the next time they are open after that. One that repeats comes back after Done, and a checklist is unchecked then.'),
  repeat,
  h('div', { className: 'actions choices' },
    evening > Date.now() && button('This evening', () => set(evening)),
    button('Tomorrow morning', () => set(at(1, 9))),
    button('In a week', () => set(at(7, 9)))),
  field,
  h('div', { className: 'actions' },
    button('Cancel', () => close()),
    now > 0 && button('Remove', () => set(0), 'danger'),
    h('button', { className: 'text-button primary' }, 'Set'))))
}

// Links between notes. onChoose gets the name of the chosen note.

export function askNote(names, onChoose) {
  const choose = name => {
    close()
    onChoose(name)
  }
  const list = h('ul', { className: 'versions' })
  const show = () => {
    const found = names.filter(name => hasWords([name], searchWords(field.value)))
    list.replaceChildren(...found.map(name => h('li', {}, h('button', { type: 'button', onclick: () => choose(name) }, name))))
    return found
  }
  const field = h('input', { type: 'text', 'aria-label': 'Find a note', placeholder: 'Find', autocomplete: 'off', oninput: () => show() })
  const close = showBox(h('form', {
    onsubmit: event => {
      event.preventDefault()
      const [first] = show()
      if (first) {
        choose(first)
      }
    }
  },
  h('h2', {}, 'Link to a note'),
  names.length > 0 ? field : h('p', {}, 'There is no other note with a title.'),
  list,
  h('div', { className: 'actions' }, button('Cancel', () => close()))))
  show()
  field.focus()
}

// A text becomes a checklist, or the other way around

export async function convertNote(engine, id, onChanged) {
  // Makes the storage keep what is there now as an older version
  const keepThis = async () => setMeta(`versions-${id}`, { ...await getMeta(`versions-${id}`), edited: 0 })
  await keepThis()
  const before = await engine.convert(id)
  onChanged()
  showMessage(before.rows ? 'Now a note' : 'Now a checklist', async () => {
    await keepThis()
    await engine.restore(id, before)
    onChanged()
  })
}

// Rows that go to another list

// names: [id, name] of the lists they can go to
export function askMove(rows, names, onMove) {
  const boxes = rows.map(row => h('input', { type: 'checkbox', value: row.id }))
  const target = h('select', { 'aria-label': 'Move to' }, h('option', { value: '' }, 'New list'), ...names.map(([id, name]) => h('option', { value: id }, name)))
  // The first list there is, not a new one
  target.selectedIndex = Math.min(1, names.length)
  const move = h('button', { className: 'text-button primary', disabled: true }, 'Move')
  const close = showBox(h('form', {
    onchange: () => { move.disabled = !boxes.some(box => box.checked) },
    onsubmit: event => {
      event.preventDefault()
      close()
      onMove(boxes.filter(box => box.checked).map(box => box.value), target.value || null)
    }
  },
  h('h2', {}, 'Move rows'),
  h('ul', { className: 'versions picks' }, ...rows.map((row, i) => h('li', {}, h('label', {}, boxes[i], h('span', {}, getField(row, 'text')))))),
  target,
  h('div', { className: 'actions' }, button('Cancel', () => close()), move)))
}

// About, and whether there is a newer version. Nothing is asked before the button is pressed.

const PROJECT = 'https://github.com/t0ma5/NoteSync'
const NEWEST = 'https://api.github.com/repos/t0ma5/NoteSync/releases/latest'

export function showAbout(version) {
  const state = h('p', { role: 'status' })
  const open = address => window.open(address, '_blank', 'noreferrer')
  const check = button('Check for updates', async () => {
    check.disabled = true
    state.textContent = 'Asking GitHub'
    // undefined: no answer
    const newest = await fetch(NEWEST, { credentials: 'omit', signal: AbortSignal.timeout(15_000) })
      .then(response => response.ok ? response.json().then(versionIn) : undefined).catch(() => undefined)
    check.disabled = false
    if (newest && isNewer(newest, version)) {
      state.textContent = `Version ${newest} is out. Put its files into the same folder, then press reload on the page of the extensions.`
      const download = button('Download', () => open(`${PROJECT}/releases/latest`), 'primary')
      check.replaceWith(download)
      download.focus()
    } else {
      state.textContent = newest ? 'This is the newest version.' : newest === null ? 'The newest release has no version of the extension.' : 'GitHub can’t be reached, or has no answer now.'
      check.focus()
    }
  })
  const close = showBox(
    h('h2', {}, `NoteSync ${version}`),
    h('p', {}, 'Free software under the AGPL-3.0, without any warranty.'),
    state,
    h('div', { className: 'actions' }, button('Source code', () => open(PROJECT)), check, button('Close', () => close())))
}

// Older versions

const textOf = ({ body, rows }) => body ?? rows.map(({ text, done, count }) => count === undefined ? `${done ? '[x]' : '[ ]'} ${text}` : `${text}: ${count}`).join('\n')

export async function showVersions(engine, id, onRestored) {
  const { list = [] } = await getMeta(`versions-${id}`) ?? {}
  const showOne = version => {
    const close = showBox(
      h('h2', {}, `Until ${showTime(version.until)}`),
      h('pre', { className: 'version', tabIndex: 0 }, [version.title, textOf(version)].filter(Boolean).join('\n\n')),
      h('div', { className: 'actions' },
        button('Back', () => showVersions(engine, id, onRestored)),
        button('Restore', async () => {
          close()
          // Makes the storage keep what is there now, so this can be undone the same way
          await setMeta(`versions-${id}`, { edited: 0, list })
          await engine.restore(id, version)
          onRestored()
          showMessage('Restored')
        }, 'primary')))
  }
  const close = showBox(
    h('h2', {}, 'Older versions'),
    h('p', {}, list.length > 0 ? 'What this note was before it was changed in this browser, or by a sync.' : 'None yet. A version is kept when you change a note again after a while, or delete a lot at once.'),
    h('ul', { className: 'versions' }, ...list.map(version => h('li', {}, h('button', { type: 'button', onclick: () => showOne(version) },
      h('span', {}, `Until ${showTime(version.until)}`),
      h('span', { className: 'first' }, textOf(version).trim().split('\n')[0] || version.title))))),
    h('div', { className: 'actions' }, button('Close', () => close(), 'primary')))
}

// Backup, once a week, into the folder for downloads

const fileName = () => `notesync-${new Date().toLocaleDateString('sv')}.notesync`

export async function saveMarkdown(engine) {
  const url = URL.createObjectURL(makeZip(await makeMarkdownFiles(engine)))
  setTimeout(() => URL.revokeObjectURL(url), 10_000)
  h('a', { href: url, download: fileName().replace('.notesync', '.zip') }).click()
}

export async function saveBackup(engine) {
  const url = await backupUrl(engine)
  h('a', { href: url, download: fileName() }).click()
}

async function backupUrl(engine) {
  const url = URL.createObjectURL(new Blob([await makeBackup(engine, await backupKey())], { type: 'application/octet-stream' }))
  setTimeout(() => URL.revokeObjectURL(url), 10_000)
  return url
}

export const isBackupOn = async () => await getMeta('noBackup') !== true
export const setBackupOn = on => setMeta('noBackup', on ? undefined : true)

export async function backupIfDue(engine) {
  const downloads = globalThis.chrome?.downloads
  const last = await getMeta('lastBackup') ?? 0
  if (!downloads || !await isBackupOn() || Date.now() - last < BACKUP_EVERY || engine.records('note').length === 0) {
    return
  }
  // Counts only once the file is complete: this window can close before that
  const done = new Promise(resolve => {
    downloads.onChanged.addListener(function changed({ id, state }) {
      if (state && state.current !== 'in_progress') {
        started.then(mine => {
          if (mine === id) {
            downloads.onChanged.removeListener(changed)
            resolve(state.current === 'complete')
          }
        })
      }
    })
  })
  const url = await backupUrl(engine)
  const started = downloads.download({ url, filename: `NoteSync/${fileName()}`, conflictAction: 'overwrite', saveAs: false })
  try {
    await started
    if (await done) {
      await setMeta('lastBackup', Date.now())
    }
  } catch {
    // Not allowed or no space. It tries again the next time.
  }
}
