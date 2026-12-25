// All notes as Markdown files in a zip, to be read without this app. The same rules as in the Android app's Export.kt.
import { imageEnding } from '../shared/images.js'
import { compareOrder, getField } from '../shared/records.js'

// A line that is only a task
export const TASK = /^[-*+]\s+\[([ xX])\](?:\s+(.*))?$/

const RESERVED = /^(con|prn|aux|nul|com\d|lpt\d)$/i

// A name that every system accepts
export const fileNameOf = text => text.replace(/[\\/:*?"<>|\p{Cc}]+/gu, ' ').replace(/\s+/g, ' ').replace(/^[. ]+/, '').slice(0, 80).replace(/[\ud800-\udbff]$/, '').replace(/[. ]+$/, '')
  .replace(RESERVED, '$&_') || 'Untitled'

// Returns [name, bytes] of each file
export async function makeMarkdownFiles(engine) {
  const files = []
  const used = new Set()
  const encoder = new TextEncoder()
  const rowsByNote = Map.groupBy(engine.records('item').sort(compareOrder), item => getField(item, 'note'))
  for (const note of engine.records('note').filter(note => !getField(note, 'trashed')).sort(compareOrder)) {
    const type = getField(note, 'type')
    const title = getField(note, 'title') ?? ''
    const body = getField(note, 'body') ?? ''
    const tags = getField(note, 'tags') ?? []
    const rows = rowsByNote.get(note.id) ?? []
    const textOf = row => getField(row, 'text') ?? ''

    const images = []
    for (const image of engine.imagesOf(note.id)) {
      const bytes = await engine.images.read(image.id)
      if (bytes) {
        const name = `images/${image.id}.${imageEnding(image)}`
        files.push([name, bytes])
        images.push(`![](${name})`)
      }
    }
    const content = type === 'text' ? body
      : rows.map(row => type === 'counter' ? `- ${textOf(row)}: ${getField(row, 'count') ?? 0}` : `- [${getField(row, 'done') ? 'x' : ' '}] ${textOf(row)}`).join('\n')
    // What the import could not tell from the rest of the file
    const lines = body.split('\n').filter(line => line.trim())
    const fields = [
      tags.length > 0 && `tags: ${JSON.stringify(tags)}`,
      type === 'counter' && 'type: counter',
      type === 'checklist' && rows.length === 0 && 'type: checklist',
      type === 'text' && ((lines.length > 0 && lines.every(line => TASK.test(line))) || /^\s*---/.test(body)) && 'type: text',
      !title && type === 'text' && /^\s*#\s/.test(body) && 'title: ""'
    ].filter(Boolean)
    const parts = [fields.length > 0 && `---\n${fields.join('\n')}\n---`, title && `# ${title}`, images.join('\n'), content]

    const wanted = fileNameOf(title || body.trim().split('\n')[0].replace(/^[#>\-*\s]+/, '') || (rows[0] ? textOf(rows[0]) : ''))
    let name = wanted
    for (let i = 2; used.has(name.toLowerCase()); i++) {
      name = `${wanted} ${i}`
    }
    used.add(name.toLowerCase())
    files.push([`${name}.md`, encoder.encode(`${parts.filter(Boolean).join('\n\n')}\n`)])
  }
  return files
}

const CRC = Uint32Array.from({ length: 256 }, (_, i) => {
  for (let bit = 0; bit < 8; bit++) {
    i = i & 1 ? (i >>> 1) ^ 0xedb88320 : i >>> 1
  }
  return i
})

function crcOf(bytes) {
  let crc = -1
  for (const byte of bytes) {
    crc = CRC[(crc ^ byte) & 255] ^ (crc >>> 8)
  }
  return ~crc >>> 0
}

// A zip without compression: texts are small, and images are compressed already
export function makeZip(files, now = new Date()) {
  const parts = []
  const list = []
  let position = 0
  const time = (now.getHours() << 11) | (now.getMinutes() << 5) | (now.getSeconds() >> 1)
  const date = ((now.getFullYear() - 1980) << 9) | ((now.getMonth() + 1) << 5) | now.getDate()
  // [size in bytes, value] each
  const pack = (...fields) => {
    const view = new DataView(new ArrayBuffer(fields.reduce((sum, [size]) => sum + size, 0)))
    let at = 0
    for (const [size, value] of fields) {
      size === 4 ? view.setUint32(at, value, true) : view.setUint16(at, value, true)
      at += size
    }
    return new Uint8Array(view.buffer)
  }
  for (const [name, bytes] of files) {
    const title = new TextEncoder().encode(name)
    // Version 2.0, names in UTF-8, stored, time, date, checksum, both sizes, length of the name, no extras
    const same = [[2, 20], [2, 0x800], [2, 0], [2, time], [2, date], [4, crcOf(bytes)], [4, bytes.length], [4, bytes.length], [2, title.length], [2, 0]]
    const head = pack([4, 0x04034b50], ...same)
    parts.push(head, title, bytes)
    list.push(pack([4, 0x02014b50], [2, 20], ...same, [2, 0], [2, 0], [2, 0], [4, 0], [4, position]), title)
    position += head.length + title.length + bytes.length
  }
  const size = list.reduce((sum, part) => sum + part.length, 0)
  return new Blob([...parts, ...list, pack([4, 0x06054b50], [2, 0], [2, 0], [2, files.length], [2, files.length], [4, size], [4, position], [2, 0])], { type: 'application/zip' })
}
