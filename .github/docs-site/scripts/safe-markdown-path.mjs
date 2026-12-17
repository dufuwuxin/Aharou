import { realpathSync } from 'node:fs'
import { isAbsolute, relative, resolve, sep } from 'node:path'

export function safeMarkdownPath(root, encodedPath) {
  try {
    const realRoot = realpathSync(root)
    const realTarget = realpathSync(resolve(realRoot, decodeURIComponent(encodedPath)))
    const rel = relative(realRoot, realTarget)
    return rel === '..' || rel.startsWith(`..${sep}`) || isAbsolute(rel) ? null : realTarget
  } catch {
    return null
  }
}
