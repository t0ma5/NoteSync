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

// items: [label, action, checked?] or null for a divider
export function openMenu(button, items) {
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
  menu.addEventListener('toggle', event => {
    if (event.newState === 'closed') {
      menu.remove()
    }
  })
  menu.addEventListener('keydown', event => {
    const step = { ArrowDown: 1, ArrowUp: -1 }[event.key]
    if (step) {
      event.preventDefault()
      const buttons = [...menu.querySelectorAll('button')]
      buttons.at((buttons.indexOf(document.activeElement) + step) % buttons.length).focus()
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
  dialog.replaceChildren(...content)
  if (!dialog.open) {
    dialog.showModal()
  }
  return () => dialog.close()
}

// Resolves to the typed text (or true without an input), or null when cancelled
export function ask({ title, text, action, input }) {
  const dialog = document.getElementById('question')
  return new Promise(resolve => {
    // Answers at once: the close event can come late, even after the next question was opened
    const finish = result => {
      dialog.removeEventListener('close', closed)
      dialog.close()
      resolve(result)
    }
    const closed = () => dialog.open || finish(null)
    const field = input && h('input', { type: input, 'aria-label': title, autocomplete: 'off' })
    dialog.replaceChildren(h('form', {
      method: 'dialog',
      onsubmit: event => {
        event.preventDefault()
        finish(field ? field.value : true)
      }
    },
    h('h2', {}, title),
    h('p', {}, text),
    field,
    h('div', { className: 'actions' },
      h('button', { type: 'button', className: 'text-button', onclick: () => finish(null) }, 'Cancel'),
      h('button', { className: 'text-button primary' }, action))))
    dialog.addEventListener('close', closed)
    dialog.showModal()
  })
}

// Kept here, because it moves into an open dialog and is dropped when that one is filled again
const bar = document.getElementById('snackbar')
let snackbarTimer
export function showMessage(text, undo) {
  bar.replaceChildren(h('span', {}, text))
  if (undo) {
    bar.append(h('button', {
      type: 'button',
      onclick: () => {
        bar.hidePopover()
        undo()
      }
    }, 'Undo'))
  }
  bar.popover = 'manual'
  // Again to the front, above a dialog that was opened after the last message
  if (bar.isConnected && bar.matches(':popover-open')) {
    bar.hidePopover()
  }
  const parent = document.querySelector('dialog[open]') ?? document.body
  parent.append(bar)
  bar.showPopover()
  clearTimeout(snackbarTimer)
  snackbarTimer = setTimeout(() => bar.matches(':popover-open') && bar.hidePopover(), undo ? 5000 : 4000)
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
