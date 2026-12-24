// What a right click in the browser saves as a note

// selection: the marked text, link: the address that was clicked, page: { title, url }
export function clipToNote({ selection = '', link = '', page = {} }) {
  const text = selection.replaceAll('\r\n', '\n').trim()
  const source = link || page.url || ''
  // Only addresses that lead somewhere outside of this browser
  const address = /^https?:/i.test(source) ? source : ''
  return { title: page.title?.trim() ?? '', body: [text, address].filter(Boolean).join('\n\n') }
}
