// Records, stamps, order keys and merging. See docs/FORMAT.md. No I/O in here.
const DIGITS = '0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz'
const ID_CHARS = '0123456789abcdefghijklmnopqrstuvwxyz'

function randomText(length) {
  let text = ''
  while (text.length < length) {
    for (const byte of crypto.getRandomValues(new Uint8Array(length))) {
      // 252 = 7 * 36, higher bytes would make some characters more likely
      if (byte < 252 && text.length < length) {
        text += ID_CHARS[byte % 36]
      }
    }
  }
  return text
}

export const newId = () => randomText(20)
export const newDeviceId = () => randomText(8)

export const stampDevice = stamp => stamp.slice(13)

// Makes stamps that only go up, also when the device's clock is set back or runs behind another device
export class Clock {
  constructor(device, last = '', time = Date.now) {
    this.device = device
    this.last = last
    this.time = time
  }

  now() {
    const lastMs = parseInt(this.last.slice(0, 9) || '0', 36)
    const lastCounter = parseInt(this.last.slice(9, 13) || '0', 36)
    let ms = this.time()
    let counter = 0
    if (ms <= lastMs) {
      ms = lastMs
      counter = lastCounter + 1
      if (counter >= 36 ** 4) {
        ms++
        counter = 0
      }
    }
    this.last = ms.toString(36).padStart(9, '0') + counter.toString(36).padStart(4, '0') + this.device
    return this.last
  }

  observe(record) {
    for (const [, stamp] of Object.values(record.f)) {
      if (stamp > this.last) {
        this.last = stamp
      }
    }
  }
}

// What the known fields hold. Someone in a shared note could send anything.
const KINDS_OF_VALUES = [
  [value => typeof value === 'string', ['type', 'title', 'body', 'text', 'note', 'order', 'repeat', 'conflictOf', 'key', 'name', 'was']],
  [Number.isFinite, ['created', 'trashed', 'remind', 'count', 'width', 'height', 'size']],
  [value => typeof value === 'boolean', ['pinned', 'readOnly', 'done', 'gone']],
  [value => Array.isArray(value) && value.every(tag => typeof tag === 'string'), ['tags']]
]
const CHECKS = new Map(KINDS_OF_VALUES.flatMap(([check, names]) => names.map(name => [name, check])))

const MAX_AHEAD = 50 * 365 * 86400_000

// A stamp that can be taken from outside. One from far ahead would pull the stamps of this device up to it, and after the
// highest one there is no next. A clock that is wrong by days or years is still fine.
export const isStamp = (stamp, now) => typeof stamp === 'string' && /^[0-9a-z]{21}$/.test(stamp) && parseInt(stamp.slice(0, 9), 36) <= now + MAX_AHEAD

// A record that came from outside, without fields that hold something they can't. Throws when it isn't one at all.
// The Android app has the same rules in Records.kt.
export function checkRecord(record, now = Date.now()) {
  const fields = Object.entries(record.f)
  if (!fields.every(([, field]) => Array.isArray(field) && field.length === 2 && isStamp(field[1], now))) {
    throw new Error('Not a record')
  }
  const f = Object.fromEntries(fields.filter(([name, [value]]) => CHECKS.get(name)?.(value) ?? true))
  return Object.keys(f).length === fields.length ? record : { ...record, f }
}

export const getField = (record, name) => record.f[name]?.[0]
export const isGone = record => getField(record, 'gone') === true

// When a reminder comes back after `time`, later than now, in local time. 0 = never.
// repeat: day, week, year or month:<day>. It keeps the day, so one on the 31st is there again after a short month.
export function nextTime(time, repeat, now = Date.now()) {
  const day = Number(/^month:(\d{1,2})$/.exec(repeat)?.[1] ?? 0)
  if (!['day', 'week', 'year'].includes(repeat) && day === 0) {
    return 0
  }
  for (let i = 1; i < 40_000; i++) {
    const next = new Date(time)
    if (repeat === 'day' || repeat === 'week') {
      next.setDate(next.getDate() + i * (repeat === 'week' ? 7 : 1))
    } else {
      const wanted = day || next.getDate()
      next.setDate(1)
      next.setMonth(next.getMonth() + i * (day ? 1 : 12))
      next.setDate(Math.min(wanted, new Date(next.getFullYear(), next.getMonth() + 1, 0).getDate()))
    }
    if (next.getTime() > now) {
      return next.getTime()
    }
  }
  return 0
}

// Links between notes are written [[Title]]. This is a title as it is written there.
export const linkName = title => title.replace(/[[\]\s]+/g, ' ').trim()

// A new record object with some fields changed; fields that already have the value keep their stamp
export function withFields(record, values, clock) {
  const f = { ...record.f }
  let stamp
  for (const [name, value] of Object.entries(values)) {
    if (JSON.stringify(f[name]?.[0]) !== JSON.stringify(value)) {
      stamp ??= clock.now()
      f[name] = [value, stamp]
    }
  }
  return stamp ? withoutLeftovers({ ...record, f }) : record
}

