// Images are made small enough before they are kept. Also used by the background script, which has no window.
const MAX_SIDE = 2000
const MAX_BYTES = 1_500_000
// A small screenshot stays exactly as it is
const KEEP_BYTES = 500_000

// Resolves to { bytes, type, width, height }, or null when the browser can't read it. Photos are always written anew,
// which also removes the place where they were taken.
export async function prepareImage(file) {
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
