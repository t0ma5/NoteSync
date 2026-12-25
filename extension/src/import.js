// Markdown files as notes: those of the export, single or as the whole zip, and those of other apps. The same rules as in
// the Android app's Import.kt.
import { fileNameOf, TASK } from './export.js'
import { prepareImage } from './prepare.js'

const COUNT = /^[-*+]\s+(.*):\s+(-?\d{1,15})$/
const IMAGE = /^!\[[^\]]*\]\((?:<([^<>]+)>|([^()\s]+))\)$/
const FIELD = /^([\w-]+):(?:\s+(.*))?$/
const FIELD_ITEM = /^\s*-\s+(.*)$/
const MARKDOWN = /\.(?:md|markdown)$/i
const LARGEST_FILE = 50_000_000
// All the texts of one zip
const LARGEST_TEXTS = 50_000_000
const LARGEST_ZIP = 1_000_000_000
const TYPES = { png: 'image/png', jpg: 'image/jpeg', jpeg: 'image/jpeg', webp: 'image/webp', gif: 'image/gif' }

export const isMarkdown = file => /\.(?:md|markdown|zip)$/i.test(file.name)

const unquoted = text => /^(["']).*\1$/.test(text) && text.length > 1 ? text.slice(1, -1) : text

function readTags({ value, list }) {
  let tags = null
  if (value.startsWith('[')) {
    try {
      tags = JSON.parse(value).map(String)
    } catch {
      // Without quotes, as most apps write it
    }
  }
  tags ??= [...value.replace(/^\[|\]$/g, '').split(','), ...list]
  return [...new Set(tags.map(tag => unquoted(tag.trim()).trim().replace(/^#/, '')).filter(Boolean))]
}

// The block between two --- at the start, when it holds nothing but fields. Returns the fields and the lines after it.
function readFields(lines) {
  const end = lines[0]?.trimEnd() === '---' ? lines.findIndex((line, i) => i > 0 && line.trimEnd() === '---') : -1
  const fields = new Map()
  let last = null
  for (const line of lines.slice(1, Math.max(end, 1))) {
    const [, name, value] = FIELD.exec(line) ?? []
    const [, item] = FIELD_ITEM.exec(line) ?? []
    if (name) {
      last = { value: (value ?? '').trim(), list: [] }
      fields.set(name.toLowerCase(), last)
    } else if (item !== undefined && last) {
      last.list.push(item)
    } else if (line.trim() && !/^\s/.test(line)) {
      return [new Map(), lines]
    }
  }
  return end > 0 ? [fields, lines.slice(end + 1)] : [fields, lines]
}

// hasFile(path): whether the zip holds this image. Returns { title, type, body or rows, tags, images }, images being paths.
export function readMarkdown(name, text, hasFile = () => false) {
  const [fields, rest] = readFields(text.replace(/^\ufeff/, '').replace(/\r\n?/g, '\n').split('\n'))
  const images = []
  const lines = rest.filter(line => {
    const [, long, short] = IMAGE.exec(line.trim()) ?? []
    const path = long ?? short
    if (path === undefined || !hasFile(path)) {
      return true
    }
    images.push(path)
    return false
  })
  const skipEmpty = () => {
    while (lines.length > 0 && !lines[0].trim()) {
      lines.shift()
    }
  }
  skipEmpty()
  let title = fields.has('title') ? unquoted(fields.get('title').value) : null
  const [, heading] = /^#\s+(.*)$/.exec(lines[0] ?? '') ?? []
  if (heading !== undefined && (title === null || title === heading.trim())) {
    title = heading.trim()
    lines.shift()
    skipEmpty()
  }
  const wanted = fields.get('type')?.value
  const full = lines.filter(line => line.trim())
  const note = { tags: fields.has('tags') ? readTags(fields.get('tags')) : [], images }
  if (wanted === 'counter' && full.every(line => COUNT.test(line))) {
    note.type = 'counter'
    note.rows = full.map(line => COUNT.exec(line)).map(([, row, count]) => ({ text: row.trim(), count: Number(count) }))
  } else if (wanted !== 'text' && (full.length > 0 || wanted === 'checklist') && full.every(line => TASK.test(line))) {
    note.type = 'checklist'
    note.rows = full.map(line => TASK.exec(line)).map(([, box, row]) => ({ text: (row ?? '').trim(), done: box !== ' ' }))
  } else {
    note.type = 'text'
    note.body = lines.join('\n').trimEnd()
  }
  if (title === null) {
    // The name of the file, unless the export took that from the first words of the note
    const stem = name.split('/').at(-1).replace(MARKDOWN, '')
    const first = note.rows ? note.rows[0]?.text ?? '' : note.body.split('\n')[0].replace(/^[#>\-*\s]+/, '')
    const start = fileNameOf(first)
    title = stem === start || stem.replace(/ \d+$/, '') === start || /^Untitled(?: \d+)?$/.test(stem) ? '' : stem
  }
  return { title, ...note }
}

// Counted while reading: a small zip can hold a file of any size, and say something else. Null when it is too large.
async function unpack(data) {
  const parts = []
  let size = 0
  for await (const part of new Blob([data]).stream().pipeThrough(new DecompressionStream('deflate-raw'))) {
    size += part.length
    if (size > LARGEST_FILE) {
      return null
    }
    parts.push(part)
  }
  return new Uint8Array(await new Blob(parts).arrayBuffer())
}

// The files in a zip: path -> function that resolves to the bytes, or to null when they can't be read. Throws when it is
// not a zip.
export function readZip(bytes) {
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength)
  let end = bytes.length - 22
  while (view.getUint32(end, true) !== 0x06054b50) {
    end--
  }
  const files = new Map()
  let at = view.getUint32(end + 16, true)
  for (let i = view.getUint16(end + 10, true); i > 0; i--) {
    if (view.getUint32(at, true) !== 0x02014b50) {
      throw new Error('Not a zip')
    }
    const isEncrypted = view.getUint16(at + 8, true) & 1
    const method = view.getUint16(at + 10, true)
    const packed = view.getUint32(at + 20, true)
    const [name, extra, comment] = [28, 30, 32].map(place => view.getUint16(at + place, true))
    const local = view.getUint32(at + 42, true)
    const path = new TextDecoder().decode(bytes.subarray(at + 46, at + 46 + name))
    files.set(path, async () => {
      if (isEncrypted || packed > LARGEST_FILE || (method !== 0 && method !== 8)) {
        return null
      }
      try {
        const start = local + 30 + view.getUint16(local + 26, true) + view.getUint16(local + 28, true)
        const data = bytes.subarray(start, start + packed)
        return method === 0 ? data : await unpack(data)
      } catch {
        return null
      }
    })
    at += 46 + name + extra + comment
  }
  return files
}

// Where a path in a note leads, seen from the folder the note is in
export function pathFrom(note, path) {
  let plain = path
  try {
    plain = decodeURIComponent(path)
  } catch {
    // A % that means itself
  }
  const parts = note.split('/').slice(0, -1)
  for (const part of plain.split('/')) {
    part === '..' ? parts.pop() : part !== '.' && parts.push(part)
  }
  return parts.join('/')
}

// Not the settings of other apps, nor what a Mac adds to a zip
const isNote = path => MARKDOWN.test(path) && !path.split('/').some(part => part.startsWith('.') || part === '__MACOSX')

// files: .md files and zips. Resolves to { count, failed }: the notes that are new, and what could not be read.
export async function importMarkdown(engine, files, prepare = prepareImage) {
  const list = []
  let failed = 0
  const read = bytes => new TextDecoder().decode(bytes)
  for (const file of files) {
    try {
      if (file.size > LARGEST_ZIP) {
        throw new Error('Too large')
      }
      const bytes = new Uint8Array(await file.arrayBuffer())
      if (MARKDOWN.test(file.name)) {
        list.push(readMarkdown(file.name, read(bytes)))
        continue
      }
      const zip = readZip(bytes)
      let size = 0
      for (const path of [...zip.keys()].filter(isNote)) {
        const text = await zip.get(path)()
        size += text?.length ?? 0
        if (text && size <= LARGEST_TEXTS) {
          const note = readMarkdown(path, read(text), image => zip.has(pathFrom(path, image)))
          list.push({ ...note, images: note.images.map(image => [image, zip.get(pathFrom(path, image))]) })
        } else {
          failed++
        }
      }
    } catch {
      failed++
    }
  }
  const ids = await engine.addNotes(list)
  for (const [i, id] of ids.entries()) {
    for (const [path, readImage] of id ? list[i].images : []) {
      const bytes = await readImage()
      const image = bytes && await prepare(new Blob([bytes], { type: TYPES[path.split('.').at(-1).toLowerCase()] ?? '' }))
      image ? await engine.addImage(id, image) : failed++
    }
  }
  return { count: ids.filter(Boolean).length, failed }
}
