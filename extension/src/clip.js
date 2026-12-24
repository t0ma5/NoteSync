// What a right click in the browser saves as a note
import { getField } from '../shared/records.js'

// The tag of everything that was saved from the web
const SAVED = 'saved'
const LONGEST = 500
const TRACKING = /^(utm_\w+|fbclid|gclid|dclid|msclkid|igshid|mc_eid)$/i

const oneLine = text => text.replace(/\s+/g, ' ').trim()

// Without what only serves to follow people around. Empty when it leads nowhere outside of this browser.
function cleanAddress(text) {
  let url
  try {
    url = new URL(text)
  } catch {
    return ''
  }
  for (const name of [...url.searchParams.keys()]) {
    if (TRACKING.test(name)) {
      url.searchParams.delete(name)
    }
  }
  return /^https?:$/.test(url.protocol) ? url.href : ''
}

// selection: the marked text, link: the address that was clicked, page: { title, url, description }
// The words of the page become a quote, so a # in them is not taken for a tag.
export function clipToNote({ selection = '', link = '', linkText = '', page = {} }) {
  const address = cleanAddress(link || page.url || '')
  const text = selection.replaceAll('\r\n', '\n').trim() || (link ? '' : oneLine(page.description ?? '').slice(0, LONGEST))
  return {
    // A # there would become a tag
    title: oneLine(link ? linkText || address : page.title ?? '').replace(/(?<![^\s(])#(?=\p{L})/gu, '').slice(0, LONGEST),
    address,
    quote: text && text.split('\n').map(line => `> ${line}`.trimEnd()).join('\n')
  }
}

// Everything from one page goes into one note, which begins with its address. Resolves to the id of the note.
export async function saveClip(engine, { title, address, quote }) {
  const bodyOf = note => getField(note, 'body') ?? ''
  const known = address && engine.records('note').find(note =>
    getField(note, 'type') === 'text' && !getField(note, 'trashed') && !getField(note, 'readOnly') && bodyOf(note).split('\n')[0].trim() === address)
  if (!known) {
    return (await engine.addNote('text', { title, body: [address, quote].filter(Boolean).join('\n\n'), tags: [SAVED] })).id
  }
  if (quote && !bodyOf(known).includes(quote)) {
    await engine.update(known.id, { body: `${bodyOf(known).trimEnd()}\n\n${quote}` })
  }
  return known.id
}
