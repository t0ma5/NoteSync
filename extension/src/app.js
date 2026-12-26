import { cleanImages } from '../shared/images.js'
import { compareOrder, getField, hasWords, linesWith, linkName, marksIn, newId, orderBetween, rowsIn, searchWords, tagsIn } from '../shared/records.js'
import { importBackup, LOCKED, needsPassword, openTomatoBackup } from './backup.js'
import { ask, clearMessage, h, icon, iconButton, makeSortable, openMenu, placeMessage, showMessage } from './dom.js'
import { askMove, askNote, askReminder, backupIfDue, convertNote, isDue, remindTime, showVersions } from './extras.js'
import { showTime } from './time.js'
import { importMarkdown, isMarkdown } from './import.js'
import { renderMarkdown, setTask } from './markdown.js'
import { addImages, forgetImages, isImage, showImages } from './pictures.js'
import { refreshSettings, showSettings } from './settings.js'
import { openNotes, tellBackground } from './storage.js'
import { addShared, askToShare, backupKey, showShareCode, showSync, startSync, syncNow } from './sync.js'

const PINNED_ROWS = 12

const $ = id => document.getElementById(id)
const list = $('list')
const editor = $('editor')
const search = $('search')
const isPopup = document.documentElement.classList.contains('popup')

let engine
// The tag that is chosen, or null for all notes
let filter = null
let showBin = false
// The ids of the notes that are selected, or null while none can be
let selected = null

// Reading

const typeOf = note => getField(note, 'type') ?? 'text'
const titleOf = note => getField(note, 'title') ?? ''
const tagsOf = note => getField(note, 'tags') ?? []
// With those that are written in it as #word
const allTagsOf = note => [...tagsOf(note), ...[titleOf(note), getField(note, 'body') ?? '', ...rowsOf(note.id).map(row => getField(row, 'text') ?? '')].flatMap(tagsIn)]
const isTag = (a, b) => a.toLowerCase() === b?.toLowerCase()
const isTrashed = note => Boolean(getField(note, 'trashed'))
const isPinned = note => Boolean(getField(note, 'pinned'))

// The rows and images of each note, read once for every refresh: looking them up for each note takes too long with many
let rowsByNote = new Map()
let imagesByNote = new Map()
const rowsOf = id => rowsByNote.get(id) ?? []
const imagesOf = id => imagesByNote.get(id) ?? []

function readRows() {
  [rowsByNote, imagesByNote] = ['item', 'image'].map(kind => Map.groupBy(engine.records(kind).sort(compareOrder), record => getField(record, 'note')))
}

const sortedNotes = () => engine.records('note').filter(note => !isTrashed(note))
  .sort((a, b) => Number(isPinned(b)) - Number(isPinned(a)) || compareOrder(a, b))

function visibleNotes() {
  const words = searchWords(search.value)
  const notes = showBin
    ? engine.records('note').filter(isTrashed).sort((a, b) => getField(b, 'trashed') - getField(a, 'trashed'))
    : sortedNotes()
  return notes.filter(note => {
    if (!showBin && filter && !allTagsOf(note).some(tag => isTag(tag, filter))) {
      return false
    }
    return words.length === 0 ||
      hasWords([titleOf(note), getField(note, 'body') ?? '', ...tagsOf(note).map(tag => `#${tag}`), ...rowsOf(note.id).map(row => getField(row, 'text') ?? '')], words)
  })
}

// Writing. Every key is saved at once: the toolbar window closes without warning when something else is clicked.

async function change(id, values) {
  await engine.update(id, values)
  refresh()
}

// A row that is typed but not added yet, kept per note until it is
const draftKey = id => `draft-${id}`
const draftOf = id => localStorage.getItem(draftKey(id)) ?? ''
const keepDraft = (id, text) => text ? localStorage.setItem(draftKey(id), text) : localStorage.removeItem(draftKey(id))

// Puts a record between its new neighbors. Two devices can give the same key; then the whole list gets new ones.
async function moveTo(list, id, targetId, after) {
  const others = list.filter(record => record.id !== id)
  const index = others.findIndex(record => record.id === targetId) + (after ? 1 : 0)
  const order = position => getField(others[position], 'order') ?? ''
  try {
    await engine.update(id, { order: orderBetween(index > 0 ? order(index - 1) : '', index < others.length ? order(index) : null) })
  } catch {
    others.splice(index, 0, engine.get(id))
    let last = ''
    for (const record of others) {
      last = orderBetween(last, null)
      await engine.update(record.id, { order: last })
    }
  }
  refresh()
}

async function createNote(type) {
  const note = await engine.addNote(type, { tags: filter ? [filter] : [] })
  leaveBin()
  refreshNow()
  openEditor(note.id, true)
}

async function addRows(noteId, text) {
  const type = typeOf(engine.get(noteId))
  if (type === 'text') {
    // It was a list when this was typed
    await engine.update(noteId, { body: [getField(engine.get(noteId), 'body'), text.trim()].filter(Boolean).join('\n') })
    refreshNow()
    return
  }
  let last = rowsOf(noteId).map(row => getField(row, 'order') ?? '').sort().at(-1) ?? ''
  // All in one go: the toolbar window can close right after
  await engine.createAll('item', rowsIn(text).map(({ text: row, done }) => {
    last = orderBetween(last, null)
    return { note: noteId, text: row, ...(type === 'counter' ? { count: 0 } : { done }), order: last, created: Date.now() }
  }))
  refreshNow()
}

// Several lines pasted where only one fits become rows
const pasteRows = noteId => async event => {
  const text = event.clipboardData.getData('text')
  if (text.trim().includes('\n') && !getField(engine.get(noteId), 'readOnly')) {
    event.preventDefault()
    await addRows(noteId, text)
  }
}

// For the squares of a text: ticks the task on that line
const tickTask = id => (line, done) => change(id, { body: setTask(getField(engine.get(id), 'body') ?? '', line, done) })

