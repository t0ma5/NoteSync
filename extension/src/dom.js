// Small helpers for building the page: elements, icons, menus, questions, the snackbar and dragging
const ICONS = {
  menu: 'M12 5h.01M12 12h.01M12 19h.01',
  pin: 'M9 4h6l-1 6 3 3H7l3-3zM12 13v7',
  close: 'M6 6l12 12M18 6L6 18',
  back: 'M19 12H5M11 6l-6 6 6 6',
  handle: 'M9 6h.01M15 6h.01M9 12h.01M15 12h.01M9 18h.01M15 18h.01',
  plus: 'M12 5v14M5 12h14',
  minus: 'M5 12h14'
}

export function h(tag, properties = {}, ...children) {
  const element = document.createElement(tag)
  for (const [name, value] of Object.entries(properties)) {
    if (name.startsWith('on')) {
      element.addEventListener(name.slice(2), value)
    } else if (name in element) {
      element[name] = value
    } else if (value !== undefined && value !== false) {
      element.setAttribute(name, value)
    }
  }
  element.append(...children.filter(child => child !== null && child !== undefined && child !== false))
  return element
}

export function icon(name) {
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg')
  svg.setAttribute('viewBox', '0 0 24 24')
  svg.setAttribute('aria-hidden', 'true')
  svg.classList.toggle('dots', name === 'menu' || name === 'handle')
  const path = document.createElementNS('http://www.w3.org/2000/svg', 'path')
  path.setAttribute('d', ICONS[name])
  svg.append(path)
  return svg
}

export function iconButton(name, label, onclick, className = 'icon') {
  return h('button', { type: 'button', className, title: label, 'aria-label': label, onclick }, icon(name))
}

// The menu that is open, and the button that was pressed while its menu was open
let shownMenu = null
let pressed = null
document.addEventListener('pointerdown', event => { pressed = shownMenu?.button.contains(event.target) ? shownMenu.button : null }, true)
document.addEventListener('keydown', () => { pressed = null }, true)

// items: [label, action, checked?] or null for a divider
export function openMenu(button, items) {
  // The press on the button has closed its menu already, the click must not open it again
  if (pressed === button) {
    pressed = null
    return
  }
  const menu = h('div', { className: 'menu', popover: 'auto', role: 'menu' })
  for (const item of items.filter((entry, i) => entry !== false && !(entry === null && i === 0))) {
    if (item === null) {
      menu.append(h('hr'))
      continue
    }
    const [label, action, checked] = item
    menu.append(h('button', {
      type: 'button',
      role: checked === undefined ? 'menuitem' : 'menuitemcheckbox',
      'aria-checked': checked === undefined ? undefined : String(checked),
      onclick: () => {
        menu.hidePopover()
        action()
      }
    }, label))
  }
  menu.addEventListener('beforetoggle', event => {
    const opens = event.newState === 'open'
    if (opens) {
      shownMenu = { menu, button }
    } else if (shownMenu?.menu === menu) {
      shownMenu = null
    }
    button.setAttribute('aria-expanded', String(shownMenu?.button === button))
  })
  menu.addEventListener('toggle', event => {
    if (event.newState === 'closed') {
      menu.remove()
    }
  })
  menu.addEventListener('keydown', event => {
    const buttons = [...menu.querySelectorAll('button')]
    const at = buttons.indexOf(document.activeElement)
    const next = { ArrowDown: (at + 1) % buttons.length, ArrowUp: at - 1, Home: 0, End: -1 }[event.key]
    if (next !== undefined) {
      event.preventDefault()
      buttons.at(next).focus()
    }
  })
  // Inside an open dialog the menu has to belong to it, everything else can't be clicked
  const parent = button.closest('dialog') ?? document.body
  parent.append(menu)
  menu.showPopover()
  const place = button.getBoundingClientRect()
  const { width, height } = menu.getBoundingClientRect()
  menu.style.left = `${Math.max(8, Math.min(place.right - width, innerWidth - width - 8))}px`
  menu.style.top = `${Math.max(8, Math.min(place.bottom + 4, innerHeight - height - 8))}px`
  menu.querySelector('button').focus()
}

// Shows content in the box for questions; returns what closes it
export function showBox(...content) {
  const dialog = document.getElementById('question')
  const hadMessage = dialog.contains(bar)
  dialog.replaceChildren(...content)
  if (!dialog.open) {
    dialog.showModal()
  }
  // One from before stays behind the box: in front it could cover the buttons
  if (hadMessage) {
    placeMessage()
  }
  return () => dialog.close()
}

// A field with its label above it
export const labelled = (label, field) => h('label', { className: 'form' }, h('span', {}, label), field)

