// Images in a note: made small enough, shown under the title, and opened large
import { getField } from '../shared/records.js'
import { ask, h, showMessage } from './dom.js'

const MAX_SIDE = 2000
const MAX_BYTES = 1_500_000
// A small screenshot stays exactly as it is
const KEEP_BYTES = 500_000

const viewer = document.getElementById('viewer')

export const isImage = file => file.type.startsWith('image/')

// Resolves to { bytes, type, width, height }, or null when the browser can't read it. Photos are always written anew,
// which also removes the place where they were taken.
async function prepare(file) {
  let picture
  try {
    picture = await createImageBitmap(file)
  } catch {
    return null
  }
  const { width, height } = picture
  const isSmall = Math.max(width, height) <= MAX_SIDE
  if ((file.type === 'image/png' && isSmall && file.size <= KEEP_BYTES) || (file.type === 'image/gif' && file.size <= MAX_BYTES)) {
    return { bytes: new Uint8Array(await file.arrayBuffer()), type: file.type, width, height }
  }
  for (let side = Math.min(MAX_SIDE, Math.max(width, height)), quality = 0.88; ; side *= 0.8, quality = 0.75) {
    const scale = side / Math.max(width, height)
    const canvas = new OffscreenCanvas(Math.max(1, Math.round(width * scale)), Math.max(1, Math.round(height * scale)))
    canvas.getContext('2d').drawImage(picture, 0, 0, canvas.width, canvas.height)
    const blob = await canvas.convertToBlob({ type: 'image/webp', quality })
    if (blob.size <= MAX_BYTES) {
      return { bytes: new Uint8Array(await blob.arrayBuffer()), type: blob.type, width: canvas.width, height: canvas.height }
    }
  }
}

export async function addImages(engine, noteId, files) {
  let failed = 0
  for (const file of files) {
    const image = await prepare(file)
    image ? await engine.addImage(noteId, image) : failed++
  }
  if (failed > 0) {
    showMessage('This image can’t be read')
  }
}

// The addresses of the images that are shown, until the note is closed
const urls = new Map()

export function forgetImages() {
  urls.forEach(url => URL.revokeObjectURL(url))
  urls.clear()
}

async function urlOf(engine, image) {
  if (!urls.has(image.id)) {
    const bytes = await engine.images.read(image.id)
    if (!bytes) {
      return null
    }
    urls.set(image.id, URL.createObjectURL(new Blob([bytes], { type: getField(image, 'type') })))
  }
  return urls.get(image.id)
}

// Fills the box with the images of the note; those that are there already stay
export function showImages(engine, noteId, box, readOnly) {
  const images = engine.imagesOf(noteId)
  box.hidden = images.length === 0
  const shown = new Map([...box.children].map(element => [element.dataset.id, element]))
  const wanted = images.map(image => {
    const element = shown.get(image.id) ?? h('button', { type: 'button', className: 'image', 'data-id': image.id, 'aria-label': 'Open image' }, h('span', { className: 'caps' }, 'Loading'))
    if (!element.querySelector('img')) {
      urlOf(engine, image).then(url => {
        if (url && !element.querySelector('img')) {
          element.replaceChildren(h('img', { src: url, alt: '', width: getField(image, 'width'), height: getField(image, 'height') }))
          element.onclick = () => openImage(engine, image, url, readOnly)
        }
      })
    }
    return element
  })
  if (wanted.length !== box.children.length || wanted.some((element, i) => box.children[i] !== element)) {
    box.replaceChildren(...wanted)
  }
}

function openImage(engine, image, url, readOnly) {
  const button = (text, onclick, extra = '') => h('button', { type: 'button', className: `text-button ${extra}`, onclick }, text)
  const ending = getField(image, 'type').split('/')[1]
  viewer.replaceChildren(
    h('img', { src: url, alt: '' }),
    h('div', { className: 'actions' },
      !readOnly && button('Remove', async () => {
        if (await ask({ title: 'Remove this image?', text: 'It will be gone for good, on all devices.', action: 'Remove' })) {
          viewer.close()
          await engine.updateAll([image.id], { gone: true })
          engine.onChange()
        }
      }, 'danger'),
      button('Save', () => h('a', { href: url, download: `notesync-${image.id.slice(0, 6)}.${ending}` }).click()),
      button('Close', () => viewer.close(), 'primary')))
  viewer.showModal()
}
