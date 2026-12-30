import test from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'

// Load the Nuxt ES module without changing this project's CommonJS package type.
const source = await readFile(new URL('../utils/olderDownloads.js', import.meta.url), 'utf8')
const utils = await import(`data:text/javascript;base64,${Buffer.from(source).toString('base64')}`)
const { olderDownloadsDialog, olderDownloadsResult } = utils
const strings = JSON.parse(await readFile(new URL('../strings/en-us.json', import.meta.url), 'utf8'))
const page = await readFile(new URL('../pages/settings.vue', import.meta.url), 'utf8')

const size = (bytes) => `${bytes} B`
const fill = (key, args = []) => {
  assert.ok(strings[key], `missing string ${key}`)
  return args.reduce((text, arg, i) => text.replace(`{${i}}`, arg), strings[key])
}
const preview = (values) => ({ token: 't', episodes: 0, removeCount: 0, removeBytes: 0, missingOnServer: 0, failedPodcasts: 0, ...values })

test('the dialog follows what the preview found', () => {
  const pick = (values) => {
    const { kind, messageKey, args } = olderDownloadsDialog(preview(values), size)
    return [kind, messageKey, args]
  }
  assert.deepEqual(pick({ episodes: 9, removeCount: 4, removeBytes: 100, missingOnServer: 2 }), ['confirm', 'MessageOlderDownloadsConfirm', [4, '100 B']])
  assert.deepEqual(pick({ episodes: 9, missingOnServer: 2 }), ['confirm', 'MessageOlderDownloadsAdoptOnly', [9]])
  assert.deepEqual(pick({ missingOnServer: 2 }), ['missing', 'MessageOlderDownloadsMissing', []])
  assert.deepEqual(pick({ failedPodcasts: 3 }), ['failed', 'ToastOlderDownloadsLoadFailed', [3]])
  assert.deepEqual(pick({}), ['none', 'ToastOlderDownloadsNone', []])
  assert.deepEqual(pick({ inPlayback: 2 }), ['none', 'ToastOlderDownloadsInPlayback', [2]])
  assert.deepEqual(pick({ inPlayback: 2, failedPodcasts: 1 }), ['failed', 'ToastOlderDownloadsLoadFailed', [1]])
  assert.deepEqual(pick({ inPlayback: 2, episodes: 1 }), ['confirm', 'MessageOlderDownloadsAdoptOnly', [1]])
  assert.equal(olderDownloadsDialog(preview({ episodes: 9, removeCount: 4, failedPodcasts: 1 }), size).failedPodcasts, 1)
  assert.equal(olderDownloadsDialog(preview({ episodes: 9, removeCount: 4, missingOnServer: 2 }), size).missingOnServer, 2)
  assert.equal(olderDownloadsDialog(preview({ episodes: 9, missingOnServer: 2 }), size).missingOnServer, 2)
  assert.equal(olderDownloadsDialog(preview({ missingOnServer: 1, failedPodcasts: 1 }), size).failedPodcasts, 1)
})

test('both confirmations say what happens to the downloads that stay', () => {
  assert.match(fill('MessageOlderDownloadsConfirm', [4, '100 B']), /^4 episodes \(100 B\) will be removed now/)
  assert.match(fill('MessageOlderDownloadsAdoptOnly', [9]), /^Nothing will be removed now/)
  for (const key of ['MessageOlderDownloadsConfirm', 'MessageOlderDownloadsAdoptOnly']) {
    assert.match(strings[key], /become automatic downloads and are removed later by the same rule/)
    assert.match(strings[key], /you downloaded yourself/)
  }
  // the warning covers what is removed now, not only what stays
  assert.match(strings.MessageOlderDownloadsConfirm, /including those removed now, may be ones you downloaded yourself/)
})

