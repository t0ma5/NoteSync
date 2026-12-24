// Makes the pictures of the README from the real app and the real extension, both with the notes in test/shared/demo.notesync:
//   node tools/readme-pictures.mjs <folder with the screenshots of the Android tests, from the reports of a run on GitHub>
// Without a folder it only writes demo.notesync again. BROWSER = path of Brave or Chrome. Uses a throwaway profile.
import { spawn } from 'node:child_process'
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { makeBackup } from '../extension/src/backup.js'
import { makeDevice, makeServer } from '../test/helpers.js'

const root = join(import.meta.dirname, '..')
const demo = join(root, 'test/shared/demo.notesync')

const TRIP = `Train leaves at **19:29**, see [timetable](https://example.com).

## To do
- [x] Tickets
- [x] Book the cabin
- [ ] Headlamp and batteries
- [ ] Thermos

> The key is under the lantern.

Food is in [[Shopping]].`

async function writeDemo() {
  const device = makeDevice(await makeServer())
  // The last one is on top
  await device.addNote('text', { title: 'Tomato sauce', body: 'Two onions, slowly, then the tomatoes. Basil at the end.', tags: ['home'] })
  const cups = await device.addNote('counter', { title: 'Coffee', tags: ['home'] })
  await device.createAll('item', [{ note: cups.id, text: 'Cups today', count: 2, order: 'V' }])
  await device.addNote('text', { title: 'Book club', body: 'Next one on Thursday. Bring the *short* one.', tags: ['reading'] })
  const work = await device.addNote('checklist', { title: 'Work', tags: ['work'] })
  await device.createAll('item', ['Send the invoice', 'Call Mika', 'Book a meeting room'].map((text, i) => ({ note: work.id, text, done: false, order: `V${i + 1}` })))
  await device.addNote('text', { title: 'Weekend in the north', body: TRIP, tags: ['travel'] })
  const shopping = await device.addNote('checklist', { title: 'Shopping', tags: ['home'], pinned: true })
  const rows = [['Milk'], ['Rye bread'], ['Tomatoes'], ['Candles'], ['Coffee', true], ['Oat biscuits', true]]
  await device.createAll('item', rows.map(([text, done = false], i) => ({ note: shopping.id, text, done, order: `V${i + 1}` })))
  writeFileSync(demo, await makeBackup(device))
}

const wait = ms => new Promise(resolve => setTimeout(resolve, ms))