async function deleteRow(row) {
  const values = Object.fromEntries(Object.entries(row.f).map(([name, [value]]) => [name, value]))
  await engine.update(row.id, { gone: true })
  refresh()
  showMessage('Row deleted', async () => {
    await engine.create('item', values)
    refresh()
  })
}

function moreButton(id) {
  const more = iconButton('menu', 'More', () => openMenu(more, noteMenu(id)))
  more.ariaHasPopup = 'menu'
  more.ariaExpanded = 'false'
  return more
}

async function moveToBin(id) {
  await change(id, { trashed: Date.now() })
  showMessage('Moved to the bin', async () => {
    await change(id, { trashed: 0 })
    focusNote(id)
  })
}

// "Undo" leads to what came back
function focusNote(id) {
  refreshNow()
  if (!document.querySelector('dialog[open]')) {
    list.querySelector(`[data-key="note-${id}"]`)?.focus()
  }
}

async function deleteForGood(notes) {
  const title = notes.length === 1 ? 'Delete 1 note for good?' : `Delete ${notes.length} notes for good?`
  const text = notes.length === 1 ? `“${nameOf(notes[0])}” can’t be brought back.` : 'They can’t be brought back.'
  const others = notes.some(note => engine.isShared(note.id)) ? ' Shared notes stay with the others.' : ''
  if (await ask({ title, text: text + others, action: 'Delete', danger: true })) {
    for (const note of notes) {
      await engine.delete(note.id)
    }
    // It may offer to undo what is gone now
    clearMessage()
    refresh()
  }
}

function plainText(note) {
  const rows = rowsOf(note.id)
  const content = typeOf(note) === 'text' ? getField(note, 'body') ?? ''
    : typeOf(note) === 'counter' ? rows.map(row => `${getField(row, 'text')}: ${getField(row, 'count') ?? 0}`).join('\n')
      : rows.map(row => `${getField(row, 'done') ? '[x]' : '[ ]'} ${getField(row, 'text')}`).join('\n')
  return [titleOf(note), content].filter(Boolean).join('\n\n')
}

// Several notes at once

function select(ids) {
  selected = ids && new Set(ids)
  refreshNow()
}

function toggleSelected(id) {
  const ids = new Set(selected)
  ids.delete(id) || ids.add(id)
  select(ids)
}

// Selecting has begun: the first check box gets the focus once it is there
let isFirstDue = false

function renderSelection() {
  const notes = selected ? visibleNotes() : []
  if (selected) {
    // What a search or a tag hides must not be changed unseen
    selected = new Set(notes.map(note => note.id).filter(id => selected.has(id)))
  }
  const bar = $('selected-actions')
  const chosen = notes.filter(note => selected.has(note.id))
  const looks = JSON.stringify(selected && [notes.map(note => note.id), chosen.map(note => [note.id, isPinned(note)])])
  if (bar.dataset.looks === looks) {
    return
  }
  bar.dataset.looks = looks
  const focused = bar.contains(document.activeElement) && document.activeElement.textContent
  const isSwitched = $('selection').hidden === Boolean(selected)
  // The bar goes away with the button that was pressed in it
  const hadFocus = $('selection').contains(document.activeElement) || document.activeElement === document.body
  $('selection').hidden = !selected
  $('heading').parentElement.hidden = Boolean(selected)
  if (isSwitched && (selected || hadFocus)) {
    $(selected ? 'stop-selecting' : 'menu').focus()
    isFirstDue = Boolean(selected)
  }
  if (!selected) {
    bar.replaceChildren()
    return
  }
  const ids = chosen.map(note => note.id)
  const pinned = chosen.length > 0 && chosen.every(isPinned)
  const action = (text, onclick, extra = '') => h('button', { type: 'button', className: `text-button ${extra}`, disabled: ids.length === 0, onclick }, text)
  $('selected').textContent = `${ids.length} selected`
  bar.replaceChildren(
    ...(ids.length < notes.length ? [h('button', { type: 'button', className: 'text-button', onclick: () => select(notes.map(note => note.id)) }, 'All')] : []),
    action(pinned ? 'Unpin' : 'Pin', async () => {
      await engine.updateAll(ids, { pinned: !pinned })
      select(null)
    }),
    action('Tag', () => tagSelected(ids)),
    action('Delete', async () => {
      await engine.updateAll(ids, { trashed: Date.now() })
      select(null)
      showMessage(ids.length === 1 ? 'Moved to the bin' : `${ids.length} notes moved to the bin`, async () => {
        await engine.updateAll(ids, { trashed: 0 })
        focusNote(ids[0])
      })
    }))
  if (focused) {
    [...bar.querySelectorAll('button')].find(button => button.textContent === focused && !button.disabled)?.focus()
  }
}

