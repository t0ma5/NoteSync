// Two browsers with the extension, syncing through the Worker on this PC: node tools/extension-check.mjs [folder for pictures]
// BROWSER = path of Brave or Chrome. Uses throwaway profiles, never your own.
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { cpSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { createServer } from 'node:http'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { deriveKeys, makeCode, newVaultKey, PAIRING } from '../extension/shared/crypto.js'
import { startServer } from './local-server.mjs'

const folder = mkdtempSync(join(tmpdir(), 'notesync-check-'))
const pictures = process.argv[2]
const wait = ms => new Promise(resolve => setTimeout(resolve, ms))
setTimeout(() => {
  console.error('Took too long')
  process.exit(1)
}, 110_000).unref()

// The same extension, but allowed to reach this PC and to read pages without asking: nobody can click on the question or
// on the right-click menu here
const extension = join(folder, 'extension')
cpSync(join(import.meta.dirname, '../extension'), extension, { recursive: true })
const manifest = JSON.parse(readFileSync(join(extension, 'manifest.json'), 'utf8'))
manifest.host_permissions = ['<all_urls>']
writeFileSync(join(extension, 'manifest.json'), JSON.stringify(manifest))

async function openBrowser(name) {
  // Backups must not end up in the real folder for downloads
  const downloads = join(folder, `${name}-downloads`)
  mkdirSync(join(folder, name, 'Default'), { recursive: true })
  mkdirSync(downloads)
  writeFileSync(join(folder, name, 'Default', 'Preferences'), JSON.stringify({ download: { default_directory: downloads, prompt_for_download: false } }))
  const args = [`--user-data-dir=${join(folder, name)}`, '--headless=new', '--no-first-run', '--remote-debugging-pipe', '--enable-unsafe-extension-debugging', 'about:blank']
  const browser = spawn(process.env.BROWSER, args, { stdio: ['ignore', 'ignore', 'ignore', 'pipe', 'pipe'] })
  const answers = new Map()
  const problems = []
  let count = 0
  let text = ''
  browser.stdio[4].on('data', data => {
    text += data
    const messages = text.split('\0')
    text = messages.pop()
    for (const message of messages.map(JSON.parse)) {
      answers.get(message.id)?.(message)
      if (message.method === 'Runtime.exceptionThrown') {
        problems.push(message.params.exceptionDetails.exception?.description ?? message.params.exceptionDetails.text)
      }
    }
  })
  const send = (method, params = {}, sessionId) => new Promise((resolve, reject) => {
    answers.set(++count, message => message.error ? reject(new Error(`${method}: ${message.error.message}`)) : resolve(message.result))
    browser.stdio[3].write(JSON.stringify({ id: count, method, params, sessionId }) + '\0')
  })
  const { id } = await send('Extensions.loadUnpacked', { path: extension })

  return {
    problems,
    // Windows and the side panel, not the toolbar window
    countPages: async () => (await send('Target.getTargets', { filter: [{}] })).targetInfos.filter(({ url }) => url === `chrome-extension://${id}/app.html`).length,
    savedFiles: () => readdirSync(downloads, { recursive: true }).filter(file => file.endsWith('.notesync')),
    async runInBackground(expression) {
      const { targetInfos } = await send('Target.getTargets')
      const { targetId } = targetInfos.find(({ type, url }) => type === 'service_worker' && url.includes(id))
      const { sessionId } = await send('Target.attachToTarget', { targetId, flatten: true })
      const { exceptionDetails, result } = await send('Runtime.evaluate', { expression: `Promise.resolve(${expression}).then(list => Array.isArray(list) ? list.map(({ name, shortcut }) => [name, shortcut]) : null)`, awaitPromise: true, returnByValue: true }, sessionId)
      assert.equal(exceptionDetails, undefined)
      return result.value
    },
    // Resolves to a function that runs code in that page
    async openPage(url) {
      const { targetId } = await send('Target.createTarget', { url, newWindow: true, width: 800, height: 600 })
      const { sessionId } = await send('Target.attachToTarget', { targetId, flatten: true })
      return expression => send('Runtime.evaluate', { expression }, sessionId)
    },
    async open(query = '') {
      const { targetId } = await send('Target.createTarget', { url: `chrome-extension://${id}/app.html${query}`, newWindow: true, width: 420, height: 640 })
      const { sessionId } = await send('Target.attachToTarget', { targetId, flatten: true })
      await send('Runtime.enable', {}, sessionId)
      const run = async code => {
        const expression = `(async () => {
          const wait = ms => new Promise(resolve => setTimeout(resolve, ms))
          const $ = (selector, root = document) => root.querySelector(selector)
          const button = (name, root = document) => [...root.querySelectorAll('button')].find(b => b.textContent === name || b.title === name || b.ariaLabel === name || $('.setting-name', b)?.textContent === name)
          // Opens the settings, if they are not open yet, and presses one
          const setting = async name => {
            if (!$('#settings').open) {
              button('Menu').click(); await wait(100); button('Settings', $('.menu')).click(); await until(() => $('#settings').open)
            }
            button(name, $('#settings')).click(); await wait(200)
          }
          const type = (field, value) => { field.value = value; field.dispatchEvent(new Event('input')) }
          const titles = () => [...document.querySelectorAll('.note h2 button')].map(b => b.textContent).sort()
          const until = async test => { for (let i = 0; i < 300 && !await test(); i++) await wait(50); if (!await test()) throw new Error('never: ' + test) }
          ${code}
        })()`
        const { result, exceptionDetails } = await send('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true, userGesture: true }, sessionId)
        if (exceptionDetails) {
          throw new Error(exceptionDetails.exception?.description ?? exceptionDetails.text)
        }
        return result.value
      }
      // Fails while the page is still being loaded
      for (let tries = 0; !await run('return Boolean(button("Menu")?.firstChild)').catch(() => false); tries++) {
        assert.ok(tries < 100, 'The page did not open')
        await wait(100)
      }
      return {
        run,
        close: () => send('Target.closeTarget', { targetId }),
        // With the mouse, not by script
        async click(selector) {
          const [x, y] = await run(`const box = $('${selector}').getBoundingClientRect(); return [box.x + box.width / 2, box.y + box.height / 2]`)
          for (const type of ['mousePressed', 'mouseReleased']) {
            await send('Input.dispatchMouseEvent', { type, x, y, button: 'left', clickCount: 1 }, sessionId)
          }
        },
        async picture(file) {
          if (pictures) {
            const { data } = await send('Page.captureScreenshot', { format: 'png' }, sessionId)
            writeFileSync(join(pictures, `${file}.png`), Buffer.from(data, 'base64'))
          }
        }
      }
    },
    async close() {
      const closed = new Promise(resolve => browser.on('exit', resolve))
      send('Browser.close').catch(() => {})
      await Promise.race([closed, wait(5000)])
      browser.kill()
    }
  }
}

const vaultKey = newVaultKey()
const keys = await deriveKeys(vaultKey)
let server = await startServer([keys], join(folder, 'server'))
const { port } = await server.ready
const code = await makeCode(PAIRING, `http://localhost:${port}`, vaultKey)

const checklist = JSON.stringify([{ id: 0, title: 'Milk', isDone: false }, { id: 1, title: 'Bread', isDone: true }])
const old = { path: '', protectionType: -1, protectionHash: '' }
const backup = JSON.stringify({ notes: [
  { ...old, title: 'Shopping', type: 'TYPE_CHECKLIST', value: checklist, pinned: 1, sortOrder: 1 },
  { ...old, title: 'Plan', type: 'TYPE_TEXT', value: 'one\ntwo\nthree', sortOrder: 2 }
] })
const importNotes = `
  const files = new DataTransfer(); files.items.add(new File([${JSON.stringify(backup)}], 'b.json'))
  $('#file').files = files.files; $('#file').dispatchEvent(new Event('change')); await until(() => titles().length === 2);`
const connectWith = pairing => `
  await setting('Sync');
  type($('#question input'), ${JSON.stringify(pairing)}); button('Connect').click()
  await until(() => $('#snackbar').textContent === 'Connected');`
const connect = connectWith(code)
const sync = 'await chrome.runtime.sendMessage("sync"); await wait(200);'
const bodyOf = title => `
  button(${JSON.stringify(title)}).click(); await wait(50); if (button('Edit')) button('Edit').click(); const body = $('#editor .body');`

const [a, b] = await Promise.all([openBrowser('a'), openBrowser('b')])
let failed = true
try {
  const pageA = await a.open()
  const pageB = await b.open()
  await pageA.run(importNotes + 'type($("#search"), "")')
  assert.equal(await pageA.run(`await setting('Sync');
    type($('#question input'), 'TN1.wrong'); button('Connect').click(); await wait(200); const text = $('#question .error').textContent; button('Cancel').click(); return text`), 'This code is not complete.')
  await pageA.run(connect)
  await pageB.run(importNotes + connect)
  assert.deepEqual(await pageB.run('return titles()'), ['Plan', 'Shopping'])
  await pageA.run(sync)
  assert.deepEqual(await pageA.run('return titles()'), ['Plan', 'Shopping'])
  console.log('both connected, the same backup on both gives each note once')

  await pageA.run("await setting('Sync')")
  await pageA.picture('sync')
  await pageA.run("button('Add phone').click(); await until(() => $('.qr'))")
  await pageA.picture('qr')
  await pageA.run("button('Close').click()")

  // A toolbar window that closes right after typing: the background script still sends it
  const popup = await a.open('?popup')
  await popup.run(bodyOf('Plan') + "type(body, 'one\\ntwo\\nthree, from A')")
  await popup.close()
  await wait(3500)
  assert.match(await pageB.run(sync + bodyOf('Plan') + 'return body.value'), /from A$/)
  console.log('typed in a window that closed at once: arrives')

  // Open in B, changed in A, and typed on in B
  await pageA.run(bodyOf('Plan') + "type(body, 'ONE\\ntwo\\nthree, from A')")
  await wait(3000)
  await pageB.run("type($('#editor .body'), $('#editor .body').value + '\\nfour'); " + sync)
  assert.equal(await pageB.run("return $('#editor .body').value"), 'ONE\ntwo\nthree, from A\nfour')
  await pageA.run(sync)
  assert.equal(await pageA.run("return $('#editor .body').value"), 'ONE\ntwo\nthree, from A\nfour')
  console.log('the same note open on both: both changes stay')

  await server.dispose()
  await pageA.run("button('Back').click(); type($('.add'), 'Eggs'); $('.add').dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter' })); await wait(200); " + sync)
  assert.equal(await pageA.run("return $('#sync-state').textContent"), 'Offline')
  await pageA.picture('offline')
  server = await startServer([keys], join(folder, 'server'), Number(port))
  await pageA.run(sync)
  assert.equal(await pageA.run("return $('#sync-state').textContent"), '')
  assert.deepEqual(await pageB.run(sync + "button('Back').click(); await wait(100); return [...document.querySelectorAll('.note .text')].map(e => e.textContent)"), ['Milk', 'Eggs'])
  console.log('server away and back: shown, and nothing lost')

  await pageB.run("await setting('Sync'); button('Disconnect').click(); await wait(200); button('Disconnect').click(); await wait(500)")
  assert.deepEqual(await pageB.run('return [titles(), Boolean(button("Menu"))]'), [['Plan', 'Shopping'], true])
  await pageB.run(connect)
  assert.deepEqual(await pageB.run(sync + 'return titles()'), ['Plan', 'Shopping'])
  console.log('disconnected and connected again: nothing twice')

  // B writes into a note, and A shares it before it has heard of that. Without the server it is not shared at all.
  const shareNow = "button('More').click(); await wait(100); button('Share').click(); await wait(200); button('Share', $('#question')).click();"
  await pageA.run("button('New note').click(); await wait(100); button('Note', $('.menu')).click(); await wait(100); type($('#editor .title'), 'Both'); type($('#editor .body'), 'first'); await wait(300); button('Back').click(); await wait(200); " + sync)
  await pageB.run(sync + bodyOf('Both') + "type(body, 'first, and more from B'); await wait(300); button('Back').click(); await wait(200)")
  await server.dispose()
  assert.equal(await pageA.run("button('Both').click(); await wait(100); " + shareNow + " await until(() => $('#snackbar').textContent.startsWith('Not shared')); return titles().includes('Both')"), true)
  server = await startServer([keys], join(folder, 'server'), Number(port))
  await pageB.run(sync)
  await pageA.run("button('Both').click(); await wait(100); " + shareNow + " await until(() => $('.qr')); button('Close').click(); await wait(100); if (button('Edit')) button('Edit').click()")
  assert.equal(await pageA.run("return $('#editor .body').value"), 'first, and more from B')
  await pageA.run("button('More').click(); await wait(100); button('Delete').click(); await wait(300); " + sync)
  await pageB.run(sync)
  assert.deepEqual([await pageA.run('return titles()'), await pageB.run('return titles()')], [['Plan', 'Shopping'], ['Plan', 'Shopping']])
  console.log('shared right after a change on another device: the change is in it')

  // B now belongs to a friend, who connects with a pairing code of their own
  await pageB.run("await setting('Sync'); button('Disconnect').click(); await wait(200); button('Disconnect').click(); await wait(500)")
  const friendCode = await pageA.run(`
    let copied; navigator.clipboard.writeText = async text => { copied = text }
    await setting('People'); button('Add person').click(); await wait(100)
    type($('#question input'), 'Mika'); button('Add', $('#question')).click()
    await until(() => $('.qr')); button('Copy code').click(); await wait(100); button('Close').click(); await wait(100)
    await setting('People'); await until(() => $('.people li')); return copied`)
  await pageA.picture('people')
  await pageA.run("button('Close').click()")
  await wait(3500)
  await pageB.run(connectWith(friendCode))
  assert.equal(await pageB.run(sync + "button('Menu').click(); await wait(100); button('Settings', $('.menu')).click(); await until(() => $('#settings').open); const seen = !button('People', $('#settings')).hidden; $('#settings').close(); return seen"), false)
  const shareCode = await pageA.run(`
    let copied; navigator.clipboard.writeText = async text => { copied = text }
    button('Shopping').click(); await wait(100); type($('#editor .add'), 'Half typed')
    button('More').click(); await wait(100); button('Share').click(); await wait(200); button('Share', $('#question')).click()
    await until(() => $('.qr')); button('Copy code').click(); await wait(100)
    return copied`)
  await pageA.picture('share')
  await pageA.run("button('Close').click(); await wait(100); " + sync)
  assert.match(shareCode, /^TNS1\./)
  await pageA.picture('shared-note')
  const add = value => `button('Menu').click(); await wait(100); button('Add shared note').click(); await wait(200)
    type($('#question input'), ${JSON.stringify(value)}); button('Add', $('#question')).click(); await wait(200); await until(() => $('#snackbar').textContent); await wait(1500); return $('#snackbar span').textContent`
  assert.equal(await pageB.run(add(code)), 'This is a pairing code, not the code of a shared note')
  assert.equal(await pageB.run(add(shareCode)), 'Shared note added')
  assert.deepEqual(await pageB.run('return titles()'), ['Plan', 'Shopping', 'Shopping'])
  await pageB.picture('friend')
  const shownRows = "[...document.querySelectorAll('#editor .row textarea')].map(e => e.value)"
  assert.deepEqual(await pageB.run(`[...document.querySelectorAll('.note')].find(n => n.textContent.includes('Shared')).querySelector('h2 button').click(); await wait(100)
    type($('#editor .add'), 'From the friend'); $('#editor .add').dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter' })); await wait(300); ${sync} return ${shownRows}`), ['Milk', 'Eggs', 'Half typed', 'From the friend', 'Bread'])
  assert.deepEqual(await pageA.run(sync + `return ${shownRows}`), ['Milk', 'Eggs', 'Half typed', 'From the friend', 'Bread'])
  assert.deepEqual(await pageA.run("button('Back').click(); await wait(100); return titles()"), ['Plan', 'Shopping'])
  console.log('shared with a friend: both see the same rows, and only of that note')

  await pageA.run(`await setting('People'); button('Remove').click(); await wait(100)
    button('Remove', $('#question')).click(); await until(() => $('#question').open && !$('.people li') && button('Add person')); button('Close').click()`)
  await wait(3500)
  assert.equal(await pageB.run(sync + "return $('#sync-state').textContent"), 'Not synced')
  console.log('added and removed in People, which only the admin has')

  // The four extras
  await pageA.run(sync)
  await a.runInBackground(`chrome.contextMenus.onClicked.dispatch({ menuItemId: 'selection', selectionText: 'Marked words', pageUrl: 'https://example.com/a' }, { id: -1, title: 'Example page' })`)
  assert.equal(await pageA.run(`await until(() => titles().includes('Example page')); ${bodyOf('Example page')} const text = body.value; button('Back').click(); await wait(100); return text`), 'https://example.com/a\n\n> Marked words')

  // A page with two images. The browser doesn't hand out the one from another address, so that one is taken off the screen.
  const site = createServer((request, response) => {
    if (request.url.startsWith('/pic')) {
      response.setHeader('Content-Type', 'image/png')
      response.end(readFileSync(join(import.meta.dirname, '../extension/icons/128.png')))
      return
    }
    response.setHeader('Content-Type', 'text/html')
    response.end(`<title>Soup</title><meta name="description" content="How to  cook it"><body style="margin:0;background:#fff">
      <a href="/other?utm_source=x">Another <b>soup</b></a><br>
      <div id="words"><h2>For <i>two</i></h2><p>Take <b>one <strong>big</strong> </b>onion,\n see <a href="/onions">all onions</a><a href="#n">[1]</a>.</p><style>x</style><p hidden>no</p>
        <ul><li>Cut<ul><li><em>small</em></li></ul></li><li><p>Fry</p><p>5 * 2 min</p></li></ul><pre>a  b\n  c</pre><table><tr><td>Salt</td><td>1 g</td></tr><tr><td>Oil</td><td>2 g</td></tr></table>
        <blockquote><p>Said</p><pre>x
\`\`\`y</pre></blockquote><ul><li><pre>z</pre></li><ul><li>deep</li></ul></ul><table><tr><td><pre>1\n2</pre></td><td><pre>m\nn</pre></td></tr></table></div><img src="/pic1.png" width="64"><br>
      <img src="http://127.0.0.1:${site.address().port}/pic2.png" width="200" height="100" style="position:absolute;left:300px;top:200px">`)
  })
  await new Promise(resolve => site.listen(0, resolve))
  const address = `http://localhost:${site.address().port}/`
  await a.openPage(address)
  await wait(500)
  const save = info => a.runInBackground(`chrome.tabs.query({ url: '${address}' }).then(([tab]) => chrome.contextMenus.onClicked.dispatch({ pageUrl: tab.url, frameId: 0, ...${JSON.stringify(info)} }, tab))`)
  await save({ menuItemId: 'page' })
  await pageA.run("await until(() => titles().includes('Soup'))")
  // With its formatting
  const words = await a.openPage(`${address}?words`)
  await wait(300)
  await words("getSelection().selectAllChildren(document.getElementById('words'))")
  await a.runInBackground(`chrome.tabs.query({ url: '${address}?words' }).then(([tab]) => chrome.contextMenus.onClicked.dispatch({ menuItemId: 'selection', selectionText: 'x', pageUrl: 'https://example.com/words', frameId: 0 }, { ...tab, title: 'Words' }))`)
  await pageA.run("await until(() => titles().includes('Words')); button('Words').click(); await wait(100)")
  await pageA.picture('words')
  assert.equal(await pageA.run(`button('Edit').click(); const text = $('#editor .body').value; button('Back').click(); await wait(100); return text`), ['https://example.com/words', '',
    ...['## For two', '', `Take **one big** onion, see [all onions](${address}onions)[1].`, '', '- Cut', '  - *small*', '- Fry', '  5 \\* 2 min', '', '```', 'a  b', '  c', '```', '', 'Salt | 1 g', 'Oil | 2 g', '', '> Said', '>', '> ```', '> x', '> \u200b```y', '> ```', '', '```', 'z', '```', '  - deep', '', '```', 'm', 'n', '```'].map(line => `> ${line}`.trim())].join('\n'))

  await save({ menuItemId: 'link', linkUrl: `${address}other?utm_source=x` })
  await pageA.run("await until(() => titles().includes('Another soup'))")
  await save({ menuItemId: 'image', srcUrl: `${address}pic1.png` })
  await pageA.run(`button('Soup').click(); await until(() => $('#editor .image img')?.naturalWidth === 128)`)
  await save({ menuItemId: 'image', srcUrl: `http://127.0.0.1:${site.address().port}/pic2.png` })
  const sizes = await pageA.run(`await until(() => document.querySelectorAll('#editor .image img').length === 2 && [...document.querySelectorAll('#editor .image img')].every(image => image.naturalWidth)); await wait(200)
    return [...document.querySelectorAll('#editor .image img')].map(image => [image.naturalWidth, image.naturalHeight])`)
  assert.equal(sizes[1][0] / sizes[1][1], 2)
  await pageA.picture('saved-page')
  assert.equal(await pageA.run(`if (button('Edit')) button('Edit').click(); const text = $('#editor .body').value; button('Back').click(); await wait(100); return text`), `${address}\n\n> How to cook it`)
  assert.equal(await pageA.run(`${bodyOf('Another soup')} const text = body.value; button('Back').click(); await wait(100); return text`), `${address}other`)
  site.closeAllConnections()
  site.close()

  // Tags in the text, and the filter with everything that was saved
  await pageA.run(`${bodyOf('Plan')} type(body, body.value + '\\n#Work'); await wait(300); button('Back').click(); await wait(200); button('Work', $('#chips')).click(); await wait(100)`)
  assert.deepEqual(await pageA.run('return titles()'), ['Plan'])
  await pageA.run("button('saved', $('#chips')).click(); await wait(100)")
  await pageA.picture('saved')
  assert.deepEqual(await pageA.run('return titles()'), ['Another soup', 'Example page', 'Soup', 'Words'])
  // Tasks in a text, and a list pasted into the title of a new one
  assert.equal(await pageA.run(`button('All', $('#chips')).click(); await wait(100); button('New note').click(); await wait(100); button('Note', $('.menu')).click(); await wait(100)
    type($('#editor .title'), 'Tasks'); type($('#editor .body'), '- [ ] one\\n- [x] two'); await wait(200); button('View').click(); await wait(100)
    $('.task input').click(); await wait(200); const kept = document.activeElement.dataset.key; button('Edit').click(); const text = $('#editor .body').value; button('Back').click(); await wait(100); return text`), '- [x] one\n- [x] two')
  assert.deepEqual(await pageA.run(`button('New note').click(); await wait(100); button('Checklist', $('.menu')).click(); await wait(100)
    const data = new DataTransfer(); data.setData('text', '1. Flour\\n2. Sugar\\n'); $('#editor .title').dispatchEvent(new ClipboardEvent('paste', { clipboardData: data, bubbles: true, cancelable: true }))
    await wait(300); const rows = [...document.querySelectorAll('#editor .row textarea')].map(row => row.value); type($('#editor .title'), 'Baking'); await wait(200); button('Back').click(); await wait(100); return rows`), ['Flour', 'Sugar'])
  await pageA.run("button('All', $('#chips')).click(); await wait(100)")
  // A list that is read only can't be sorted, and a link follows a note that was renamed when the window closed at once
  await pageA.run("button('New note').click(); await wait(100); button('Note', $('.menu')).click(); await wait(100); type($('#editor .title'), 'Points'); type($('#editor .body'), 'to [[Baking]]'); await wait(200); button('Back').click(); await wait(100)")
  const quick = await a.open()
  await quick.run("button('Baking').click(); await wait(100); type($('#editor .title'), 'Cakes'); await wait(100)")
  await quick.close()
  const later = await a.open()
  assert.equal(await later.run("await wait(300); button('Points').click(); await wait(100); if (button('Edit')) button('Edit').click(); return $('#editor .body').value"), 'to [[Cakes]]')
  await later.close()
  console.log('a right click saves text, pages, links and images, one note for each page; #tags work')

  assert.equal(await pageA.run(`${bodyOf('Plan')} const before = body.value; type(body, 'x'.repeat(150)); await wait(200); type(body, 'Oops'); await wait(300)
    button('More').click(); await wait(100); button('Older versions').click(); await until(() => $('.versions button')); return $('.versions .first').textContent`), 'x'.repeat(150))
  await pageA.picture('versions')
  assert.equal(await pageA.run(`$('.versions button').click(); await wait(100); button('Restore').click(); await wait(400); return $('#editor .body').value`), 'x'.repeat(150))
  assert.equal(await pageA.run(`button('More').click(); await wait(100); button('Older versions').click(); await until(() => $('.versions button')); const first = $('.versions .first').textContent
    button('Close').click(); return first`), 'Oops')
  console.log('older versions: brought back, and the one before that is kept too')

  await pageA.run("button('More').click(); await wait(100); button('Remind me').click(); await wait(200)")
  await pageA.picture('remind')
  assert.equal(await pageA.run(`type($('#question input'), '2026-01-02T09:00'); button('Set').click(); await wait(300); button('Back').click(); await wait(200); return $('.reminder button span:last-child').textContent`), 'Plan')
  await pageA.picture('reminder')
  await pageA.run("button('Done', $('#reminders')).click(); await wait(300); if ($('.reminder')) throw new Error('still there')")
  console.log('a reminder stays on top until it is done')

  // The new-note menu has as much space on the right as on the left
  const sides = await pageA.run(`button('New note').click(); await wait(150)
    const menu = $('.menu').getBoundingClientRect(); const lines = [...document.querySelectorAll('.menu button')].map(line => {
      const range = document.createRange(); range.selectNodeContents(line); return range.getBoundingClientRect() })
    return [Math.min(...lines.map(line => line.left)) - menu.left, menu.right - Math.max(...lines.map(line => line.right))].map(Math.round)`)
  assert.ok(Math.abs(sides[0] - sides[1]) <= 1, `menu: ${sides}`)
  await pageA.picture('menu-new')
  await pageA.run("$('.menu').hidePopover(); await wait(100)")

  // One that repeats, and a link from one note to another
  await pageA.run(`button('Plan').click(); await wait(200); button('More').click(); await wait(100); button('Remind me').click(); await wait(200)
    $('#question select').value = 'day'; type($('#question input'), '2026-01-02T09:00'); button('Set').click(); await wait(300)
    if ($('#editor .body').hidden) button('Edit').click(); await wait(100)
    const body = $('#editor .body'); body.focus(); body.setSelectionRange(0, 0); document.execCommand('insertText', false, '['); document.execCommand('insertText', false, '['); await wait(200)`)
  await pageA.picture('link')
  assert.equal(await pageA.run(`button('Shopping', $('#question')).click(); await wait(300); return $('#editor .body').value.slice(0, 12)`), '[[Shopping]]')
  assert.equal(await pageA.run(`button('View').click(); await wait(100); $('.note-link').click(); await wait(300); return $('#editor .title').value`), 'Shopping')
  assert.equal(await pageA.run(`button('Back').click(); await wait(300); return $('#editor .title').value`), 'Plan')
  await pageA.run(`button('Back').click(); await wait(300); button('Done', $('#reminders')).click(); await wait(300)
    if ($('.reminder')) throw new Error('still there'); if (!$('#snackbar').textContent.startsWith('Again ')) throw new Error($('#snackbar').textContent)`)
  console.log('a daily reminder comes back, and a link opens the other note')

  // A screenshot from the clipboard, into the open note and, without one, into a new note
  const paste = `
    const canvas = new OffscreenCanvas(3000, 1500); const paint = canvas.getContext('2d')
    paint.fillStyle = '#3a6'; paint.fillRect(0, 0, 3000, 1500); paint.fillStyle = '#fff'; paint.font = '300px sans-serif'; paint.fillText('Screenshot', 300, 900)
    const data = new DataTransfer(); data.items.add(new File([await canvas.convertToBlob()], 'image.png', { type: 'image/png' }))
    document.dispatchEvent(new ClipboardEvent('paste', { clipboardData: data, bubbles: true, cancelable: true }));
    await until(() => $('#editor .image img')?.naturalWidth);`
  assert.equal(await pageA.run(`button('Shopping').click(); await wait(100); ${paste} return $('#editor .image img').naturalWidth`), 2000)
  await pageA.picture('image')
  await pageA.run("$('.image').click(); await wait(200)")
  await pageA.picture('image-open')
  await pageA.run("button('Close', $('#viewer')).click(); button('Back').click(); await wait(200)")
  await pageA.run(`${paste} button('Back').click(); await wait(200)`)
  assert.equal(await pageA.run("return titles().filter(title => title === 'Image').length"), 1)
  await pageA.run(sync)
  // B is the same person on another computer
  await pageB.run("await setting('Sync'); button('Disconnect').click(); await wait(200); button('Disconnect').click(); await wait(500)")
  await pageB.run(connect)
  await pageB.run(sync + "button('Image').click(); await until(() => $('#editor .image img')?.naturalWidth); button('Back').click()")
  console.log('a pasted screenshot arrives on the other computer')

  // Search, a list made into a note and back, the export imported on the other computer, and links seen from the other side
  await pageA.run("if ($('#editor').open) button('Back').click(); $('#settings').close(); await wait(100); type($('#search'), 'eggs MÍLK'); await wait(200)")
  await pageA.picture('search')
  assert.deepEqual(await pageA.run("return [titles(), [...document.querySelectorAll('mark')].map(mark => mark.textContent)]"), [['Shopping', 'Shopping'], ['Milk', 'Eggs', 'Milk', 'Eggs']])
  // In a name too: bright, and the rest of it quiet
  assert.deepEqual(await pageA.run(`const colorOf = element => getComputedStyle(element).color; const name = () => $('.note h2 button'); const plain = colorOf(name()); type($('#search'), 'shop'); await wait(200)
    return [colorOf($('mark', name())) === plain, colorOf(name()) === plain, colorOf(name()) === colorOf($('.note-info')), getComputedStyle($('mark')).backgroundColor]`), [true, false, true, 'rgba(0, 0, 0, 0)'])
  await pageA.picture('search-name')
  await pageA.run("type($('#search'), ''); await wait(100); button('Shopping').click(); await wait(100)")
  const rowsBefore = await pageA.run(`return ${shownRows}`)
  await pageA.run("type($('#editor .add'), 'Typed'); button('More').click(); await wait(100); button('Make it a note').click(); await until(() => $('#editor .body'))")
  await pageA.picture('now-a-note')
  assert.deepEqual((await pageA.run("return $('#editor .body').value")).split('\n').map(line => line.slice(6)).sort(), [...rowsBefore, 'Typed'].sort())
  await pageA.run("button('Undo').click(); await until(() => $('#editor .row'))")
  assert.deepEqual((await pageA.run(`return ${shownRows}`)).sort(), [...rowsBefore, 'Typed'].sort())
  await pageA.run("button('Back').click(); await wait(100)")
  await pageA.run(`
    const file = new File(['---\\ntags: [read]\\n---\\n# Reading\\n\\nsee [[Plan]]'], 'Reading.md'); const files = new DataTransfer(); files.items.add(file); files.items.add(new File(['- [ ] one\\n- [x] two'], 'Two.md'))
    $('#file').files = files.files; $('#file').dispatchEvent(new Event('change')); await until(() => $('#snackbar')?.textContent === '2 notes imported')
    button('Plan').click(); await wait(100)`)
  await pageA.picture('linked-from')
  await pageA.run("button('Reading', $('#editor .linked')).click(); await until(() => $('#editor .title').value === 'Reading'); button('Back').click(); await until(() => $('#editor .title').value === 'Plan'); button('Back').click(); await wait(100)")
  assert.deepEqual(await a.runInBackground("chrome.commands.getAll()"), [['_execute_action', 'Alt+N'], ['panel', 'Alt+B'], ['save', 'Alt+S']])
  console.log('search, a list as a note, Markdown files, links from the other side, and the keys')

  // Several notes, rows to another list, a note moved with the keys, and About
  const several = await a.open()
  const names = "[...document.querySelectorAll('.note h2 button')].map(b => b.textContent)"
  const chooseMenu = (menu, item) => `button('${menu}').click(); await wait(150); button('${item}', $('.menu')).click(); await wait(150);`
  await several.run("await until(() => titles().includes('Two')); " + chooseMenu('Menu', 'Select notes') + "button('Two').click(); await wait(100); button('Reading').click(); await wait(100)")
  await several.picture('select')
  assert.equal(await several.run("return $('#selected').textContent"), '2 selected')
  await several.run("button('Tag').click(); await wait(100); type($('#question input'), 'both, #Read'); button('Add', $('#question')).click(); await until(() => $('#selection').hidden)")
  assert.deepEqual(await several.run("return [...document.querySelectorAll('.chip')].map(chip => chip.textContent)"), ['All', 'both', 'read', 'saved'])
  // With a filter only what is shown counts
  await several.run("button('both').click(); await wait(100); " + chooseMenu('Menu', 'Select notes') + "button('All', $('#selection')).click(); await wait(100); button('Delete').click(); await until(() => $('#selection').hidden && !titles().includes('Two'))")
  assert.equal(await several.run("return $('#snackbar span').textContent"), '2 notes moved to the bin')
  await several.run("button('Undo').click(); await until(() => titles().includes('Two') && titles().includes('Reading'))")
  await several.run("button('Two').click(); await wait(100); " + chooseMenu('More', 'Move rows') + "$('#question .picks input').click(); await wait(50)")
  await several.picture('move-rows')
  assert.deepEqual(await several.run("$('#question select').value = ''; button('Move').click(); await until(() => $('#snackbar')?.textContent.includes('Moved to a new list')); return " + shownRows), ['two'])
  assert.deepEqual(await several.run("button('Undo').click(); await wait(300); return " + shownRows), ['one', 'two'])
  assert.deepEqual(await several.run(`button('Back').click(); await wait(200); const before = ${names}; const last = [...document.querySelectorAll('.note h2 button')].at(-1); last.focus()
    last.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowUp', altKey: true, bubbles: true })); await wait(300)
    const after = ${names}; return [after.at(-2) === before.at(-1), after.at(-1) === before.at(-2), document.activeElement.textContent === before.at(-1)]`), [true, true, true])
  await several.run(`window.fetch = async () => new Response(JSON.stringify({ assets: [{ name: 'NoteSync-extension_99.0.0.zip' }] })); await setting('Check for updates'); await until(() => button('Download')); $('#settings .content').scrollTo(0, 9999)`)
  assert.deepEqual(await several.run("return [$('.setting-state').textContent.startsWith('Version 99.0.0 is out. '), Boolean($('svg', button('Source code on GitHub'))), Boolean(button('License'))]"), [true, true, true])
  await several.picture('about')
  assert.deepEqual(await several.run(`const on = name => button(name).ariaChecked; const before = [on('Light theme'), on('Weekly backup')]
    button('Light theme').click(); const theme = [document.documentElement.dataset.theme, localStorage.getItem('theme')]; $('#settings .content').scrollTo(0, 0); window.scrollTo(0, 0)
    return [before, theme, on('Light theme')]`), [['false', 'true'], ['light', 'light'], 'true'])
  await several.picture('settings-light')
  await several.run("button('Light theme').click()")
  await several.picture('settings')
  // Turned off, it stays off
  assert.equal(await several.run("button('Weekly backup').click(); await wait(200); button('Back', $('#settings')).click(); await wait(200); button('Menu').focus(); button('Menu').click(); await wait(100); button('Settings', $('.menu')).click(); await until(() => $('#settings').open); return button('Weekly backup').ariaChecked"), 'false')
  assert.equal(await several.run("button('Weekly backup').click(); await wait(200); button('Back', $('#settings')).click(); await wait(200); return document.activeElement.id"), 'menu')
  // "All" means what is shown now, not when selecting began
  await several.run(chooseMenu('Menu', 'Select notes') + "button('saved').click(); await wait(100)")
  assert.deepEqual(await several.run("button('All', $('#selection')).click(); await wait(100); return [$('#selected').textContent, titles().length + ' selected', document.activeElement !== document.body]").then(([a, b, c]) => [a === b, c]), [true, true])
  assert.equal(await several.run("$('#stop-selecting').focus(); $('#stop-selecting').click(); await wait(100); return document.activeElement.id"), 'menu')
  // The menu button closes its menu too, with real clicks
  const seen = []
  for (let i = 0; i < 3; i++) {
    await several.click('#menu')
    seen.push(await several.run("await wait(150); return [Boolean($('.menu')), $('#menu').ariaExpanded]"))
  }
  assert.deepEqual(seen, [[true, 'true'], [false, 'false'], [true, 'true']])
  await several.run("$('.menu').hidePopover(); await wait(50)")
  // Selecting begins on the first check box. What is deleted leaves the focus on the next one, "Undo" on what came back.
  assert.equal(await several.run(chooseMenu('Menu', 'Select notes') + "return document.activeElement === $('.pick')"), true)
  await several.run("$('#stop-selecting').click(); await wait(100)")
  // The message goes on when the page it came up in is closed
  assert.deepEqual(await several.run(`button('All', $('#chips')).click(); await wait(100); button('Two').focus(); button('Two').click(); await wait(100)
    const place = titles().length; ${chooseMenu('More', 'Make it a note')} await until(() => $('#snackbar').textContent.startsWith('Now a note')); button('Back').click(); await wait(200)
    const shown = $('#snackbar').getBoundingClientRect().height > 0; button('Undo').click(); await wait(300); return [shown, $('#snackbar').matches(':popover-open')]`), [true, false])
  assert.deepEqual(await several.run(`button('Two').focus(); button('Two').click(); await wait(100); ${chooseMenu('More', 'Delete')} await until(() => !titles().includes('Two')); await wait(100)
    const next = document.activeElement.closest('.note') !== null; button('Undo').click(); await until(() => titles().includes('Two')); await wait(100); return [next, document.activeElement.textContent]`), [true, 'Two'])
  // Deleting for good says how many, in red, and nothing can be undone after it
  await several.run(`button('Two').click(); await wait(100); ${chooseMenu('More', 'Delete')} await until(() => !titles().includes('Two')); ${chooseMenu('Menu', 'Bin')} [...document.querySelectorAll('.note')].find(note => note.textContent.includes('Two')).querySelector('.danger').click(); await wait(100)`)
  await several.picture('question')
  // The message from before stays behind the box
  assert.equal(await several.run("return $('#question').contains($('#snackbar'))"), false)
  assert.deepEqual(await several.run("const seen = [$('#question h2').textContent, $('#question .primary').matches('.danger')]; $('#question .primary').click(); await wait(300); return [...seen, $('#snackbar').matches(':popover-open'), document.activeElement !== document.body]"), ['Delete 1 note for good?', true, false, true])
  await several.close()
  // Beside the page: the panel shows the same page as a tab
  assert.equal(await a.runInBackground("chrome.sidePanel.getOptions({}).then(({ path }) => [{ name: 'path', shortcut: path }])").then(([[, path]]) => path.endsWith('app.html')), true)
  const small = await a.open('?popup')
  const pagesBefore = await a.countPages()
  // Here it is a tab, the only one of its window, so closing it would take the panel along
  await small.run("window.close = () => {}; button('Menu').click(); await wait(150); button('Open beside the page', $('.menu')).click()")
  await wait(1500)
  assert.ok(await a.countPages() > pagesBefore, 'The side panel did not open')
  console.log('several notes at once, rows to another list, notes moved with the keys, About')

  // The weekly backup ran when the window was opened with notes in it, not again after that
  const again = await a.open()
  await wait(1500)
  assert.equal(a.savedFiles().length, 1)
  const copy = readFileSync(join(folder, 'a-downloads', a.savedFiles()[0]), 'utf8')
  assert.equal(copy.split('\n')[0], '{"format":"notesync","version":1,"encrypted":true}')
  assert.ok(!copy.includes('Milk'))
  const third = await a.open()
  await wait(1000)
  assert.equal(a.savedFiles().length, 1)
  await Promise.all([again.close(), third.close()])
  console.log('the weekly backup is saved once')
  assert.deepEqual([...a.problems, ...b.problems], [])
  failed = false
} finally {
  await Promise.all([a.close(), b.close(), server.dispose()])
  rmSync(folder, { recursive: true, force: true, maxRetries: 8, retryDelay: 500 })
  if (failed) {
    console.error('Errors in the browsers:', [...a.problems, ...b.problems])
  }
}
process.exit()
