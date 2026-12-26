// Dates are written the same everywhere: 21 Nov 2025 · 14:05
export function showTime(time) {
  const date = new Date(time)
  const two = number => String(number).padStart(2, '0')
  const month = date.toLocaleString('en', { month: 'short' })
  return `${date.getDate()} ${month} ${date.getFullYear()} · ${two(date.getHours())}:${two(date.getMinutes())}`
}