const readTags = text => [...new Set(text.split(',').map(tag => tag.trim().replace(/^#/, '')).filter(Boolean))]

async function tagSelected(ids) {
  const text = await ask({ title: 'Add tags', text: 'With commas between them. Notes that are read only stay as they are.', action: 'Add', input: 'text', label: 'Tags' })
  const tags = readTags(text ?? '')
  if (tags.length > 0) {
    await engine.addTags(ids, tags)
    select(null)
    showMessage('Tags added')
  }
}

// Reminders whose time has come stay on top until they are done
function renderReminders() {
  const due = showBin ? [] : sortedNotes().filter(isDue).sort((a, b) => remindTime(a) - remindTime(b))
  const looks = JSON.stringify(due.map(note => [note.id, note.f, rowsOf(note.id)[0]?.f]))
  if ($('reminders').dataset.looks === looks) {
    return
  }
  $('reminders').dataset.looks = looks
  $('reminders').replaceChildren(...due.map(note => h('div', { className: 'reminder' },
    h('button', { type: 'button', onclick: () => openEditor(note.id) }, h('span', { className: 'caps' }, `Reminder \u00b7 ${showTime(remindTime(note))}`), h('span', {}, nameOf(note))),
    h('button', { type: 'button', className: 'text-button', onclick: () => finishReminder(note.id) }, 'Done'))))
}

async function finishReminder(id) {
  const next = await engine.finishReminder(id)
  refresh()
  if (next > 0) {
    showMessage(`Again ${showTime(next)}`)
  }
}

// Links between notes, written [[Title]]

async function followLink(name) {
  const note = engine.findByTitle(name)
  if (!note) {
    showMessage(`There is no note called “${name}”`)
    return
  }
  goTo(note.id)
}

// From one note to another, so Back leads to where it was
function goTo(id) {
  if (id !== open?.id) {
    const cameFrom = open ? [...open.cameFrom, open.id] : []
    openEditor(id)
    open.cameFrom = cameFrom
  }
}

// The notes with a link to the open one
function showLinked() {
  // Links get a new title when the note is closed
  const linked = engine.linksTo(open.id, open.firstTitle || titleOf(engine.get(open.id)))
  const looks = JSON.stringify(linked.map(note => [note.id, note.f.title, note.f.body]))
  if (open.linked.dataset.looks !== looks) {
    open.linked.dataset.looks = looks
    open.linked.hidden = linked.length === 0
    open.linked.replaceChildren(h('div', { className: 'caps' }, 'Linked from'),
      ...linked.map(note => h('button', { type: 'button', onclick: () => goTo(note.id) }, nameOf(note))))
  }
}

// To the note with the link that led here, or to the list
function goBack() {
  // A second click, when it is closed already
  if (!open) {
    return
  }
  const { cameFrom } = open
  closeEditor()
  const last = cameFrom.findLastIndex(id => sortedNotes().some(note => note.id === id))
  if (last >= 0) {
    openEditor(cameFrom[last])
    open.cameFrom = cameFrom.slice(0, last)
  }
}

// typed: whether [[ is there already
function insertLink(typed) {
  const { id, body } = open
  const at = body.selectionEnd
  const names = [...new Set(sortedNotes().filter(note => note.id !== id).map(note => linkName(titleOf(note))).filter(Boolean))]
  askNote(names, name => {
    if (open?.id === id) {
      body.focus()
      body.setRangeText(typed ? `${name}]]` : `[[${name}]]`, at, at, 'end')
      change(id, { body: body.value })
    }
  })
}

document.addEventListener('click', event => {
  const link = event.target.closest?.('[data-note]')
  if (link) {
    event.preventDefault()
    followLink(link.dataset.note)
  }
})

// The list. Pinned notes show their content, the others only a line.

function checkbox(row) {
  return h('input', {
    type: 'checkbox',
    checked: Boolean(getField(row, 'done')),
    'aria-label': getField(row, 'text'),
    'data-key': row.id,
    onchange: event => change(row.id, { done: event.target.checked })
  })
}

function counterButtons(row) {
  const step = by => () => change(row.id, { count: (getField(engine.get(row.id), 'count') ?? 0) + by })
  return [
    iconButton('minus', `One less: ${getField(row, 'text')}`, step(-1), 'icon small'),
    h('span', { className: 'count' }, String(getField(row, 'count') ?? 0)),
    iconButton('plus', `One more: ${getField(row, 'text')}`, step(1), 'icon small')
  ]
}

const openRows = note => rowsOf(note.id).filter(row => typeOf(note) === 'counter' || !getField(row, 'done'))

function noteInfo(note) {
  const rows = rowsOf(note.id)
  const shared = engine.isShared(note.id) && 'Shared'
  const count = openRows(note).length
  const progress = typeOf(note) === 'checklist' && rows.length > 0 && (count === 0 ? 'Done' : `${count} open`)
  const reminder = remindTime(note) > Date.now() && showTime(remindTime(note))
  const pictures = imagesOf(note.id).length
  const images = pictures > 0 && `${pictures} ${pictures === 1 ? 'image' : 'images'}`
  return [shared, reminder, images, progress].filter(Boolean).join(' \u00b7 ')
}

// Without a title the first words of the note stand in
function nameOf(note) {
  const words = titleOf(note) || (getField(note, 'body') ?? '').trim().split('\n')[0].replace(/^[#>\-*\s]+/, '').slice(0, 80) ||
    getField(rowsOf(note.id)[0] ?? { f: {} }, 'text') || (imagesOf(note.id).length > 0 && 'Image')
  return words || h('span', { className: 'untitled' }, 'Untitled')
}

// A text with the words of the search marked, for an element
function marked(text, words) {
  if (typeof text !== 'string') {
    return [text]
  }
  const parts = []
  let at = 0
  for (const [start, end] of marksIn(text, words)) {
    parts.push(text.slice(at, start), h('mark', {}, text.slice(start, end)))
    at = end
  }
  return [...parts, text.slice(at)].filter(Boolean)
}

// Where the words of the search are in a note, besides its name
function hits(note, words) {
  const name = nameOf(note)
  const lines = [...(getField(note, 'body') ?? '').split('\n'), ...rowsOf(note.id).map(row => getField(row, 'text') ?? ''), ...tagsOf(note).map(tag => `#${tag}`)]
  const found = linesWith(lines, words).filter(line => line !== name)
  return found.length > 0 && h('ul', { className: 'hits' }, ...found.map(line => h('li', {}, ...marked(line, words))))
}

function pinnedContent(note) {
  if (typeOf(note) === 'text') {
    const body = getField(note, 'body')
    return body && titleOf(note) ? h('div', { className: 'markdown' }, renderMarkdown(body.slice(0, 2000), { key: note.id, onTask: !getField(note, 'readOnly') && tickTask(note.id) })) : null
  }
  const readOnly = Boolean(getField(note, 'readOnly'))
  const rows = openRows(note).slice(0, PINNED_ROWS).map(row => h('li', { className: 'row' },
    typeOf(note) === 'checklist' && checkbox(row),
    h('span', { className: 'text' }, getField(row, 'text')),
    ...(typeOf(note) === 'counter' ? counterButtons(row) : [])))
  const content = h('ul', { className: 'rows' }, ...rows)
  if (readOnly) {
    content.querySelectorAll('input, button').forEach(control => { control.disabled = true })
    return content
  }
  content.append(h('li', {}, h('input', {
    className: 'add',
    placeholder: 'Add',
    'aria-label': `Add a row to ${titleOf(note) || 'this list'}`,
    'data-key': `add-${note.id}`,
    value: draftOf(note.id),
    oninput: event => keepDraft(note.id, event.target.value),
    onpaste: pasteRows(note.id),
    onkeydown: async event => {
      if (event.key === 'Enter' && event.target.value.trim()) {
        const text = event.target.value
        event.target.value = ''
        keepDraft(note.id, '')
        await addRows(note.id, text)
      }
    }
  })))
  return content
}

function buildEntry(note) {
  const info = noteInfo(note)
  const words = searchWords(search.value)
  const isSelected = selected?.has(note.id)
  const open = () => showBin ? null : selected ? toggleSelected(note.id) : openEditor(note.id)
  // Alt with up or down moves the note among those that are pinned like it
  const move = event => {
    const down = event.key === 'ArrowDown'
    if (!event.altKey || (!down && event.key !== 'ArrowUp')) {
      return
    }
    event.preventDefault()
    const group = visibleNotes().filter(other => isPinned(other) === isPinned(note)).map(other => other.id)
    const target = group[group.indexOf(note.id) + (down ? 1 : -1)]
    if (target && !showBin && !selected) {
      moveTo(sortedNotes(), note.id, target, down)
    }
  }
  return h('article', {
    className: 'note',
    'data-id': note.id,
    'data-group': String(isPinned(note)),
    onclick: event => {
      if ((event.ctrlKey || event.metaKey) && !showBin && !event.target.closest('input, a')) {
        toggleSelected(note.id)
      } else if (!event.target.closest('button, input, a') && !getSelection().toString()) {
        open()
      }
    }
  },
  h('h2', {},
    selected && h('input', { type: 'checkbox', className: 'pick', checked: isSelected, 'data-key': `pick-${note.id}`, 'aria-label': `Select ${titleOf(note) || 'this note'}`, onchange: () => toggleSelected(note.id) }),
    h('button', { type: 'button', 'data-key': `note-${note.id}`, 'aria-keyshortcuts': 'Alt+ArrowUp Alt+ArrowDown', onclick: event => event.ctrlKey || event.metaKey || open(), onkeydown: move, disabled: showBin }, ...marked(nameOf(note), words)),
    info && h('span', { className: 'note-info' }, info)),
  words.length > 0 ? hits(note, words) : !showBin && !selected && isPinned(note) && pinnedContent(note),
  showBin && h('div', { className: 'actions' },
    h('button', { type: 'button', className: 'text-button', onclick: () => change(note.id, { trashed: 0 }) }, 'Restore'),
    h('button', { type: 'button', className: 'text-button danger', onclick: () => deleteForGood([note]) }, 'Delete')))
}

const shownEntries = new Map()

function renderList() {
  const notes = visibleNotes()
  const focused = document.activeElement?.dataset?.key
  const place = [...list.children].findIndex(entry => entry.contains(document.activeElement))
  const wanted = notes.map(note => {
    const looks = JSON.stringify([showBin, selected && selected.has(note.id), searchWords(search.value), isDue(note), imagesOf(note.id).length, note.f, rowsOf(note.id).map(row => [row.id, row.f])])
    const shown = shownEntries.get(note.id)
    if (shown?.looks === looks) {
      return shown.entry
    }
    const entry = buildEntry(note)
    shownEntries.set(note.id, { looks, entry })
    return entry
  })
  const ids = new Set(notes.map(note => note.id))
  for (const id of shownEntries.keys()) {
    if (!ids.has(id)) {
      shownEntries.delete(id)
    }
  }
  if (wanted.length === 0) {
    wanted.push(emptyMessage())
  }
  if (wanted.length !== list.children.length || wanted.some((entry, i) => list.children[i] !== entry)) {
    list.replaceChildren(...wanted)
    if (place >= 0 && document.activeElement === document.body) {
      // If it is gone, to the one that took its place
      const next = (focused && list.querySelector(`[data-key="${focused}"]`)) ?? wanted[Math.min(place, wanted.length - 1)].querySelector('button:enabled') ?? $('menu')
      next.focus()
    }
  }
  list.querySelectorAll('.note > .markdown').forEach(text => text.classList.toggle('cut', text.scrollHeight > text.clientHeight))
}

function emptyMessage() {
  if (showBin) {
    return h('p', { className: 'empty' }, 'The bin is empty')
  }
  if (search.value.trim() || filter) {
    return h('p', { className: 'empty' }, 'Nothing found')
  }
  return h('div', { className: 'empty' }, 'No notes yet', h('div', { className: 'actions' },
    h('button', { type: 'button', className: 'text-button primary', onclick: () => createNote('checklist') }, 'New checklist'),
    h('button', { type: 'button', className: 'text-button', onclick: chooseBackup }, 'Import')))
}

function renderTags() {
  // The first way it is written counts for all
  const tags = [...Map.groupBy(sortedNotes().flatMap(allTagsOf), tag => tag.toLowerCase()).values()].map(([tag]) => tag).sort((a, b) => a.localeCompare(b))
  filter = tags.find(tag => isTag(tag, filter)) ?? null
  const looks = JSON.stringify([tags, filter, showBin])
  if ($('chips').dataset.looks === looks) {
    return
  }
  $('chips').dataset.looks = looks
  const hadFocus = $('chips').contains(document.activeElement)
  $('chips').replaceChildren(...(showBin || tags.length === 0 ? [] : [null, ...tags].map(tag => h('button', {
    type: 'button',
    className: 'chip',
    'aria-pressed': String(tag === filter),
    onclick: () => {
      filter = tag
      refreshNow()
    }
  }, tag ?? 'All'))))
  if (hadFocus) {
    $('chips').querySelector('[aria-pressed="true"]')?.focus()
  }
}

// Editor

let open = null
// Notes that wait for an image. An empty one is not deleted before it is there.
const receiving = new Set()

// The titles that notes had before they were changed, until the links to them are too. The toolbar window can close at
// any time, so this outlives it.
const readRenames = () => JSON.parse(localStorage.getItem('renames') ?? '{}')
const keepRenames = renames => localStorage.setItem('renames', JSON.stringify(renames))

function noteRename(id) {
  const renames = readRenames()
  if (!(id in renames)) {
    keepRenames({ ...renames, [id]: open.firstTitle })
  }
}

// What was left when a window closed. Another window may still be in the middle of typing: that one goes on from here.
async function finishRenames() {
  for (const [id, title] of Object.entries(readRenames())) {
    const now = titleOf(engine.get(id) ?? { f: {} })
    const { [id]: before, ...others } = readRenames()
    keepRenames(!now || now === title ? others : { ...others, [id]: now })
    await engine.renameLinks(title, now)
  }
}

async function deleteIfEmpty(id) {
  const note = engine.get(id)
  if (!note || titleOf(note) || getField(note, 'body') || receiving.has(id)) {
    return
  }
  // Whether the server has the note is only certain in what is stored: this window may have missed the last sync
  await engine.load()
  if (!receiving.has(id)) {
    await engine.discardEmpty(id)
  }
}

const isReadOnly = id => Boolean(getField(engine.get(id) ?? { f: {} }, 'readOnly'))

function openEditor(id, isNew = false) {
  finishEditor()
  const note = engine.get(id)
  const type = typeOf(note)
  open = { id, type, firstTitle: titleOf(note), cameFrom: [], rows: new Map(), markdown: type === 'text' && !isNew && Boolean(getField(note, 'body')) }

  const field = (tag, name, properties) => h(tag, {
    ...properties,
    oninput: event => change(id, { [name]: event.target.value })
  })
  open.title = field('input', 'title', { className: 'title', placeholder: 'Title', 'aria-label': 'Title' })
  open.title.addEventListener('input', () => noteRename(id))
  open.pin = iconButton('pin', 'Pin', () => change(id, { pinned: !isPinned(engine.get(id)) }))
  open.view = h('button', { type: 'button', className: 'text-button', onclick: toggleMarkdown })
  open.notice = h('p', { className: 'notice' })
  open.tags = h('input', {
    className: 'tags',
    placeholder: 'Tags, with commas',
    'aria-label': 'Tags',
    onchange: event => change(id, { tags: readTags(event.target.value) })
  })

  open.images = h('div', { className: 'images' })
  const content = h('div', { className: 'content' }, open.title, open.notice, open.images)
  if (type === 'text') {
    open.body = field('textarea', 'body', { className: 'body', placeholder: 'Write', 'aria-label': 'Text' })
    open.body.addEventListener('input', event => {
      const at = open.body.selectionEnd
      if (event.data === '[' && open.body.value.slice(at - 2, at) === '[[') {
        insertLink(true)
      }
    })
    open.preview = h('div', { className: 'markdown' })
    content.append(open.body, open.preview)
  } else {
    open.list = h('ul', { className: 'rows' })
    open.doneList = h('ul', { className: 'rows' })
    open.doneTitle = h('summary')
    open.done = h('details', { open: true }, open.doneTitle, open.doneList)
    open.add = h('textarea', {
      className: 'add',
      rows: 1,
      placeholder: 'Add',
      'aria-label': 'Add a row',
      value: draftOf(id),
      oninput: () => keepDraft(id, open.add.value),
      onkeydown: async event => {
        if (event.key === 'Enter') {
          event.preventDefault()
          const text = open.add.value
          open.add.value = ''
          keepDraft(id, '')
          await addRows(id, text)
        }
      },
      onpaste: pasteRows(id)
    })
    for (const rows of [open.list, open.doneList]) {
      makeSortable(rows, { handle: '.handle', onMove: (row, target, after) => isReadOnly(id) ? null : moveTo(rowsOf(id), row, target, after) })
    }
    content.append(open.list, open.add, open.done)
    // A new list begins with its title, so that is where a copied one is pasted
    open.title.addEventListener('paste', event => open.title.value || pasteRows(id)(event))
  }

  open.linked = h('div', { className: 'linked' })
  content.append(open.tags, open.linked)
  editor.replaceChildren(
    h('div', { className: 'bar' },
      iconButton('back', 'Back', goBack), h('span', { className: 'space' }),
      type === 'text' && open.view, open.pin,
      moreButton(id)),
    content)
  renderEditor()
  if (!open) {
    // Deleted in the meantime
    return
  }
  editor.showModal()
  placeMessage()
  if (isNew) {
    open.title.focus()
  } else {
    // Nothing is selected on opening, so a stray key changes nothing
    document.activeElement.blur()
  }
}

function toggleMarkdown() {
  open.markdown = !open.markdown
  renderEditor()
  if (!open.markdown) {
    open.body.focus()
  }
}

// Only what differs is touched, so the cursor stays where it is
function setValue(element, value) {
  if (element.value !== value) {
    const { selectionStart, selectionEnd } = element
    element.value = value
    if (document.activeElement === element) {
      element.setSelectionRange(selectionStart, selectionEnd)
    }
  }
}

function renderEditor() {
  const note = engine.get(open.id)
  if (!note || getField(note, 'gone') || isTrashed(note)) {
    closeEditor()
    return
  }
  if (typeOf(note) !== open.type) {
    // Made into a list or a text, here or on another device
    const { cameFrom } = open
    openEditor(open.id)
    if (open) {
      open.cameFrom = cameFrom
    }
    return
  }
  const readOnly = Boolean(getField(note, 'readOnly'))
  setValue(open.title, titleOf(note))
  if (document.activeElement !== open.tags) {
    open.tags.value = tagsOf(note).join(', ')
  }
  open.pin.setAttribute('aria-pressed', String(isPinned(note)))
  open.pin.title = isPinned(note) ? 'Unpin' : 'Pin'
  open.pin.setAttribute('aria-label', open.pin.title)
  open.title.readOnly = open.tags.readOnly = readOnly
  open.notice.textContent = [
    getField(note, 'conflictOf') && 'This note was changed on two devices at once. This is the earlier version.',
    readOnly && 'Read only. You can change that in the menu.'
  ].filter(Boolean).join(' ')
  open.notice.hidden = !open.notice.textContent
  showImages(engine, open.id, open.images, readOnly)
  showLinked()

  if (open.type === 'text') {
    const text = getField(note, 'body') ?? ''
    setValue(open.body, text)
    open.body.readOnly = readOnly
    open.body.hidden = open.markdown
    open.preview.hidden = !open.markdown
    open.view.textContent = open.markdown ? 'Edit' : 'View'
    if (open.markdown) {
      const key = open.preview.contains(document.activeElement) && document.activeElement.dataset.key
      open.preview.replaceChildren(renderMarkdown(text, { key: 'open', onTask: !readOnly && tickTask(open.id) }))
      if (key) {
        open.preview.querySelector(`[data-key="${key}"]`)?.focus()
      }
    }
    return
  }

  const rows = rowsOf(open.id)
  const isDone = row => open.type === 'checklist' && Boolean(getField(row, 'done'))
  const done = rows.filter(isDone)
  placeRows(open.list, rows.filter(row => !isDone(row)), readOnly)
  placeRows(open.doneList, done, readOnly)
  open.done.hidden = done.length === 0
  open.doneTitle.textContent = `Done (${done.length})`
  open.add.hidden = readOnly
  const ids = new Set(rows.map(row => row.id))
  for (const id of open.rows.keys()) {
    if (!ids.has(id)) {
      open.rows.delete(id)
    }
  }
}

function placeRows(list, rows, readOnly) {
  const wanted = rows.map(row => {
    const shown = open.rows.get(row.id) ?? buildRow(row)
    open.rows.set(row.id, shown)
    shown.element.classList.toggle('done', Boolean(getField(row, 'done')))
    setValue(shown.text, getField(row, 'text') ?? '')
    shown.text.readOnly = readOnly
    if (shown.box) {
      shown.box.checked = Boolean(getField(row, 'done'))
    } else {
      shown.element.querySelector('.count').textContent = String(getField(row, 'count') ?? 0)
    }
    shown.element.querySelectorAll('button, input').forEach(control => { control.disabled = readOnly })
    return shown.element
  })
  if (wanted.length !== list.children.length || wanted.some((element, i) => list.children[i] !== element)) {
    const focused = document.activeElement
    list.replaceChildren(...wanted)
    if (list.contains(focused)) {
      focused.focus()
    }
  }
}

function buildRow(row) {
  const { id } = row
  const box = open.type === 'checklist' ? checkbox(row) : null
  const text = h('textarea', {
    rows: 1,
    'aria-label': 'Row',
    oninput: event => change(id, { text: event.target.value }),
    onkeydown: event => {
      if (event.key === 'Enter') {
        event.preventDefault()
        open.add.focus()
      } else if (event.altKey && (event.key === 'ArrowUp' || event.key === 'ArrowDown')) {
        event.preventDefault()
        const down = event.key === 'ArrowDown'
        const next = down ? element.nextElementSibling : element.previousElementSibling
        if (next && !isReadOnly(getField(row, 'note'))) {
          moveTo(rowsOf(getField(row, 'note')), id, next.dataset.id, down)
        }
      }
    }
  })
  const element = h('li', { className: 'row', 'data-id': id },
    h('span', { className: 'handle', title: 'Drag to move, or Alt+Up and Alt+Down in the text' }, icon('handle')),
    box, text,
    ...(box ? [] : counterButtons(row)),
    iconButton('close', 'Delete row', () => deleteRow(engine.get(id)), 'icon small'))
  return { element, text, box }
}

// Sharing waits for a sync. Not a second time meanwhile.
let sharing = false

async function share(id) {
  let shared = id
  if (!engine.isShared(id)) {
    if (sharing || !await askToShare()) {
      return
    }
    sharing = true
    try {
      shared = await moveToShared(id)
    } finally {
      sharing = false
    }
    if (!shared) {
      return
    }
    refreshNow()
    openEditor(shared)
  }
  await showShareCode(engine, shared)
}

// Resolves to the new id of the note, or null when it was not shared
async function moveToShared(id) {
  const isHere = () => engine.records('note').some(note => note.id === id && !isTrashed(note))
  // Saves a row that is typed but not added yet, and removes a note that is still empty
  await closeEditor()
  if (!isHere()) {
    showMessage('There is nothing to share yet')
    return null
  }
  // Sharing moves the note as it is here, so what the other devices wrote into it has to be here first
  showMessage('Syncing…')
  const problem = await syncNow(engine)
  refreshNow()
  if (problem) {
    showMessage(problem === 'refused' ? 'Not shared: the server refused this code' : 'Not shared: the server can’t be reached')
    return null
  }
  const changedElsewhere = 'This note was deleted or shared on another device'
  if (!isHere()) {
    showMessage(changedElsewhere)
    return null
  }
  // It gets a new id, and so do its images
  const files = new Map()
  for (const image of engine.imagesOf(id)) {
    files.set(image.id, await engine.images.read(image.id))
  }
  if ([...files.values()].includes(undefined)) {
    showMessage('Some images are still loading. Try again in a moment.')
    return null
  }
  const newIds = new Map([...files.keys()].map(old => [old, newId()]))
  for (const [old, bytes] of files) {
    await engine.images.save(newIds.get(old), bytes)
  }
  // A sync can have come in while the files were copied
  if (!isHere()) {
    showMessage(changedElsewhere)
    return null
  }
  return engine.shareNote(id, newIds)
}

function noteMenu(id) {
  const note = engine.get(id)
  const done = rowsOf(id).filter(row => getField(row, 'done'))
  const readOnly = Boolean(getField(note, 'readOnly'))
  return [
    ['Copy text', async () => {
      await navigator.clipboard.writeText(plainText(engine.get(id)))
      showMessage('Copied')
    }],
    ['Share', () => share(id)],
    ['Remind me', () => askReminder(engine, id, (remind, repeat) => change(id, { remind, repeat })), remindTime(note) > 0 || undefined],
    null,
    !readOnly && ['Add image', () => chooseImage(id)],
    !readOnly && open.type === 'text' && !open.markdown && ['Link to a note', () => insertLink(false)],
    !readOnly && open.type !== 'counter' && (rowsOf(id).length > 0 || open.add?.value.trim() || rowsIn(getField(note, 'body') ?? '', true).length > 0) &&
      [open.type === 'text' ? 'Make it a checklist' : 'Make it a note', () => convert(id)],
    !readOnly && open.type !== 'text' && Boolean(rowsOf(id).length > 0 || open.add?.value.trim()) && ['Move rows', () => moveRows(id)],
    !readOnly && ['Older versions', () => showVersions(engine, id, refresh)],
    ['Read only', () => change(id, { readOnly: !readOnly }), readOnly],
    done.length > 0 && !readOnly && null,
    done.length > 0 && !readOnly && ['Uncheck all', async () => {
      await engine.updateAll(done.map(row => row.id), { done: false })
      refresh()
    }],
    done.length > 0 && !readOnly && ['Delete done rows', async () => {
      if (await ask({ title: `Delete ${done.length} ${done.length === 1 ? 'row' : 'rows'} for good?`, text: `${done.length === 1 ? 'It' : 'They'} can’t be brought back.`, action: 'Delete', danger: true })) {
        await engine.updateAll(done.map(row => row.id), { gone: true })
        refresh()
      }
    }],
    null,
    ['Delete', async () => {
      closeEditor()
      await moveToBin(id)
    }]
  ]
}

// A row that was typed but not confirmed with Enter
async function addTyped(id) {
  const text = open.add?.value ?? ''
  if (text.trim()) {
    open.add.value = ''
    keepDraft(id, '')
    await addRows(id, text)
  }
}

async function moveRows(id) {
  await addTyped(id)
  const type = typeOf(engine.get(id))
  const others = sortedNotes().filter(note => note.id !== id && typeOf(note) === type && !getField(note, 'readOnly'))
  askMove(rowsOf(id), others.map(note => [note.id, titleOf(note) || getField(rowsOf(note.id)[0] ?? { f: {} }, 'text') || 'Untitled']), async (rows, target) => {
    const list = target ?? (await engine.addNote(type, { tags: tagsOf(engine.get(id)) })).id
    const back = await engine.moveRows(rows.map(row => ({ id: row })), list)
    if (back.length === 0) {
      // Something else changed or removed them meanwhile
      if (!target) {
        await deleteIfEmpty(list)
      }
      refresh()
      showMessage('Nothing was moved')
      return
    }
    refresh()
    showMessage(target ? `Moved to ${titleOf(engine.get(target)) || 'the other list'}` : 'Moved to a new list', async () => {
      await engine.moveRows(back, id)
      if (!target) {
        await deleteIfEmpty(list)
      }
      refresh()
    })
  })
}

async function convert(id) {
  await addTyped(id)
  await convertNote(engine, id, refreshNow)
}

// The close event can come late, when the next note is already open, so that one must not be taken for the closed one
editor.addEventListener('close', () => editor.open || finishEditor())

function closeEditor() {
  editor.close()
  return finishEditor()
}

async function finishEditor() {
  if (!open) {
    return
  }
  const { id, add, firstTitle } = open
  open = null
  forgetImages()
  // A row that was typed but not confirmed with Enter
  if (add?.value.trim()) {
    keepDraft(id, '')
    await addRows(id, add.value)
  }
  // A new note that stayed empty is not worth keeping
  await deleteIfEmpty(id)
  const { [id]: title, ...others } = readRenames()
  if (title !== undefined) {
    keepRenames(others)
    await engine.renameLinks(title, titleOf(engine.get(id) ?? { f: {} }))
  }
  refresh()
}

// Images. They can be pasted or dropped anywhere, chosen in the menu, and without an open note they make a new one.

function chooseImage(id) {
  // The toolbar window closes when a file dialog opens
  if (isPopup) {
    openTab(`?image=${id}`)
    return
  }
  $('image-file').value = ''
  $('image-file').click()
}

async function takeImages(files) {
  if ($('question').open || $('viewer').open) {
    return
  }
  let id = open?.id
  if (id && getField(engine.get(id), 'readOnly')) {
    showMessage('This note is read only')
    return
  }
  const before = open
  id ??= (await engine.addNote('text', { tags: filter ? [filter] : [] })).id
  receiving.add(id)
  try {
    await addImages(engine, id, files)
  } finally {
    receiving.delete(id)
  }
  if (!before && !open) {
    leaveBin()
    refreshNow()
    openEditor(id)
  } else if (open?.id !== id) {
    // Closed while the image was made smaller
    await deleteIfEmpty(id)
    refresh()
  }
}

document.addEventListener('paste', event => {
  const files = [...event.clipboardData.files].filter(isImage)
  // A copied table or text can come with a picture of itself
  if (files.length > 0 && !event.clipboardData.getData('text/plain').trim()) {
    event.preventDefault()
    takeImages(files)
  }
})
document.addEventListener('dragover', event => event.dataTransfer.types.includes('Files') && event.preventDefault())
document.addEventListener('drop', event => {
  if (event.dataTransfer.types.includes('Files')) {
    event.preventDefault()
    const files = [...event.dataTransfer.files]
    if (files.some(isMarkdown)) {
      readFiles(files)
    } else {
      takeImages(files.filter(isImage))
    }
  }
})

// Backup

function chooseBackup() {
  // The toolbar window closes when a file dialog opens
  if (isPopup) {
    openTab('?import')
    return
  }
  $('file').value = ''
  $('file').click()
}

async function readFiles(files) {
  const texts = files.filter(isMarkdown)
  if (texts.length === 0) {
    await readBackup(files[0])
    return
  }
  const { count, failed } = await importMarkdown(engine, texts)
  tellBackground('changed')
  refresh()
  showMessage(failed > 0 ? `${countNotes(count)}, but something in the files can’t be read` : count > 0 ? countNotes(count) : 'Nothing new in this file')
}

const countNotes = count => `${count} ${count === 1 ? 'note' : 'notes'} imported`

async function readBackup(file) {
  let text = await file.text()
  if (needsPassword(text)) {
    const password = await ask({ title: 'Password', text: 'This backup is encrypted. Type its password.', action: 'Import', input: 'password', label: 'Password' })
    if (password === null) {
      return
    }
    text = await openTomatoBackup(text, password)
    if (text === null) {
      showMessage('Wrong password, or the file is damaged')
      return
    }
  }
  let count = await importBackup(engine, text, await backupKey())
  while (count === LOCKED) {
    const code = await ask({ title: 'Pairing code', text: 'This backup is encrypted with another pairing code than the one here. Paste that code.', action: 'Import', input: 'text', label: 'Pairing code' })
    if (code === null) {
      return
    }
    count = await importBackup(engine, text, await backupKey(code))
  }
  tellBackground('changed')
  refresh()
  showMessage(count === null ? 'This file is not a backup' : count === 0 ? 'Nothing new in this file' : countNotes(count))
}

// Page

function openTab(query = '') {
  window.open(`app.html${query}`)
  window.close()
}

function leaveBin() {
  showBin = false
  search.value = ''
}

function mainMenu() {
  const trashed = engine.records('note').filter(isTrashed)
  return [
    ...(showBin
      ? [
          ['Back to notes', () => { leaveBin(); refreshNow() }],
          trashed.length > 0 && ['Empty bin', () => deleteForGood(trashed)]
        ]
      : [
          visibleNotes().length > 1 && ['Select notes', () => select([])],
          ['Bin', () => { leaveBin(); showBin = true; refreshNow() }],
          ['Add shared note', async () => {
            await addShared(engine)
            refresh()
          }],
          ['Settings', () => showSettings({
            engine,
            isLinked: linked,
            openSync: () => isPopup && !linked() ? openTab('?sync') : showSync(),
            chooseBackup
          })]
        ]),
    isPopup && null,
    isPopup && ['Open beside the page', async () => {
      try {
        await chrome.sidePanel.open({ windowId })
        window.close()
      } catch {
        showMessage('This browser has no side panel')
      }
    }],
    isPopup && ['Open in a tab', () => openTab()]
  ]
}

let refreshing = false

function refresh() {
  if (!refreshing) {
    refreshing = true
    queueMicrotask(refreshNow)
  }
}

function refreshNow() {
  refreshing = false
  readRows()
  $('heading').textContent = showBin ? 'Bin' : 'Notes'
  renderTags()
  renderReminders()
  renderSelection()
  renderList()
  if (isFirstDue) {
    isFirstDue = false
    list.querySelector('.pick')?.focus()
  }
  if (open && editor.open) {
    renderEditor()
  }
}

async function clearOldBin() {
  // With a server the background script does it, once it has heard from the other devices
  if (!linked()) {
    await engine.emptyOldBin()
  }
  await engine.deleteLostRows()
  await cleanImages(engine, engine.images)
}

engine = await openNotes(refresh)
const linked = await startSync(engine.channel, state => {
  $('sync-state').textContent = state
  refreshSettings()
})
await clearOldBin()
await finishRenames()
$('menu').append(icon('menu'))
$('new').append(icon('plus'))
$('stop-selecting').append(icon('close'))
$('stop-selecting').addEventListener('click', () => select(null))
$('menu').addEventListener('click', () => openMenu($('menu'), mainMenu()))
$('new').addEventListener('click', () => openMenu($('new'), [
  ['Note', () => createNote('text')],
  ['Checklist', () => createNote('checklist')],
  ['Counter', () => createNote('counter')]
]))
$('file').addEventListener('change', () => $('file').files[0] && readFiles([...$('file').files]))
$('image-file').addEventListener('change', () => takeImages([...$('image-file').files]))
search.addEventListener('input', refresh)
makeSortable(list, {
  onMove: (id, target, after) => showBin || selected ? null : moveTo(sortedNotes(), id, target, after)
})
// Known before the menu is used: the panel only opens right after a click
const windowId = isPopup ? (await chrome.windows.getCurrent()).id : null
document.addEventListener('keydown', event => {
  if (event.key === 'Escape' && selected && !document.querySelector('dialog[open], .menu')) {
    // In the toolbar window this key would also close it
    event.preventDefault()
    select(null)
  }
  if (event.key === '/' && !selected && !event.target.closest('input, textarea, dialog')) {
    event.preventDefault()
    search.focus()
  }
})
refreshNow()
// A reminder can become due while this is open
setInterval(refresh, 30_000)
backupIfDue(engine)

if (location.search === '?sync') {
  history.replaceState(null, '', 'app.html')
  showSync()
} else if (location.search === '?import') {
  // Browsers only open a file dialog after a click
  history.replaceState(null, '', 'app.html')
  ask({ title: 'Import', text: 'A backup of this app or of Tomato Notes, Markdown files (.md), or a zip of them.', action: 'Choose file' }).then(yes => yes && chooseBackup())
} else if (location.search.startsWith('?image=')) {
  const id = location.search.slice(7)
  history.replaceState(null, '', 'app.html')
  if (engine.records('note').some(note => note.id === id)) {
    openEditor(id)
    showMessage('Paste or drop an image, or choose one in the menu')
  }
}
