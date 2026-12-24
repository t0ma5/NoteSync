// These run inside the page that something is saved from. Each has to stand on its own: the browser takes only the text of
// the function there, nothing from around it.

// address: the link that was clicked, or null
export function readPage(address) {
  const link = address && [...document.links].find(({ href }) => href === address)
  const range = getSelection().rangeCount > 0 ? getSelection().getRangeAt(0) : null
  const codes = []
  const SKIPPED = new Set(['script', 'style', 'noscript', 'template', 'svg', 'canvas', 'video', 'audio', 'iframe', 'object', 'select', 'textarea', 'input'])
  const MARKS = { b: '**', strong: '**', i: '*', em: '*', s: '~~', del: '~~', strike: '~~' }

  // No spaces at the ends of lines, no single one at their start, and never more than one empty line
  const clean = text => text.replace(/[ \t]+(?=\n|$)/g, '').replace(/(^|\n) (?! )/g, '$1').replace(/\n{3,}/g, '\n\n').trim()
  const oneLine = text => text.replace(/\s+/g, ' ').trim()

  // The marks have to touch the words
  function mark(text, sign) {
    const [, before, words, after] = /^(\s*)([\s\S]*?)(\s*)$/.exec(text)
    return words && !words.includes('\n') ? `${before}${sign}${words}${sign}${after}` : text
  }

  function readText(node, inside) {
    const start = node === range.startContainer ? range.startOffset : 0
    const end = node === range.endContainer ? range.endOffset : node.data.length
    const text = node.data.slice(start, end)
    if (inside.code) {
      return text
    }
    const spaces = getComputedStyle(node.parentElement).whiteSpaceCollapse ?? 'collapse'
    const words = spaces === 'collapse' ? text.replace(/\s+/g, ' ') : text
    // What would be read as Markdown but isn't meant so
    return words.replace(/[\\`*]/g, '\\$&').replace(/\[(?=\[)/g, '\\[').replace(/~~/g, '\\~\\~')
  }

  function read(node, inside) {
    if (!range.intersectsNode(node)) {
      return ''
    }
    if (node.nodeType === Node.TEXT_NODE) {
      return readText(node, inside)
    }
    if (node.nodeType !== Node.ELEMENT_NODE) {
      return ''
    }
    const tag = node.localName
    const { display, visibility, userSelect } = getComputedStyle(node)
    if (SKIPPED.has(tag) || display === 'none' || visibility === 'hidden' || userSelect === 'none') {
      return ''
    }
    const children = now => [...node.childNodes].map(child => read(child, { ...inside, ...now })).join('')
    if (tag === 'br') {
      return '\n'
    }
    if (inside.code) {
      return children()
    }
    if (tag === 'pre') {
      codes.push(children({ code: true }).replace(/^\n+|\s+$/g, ''))
      return `\n\n\u0000${codes.length - 1}\u0000\n\n`
    }
    if (tag === 'code') {
      const code = children({ code: true })
      return code.includes('`') || !code.trim() ? code : mark(code.replace(/\s+/g, ' '), '`')
    }
    if (tag in MARKS) {
      const sign = MARKS[tag]
      return inside[sign] || inside.heading ? children() : mark(children({ [sign]: true }), sign)
    }
    if (tag === 'a') {
      const text = children()
      const words = oneLine(text).replaceAll('[', '(').replaceAll(']', ')')
      // Not the footnotes and headings that only lead to another place on the same page
      const isElsewhere = /^https?:/.test(node.href) && node.href.split('#')[0] !== location.href.split('#')[0]
      return words && isElsewhere ? `[${words}](${node.href.replaceAll('(', '%28').replaceAll(')', '%29')})` : text
    }
    if (/^h[1-6]$/.test(tag)) {
      const words = oneLine(children({ heading: true }))
      return words && `\n\n${'#'.repeat(Number(tag[1]))} ${words}\n\n`
    }
    if (tag === 'ul' || tag === 'ol') {
      let number = tag === 'ol' ? node.start : 0
      const items = [...node.children].map(child => {
        const text = clean(read(child, inside)).replace(/\n{2,}/g, '\n').replaceAll('\n', '\n  ')
        if (child.localName === 'ul' || child.localName === 'ol') {
          return text && `  ${text}`
        }
        const sign = tag === 'ol' ? `${number++}.` : '-'
        return text && `${sign} ${text}`
      })
      return `\n\n${items.filter(Boolean).join('\n')}\n\n`
    }
    if (tag === 'blockquote') {
      return `\n\n${clean(children()).split('\n').map(line => `> ${line}`).join('\n')}\n\n`
    }
    if (tag === 'hr') {
      return '\n\n---\n\n'
    }
    if (tag === 'tr') {
      return `${[...node.children].map(cell => oneLine(read(cell, inside))).filter(Boolean).join(' | ')}\n`
    }
    return display.startsWith('inline') || display === 'contents' ? children() : `\n\n${children()}\n\n`
  }

  // Code gets lines of its own, also inside of a list or a table. In a quote each line needs the sign for that.
  function putCode(line) {
    const parts = line.split(/\u0000(\d+)\u0000/)
    if (parts.length === 1) {
      return line
    }
    const quote = /^[>\s]*/.exec(line)[0]
    const blocks = parts.filter((_, i) => i % 2 === 1).map(i => codes[i])
    // Next to code in a table: its line numbers
    const isNumbers = code => blocks.length > 1 && /^[\d\s]*$/.test(code)
    return parts.flatMap((part, i) => {
      if (i % 2 === 1) {
        // An invisible character before a fence in the code itself, or it would end there
        return isNumbers(codes[part]) ? [] : ['```', ...codes[part].replace(/^(\s*)```/gm, '$1\u200b```').split('\n'), '```'].map(code => quote + code)
      }
      const words = (i === 0 ? part.slice(quote.length) : part).replace(/^[\s|]+|[\s|]+$/g, '')
      return !words || /^(?:-|\d+\.)$/.test(words) ? [] : [quote + words]
    }).join('\n')
  }

  let selection = ''
  if (range && !range.collapsed) {
    const top = range.commonAncestorContainer
    // From the paragraph or code around it, so marking a part of one keeps what it is
    const element = top.nodeType === Node.ELEMENT_NODE ? top : top.parentElement
    selection = clean(read(element?.closest('pre, ul, ol') ?? element, {}))
      .split('\n').map(putCode).join('\n')
  }
  return {
    // What is marked in a text field is only in the plain text
    selection: selection || getSelection().toString(),
    linkText: link?.innerText ?? '',
    description: document.querySelector('meta[name="description"], meta[property="og:description"]')?.content ?? ''
  }
}

export async function readImage(address) {
  let data = null
  try {
    const response = await fetch(address, { signal: AbortSignal.timeout(10_000) })
    const blob = await response.blob()
    data = !response.ok || blob.size > 20_000_000 ? null : await new Promise(resolve => {
      const reader = new FileReader()
      reader.onload = () => resolve(reader.result)
      reader.onerror = () => resolve(null)
      reader.readAsDataURL(blob)
    })
  } catch {
    // Many sites keep their images on another server, which only lets the page show them
  }
  const shown = [...document.images].filter(({ currentSrc, src }) => currentSrc === address || src === address).map(image => image.getBoundingClientRect())
    .find(({ top, left, bottom, right }) => bottom > 0 && right > 0 && top < innerHeight && left < innerWidth)
  return { data, screen: [innerWidth, innerHeight], place: shown && { left: shown.left, top: shown.top, right: shown.right, bottom: shown.bottom } }
}
