import { compareOrder, getField, orderBetween } from '../shared/records.js'
import { importBackup, makeBackup, needsPassword, openTomatoBackup } from './backup.js'
import { ask, h, icon, iconButton, makeSortable, openMenu, showMessage } from './dom.js'
import { renderMarkdown } from './markdown.js'
import { openNotes } from './storage.js'

const TILE_ROWS = 8
const BIN_DAYS = 30
const TYPE_NAMES = { text: 'Note', checklist: 'Checklist', counter: 'Counter' }

const $ = id => document.getElementById(id)
const grid = $('grid')
const editor = $('editor')
const search = $('search')

let engine
let filter = 'all'
let showBin = false

// Reading

const typeOf = note => getField(note, 'type') ?? 'text'
const titleOf = note => getField(note, 'title') ?? ''
const tagsOf = note => getField(note, 'tags') ?? []
const isTrashed = note => Boolean(getField(note, 'trashed'))
const isPinned = note => Boolean(getField(note, 'pinned'))

let rowsByNote = new Map()
const rowsOf = id => rowsByNote.get(id) ?? []

function readRows() {
  rowsByNote = Map.groupBy(engine.records('item').sort(compareOrder), item => getField(item, 'note'))
}

const sortedNotes = () => engine.records('note').filter(note => !isTrashed(note))
  .sort((a, b) => Number(isPinned(b)) - Number(isPinned(a)) || compareOrder(a, b))

function visibleNotes() {
  const words = search.value.trim().toLowerCase()
  const notes = showBin
    ? engine.records('note').filter(isTrashed).sort((a, b) => getField(b, 'trashed') - getField(a, 'trashed'))
    : sortedNotes()
  return notes.filter(note => {
    if (!showBin && filter !== 'all' && !(filter === 'pinned' ? isPinned(note) : filter.startsWith('#') ? tagsOf(note).includes(filter.slice(1)) : typeOf(note) === filter)) {
      return false
    }
    return !words || [titleOf(note), getField(note, 'body') ?? '', ...tagsOf(note), ...rowsOf(note.id).map(row => getField(row, 'text') ?? '')]
      .some(text => text.toLowerCase().includes(words))
  })
}

// Writing. Typing is saved shortly after the last key, and at once when a field or the page is left.

const waiting = new Map()

function saveLater(key, write) {
  clearTimeout(waiting.get(key)?.timer)
  waiting.set(key, { write, timer: setTimeout(() => saveNow(key), 400) })
}

async function saveNow(key) {
  const change = waiting.get(key)
  if (change) {
    clearTimeout(change.timer)
    waiting.delete(key)
    await change.write()
    refresh()
  }
}

const saveAllNow = () => Promise.all([...waiting.keys()].map(saveNow))

async function change(id, values) {
  await engine.update(id, values)
  refresh()
}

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
  await saveAllNow()
  const orders = engine.records('note').map(note => getField(note, 'order') ?? '').filter(Boolean).sort()
  const tags = filter.startsWith('#') ? [filter.slice(1)] : []
  const note = await engine.create('note', {
    type, title: '', ...(type === 'text' ? { body: '' } : {}), tags, pinned: false, order: orderBetween('', orders[0] ?? null), created: Date.now(), trashed: 0
  })
  leaveBin()
  refreshNow()
  openEditor(note.id, true)
}

async function addRows(noteId, text) {
  const type = typeOf(engine.get(noteId))
  let last = rowsOf(noteId).map(row => getField(row, 'order') ?? '').sort().at(-1) ?? ''
  for (const line of text.split('\n').map(part => part.trim()).filter(Boolean)) {
    last = orderBetween(last, null)
    await engine.create('item', { note: noteId, text: line, ...(type === 'counter' ? { count: 0 } : { done: false }), order: last, created: Date.now() })
  }
  refreshNow()
}

async function deleteRow(row) {
  const values = Object.fromEntries(Object.entries(row.f).map(([name, [value]]) => [name, value]))
  await engine.update(row.id, { gone: true })
  refresh()
  showMessage('Row deleted', async () => {
    await engine.create('item', values)
    refresh()
  })
}

async function moveToBin(id) {
  await change(id, { trashed: Date.now() })
  showMessage('Moved to the recycle bin', () => change(id, { trashed: 0 }))
}

