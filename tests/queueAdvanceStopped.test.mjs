// The queue stopped natively at the end of an item: the UI follows the queue native went back to
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import vm from 'node:vm'

const read = async (path) => (await readFile(new URL(path, import.meta.url), 'utf8')).replace(/\r\n/g, '\n')
const helpers = await import(`data:text/javascript;base64,${Buffer.from(await read('../utils/playbackQueue.js')).toString('base64')}`)
const script = (await read('../components/app/AudioPlayerContainer.vue'))
  .match(/<script>([\s\S]*?)<\/script>/)[1]
  .replace(/^import .*$/gm, '')
  .replace('export default', 'globalThis.component =')

const items = ['A', 'X', 'B'].map((episodeId) => ({ libraryItemId: 'p', episodeId, ...(episodeId === 'B' ? { auto: true } : {}) }))

function ui(native) {
  const sandbox = { AbsAudioPlayer: { getPlaylistQueue: async () => ({ items: helpers.nativeQueueItems(native.items), currentIndex: native.currentIndex }) }, CellularPermissionHelpers: {}, ...helpers, console }
  vm.runInNewContext(script, sandbox)
  const calls = { toasts: [], stopped: 0 }
  const state = { playbackQueue: { sourceType: 'podcast', sourceId: 'p', items, currentIndex: 1 }, currentPlaybackSession: { id: 's' } }
  const ctx = {
    $platform: 'android',
    $strings: { ToastStreamingNotAllowedOnCellular: 'cellular' },
    $toast: { error: (message) => calls.toasts.push(message) },
    $refs: { audioPlayer: { showStopped: () => calls.stopped++ } },
    $store: {
      state,
      commit(type, payload) {
        if (type === 'setPlaybackQueue') state.playbackQueue = payload
        else if (type === 'clearPlaybackQueue') state.playbackQueue = null
        else assert.fail(`unexpected ${type}`)
      }
    }
  }
  for (const [name, fn] of Object.entries(sandbox.component.methods)) ctx[name] = fn.bind(ctx)
  return { ctx, state, calls }
}

test('the index goes back with native, the session and the queued entries stay, and only cellular explains itself', async () => {
  for (const reason of ['cellular', 'server']) {
    const app = ui({ items, currentIndex: 0 })
    await app.ctx.onQueueAdvanceStopped({ reason })
    assert.equal(app.state.playbackQueue.currentIndex, 0)
    assert.equal(app.state.playbackQueue.items, items)
    assert.equal(app.state.currentPlaybackSession.id, 's')
    assert.equal(app.calls.stopped, 1)
    assert.deepEqual(app.calls.toasts, reason === 'cellular' ? ['cellular'] : [])
  }
})

test('a seek in the ended item brings the index back without showing the player as stopped', async () => {
  const app = ui({ items, currentIndex: 0 })
  await app.ctx.onQueueAdvanceStopped({ reason: 'seek' })
  assert.equal(app.state.playbackQueue.currentIndex, 0)
  assert.equal(app.calls.stopped, 0)
})

test('a queue native dropped leaves Up Next empty', async () => {
  const app = ui({ items: [], currentIndex: -1 })
  await app.ctx.onQueueAdvanceStopped({ reason: 'missing' })
  assert.equal(app.state.playbackQueue, null)
})
