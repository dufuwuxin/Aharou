import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import { readFile, readdir } from 'node:fs/promises'
import { dirname, relative, resolve, sep } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'
import MiniSearch from 'minisearch'

const dist = resolve(dirname(fileURLToPath(import.meta.url)), '../.vitepress/dist')
const assets = resolve(dist, 'assets')
const chunks = resolve(assets, 'chunks')
const entries = (await readdir(chunks)).filter(name => name.startsWith('@localSearchIndex') && name.endsWith('.js'))
const locales = ['en', 'root']
assert.deepEqual(entries.map(name => name.slice('@localSearchIndex'.length).split('.')[0]).sort(), locales)

const server = createServer(async (request, response) => {
  const pathname = new URL(request.url, 'http://localhost').pathname
  if (!pathname.startsWith('/Aharou/assets/')) {
    response.writeHead(404).end()
    return
  }
  const file = resolve(assets, pathname.slice('/Aharou/assets/'.length))
  if (!file.startsWith(`${assets}${sep}`)) {
    response.writeHead(400).end()
    return
  }
  try {
    response.setHeader('Content-Type', 'application/json; charset=utf-8')
    response.end(await readFile(file))
  } catch {
    response.writeHead(404).end()
  }
})

const originalFetch = globalThis.fetch
try {
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
  const origin = `http://127.0.0.1:${server.address().port}`
  for (const locale of locales) {
    const name = entries.find(entry => entry.startsWith(`@localSearchIndex${locale}.`))
    const file = resolve(chunks, name)
    const code = await readFile(file, 'utf8')
    assert.ok(Buffer.byteLength(code) < 500_000, `${name} remains an oversized JS chunk`)
    assert.match(code, /!\w+\.ok|!\w+\.ok\)/, `${name} must reject failed fetch responses`)
    const urlMatch = code.match(/new URL\(\s*(["'])([^"']+\.json)\1\s*,\s*import\.meta\.url\s*\)/)
    assert.ok(urlMatch, `${name} must load its external JSON resource`)

    const deployedModule = new URL(`/Aharou/assets/chunks/${name}`, origin)
    const deployedIndex = new URL(urlMatch[2], deployedModule)
    assert.ok(deployedIndex.pathname.startsWith('/Aharou/assets/'), deployedIndex.pathname)
    const directResponse = await originalFetch(deployedIndex)
    assert.equal(directResponse.status, 200, deployedIndex.pathname)
    const expectedJson = await directResponse.text()
    assert.ok(JSON.parse(expectedJson).documentCount > 0, `${locale} index is empty`)

    globalThis.fetch = async (input, options) => {
      const filePath = fileURLToPath(new URL(input))
      const assetPath = relative(assets, filePath).split(sep).join('/')
      assert.ok(!assetPath.startsWith('../'), assetPath)
      return originalFetch(new URL(`/Aharou/assets/${assetPath}`, origin), options)
    }
    const module = await import(`${pathToFileURL(file).href}?test=${locale}`)
    assert.equal(typeof module.default, 'string', `${locale} export must be resolved JSON, not a Promise`)
    assert.equal(module.default, expectedJson)

    const index = MiniSearch.loadJSON(module.default, {
      fields: ['title', 'titles', 'text'],
      storeFields: ['title', 'titles'],
      searchOptions: { fuzzy: 0.2, prefix: true, boost: { title: 4, text: 2, titles: 1 } }
    })
    const query = locale === 'root' ? '容器' : 'container'
    const results = index.search(query)
    assert.ok(results.some(result => result.id.includes(locale === 'root' ? '/guide/quick-start#' : '/en/guide/quick-start#')), `${locale} MiniSearch query failed`)
    console.log(`${locale}: ${Buffer.byteLength(code)}-byte JS entry, ${Buffer.byteLength(expectedJson)}-byte index, ${results.length} hits via /Aharou/`)
  }

  const englishEntry = resolve(chunks, entries.find(entry => entry.startsWith('@localSearchIndexen.')))
  globalThis.fetch = async () => new Response('', { status: 404 })
  await assert.rejects(import(`${pathToFileURL(englishEntry).href}?test=404`), /404/)
  console.log('404 response rejected')
} finally {
  globalThis.fetch = originalFetch
  await new Promise((resolve, reject) => server.close(error => error ? reject(error) : resolve()))
}
