// Images in a note: made small enough, shown under the title, and opened large
import { imageEnding } from '../shared/images.js'
import { getField } from '../shared/records.js'
import { ask, h, showMessage } from './dom.js'
import { prepareImage } from './prepare.js'

const viewer = document.getElementById('viewer')

export const isImage = file => file.type.startsWith('image/')

export async function addImages(engine, noteId, files) {
  let failed = 0
  for (const file of files) {
    const image = await prepareImage(file)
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
  const ending = imageEnding(image)
  viewer.replaceChildren(
    h('img', { src: url, alt: '' }),
    h('div', { className: 'actions' },
      !readOnly && button('Remove', async () => {
        if (await ask({ title: 'Remove this image?', text: 'It will be gone for good, on all devices.', action: 'Remove', danger: true })) {
          viewer.close()
          await engine.updateAll([image.id], { gone: true })
          engine.onChange()
        }
      }, 'danger'),
      button('Save', () => h('a', { href: url, download: `notesync-${image.id.slice(0, 6)}.${ending}` }).click()),
      button('Close', () => viewer.close(), 'primary')))
  viewer.showModal()
}