test('the result says how the run ended', () => {
  const text = (result) => {
    const { messageKey, args, isError } = olderDownloadsResult({ removed: 0, removedBytes: 0, failedPodcasts: 0, ...result }, size)
    return [fill(messageKey, args), isError]
  }
  assert.deepEqual(text({ removed: 2, removedBytes: 30 }), ['Removed 2 episodes, freed 30 B', false])
  assert.deepEqual(text({ removed: 2, removedBytes: 30, failedPodcasts: 1 }), ['Removed 2 episodes, freed 30 B. Could not load 1 podcasts', true])
  assert.deepEqual(text({ adopted: 3 }), ['3 older downloads are now automatic downloads. Nothing was removed.', false])
  assert.deepEqual(text({ adopted: 4, notRemoved: 4 }), ['Nothing was removed: 4 episodes were kept. They are now automatic downloads.', true])
  assert.deepEqual(text({ adopted: 4, removed: 1, removedBytes: 5, notRemoved: 3 }), ['Removed 1 episodes, freed 5 B. 3 were kept and are now automatic downloads.', true])
  assert.deepEqual(text({ adopted: 4, removed: 2, removedBytes: 30 }), ['Removed 2 episodes, freed 30 B', false])
  assert.deepEqual(text({ errorCode: 'offline' }), ['Could not reach the server', true])
  assert.deepEqual(text({ errorCode: 'busy' }), [strings.ToastOlderDownloadsBusy, true])
  assert.deepEqual(text({ errorCode: 'changed' }), [strings.ToastOlderDownloadsChanged, true])
  assert.deepEqual(text({ errorCode: 'interrupted', removed: 2, removedBytes: 30 }), ['Stopped because the account changed. Removed 2 episodes (30 B)', true])
})

// Runs the page's own component script with its imports replaced, so the real methods are what is tested
function settingsPage({ found, confirm = true, done = { removed: 1, removedBytes: 5, failedPodcasts: 0 } }) {
  const calls = []
  const script = page.match(/<script>([\s\S]*)<\/script>/)[1]
  const names = [...script.matchAll(/^import\s+(.+?)\s+from\s+.*$/gm)].flatMap((m) => m[1].replace(/[{}]/g, '').split(',').map((n) => n.trim()))
  const modules = {
    ...utils,
    Dialog: {
      confirm: async (options) => (calls.push(['confirm', options.message]), { value: typeof confirm === 'function' ? await confirm() : confirm }),
      alert: async (options) => void calls.push(['alert', options.message])
    },
    AbsDownloader: {
      previewOlderDownloads: async () => (calls.push(['preview']), found),
      cleanUpOlderDownloads: async ({ token }) => (calls.push(['cleanUp', token]), done)
    }
  }
  const body = script.replace(/^import .*$/gm, '').replace('export default', 'return')
  const component = new Function(...names, body)(...names.map((n) => modules[n]))
  const vm = {
    ...component.methods,
    cleaningOlderDownloads: false,
    $strings: strings,
    $getString: fill,
    $bytesPretty: size,
    $toast: Object.fromEntries(['success', 'error', 'info'].map((kind) => [kind, (text) => calls.push([kind, text])])),
    loadDownloadsStorage: async () => void calls.push(['reload'])
  }
  return { component, vm, calls, names: () => calls.map((c) => c[0]) }
}

const confirmable = preview({ episodes: 3, removeCount: 1, removeBytes: 5 })

test('nothing is cleaned up without the confirmation', async () => {
  const declined = settingsPage({ found: confirmable, confirm: false })
  await declined.vm.requestOlderDownloadsCleanup()
  assert.deepEqual(declined.names(), ['preview', 'confirm', 'reload'])
  assert.equal(declined.vm.cleaningOlderDownloads, false)

  const accepted = settingsPage({ found: confirmable })
  await accepted.vm.requestOlderDownloadsCleanup()
  assert.deepEqual(accepted.names(), ['preview', 'confirm', 'cleanUp', 'success', 'reload'])
  assert.deepEqual(accepted.calls[2], ['cleanUp', 't'])
})

test('episodes gone from the server are only reported, then set aside', async () => {
  const run = settingsPage({ found: preview({ missingOnServer: 2 }), done: { removed: 0, removedBytes: 0, failedPodcasts: 0 } })
  await run.vm.requestOlderDownloadsCleanup()
  assert.deepEqual(run.names(), ['preview', 'alert', 'cleanUp', 'reload'])
})

test('a preview with nothing to do, or without the server, opens no dialog and cleans nothing', async () => {
  for (const [found, kind] of [[preview({ failedPodcasts: 2 }), 'error'], [preview({}), 'info'], [{ errorCode: 'offline' }, 'error']]) {
    const run = settingsPage({ found })
    await run.vm.requestOlderDownloadsCleanup()
    assert.deepEqual(run.names(), ['preview', kind, 'reload'])
  }
})

test('when playback holds all older downloads the toast says they stay', async () => {
  const run = settingsPage({ found: preview({ inPlayback: 2 }) })
  await run.vm.requestOlderDownloadsCleanup()
  assert.deepEqual(run.calls[1], ['info', '2 older downloads are in your playback queue and stay on this device'])
  assert.deepEqual(run.names(), ['preview', 'info', 'reload'])
})

