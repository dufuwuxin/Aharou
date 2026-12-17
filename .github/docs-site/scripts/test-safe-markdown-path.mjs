import assert from 'node:assert/strict'
import { mkdtempSync, mkdirSync, realpathSync, rmSync, symlinkSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { tmpdir } from 'node:os'
import { safeMarkdownPath } from './safe-markdown-path.mjs'

const root = mkdtempSync(join(tmpdir(), 'aharou-markdown-path-'))
try {
  const docs = join(root, 'docs')
  const outside = join(root, 'outside')
  mkdirSync(docs)
  mkdirSync(outside)
  const valid = join(docs, 'guide.md')
  const secret = join(outside, 'private.txt')
  writeFileSync(valid, 'public')
  writeFileSync(secret, 'private')
  symlinkSync(secret, join(docs, 'linked.md'))

  assert.equal(safeMarkdownPath(docs, 'guide.md'), realpathSync(valid))
  for (const path of ['../outside/private.txt', '%2e%2e/outside/private.txt', 'linked.md', '%']) {
    assert.equal(safeMarkdownPath(docs, path), null, path)
  }
} finally {
  rmSync(root, { recursive: true, force: true })
}
