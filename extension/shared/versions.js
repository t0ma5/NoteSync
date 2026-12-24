// Older versions of notes, to bring back what was overwritten. Each device keeps its own and never sends them.
// The Android app does the same in data/Versions.kt.
import { compareOrder, getField } from './records.js'

// After a pause this long, the next change is a new round of editing, and what was there before it is kept
export const PAUSE = 10 * 60_000
// So is what one single change takes away, if it is this many characters
const BIG_LOSS = 100
const MAX_VERSIONS = 20
const MAX_CHARS = 400_000

// The words of all notes: id -> { title, body } or { title, rows }
export function readContents(engine) {
  const rows = Map.groupBy(engine.records('item').sort(compareOrder), item => getField(item, 'note'))
  return new Map(engine.records('note').map(note => {
    const title = getField(note, 'title') ?? ''
    const type = getField(note, 'type') ?? 'text'
    if (type === 'text') {
      return [note.id, { title, body: getField(note, 'body') ?? '' }]
    }
    const state = type === 'counter' ? row => ({ count: getField(row, 'count') ?? 0 }) : row => ({ done: Boolean(getField(row, 'done')) })
    return [note.id, { title, rows: (rows.get(note.id) ?? []).map(row => ({ text: getField(row, 'text') ?? '', ...state(row) })) }]
  }))
}

const wordsOf = ({ title, body, rows }) => [title, body ?? '', ...(rows ?? []).map(row => row.text)]
const lengthOf = content => wordsOf(content).reduce((sum, words) => sum + words.length, 0)

// Ticking a row is no new version
export function sameWords(a, b) {
  const [x, y] = [wordsOf(a), wordsOf(b)]
  return x.length === y.length && x.every((words, i) => words === y[i])
}

// kept: { edited: time of the last change, list: newest first }, or undefined. Returns the new one.
export function keepVersion(kept, before, after, now) {
  const { edited = 0, list = [] } = kept ?? {}
  const isNew = now - edited > PAUSE || lengthOf(before) - lengthOf(after) >= BIG_LOSS
  if (!isNew || lengthOf(before) === 0 || (list[0] && sameWords(list[0], before))) {
    return { edited: now, list }
  }
  let chars = 0
  // until: when it was replaced
  const all = [{ until: now, ...before }, ...list].slice(0, MAX_VERSIONS)
  return { edited: now, list: all.filter(version => (chars += lengthOf(version)) <= MAX_CHARS) }
}