function withoutLeftovers(record) {
  return isGone(record) ? { ...record, f: { gone: record.f.gone } } : record
}

// Equal stamps can only differ through a broken app; the comparison of the values still makes all devices agree
function laterField(a, b) {
  if (!a || !b) {
    return a ?? b
  }
  if (a[1] !== b[1]) {
    return a[1] > b[1] ? a : b
  }
  return JSON.stringify(a[0]) >= JSON.stringify(b[0]) ? a : b
}

export function mergeRecords(a, b) {
  const goneA = isGone(a)
  const goneB = isGone(b)
  if (goneA !== goneB) {
    return goneA ? a : b
  }
  const f = {}
  for (const name of [...new Set([...Object.keys(a.f), ...Object.keys(b.f)])].sort()) {
    f[name] = laterField(a.f[name], b.f[name])
  }
  return { ...a, f }
}

export function sameRecord(a, b) {
  const names = Object.keys(a.f)
  return names.length === Object.keys(b.f).length &&
    names.every(name => b.f[name] && a.f[name][1] === b.f[name][1] && JSON.stringify(a.f[name][0]) === JSON.stringify(b.f[name][0]))
}

export function compareOrder(a, b) {
  const orderA = getField(a, 'order') ?? ''
  const orderB = getField(b, 'order') ?? ''
  if (orderA !== orderB) {
    return orderA < orderB ? -1 : 1
  }
  return a.id < b.id ? -1 : a.id > b.id ? 1 : 0
}

// A key between two others; '' = before everything, null = after everything
export function orderBetween(before, after) {
  if (after !== null && before >= after) {
    throw new Error('The keys are not in order')
  }
  if (before === '' && after === null) {
    return 'V'
  }
  if (after !== null) {
    let same = 0
    while ((before[same] ?? '0') === after[same]) {
      same++
    }
    if (same > 0) {
      return after.slice(0, same) + orderBetween(before.slice(same), after.slice(same))
    }
  }
  const low = before === '' ? 0 : DIGITS.indexOf(before[0])
  const high = after === null ? DIGITS.length : DIGITS.indexOf(after[0])
  if (high - low > 1) {
    // One step at the ends keeps keys short when rows are always added at the top or the bottom
    if (after === null) {
      return DIGITS[low + 1]
    }
    return before === '' ? DIGITS[high - 1] : DIGITS[Math.floor((low + high) / 2)]
  }
  return after !== null && after.length > 1 ? after[0] : DIGITS[low] + orderBetween(before.slice(1), null)
}

// For each line of base its line in other, or -1 (longest common subsequence)
function matchLines(base, other) {
  const matches = new Array(base.length).fill(-1)
  let start = 0
  while (start < base.length && start < other.length && base[start] === other[start]) {
    matches[start] = start
    start++
  }
  let baseEnd = base.length
  let otherEnd = other.length
  while (baseEnd > start && otherEnd > start && base[baseEnd - 1] === other[otherEnd - 1]) {
    matches[--baseEnd] = --otherEnd
  }
  const rows = baseEnd - start
  const columns = otherEnd - start
  if (rows * columns > 4_000_000) {
    return null
  }
  const width = columns + 1
  const lengths = new Uint32Array((rows + 1) * width)
  for (let i = rows - 1; i >= 0; i--) {
    for (let j = columns - 1; j >= 0; j--) {
      lengths[i * width + j] = base[start + i] === other[start + j]
        ? lengths[(i + 1) * width + j + 1] + 1
        : Math.max(lengths[(i + 1) * width + j], lengths[i * width + j + 1])
    }
  }
  for (let i = 0, j = 0; i < rows && j < columns;) {
    if (base[start + i] === other[start + j]) {
      matches[start + i++] = start + j++
    } else if (lengths[(i + 1) * width + j] >= lengths[i * width + j + 1]) {
      i++
    } else {
      j++
    }
  }
  return matches
}

// Both changes to a text put together, or null when they touch the same lines
export function mergeText(baseText, textA, textB) {
  const [base, a, b] = [baseText, textA, textB].map(text => text.split('\n'))
  const inA = matchLines(base, a)
  const inB = matchLines(base, b)
  if (!inA || !inB) {
    return null
  }
  const result = []
  let [i, ia, ib] = [0, 0, 0]
  while (i < base.length || ia < a.length || ib < b.length) {
    if (i < base.length && inA[i] === ia && inB[i] === ib) {
      result.push(base[i])
      i++
      ia++
      ib++
      continue
    }
    let next = i
    while (next < base.length && (inA[next] === -1 || inB[next] === -1)) {
      next++
    }
    const endA = next < base.length ? inA[next] : a.length
    const endB = next < base.length ? inB[next] : b.length
    const [partBase, partA, partB] = [base.slice(i, next), a.slice(ia, endA), b.slice(ib, endB)]
    const same = (x, y) => x.length === y.length && x.every((line, n) => line === y[n])
    if (same(partA, partBase) || same(partA, partB)) {
      result.push(...partB)
    } else if (same(partB, partBase)) {
      result.push(...partA)
    } else {
      return null
    }
    i = next
    ia = endA
    ib = endB
  }
  return result.join('\n')
}

