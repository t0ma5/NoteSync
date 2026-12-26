// The only part that talks to the server. The windows send it messages; it starts, syncs, and stops again by itself.
import { deriveKeys, PAIRING, readCode } from '../shared/crypto.js'
import { syncWithImages } from '../shared/images.js'
import { clipToNote, saveClip } from './clip.js'
import { readImage, readPage } from './page.js'
import { prepareImage } from './prepare.js'
import { getMeta, openNotes, setMeta } from './storage.js'

const WAIT_AFTER_CHANGE = 2000
const TIMEOUT = 30_000
// 2 MB over a slow connection
const IMAGE_TIMEOUT = 120_000
const WAIT_FOR_IMAGES = 10_000

class Refused extends Error {}

const notes = openNotes(() => {}, { isBackground: true })

// The link: { code, joined } - joined = the notes that were here before, until the first sync is through
async function open(link) {
  const engine = await notes
  const { server, vaultKey } = await readCode(PAIRING, link.code)
  const { encryptKey, token, vault } = await deriveKeys(vaultKey)
  engine.encryptKey = encryptKey
  const request = (path, method, body, headers = {}) => fetch(`${server}/v1/${vault}/${path}`, {
    method,
    headers: { Authorization: `Bearer ${token}`, ...headers },
    body,
    credentials: 'omit',
    // The code is never sent on to another address
    redirect: 'error',
    signal: AbortSignal.timeout(path === 'sync' ? TIMEOUT : IMAGE_TIMEOUT)
  })
  engine.requestImage = async (method, id, share, bytes) => {
    const response = await request(`image/${id}`, method, bytes, share ? { Share: `${share.vault}.${share.token}` } : {})
    return { status: response.status, bytes: new Uint8Array(await response.arrayBuffer()) }
  }
  engine.send = async body => {
    const response = await request('sync', 'POST', JSON.stringify(body))
    if ([401, 403, 404].includes(response.status)) {
      throw new Refused()
    }
    if (!response.ok) {
      throw new Error(`Status ${response.status}`)
    }
    return response.json()
  }
  await engine.load()
  if (engine.imageFailures.size === 0) {
    // The browser stops this script when there is nothing to do, and then it has forgotten them
    engine.imageFailures = new Map(await getMeta('imageFailures') ?? [])
  }
  return engine
}

async function syncOnce() {
  const link = await getMeta('link')
  if (!link) {
    return
  }
  const { channel } = await notes
  try {
    const engine = await open(link)
    const syncAll = () => syncWithImages(engine, engine.images, engine.requestImage)
    let result = await syncAll()
    const { unreadable } = result
    // Both delete for good, so they need what the windows wrote during the sync: a note may be out of the bin again
    if (link.joined) {
      await engine.load()
      await engine.deleteDoubles(link.joined)
      result = await syncAll()
      await setMeta('link', { code: link.code })
    }
    await engine.load()
    await engine.emptyOldBin()
    await engine.showHiddenRows()
    await setMeta('imageFailures', engine.imageFailures.size > 0 ? [...engine.imageFailures] : undefined)
    if (result.imagesLeft) {
      setTimeout(sync, WAIT_FOR_IMAGES)
    }
    // The windows may show an image that has just arrived
    engine.channel.postMessage('changed')
    const problem = unreadable > 0 ? 'unreadable' : result.tooLong > 0 ? 'tooLong' : result.refused > 0 ? 'shareRefused' : null
    await setMeta('status', { time: Date.now(), problem, admin: result.admin })
  } catch (error) {
    const last = await getMeta('status')
    await setMeta('status', { ...last, time: last?.time ?? null, problem: error instanceof Refused ? 'refused' : 'offline' })
  }
  channel.postMessage('status')
}

// work(engine) changes who may sync. Resolves to whether that worked.
const changePeople = work => inTurn(async () => {
  try {
    await work(await open(await getMeta('link')))
  } catch {
    return false
  }
  await syncOnce()
  return true
})

// One after the other, never two at once
let queue = Promise.resolve()
let waiting = 0
let running = 0
const inTurn = work => {
  running++
  const result = queue.then(work).finally(() => { running-- })
  queue = result.catch(() => {})
  return result
}

function sync() {
  // One that has not started yet covers everything until then
  if (waiting === 0) {
    waiting++
    return inTurn(() => {
      waiting--
      return syncOnce()
    })
  }
  return queue
}

// code: null disconnects. The notes stay here either way.
const link = code => inTurn(async () => {
  const engine = await notes
  await engine.load()
  engine.startOver(null)
  engine.imageFailures.clear()
  await setMeta('imageFailures', undefined)
  await engine.save(null)
  await setMeta('status', undefined)
  await setMeta('link', code === null ? undefined : { code, joined: engine.records('note').map(note => note.id) })
  await syncOnce()
  engine.channel.postMessage('status')
})