async function deleteForGood(notes) {
  const text = notes.length === 1 ? `“${titleOf(notes[0]) || 'Untitled'}” will be gone for good.` : `${notes.length} notes will be gone for good.`
  if (await ask({ title: 'Delete for good?', text, action: 'Delete' })) {
    for (const note of notes) {
      await engine.delete(note.id)
    }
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

// Tiles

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

function tileRows(note) {
  const rows = rowsOf(note.id)
  if (typeOf(note) === 'counter') {
    return rows.slice(0, TILE_ROWS).map(row => h('li', { className: 'row' }, h('span', { className: 'text' }, getField(row, 'text')), ...counterButtons(row)))
  }
  return rows.filter(row => !getField(row, 'done')).slice(0, TILE_ROWS)
    .map(row => h('li', { className: 'row' }, checkbox(row), h('span', { className: 'text' }, getField(row, 'text'))))
}

function tileInfo(note) {
  const rows = rowsOf(note.id)
  const open = typeOf(note) === 'counter' ? rows.length : rows.filter(row => !getField(row, 'done')).length
  return [
    open > TILE_ROWS && `${open - TILE_ROWS} more`,
    rows.length > open && `${rows.length - open} done`,
    ...tagsOf(note).map(tag => `#${tag}`)
  ].filter(Boolean).join(' · ')
}

function buildTile(note) {
  const type = typeOf(note)
  const info = tileInfo(note)
  const editable = !showBin && !getField(note, 'readOnly')
  const markdown = type === 'text' && getField(note, 'body')
    ? h('div', { className: 'markdown' }, renderMarkdown(getField(note, 'body').slice(0, 2000)))
    : null
  const open = () => showBin ? null : openEditor(note.id)
  const tile = h('article', {
    className: 'tile',
    'data-id': note.id,
    'data-group': String(isPinned(note)),
    onclick: event => {
      if (!event.target.closest('button, input, a') && !getSelection().toString()) {
        open()
      }
    }
  },
  h('h2', {},
    h('button', { type: 'button', onclick: open, disabled: showBin }, titleOf(note) || h('span', { className: 'untitled' }, 'Untitled')),
    isPinned(note) && icon('pin')),
  markdown,
  type !== 'text' && h('ul', { className: 'rows' }, ...tileRows(note)),
  type !== 'text' && editable && h('input', {
    className: 'add',
    placeholder: 'Add a row',
    'aria-label': `Add a row to ${titleOf(note) || 'this list'}`,
    'data-key': `add-${note.id}`,
    onkeydown: async event => {
      if (event.key === 'Enter' && event.target.value.trim()) {
        const text = event.target.value
        event.target.value = ''
        await addRows(note.id, text)
      }
    }
  }),
  info && h('p', { className: 'note-info' }, info),
  showBin && h('div', { className: 'bin-actions' },
    h('button', { type: 'button', onclick: () => change(note.id, { trashed: 0 }) }, 'Restore'),
    h('button', { type: 'button', onclick: () => deleteForGood([note]) }, 'Delete for good')))
  if (!editable) {
    tile.querySelectorAll('.rows input, .rows button').forEach(control => { control.disabled = true })
  }
  return tile
}

const shownTiles = new Map()
const TILE_GAP = 12
const tileSizes = new ResizeObserver(entries => {
  for (const { target } of entries) {
    target.style.gridRowEnd = `span ${Math.ceil(target.offsetHeight) + TILE_GAP}`
  }
})

function renderGrid() {
  const notes = visibleNotes()
  const focused = document.activeElement?.dataset?.key
  const wanted = notes.map(note => {
    const looks = JSON.stringify([showBin, note.f, rowsOf(note.id).map(row => [row.id, row.f])])
    const shown = shownTiles.get(note.id)
    if (shown?.looks === looks) {
      return shown.tile
    }
    const tile = buildTile(note)
    // What is being typed into the tile stays there
    const [before, after] = [shown?.tile, tile].map(element => element?.querySelector('.add'))
    if (before && after) {
      after.value = before.value
    }
    if (shown) {
      tileSizes.unobserve(shown.tile)
    }
    tileSizes.observe(tile)
    shownTiles.set(note.id, { looks, tile })
    return tile
  })
  const ids = new Set(notes.map(note => note.id))
  for (const id of shownTiles.keys()) {
    if (!ids.has(id)) {
      tileSizes.unobserve(shownTiles.get(id).tile)
      shownTiles.delete(id)
    }
  }
  if (wanted.length === 0) {
    wanted.push(emptyMessage())
  }
  if (wanted.length !== grid.children.length || wanted.some((tile, i) => grid.children[i] !== tile)) {
    grid.replaceChildren(...wanted)
    if (focused && document.activeElement === document.body) {
      grid.querySelector(`[data-key="${focused}"]`)?.focus()
    }
  }
  grid.querySelectorAll('.tile .markdown').forEach(text => text.classList.toggle('cut', text.scrollHeight > text.clientHeight))
}

function emptyMessage() {
  if (showBin) {
    return h('p', { className: 'empty' }, 'The recycle bin is empty')
  }
  if (search.value.trim() || filter !== 'all') {
    return h('p', { className: 'empty' }, 'Nothing found')
  }
  return h('div', { className: 'empty' }, 'No notes yet', h('br'),
    h('button', { type: 'button', className: 'filled', onclick: () => createNote('checklist') }, 'New checklist'), ' ',
    h('button', { type: 'button', onclick: chooseBackup }, 'Import from Tomato Notes'))
}

function renderChips() {
  const notes = sortedNotes()
  const tags = [...new Set(notes.flatMap(tagsOf))].sort((a, b) => a.localeCompare(b))
  const types = Object.keys(TYPE_NAMES).filter(type => notes.some(note => typeOf(note) === type))
  const chips = [
    ['all', 'All'],
    ...(notes.some(isPinned) ? [['pinned', 'Pinned']] : []),
    ...(types.length > 1 ? types.map(type => [type, TYPE_NAMES[type]]) : []),
    ...tags.map(tag => [`#${tag}`, `#${tag}`])
  ]
  if (!chips.some(([value]) => value === filter)) {
    filter = 'all'
  }
  const looks = JSON.stringify([chips, filter, showBin])
  if ($('chips').dataset.looks === looks) {
    return
  }
  $('chips').dataset.looks = looks
  const hadFocus = $('chips').contains(document.activeElement)
  $('chips').replaceChildren(...(showBin || chips.length === 1 ? [] : chips.map(([value, label]) => h('button', {
    type: 'button',
    className: 'chip',
    'aria-pressed': String(value === filter),
    onclick: () => {
      filter = value
      refreshNow()
    }
  }, label))))
  if (hadFocus) {
    $('chips').querySelector('[aria-pressed="true"]')?.focus()
  }
}

// Editor

let open = null

function openEditor(id, isNew = false) {
  finishEditor()
  const note = engine.get(id)
  const type = typeOf(note)
  open = { id, type, rows: new Map(), markdown: type === 'text' && !isNew && Boolean(getField(note, 'body')) }

  const field = (tag, name, properties) => h(tag, {
    ...properties,
    oninput: event => saveLater(`${id} ${name}`, () => engine.update(id, { [name]: event.target.value })),
    onblur: () => saveNow(`${id} ${name}`)
  })
  open.title = field('input', 'title', { className: 'title', placeholder: 'Title', 'aria-label': 'Title' })
  open.pin = iconButton('pin', 'Pin', () => change(id, { pinned: !isPinned(engine.get(id)) }))
  open.view = h('button', { type: 'button', onclick: toggleMarkdown })
  open.notice = h('p', { className: 'notice' })
  open.tags = h('input', {
    className: 'tags',
    placeholder: 'Tags, separated by commas',
    'aria-label': 'Tags',
    onchange: event => change(id, { tags: [...new Set(event.target.value.split(',').map(tag => tag.trim().replace(/^#/, '')).filter(Boolean))] })
  })

  const content = h('div', { className: 'content' }, open.notice)
  if (type === 'text') {
    open.body = field('textarea', 'body', { className: 'body', placeholder: 'Write something. Markdown works.', 'aria-label': 'Text' })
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
      placeholder: 'Add a row',
      'aria-label': 'Add a row',
      onkeydown: async event => {
        if (event.key === 'Enter') {
          event.preventDefault()
          const text = open.add.value
          open.add.value = ''
          await addRows(id, text)
        }
      },
      onpaste: async event => {
        const text = event.clipboardData.getData('text')
        if (text.includes('\n')) {
          event.preventDefault()
          await addRows(id, text)
        }
      }
    })
    for (const list of [open.list, open.doneList]) {
      makeSortable(list, { handle: '.handle', onMove: (row, target, after) => moveTo(rowsOf(id), row, target, after) })
    }
    content.append(open.list, open.add, open.done)
  }

  editor.replaceChildren(
    h('div', { className: 'bar' }, open.title, type === 'text' && open.view, open.pin,
      iconButton('menu', 'More', event => openMenu(event.currentTarget, noteMenu(id))),
      iconButton('close', 'Close', () => closeEditor())),
    content, open.tags)
  renderEditor()
  editor.showModal()
  if (isNew) {
    open.title.focus()
  } else {
    // Nothing is selected on opening, so a stray key changes nothing
    document.activeElement.blur()
  }
}

async function toggleMarkdown() {
  await saveAllNow()
  open.markdown = !open.markdown
  renderEditor()
  if (!open.markdown) {
    open.body.focus()
  }
}

// Only what differs is touched, so the cursor stays where it is
function setValue(element, key, value) {
  if (!waiting.has(key) && element.value !== value) {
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
  const readOnly = Boolean(getField(note, 'readOnly'))
  setValue(open.title, `${open.id} title`, titleOf(note))
  if (document.activeElement !== open.tags) {
    open.tags.value = tagsOf(note).join(', ')
  }
  open.pin.setAttribute('aria-pressed', String(isPinned(note)))
  open.pin.title = isPinned(note) ? 'Unpin' : 'Pin'
  open.pin.setAttribute('aria-label', open.pin.title)
  open.pin.style.color = isPinned(note) ? 'var(--red-text)' : ''
  open.title.readOnly = open.tags.readOnly = readOnly
  open.notice.textContent = [
    getField(note, 'conflictOf') && 'This note was changed on two devices at once. This is the earlier version.',
    readOnly && 'Read only. You can change that in the menu.'
  ].filter(Boolean).join(' ')
  open.notice.hidden = !open.notice.textContent

  if (open.type === 'text') {
    const text = getField(note, 'body') ?? ''
    setValue(open.body, `${open.id} body`, text)
    open.body.readOnly = readOnly
    open.body.hidden = open.markdown
    open.preview.hidden = !open.markdown
    open.view.textContent = open.markdown ? 'Edit' : 'Markdown view'
    if (open.markdown) {
      open.preview.replaceChildren(renderMarkdown(text))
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
    setValue(shown.text, `${row.id} text`, getField(row, 'text') ?? '')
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
    oninput: event => saveLater(`${id} text`, () => engine.update(id, { text: event.target.value })),
    onblur: () => saveNow(`${id} text`),
    onkeydown: event => {
      if (event.key === 'Enter') {
        event.preventDefault()
        open.add.focus()
      } else if (event.altKey && (event.key === 'ArrowUp' || event.key === 'ArrowDown')) {
        event.preventDefault()
        const down = event.key === 'ArrowDown'
        const next = down ? element.nextElementSibling : element.previousElementSibling
        if (next) {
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

function noteMenu(id) {
  const note = engine.get(id)
  const done = rowsOf(id).filter(row => getField(row, 'done'))
  const readOnly = Boolean(getField(note, 'readOnly'))
  return [
    ['Copy text', async () => {
      await saveAllNow()
      await navigator.clipboard.writeText(plainText(engine.get(id)))
      showMessage('Copied')
    }],
    ['Read only', () => change(id, { readOnly: !readOnly }), readOnly],
    done.length > 0 && !readOnly && null,
    done.length > 0 && !readOnly && ['Uncheck all', async () => {
      await engine.updateAll(done.map(row => row.id), { done: false })
      refresh()
    }],
    done.length > 0 && !readOnly && ['Delete done rows', async () => {
      if (await ask({ title: 'Delete done rows?', text: `${done.length} ${done.length === 1 ? 'row' : 'rows'} will be gone for good.`, action: 'Delete' })) {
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

// The close event can come late, when the next note is already open, so that one must not be taken for the closed one
editor.addEventListener('close', () => editor.open || finishEditor())

function closeEditor() {
  editor.close()
  finishEditor()
}

async function finishEditor() {
  if (!open) {
    return
  }
  const { id, add } = open
  open = null
  await saveAllNow()
  // A row that was typed but not confirmed with Enter
  if (add?.value.trim()) {
    await addRows(id, add.value)
  }
  const note = engine.get(id)
  // A new note that stayed empty is not worth keeping
  if (note && !getField(note, 'gone') && !titleOf(note) && !getField(note, 'body') && rowsOf(id).length === 0) {
    await engine.delete(id)
  }
  refresh()
}

editor.addEventListener('pointerdown', event => {
  if (event.target === editor) {
    const box = editor.getBoundingClientRect()
    if (event.clientX < box.left || event.clientX > box.right || event.clientY < box.top || event.clientY > box.bottom) {
      closeEditor()
    }
  }
})

// Backup

function chooseBackup() {
  $('file').value = ''
  $('file').click()
}

async function readBackup(file) {
  let text = await file.text()
  if (needsPassword(text)) {
    const password = await ask({ title: 'Password', text: 'This backup is encrypted. Type its password.', action: 'Import', input: 'password' })
    if (password === null) {
      return
    }
    text = await openTomatoBackup(text, password)
    if (text === null) {
      showMessage('Wrong password, or the file is damaged')
      return
    }
  }
  const count = await importBackup(engine, text)
  refresh()
  showMessage(count === null ? 'This file is not a backup' : count === 0 ? 'Nothing new in this backup' : `${count} ${count === 1 ? 'note' : 'notes'} imported`)
}

function saveBackup() {
  const url = URL.createObjectURL(new Blob([makeBackup(engine)], { type: 'application/json' }))
  h('a', { href: url, download: `tomato-notes-${new Date().toLocaleDateString('sv')}.json` }).click()
  setTimeout(() => URL.revokeObjectURL(url), 10_000)
}

// Page

function leaveBin() {
  showBin = false
  search.value = ''
}

function mainMenu() {
  const theme = localStorage.getItem('theme') ?? 'dark'
  const setTheme = value => () => {
    localStorage.setItem('theme', value)
    document.documentElement.dataset.theme = value
  }
  const trashed = engine.records('note').filter(isTrashed)
  return [
    showBin
      ? ['Back to notes', () => { leaveBin(); refreshNow() }]
      : ['Recycle bin', () => { leaveBin(); showBin = true; refreshNow() }],
    showBin && trashed.length > 0 && ['Empty recycle bin', () => deleteForGood(trashed)],
    null,
    ['Import backup', chooseBackup],
    ['Save backup', saveBackup],
    null,
    ['Dark theme', setTheme('dark'), theme === 'dark'],
    ['Light theme', setTheme('light'), theme === 'light'],
    ['System theme', setTheme('system'), theme === 'system']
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
  $('heading').textContent = showBin ? 'Recycle bin' : 'Notes'
  renderChips()
  renderGrid()
  if (open && editor.open) {
    renderEditor()
  }
}

async function clearOldBin() {
  const limit = Date.now() - BIN_DAYS * 86400_000
  for (const note of engine.records('note')) {
    if (isTrashed(note) && getField(note, 'trashed') < limit) {
      await engine.delete(note.id)
    }
  }
}

engine = await openNotes(refresh)
await clearOldBin()
$('menu').append(icon('menu'))
$('menu').addEventListener('click', () => openMenu($('menu'), mainMenu()))
$('new').addEventListener('click', () => openMenu($('new'), [
  ['Checklist', () => createNote('checklist')],
  ['Text note', () => createNote('text')],
  ['Counter', () => createNote('counter')]
]))
$('file').addEventListener('change', () => $('file').files[0] && readBackup($('file').files[0]))
search.addEventListener('input', refresh)
makeSortable(grid, {
  horizontal: !document.documentElement.classList.contains('popup'),
  onMove: (id, target, after) => showBin ? null : moveTo(sortedNotes(), id, target, after)
})
document.addEventListener('keydown', event => {
  if (event.key === '/' && !event.target.closest('input, textarea, dialog')) {
    event.preventDefault()
    search.focus()
  }
})
document.addEventListener('visibilitychange', () => document.visibilityState === 'hidden' && saveAllNow())
addEventListener('pagehide', saveAllNow)
refreshNow()