// The tags written in a text, as in "call Mika #work". Quotes and code don't count, they are mostly not one's own words,
// and neither do colors like #a1b2c3.
export function tagsIn(text) {
  if (!text.includes('#')) {
    return []
  }
  const own = text.replace(FENCED, '').split('\n').filter(line => !line.trimStart().startsWith('>')).join('\n')
  return [...own.matchAll(HASHTAG)].map(([, tag]) => tag).filter(tag => !COLOR.test(tag))
}

const FENCED = /```[\s\S]*?(?:```|$)/g
const HASHTAG = /(?<![^\s(])#(\p{L}[\p{L}\p{N}_-]*)/gu
const COLOR = /^(?:(?=.*\d)[0-9a-f]{6}|([a-f])\1{2}(?:\1{3})?)$/i

// The rows in a text with one on each line. Several lines are a list from somewhere else: its marks are not part of the
// rows, and what is ticked there stays ticked. isNote: a whole text note, also with a single line; its headings become rows.
export function rowsIn(text, isNote = false) {
  const lines = text.split(/\r\n|[\r\n\u0085\u2028\u2029]/).map(line => line.trim()).filter(line => line && !(isNote && ONLY_MARKS.test(line)))
  return lines.map(line => {
    const [, box, rest] = isNote || lines.length > 1 ? ROW.exec(isNote ? line.replace(/^#{1,6}\s+/, '') : line) : [null, undefined, line]
    return { text: rest, done: box !== undefined && box !== ' ' }
  })
}

// A line across the page, the start or end of code, or an empty row
const ONLY_MARKS = /^(?:-{3,}|\*{3,}|_{3,}|```.*|[-*+](?:\s+\[[ xX]\])?)$/

const ROW = /^(?:(?:[-*+•]|\d{1,3}[.)])\s+)?(?:\[([ xX])\]\s+)?(.*)$/

// Searching. Capitals and accents make no difference: "aakkoset" finds "Ääkköset".

const LETTERS = { ı: 'i', ø: 'o', ł: 'l', đ: 'd', æ: 'ae', œ: 'oe', ß: 'ss', ς: 'σ' }
const fold = text => text.normalize('NFD').replace(/\p{M}+/gu, '').toLowerCase().replace(/[ıøłđæœßς]/g, letter => LETTERS[letter])

// The words of what is typed into a search. All of them have to be somewhere in a note, in any order.
export const searchWords = text => [...new Set(fold(text).split(/\s+/).filter(Boolean))]

export function hasWords(texts, words) {
  const all = fold(texts.join('\n'))
  return words.every(word => all.includes(word))
}

// Where the words are in a text: [start, end] of each place, in order and never overlapping
export function marksIn(text, words) {
  let folded = ''
  // For each letter of `folded` the part of the text it stands for
  const parts = []
  let at = 0
  for (const letter of text) {
    const simple = fold(letter)
    if (!simple && parts.length > 0) {
      // An accent that is written after its letter
      parts.at(-1)[1] = at + letter.length
    }
    const part = [at, at + letter.length]
    for (let i = 0; i < simple.length; i++) {
      parts.push(part)
    }
    folded += simple
    at += letter.length
  }
  const found = []
  for (const word of words) {
    for (let i = folded.indexOf(word); i >= 0; i = folded.indexOf(word, i + word.length)) {
      found.push([parts[i][0], parts[i + word.length - 1][1]])
    }
  }
  const marks = []
  for (const [start, end] of found.sort((a, b) => a[0] - b[0])) {
    const last = marks.at(-1)
    if (last && start <= last[1]) {
      last[1] = Math.max(last[1], end)
    } else {
      marks.push([start, end])
    }
  }
  return marks
}

const MAX_LINES = 3
const MAX_CHARS = 200

// The first lines with one of the words, without the marks at their start, and cut to what is around the word
export function linesWith(lines, words) {
  const found = []
  for (const line of lines) {
    if (found.length === MAX_LINES) {
      break
    }
    const text = line.replace(LINE_START, '')
    if (!words.some(word => fold(text).includes(word))) {
      continue
    }
    const first = marksIn(text, words)[0][0]
    const space = first > 40 ? text.indexOf(' ', first - 40) : -1
    const start = first <= 40 ? 0 : space >= 0 && space < first ? space + 1 : first
    found.push((start > 0 ? '…' : '') + text.slice(start, start + MAX_CHARS).replace(/[\ud800-\udbff]$/, ''))
  }
  return found
}

// Not the # of a tag
const LINE_START = /^\s*(?:[#>\-*+]+\s+)*(?:\[[ xX]\]\s+)?/
