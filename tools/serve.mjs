// Shows the extension's page at a local address, for trying it without installing: node tools/serve.mjs
import { createServer } from 'node:http'
import { readFile } from 'node:fs/promises'
import { join, normalize, sep } from 'node:path'

const root = join(import.meta.dirname, '../extension')
const types = { html: 'text/html; charset=utf-8', js: 'text/javascript', css: 'text/css', png: 'image/png', json: 'application/json' }

const server = createServer(async (request, response) => {
  const path = decodeURIComponent(new URL(request.url, 'http://localhost').pathname)
  const file = normalize(join(root, path === '/' ? 'app.html' : path))
  try {
    if (!file.startsWith(root + sep)) {
      throw new Error('outside')
    }
    const content = await readFile(file)
    // The rules an extension page has in Chrome
    response.writeHead(200, { 'Content-Type': types[file.split('.').pop()] ?? 'text/plain', 'Cache-Control': 'no-store', 'Content-Security-Policy': "script-src 'self'; object-src 'self'" })
    response.end(content)
  } catch {
    response.writeHead(404).end()
  }
})
server.listen(Number(process.argv[2] ?? 0), '127.0.0.1', () => console.log(`http://localhost:${server.address().port}/`))
