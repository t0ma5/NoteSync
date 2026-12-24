// The files of images. A record of kind `image` says to which note one belongs; the file itself travels on its own, once,
// because it never changes. So syncing texts stays quick. Every device gets all files, for use without a connection.
//
// files: where this device keeps them, see storage.js. request(method, id, share, bytes) talks to the server and resolves
// to { status, bytes }; share = { vault, token } of a shared note.
import { decryptBytes, encryptBytes } from './crypto.js'
import { getField, isGone } from './records.js'

// In one go. The rest follows a little later, so a new device with many images is not stopped by the firewall.
const AT_ONCE = 6
// An image that can't be sent or got now waits before its next try, longer each time
const FIRST_WAIT = 20_000
const LONGEST_WAIT = 60 * 60_000

// What it is called when it is saved as a file. The type comes from others, so it could be anything.
export const imageEnding = image => /^image\/(png|jpeg|webp|gif)$/.exec(getField(image, 'type') ?? '')?.[1] ?? 'bin'

const nameOf = id => `image|${id}`

// Both resolve to the status of the answer
async function upload(engine, files, request, id) {
  const { encryptKey, share } = await engine.vaultOf(id)
  const { status } = await request('PUT', id, share, await encryptBytes(encryptKey, nameOf(id), await files.read(id)))
  if (status === 200 || status === 413) {
    await files.markSent(id)
  }
  return status
}

async function download(engine, files, request, id) {
  const { encryptKey, share } = await engine.vaultOf(id)
  const { status, bytes } = await request('GET', id, share)
  if (status === 200) {
    try {
      await files.save(id, await decryptBytes(encryptKey, nameOf(id), bytes), true)
    } catch {
      // Damaged
      return 422
    }
  }
  return status
}

// Files of images that were deleted
export async function cleanImages(engine, files) {
  for (const id of await files.ids()) {
    const entry = engine.state.entries[id]
    if (entry && isGone(entry.record)) {
      await files.remove(id)
    }
  }
}

// Returns what engine.sync() does, with imagesLeft: whether there is more to send or get right away
export async function syncWithImages(engine, files, request) {
  let left = AT_ONCE
  let isStopped = false
  const run = async (work, ids) => {
    for (const id of ids) {
      if (left === 0 || isStopped) {
        return
      }
      const failure = engine.imageFailures.get(id)
      if (failure && Date.now() < failure.until) {
        continue
      }
      left--
      // 0: no connection, or too slow for this one. The notes must not wait for it.
      const status = await work(engine, files, request, id).catch(() => 0)
      isStopped = status === 0 || status >= 429
      if (status === 200) {
        engine.imageFailures.delete(id)
      } else {
        const wait = Math.min((failure?.wait ?? FIRST_WAIT / 2) * 2, LONGEST_WAIT)
        engine.imageFailures.set(id, { wait, until: Date.now() + wait })
      }
    }
  }
  const unsent = async () => (await files.unsent()).filter(id => engine.get(id))
  // Before the first sync with a server it is not clear yet whether it is a new one
  const isConnected = ({ space }) => Boolean((space ? engine.state.shares[space] : engine.state)?.epoch)
  // Files first, so the others find them as soon as they hear about the image
  await run(upload, (await unsent()).filter(id => isConnected(engine.state.entries[id])))
  const result = await engine.sync()
  await cleanImages(engine, files)

  // A new server, or a new code: it has none of them
  const known = new Set(await files.ids())
  const images = engine.records('image').map(image => image.id)
  for (const id of images) {
    if (known.has(id) && engine.state.restarted.includes(engine.state.entries[id].space ?? '')) {
      await files.markUnsent(id)
    }
  }
  if (engine.state.restarted.length > 0) {
    if (result.admin && engine.state.restarted.includes('')) {
      await engine.sendPeople()
    }
    // What failed with the old one says nothing about this one
    engine.imageFailures.clear()
    // Only now, so that it is done after all when this was cut off
    engine.state.restarted = []
    await engine.save([])
  }
  await run(upload, await unsent())
  await run(download, images.filter(id => !known.has(id)))
  return { ...result, imagesLeft: left === 0 && !isStopped }
}