test('the dialog and the result name the podcasts that failed to load', async () => {
  const run = settingsPage({ found: { ...confirmable, failedPodcasts: 2 }, done: { removed: 1, removedBytes: 5, failedPodcasts: 2 } })
  await run.vm.requestOlderDownloadsCleanup()
  assert.ok(run.calls[1][1].endsWith(fill('MessageOlderDownloadsFailedPodcasts', [2])))
  assert.match(run.calls[3][1], /Could not load 2 podcasts/)
})

test('a mixed preview says how many episodes are gone and stay', async () => {
  for (const found of [{ ...confirmable, missingOnServer: 2 }, preview({ episodes: 3, missingOnServer: 2 })]) {
    const run = settingsPage({ found, confirm: false })
    await run.vm.requestOlderDownloadsCleanup()
    assert.ok(run.calls[1][1].endsWith(`\n\n${fill('MessageOlderDownloadsGone', [2])}`))
  }
  const gone = settingsPage({ found: preview({ missingOnServer: 2 }) })
  await gone.vm.requestOlderDownloadsCleanup()
  assert.equal(gone.calls[1][1], strings.MessageOlderDownloadsMissing)
})

test('a failure after the notice about episodes that are gone is reported', async () => {
  const run = settingsPage({ found: preview({ missingOnServer: 2 }), done: { removed: 0, removedBytes: 0, adopted: 0, notRemoved: 0, failedPodcasts: 1 } })
  await run.vm.requestOlderDownloadsCleanup()
  assert.deepEqual(run.names(), ['preview', 'alert', 'cleanUp', 'error', 'reload'])
  assert.equal(run.calls[3][1], fill('MessageOlderDownloadsFailedPodcasts', [1]))
})

test('the result of a run that could not delete names the failed podcasts too', async () => {
  const run = settingsPage({ found: confirmable, done: { removed: 0, removedBytes: 0, adopted: 1, notRemoved: 1, failedPodcasts: 2 } })
  await run.vm.requestOlderDownloadsCleanup()
  assert.deepEqual(run.calls[3], ['error', `${fill('ToastOlderDownloadsNoneDeleted', [1])} ${fill('MessageOlderDownloadsFailedPodcasts', [2])}`])
})

test('no dialog opens once the settings page is gone', async () => {
  const run = settingsPage({ found: confirmable })
  run.vm._isDestroyed = true
  await run.vm.requestOlderDownloadsCleanup()
  assert.deepEqual(run.names(), ['preview', 'reload'])
})

test('a run stopped half way says what it removed', async () => {
  const run = settingsPage({ found: confirmable, done: { removed: 1, removedBytes: 5, failedPodcasts: 0, errorCode: 'interrupted' } })
  await run.vm.requestOlderDownloadsCleanup()
  assert.deepEqual(run.calls[3], ['error', 'Stopped because the account changed. Removed 1 episodes (5 B)'])
})

test('a second press while the first one is running is ignored', async () => {
  const answers = []
  const run = settingsPage({ found: confirmable, confirm: () => new Promise((resolve) => answers.push(resolve)) })
  const tick = () => new Promise((resolve) => setImmediate(resolve))
  const first = run.vm.requestOlderDownloadsCleanup()
  await tick()
  assert.equal(run.vm.cleaningOlderDownloads, true)
  const second = run.vm.requestOlderDownloadsCleanup()
  await tick()
  // answers every dialog that opened, so a broken guard fails the assertion below instead of hanging
  answers.forEach((answer) => answer(true))
  await Promise.all([first, second])
  assert.deepEqual(run.names(), ['preview', 'confirm', 'cleanUp', 'success', 'reload'])
})

test('the row shows only with auto download on and something to clean up, and the button is busy meanwhile', () => {
  const { component } = settingsPage({ found: confirmable })
  const shows = (autoDownloadEnabled, downloadsStorage) => component.computed.showsOlderDownloads.call({ settings: { autoDownloadEnabled }, downloadsStorage })
  assert.equal(shows(true, { olderEpisodes: 1 }), true)
  assert.equal(shows(false, { olderEpisodes: 1 }), false)
  assert.equal(shows(true, { olderEpisodes: 0 }), false)
  assert.equal(shows(true, null), false)
  const button = page.split('\n').find((line) => line.includes('@click="requestOlderDownloadsCleanup"'))
  assert.ok(button.includes(':loading="cleaningOlderDownloads"'))
})
