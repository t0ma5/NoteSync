// A small Markdown reader. It returns a tree of [tag, attributes, ...children], never HTML text, so nothing in a note
// can become a script or an unknown element.
const INLINE = [
  [/\\([\\`*_~[\]()#+\-.!>])/, match => match[1]],
  [/`([^`]+)`/, match => ['code', {}, match[1]]],
  [/\[\[([^[\]\n]+)\]\]/, match => ['a', { href: '#', class: 'note-link', 'data-note': match[1].trim() }, match[1].trim()]],
  [/\[([^\]]+)\]\(([^()\s]+)\)/, match => link(match[2], inline(match[1]), match[0])],
  [/https?:\/\/[^\s<>]*[^\s<>.,;:!?)\]'"]/, match => link(match[0], [match[0]], match[0])],
  [/\*\*([^\s*](?:.*?[^\s*])?)\*\*/, match => ['strong', {}, ...inline(match[1])]],
  [/(?<![\w_])__([^\s_](?:.*?[^\s_])?)__(?![\w_])/, match => ['strong', {}, ...inline(match[1])]],
  [/~~([^\s~](?:.*?[^\s~])?)~~/, match => ['s', {}, ...inline(match[1])]],
  [/\*([^\s*](?:[^*]*[^\s*])?)\*/, match => ['em', {}, ...inline(match[1])]],
  [/(?<![\w_])_([^\s_](?:[^_]*[^\s_])?)_(?![\w_])/, match => ['em', {}, ...inline(match[1])]]
]

function link(address, children, original) {
  return /^(https?:\/\/|mailto:)/i.test(address) ? ['a', { href: address, target: '_blank', rel: 'noreferrer' }, ...children] : original
}

function inline(text) {
  const result = []
  while (text) {
    let first = null
    for (const [pattern, make] of INLINE) {
      const match = pattern.exec(text)
      if (match && (!first || match.index < first.match.index)) {
        first = { match, make }
      }
    }
    if (!first) {
      result.push(text)
      break
    }
    if (first.match.index > 0) {
      result.push(text.slice(0, first.match.index))
    }
    result.push(first.make(first.match))
    text = text.slice(first.match.index + first.match[0].length)
  }
  return result
}

const LIST_ITEM = /^(\s*)([-*+]|\d{1,9}[.)])\s+(.*)$/
const RULE = /^ {0,3}([-*_])(?:\s*\1){2,}\s*$/
const HEADING = /^(#{1,6})\s+(.*?)(?:\s+#+)?\s*$/
const FENCE = /^\s*```/

const startsBlock = line => FENCE.test(line) || HEADING.test(line) || RULE.test(line) || /^\s*>/.test(line) || LIST_ITEM.test(line)

// first: the line of the whole text that lines[0] is on
function readList(lines, start, first) {
  const [, indent, marker] = LIST_ITEM.exec(lines[start])
  const ordered = /\d/.test(marker)
  const list = [ordered ? 'ol' : 'ul', ordered && parseInt(marker, 10) !== 1 ? { start: parseInt(marker, 10) } : {}]
  let i = start
  while (i < lines.length) {
    const match = LIST_ITEM.exec(lines[i])
    if (!match || match[1].length < indent.length || RULE.test(lines[i])) {
      break
    }
    if (match[1].length > indent.length + 1) {
      const [nested, next] = readList(lines, i, first)
      list.at(-1).push(nested)
      i = next
      continue
    }
    if (/\d/.test(match[2]) !== ordered) {
      break
    }
    const task = /^\[([ xX])\]\s+(.*)$/.exec(match[3])
    list.push(task
      ? ['li', { class: 'task' }, ['input', { type: 'checkbox', disabled: true, checked: task[1] !== ' ', 'data-line': first + i }], ...inline(task[2])]
      : ['li', {}, ...inline(match[3])])
    i++
    // Lines that belong to the row, written below it
    while (i < lines.length && lines[i].trim() && !startsBlock(lines[i]) && /^\s/.test(lines[i])) {
      list.at(-1).push(['br', {}], ...inline(lines[i].trim()))
      i++
    }
  }
  return [list, i]
}

export function parseMarkdown(text, first = 0) {
  const lines = text.replaceAll('\r\n', '\n').split('\n')
  const blocks = []
  let i = 0
  while (i < lines.length) {
    const line = lines[i]
    const heading = HEADING.exec(line)
    if (!line.trim()) {
      i++
    } else if (FENCE.test(line)) {
      const code = []
      for (i++; i < lines.length && !FENCE.test(lines[i]); i++) {
        code.push(lines[i])
      }
      i++
      blocks.push(['pre', {}, ['code', {}, code.join('\n')]])
    } else if (heading) {
      blocks.push([`h${heading[1].length}`, {}, ...inline(heading[2])])
      i++
    } else if (RULE.test(line)) {
      blocks.push(['hr', {}])
      i++
    } else if (/^\s*>/.test(line)) {
      const quoted = []
      const start = first + i
      for (; i < lines.length && /^\s*>/.test(lines[i]); i++) {
        quoted.push(lines[i].replace(/^\s*> ?/, ''))
      }
      blocks.push(['blockquote', {}, ...parseMarkdown(quoted.join('\n'), start)])
    } else if (LIST_ITEM.test(line)) {
      const [list, next] = readList(lines, i, first)
      blocks.push(list)
      i = next
    } else {
      // Notes are typed line by line, so a line break stays one
      const paragraph = ['p', {}]
      for (; i < lines.length && lines[i].trim() && (paragraph.length === 2 || !startsBlock(lines[i])); i++) {
        if (paragraph.length > 2) {
          paragraph.push(['br', {}])
        }
        paragraph.push(...inline(lines[i].trim()))
      }
      blocks.push(paragraph)
    }
  }
  return blocks
}

const TASK_LINE = /^((?:\s*>)*\s*(?:[-*+]|\d{1,9}[.)])\s+\[)[ xX](?=\]\s)/

// The text with the task on this line ticked or not
export function setTask(text, line, done) {
  const lines = text.replaceAll('\r\n', '\n').split('\n')
  lines[line] = lines[line]?.replace(TASK_LINE, `$1${done ? 'x' : ' '}`)
  return lines[line] === undefined ? text : lines.join('\n')
}

// onTask(line, done): when a task is ticked. Without it they can't be. key: tells the squares of several texts apart.
export function renderMarkdown(text, { onTask, key } = {}) {
  const build = node => {
    if (typeof node === 'string') {
      return document.createTextNode(node)
    }
    const [tag, attributes, ...children] = node
    const element = document.createElement(tag)
    for (const [name, value] of Object.entries(attributes)) {
      if (value !== false) {
        element.setAttribute(name, value === true ? '' : value)
      }
    }
    element.append(...children.map(build))
    if (attributes.class === 'task') {
      const box = element.firstChild
      box.setAttribute('aria-label', element.textContent)
      box.dataset.key = `${key}-${box.dataset.line}`
      if (onTask) {
        box.disabled = false
        box.addEventListener('change', () => onTask(Number(box.dataset.line), box.checked))
      }
    }
    return element
  }
  const fragment = document.createDocumentFragment()
  fragment.append(...parseMarkdown(text).map(build))
  return fragment
}