async function openBrowser(folder) {
  const args = [`--user-data-dir=${folder}`, '--headless=new', '--no-first-run', '--hide-scrollbars', '--remote-debugging-pipe', 'about:blank']
  const browser = spawn(process.env.BROWSER, args, { stdio: ['ignore', 'ignore', 'ignore', 'pipe', 'pipe'] })
  const answers = new Map()
  let [count, text] = [0, '']
  browser.stdio[4].on('data', data => {
    text += data
    const messages = text.split('\0')
    text = messages.pop()
    messages.map(JSON.parse).forEach(message => answers.get(message.id)?.(message))
  })
  const send = (method, params = {}, sessionId) => new Promise((resolve, reject) => {
    answers.set(++count, message => message.error ? reject(new Error(`${method}: ${message.error.message}`)) : resolve(message.result))
    browser.stdio[3].write(JSON.stringify({ id: count, method, params, sessionId }) + '\0')
  })
  return {
    async open(url, width, height, scale = 2) {
      const { targetId } = await send('Target.createTarget', { url: 'about:blank' })
      const { sessionId } = await send('Target.attachToTarget', { targetId, flatten: true })
      await send('Emulation.setDeviceMetricsOverride', { width, height, deviceScaleFactor: scale, mobile: false }, sessionId)
      await send('Page.navigate', { url }, sessionId)
      await wait(1000)
      return {
        async run(code) {
          const expression = `(async () => {
            const wait = ms => new Promise(resolve => setTimeout(resolve, ms))
            const $ = selector => document.querySelector(selector)
            const button = name => [...document.querySelectorAll('button')].find(b => b.textContent === name || b.title === name || b.ariaLabel === name)
            ${code}
          })()`
          const { result, exceptionDetails } = await send('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true }, sessionId)
          if (exceptionDetails) {
            throw new Error(exceptionDetails.exception?.description ?? exceptionDetails.text)
          }
          return result.value
        },
        picture: async () => Buffer.from((await send('Page.captureScreenshot', { format: 'png' }, sessionId)).data, 'base64')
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

function serve() {
  const server = spawn(process.execPath, [join(root, 'tools/serve.mjs')], { stdio: ['ignore', 'pipe', 'inherit'] })
  return new Promise(resolve => server.stdout.once('data', data => resolve({ address: String(data).trim(), stop: () => server.kill() })))
}

const image = bytes => `data:image/png;base64,${bytes.toString('base64')}`
const font = readFileSync(join(root, 'extension/fonts/montserrat-latin-wght-normal.woff2')).toString('base64')

const style = `
  @font-face { font-family: Montserrat; src: url(data:font/woff2;base64,${font}); font-weight: 100 900; }
  * { box-sizing: border-box; margin: 0; }
  body { display: flex; justify-content: center; width: 880px; background: #e4e4e1; color: #1a1a1a; font: 500 11px Montserrat; }
  figure { display: grid; justify-items: center; gap: 16px; }
  figcaption { letter-spacing: .15em; text-transform: uppercase; }
  .phone { position: relative; padding: 9px; border-radius: 30px; background: #000; box-shadow: 0 18px 40px #0004; }
  .phone > * { display: block; width: var(--width); height: calc(var(--width) * 2); border-radius: 22px; }
  .home { position: relative; overflow: hidden; background: linear-gradient(170deg, #27343d, #54666b 45%, #a58b78 80%, #c9a98a); }
  .home .widget { position: absolute; top: 60px; left: 5%; width: 90%; }
  .home .icon { position: absolute; bottom: 34px; left: 50%; width: 42px; margin-left: -21px; border-radius: 11px; }
  .home span { position: absolute; bottom: 16px; width: 100%; color: #fff; font-size: 9px; text-align: center; }
  .window { position: relative; width: 560px; height: 474px; overflow: hidden; border-radius: 8px; background: #fff; box-shadow: 0 18px 40px #0003; }
  .bar { display: flex; align-items: center; gap: 7px; height: 38px; padding: 0 12px; background: #d6d6d3; }
  .bar i { width: 9px; height: 9px; border-radius: 50%; background: #a9a9a5; }
  .bar b { flex: 1; height: 22px; margin: 0 6px; border-radius: 11px; background: #f3f3f1; }
  .bar img { width: 18px; height: 18px; }
  .page { display: grid; gap: 11px; width: 210px; padding: 32px 0 0 28px; }
  .page u { height: 7px; background: #e6e6e3; }
  .page u:first-child { width: 70%; height: 16px; margin-bottom: 8px; background: #d2d2ce; }
  .page u:nth-child(5n) { width: 60%; margin-bottom: 12px; }
  .popup { position: absolute; top: 40px; right: 10px; width: 300px; height: 420px; box-shadow: 0 8px 26px #0006; }`

const phone = (content, width) => `<div class="phone" style="--width: ${width}px">${content}</div>`
const screen = file => `<img src="${image(file)}">`
const page = (body, css) => `data:text/html;base64,${Buffer.from(`<!doctype html><meta charset="utf-8"><style>${style}${css}</style><body>${body}`).toString('base64')}`

async function makePictures(screenshots) {
  const folder = mkdtempSync(join(tmpdir(), 'notesync-readme-'))
  const server = await serve()
  const browser = await openBrowser(folder)
  const target = join(root, 'docs/pictures')
  mkdirSync(target, { recursive: true })
  try {
    const app = await browser.open(`${server.address}?popup`, 400, 560, 3)
    await app.run(`
      const files = new DataTransfer(); files.items.add(new File([${JSON.stringify(readFileSync(demo, 'utf8'))}], 'demo.notesync'))
      $('#file').files = files.files; $('#file').dispatchEvent(new Event('change'))
      for (let i = 0; i < 100 && document.querySelectorAll('.note').length < 6; i++) await wait(50)
      if (document.querySelectorAll('.note').length !== 6) throw new Error('The demo notes are not there')
      await wait(8000)`)
    const popup = image(await app.picture())
    const icon = image(readFileSync(join(root, 'extension/icons/128.png')))
    const shot = name => readFileSync(join(screenshots, `${name}.png`))

    const lines = '<u></u>'.repeat(16)
    const browserWindow = `<div class="window"><div class="bar"><i></i><i></i><i></i><b></b><img src="${icon}"></div><div class="page">${lines}</div><img class="popup" src="${popup}"></div>`
    const sync = page(browserWindow + phone(screen(shot('readme-list')), 222), 'body { align-items: center; gap: 32px; height: 540px; }')
    const home = `<div class="home"><img class="widget" src="${image(shot('readme-widget'))}"><img class="icon" src="${icon}"><span>NoteSync</span></div>`
    const figure = (content, text) => `<figure>${phone(content, 226)}<figcaption>${text}</figcaption></figure>`
    const phones = page(
      figure(screen(shot('readme-checklist')), 'Checklists') + figure(screen(shot('readme-text')), 'Markdown') + figure(home, 'Widget'),
      'body { align-items: center; gap: 38px; height: 570px; }'
    )
    writeFileSync(join(target, 'sync.png'), await (await browser.open(sync, 880, 540)).picture())
    writeFileSync(join(target, 'phone.png'), await (await browser.open(phones, 880, 570)).picture())
  } finally {
    await browser.close()
    server.stop()
    rmSync(folder, { recursive: true, force: true, maxRetries: 8, retryDelay: 500 })
  }
}

if (process.argv[2]) {
  await makePictures(process.argv[2])
} else {
  await writeDemo()
}
process.exit()
