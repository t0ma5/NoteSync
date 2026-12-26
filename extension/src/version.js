// Whether a newer version is out. The Android app has the same in data/Update.kt.

export function isNewer(version, than) {
  const [a, b] = [version, than].map(text => text.split('.').map(Number))
  const i = a.findIndex((part, i) => part !== (b[i] ?? 0))
  return i >= 0 && a[i] > (b[i] ?? 0)
}

// The version of the extension in the newest release, or null when it holds none
export function versionIn(release) {
  return (Array.isArray(release?.assets) ? release.assets : []).map(({ name }) => /^(?:Notes|NoteSync)-extension_(\d+(?:\.\d+)+)\.zip$/.exec(name)?.[1]).find(Boolean) ?? null
}