// Saving from any page with a right click

chrome.runtime.onInstalled.addListener(() => {
  chrome.contextMenus.removeAll(() => {
    for (const [id, title, contexts] of [
      ['selection', 'Save text to NoteSync', ['selection']],
      ['link', 'Save link to NoteSync', ['link']],
      ['image', 'Save image to NoteSync', ['image']],
      ['page', 'Save page to NoteSync', ['page']]
    ]) {
      chrome.contextMenus.create({ id, title, contexts })
    }
  })
})

// Resolves to null where it is not allowed, for example in a PDF or in the settings of the browser
async function runInPage(tab, frameId, func, arg) {
  try {
    const [{ result }] = await chrome.scripting.executeScript({ target: { tabId: tab.id, frameIds: [frameId ?? 0] }, func, args: [arg ?? null] })
    return result
  } catch {
    return null
  }
}

// The file when the site gives it, else what is visible of it on the screen, or null
async function getImage({ srcUrl, frameId }, tab) {
  const { data, screen, place } = await runInPage(tab, frameId, readImage, srcUrl) ?? {}
  const image = data && await prepareImage(await (await fetch(data)).blob())
  if (image || !place || frameId || !(await chrome.tabs.get(tab.id)).active) {
    return image || null
  }
  const picture = await createImageBitmap(await (await fetch(await chrome.tabs.captureVisibleTab(tab.windowId, { format: 'png' }))).blob())
  const scale = picture.width / screen[0]
  const [left, top] = [place.left, place.top].map(side => Math.round(Math.max(side, 0) * scale))
  const [right, bottom] = [place.right, place.bottom].map((side, i) => Math.round(Math.min(side, screen[i]) * scale))
  const canvas = new OffscreenCanvas(Math.max(right - left, 1), Math.max(bottom - top, 1))
  canvas.getContext('2d').drawImage(picture, -left, -top)
  return prepareImage(await canvas.convertToBlob())
}

async function saveFrom(info, tab) {
  const { selection, linkText, description } = await runInPage(tab, info.frameId, readPage, info.linkUrl) ?? {}
  // With the keys it is what is marked, or else the page
  const kind = info.menuItemId ?? (selection?.trim() ? 'selection' : 'page')
  const image = kind === 'image' ? await getImage(info, tab).catch(() => null) : null
  const clip = clipToNote({
    // An image that can't be had is at least kept as an address
    selection: kind === 'selection' ? selection?.trim() || info.selectionText : kind === 'image' && !image && /^https?:/.test(info.srcUrl) ? info.srcUrl : '',
    link: kind === 'link' ? info.linkUrl : '',
    linkText,
    page: { title: tab?.title, url: info.pageUrl ?? tab?.url, description: kind === 'page' ? description : '' }
  })
  const engine = await notes
  const save = async () => {
    const id = await saveClip(engine, clip)
    if (image) {
      await engine.addImage(id, image)
    }
  }
  if (running > 0) {
    // A sync can take minutes with many images. It has read the notes just now, and edits may come in between.
    await save()
  } else {
    await inTurn(async () => {
      await engine.load()
      await save()
    })
  }
}

async function saveAndShow(info, tab) {
  const saved = await saveFrom(info, tab).then(() => true, () => false)
  await chrome.action.setBadgeBackgroundColor({ color: saved ? '#444444' : '#a03030' })
  await chrome.action.setBadgeText({ text: saved ? '+1' : '!' })
  setTimeout(() => chrome.action.setBadgeText({ text: '' }), 3000)
  sync()
}

chrome.contextMenus.onClicked.addListener(saveAndShow)

chrome.commands.onCommand.addListener((command, tab) => {
  if (command === 'panel' && tab) {
    // Without waiting for anything first: the browser only allows it right after the key
    chrome.sidePanel.open({ windowId: tab.windowId }).catch(() => {})
  }
  // Not the pages of the browser itself, such as its settings or a new tab
  if (command === 'save' && /^https?:/.test(tab?.url)) {
    saveAndShow({ pageUrl: tab.url }, tab)
  }
})

// What was still waiting when the browser was closed
chrome.runtime.onStartup.addListener(sync)

let timer
chrome.runtime.onMessage.addListener((message, sender, answer) => {
  if (message === 'changed') {
    clearTimeout(timer)
    timer = setTimeout(sync, WAIT_AFTER_CHANGE)
    return false
  }
  if (message.addPerson || message.removePerson) {
    changePeople(engine => message.addPerson ? engine.addPerson(message.addPerson) : engine.removePerson(message.removePerson)).then(answer)
    return true
  }
  const work = message === 'sync' ? sync() : link(message.link)
  work.then(() => answer(true), () => answer(false))
  // The answer comes later
  return true
})