// Resolves to the typed text (or true without an input), or null when cancelled. label: what to type.
// danger: something is lost for good.
export function ask({ title, text, action, input, label, danger }) {
  const dialog = document.getElementById('question')
  return new Promise(resolve => {
    // Answers at once: the close event can come late, even after the next question was opened
    const finish = result => {
      dialog.removeEventListener('close', closed)
      dialog.close()
      resolve(result)
    }
    const closed = () => dialog.open || finish(null)
    const field = input && h('input', { type: input, autocomplete: 'off' })
    dialog.replaceChildren(h('form', {
      method: 'dialog',
      onsubmit: event => {
        event.preventDefault()
        finish(field ? field.value : true)
      }
    },
    h('h2', {}, title),
    h('p', {}, text),
    field && labelled(label, field),
    h('div', { className: 'actions' },
      h('button', { type: 'button', className: 'text-button', onclick: () => finish(null) }, 'Cancel'),
      h('button', { className: `text-button primary ${danger ? 'danger' : ''}` }, action))))
    dialog.addEventListener('close', closed)
    dialog.showModal()
  })
}

// Kept here, because it moves into an open dialog and is dropped when that one is filled again
const bar = document.getElementById('snackbar')
let snackbarTimer
let isShown = false
let hold = () => {}
let goOn = () => {}
// Only a mouse can rest on it. A finger never "leaves", and the message would stay for ever.
bar.addEventListener('pointerenter', event => event.pointerType === 'mouse' && hold())
bar.addEventListener('pointerleave', event => event.pointerType === 'mouse' && goOn())
bar.addEventListener('focusin', () => hold())
bar.addEventListener('focusout', () => goOn())

// Call it too when what "Undo" would bring back is gone for good
export function clearMessage() {
  clearTimeout(snackbarTimer)
  isShown = false
  if (bar.isConnected && bar.matches(':popover-open')) {
    bar.hidePopover()
  }
}

// Inside the dialog that is on top, or it could not be clicked. They are in this order in the page.
export function placeMessage() {
  if (!isShown) {
    return
  }
  const parent = [...document.querySelectorAll('dialog[open]')].at(-1) ?? document.body
  parent.append(bar)
  if (!bar.matches(':popover-open')) {
    bar.showPopover()
  }
}

// The dialog goes, the message and its "Undo" stay for the rest of their time
document.addEventListener('close', event => (event.target.contains(bar) || !bar.isConnected) && placeMessage(), true)

export function showMessage(text, undo) {
  clearMessage()
  bar.replaceChildren(h('span', {}, text))
  if (undo) {
    bar.append(h('button', {
      type: 'button',
      onclick: () => {
        clearMessage()
        undo()
      }
    }, 'Undo'))
  }
  bar.popover = 'manual'
  isShown = true
  placeMessage()
  const wait = () => {
    clearTimeout(snackbarTimer)
    snackbarTimer = setTimeout(clearMessage, undo ? 5000 : 4000)
  }
  // Nobody loses "Undo" while on the way to it
  hold = () => clearTimeout(snackbarTimer)
  goOn = () => isShown && wait()
  wait()
}

// Drag and drop inside one container. Items carry data-id and data-group; they only move within their group.
export function makeSortable(container, { handle, onMove }) {
  let dragged = null
  const clear = () => container.querySelectorAll('.drop-before, .drop-after').forEach(item => item.classList.remove('drop-before', 'drop-after'))
  const place = event => {
    const target = event.target.closest?.('[data-id]')
    if (!dragged || !target || target === dragged || !container.contains(target) || target.dataset.group !== dragged.dataset.group) {
      return null
    }
    const box = target.getBoundingClientRect()
    return { target, after: event.clientY > box.top + box.height / 2 }
  }

  container.addEventListener('pointerdown', event => {
    const item = event.target.closest('[data-id]')
    if (item) {
      item.draggable = handle ? Boolean(event.target.closest(handle)) : !event.target.closest('input, textarea')
    }
  })
  container.addEventListener('dragstart', event => {
    dragged = event.target.closest?.('[data-id]')
    if (dragged) {
      event.dataTransfer.effectAllowed = 'move'
      event.dataTransfer.setData('application/x-notesync', dragged.dataset.id)
      dragged.classList.add('dragging')
    }
  })
  container.addEventListener('dragover', event => {
    clear()
    const spot = place(event)
    if (spot) {
      event.preventDefault()
      spot.target.classList.add(spot.after ? 'drop-after' : 'drop-before')
    }
  })
  container.addEventListener('drop', event => {
    const spot = place(event)
    if (spot) {
      event.preventDefault()
      onMove(dragged.dataset.id, spot.target.dataset.id, spot.after)
    }
  })
  container.addEventListener('dragend', () => {
    dragged?.classList.remove('dragging')
    dragged = null
    clear()
  })
}
