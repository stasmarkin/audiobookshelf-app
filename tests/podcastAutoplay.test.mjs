// Podcast episodes play one after another: the real AudioPlayerContainer methods, queue helpers, queue builder and
// store mutations over a fake Capacitor boundary. Every async step is a controlled promise.
import test from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import vm from 'node:vm'

const read = async (path) => (await readFile(new URL(path, import.meta.url), 'utf8')).replace(/\r\n/g, '\n')
const load = async (source) => import(`data:text/javascript;base64,${Buffer.from(source).toString('base64')}`)
const queueHelpers = await load(await read('../utils/playbackQueue.js'))
const episodeHelpers = await read('../utils/podcastEpisodes.js')
const builder = await load(`${episodeHelpers}\n${(await read('../utils/podcastQueue.js')).replace(/^import .*$/m, '')}`)

const storeSource = (await read('../store/index.js')).replace(/^import .*$/gm, '').replace(/^export const (\w+) =/gm, 'globalThis.$1 =')
const storeSandbox = {}
vm.runInNewContext(storeSource, storeSandbox)

const script = async (path) =>
  (await read(path))
    .match(/<script>([\s\S]*?)<\/script>/)[1]
    .replace(/^import .*$/gm, '')
    .replace('export default', 'globalThis.component =')
const containerScript = await script('../components/app/AudioPlayerContainer.vue')

const plain = (value) => JSON.parse(JSON.stringify(value))
function deferred() {
  let resolve
  const promise = new Promise((res) => (resolve = res))
  return { promise, resolve }
}
const settle = async () => {
  for (let i = 0; i < 5; i++) await new Promise((resolve) => setImmediate(resolve))
}

// Listed oldest first in these tests (ascending order), so A is followed by B and C
const episodes = ['A', 'B', 'C', 'D'].map((id, i) => ({ id, title: `Episode ${id}`, publishedAt: 1000 + i }))
const serverPodcast = () => ({ id: 'p', updatedAt: 1, media: { coverPath: '/c.jpg', metadata: { title: 'Pod', author: 'Host' }, episodes } })
const localPodcast = (...ids) => ({ id: 'local_p', libraryItemId: 'p', serverConnectionConfigId: 'server', isLocal: true, media: { metadata: { title: 'Pod' }, episodes: ids.map((id) => ({ ...episodes.find((e) => e.id === id), id: `local_${id}`, serverEpisodeId: id })) } })
const pageSource = (filter = 'all', extra = {}) => ({ sourceType: 'podcast', sourceId: 'p', libraryItem: serverPodcast(), localLibraryItem: null, isLocal: false, filter, ...extra })
const playA = (extra = {}) => ({ libraryItemId: 'p', episodeId: 'A', ...extra })
const manual = (id) => ({ libraryItemId: 'other', episodeId: id, displayTitle: id })
const finished = (episodeId) => ({ id: episodeId, libraryItemId: 'p', episodeId, isFinished: true })

function ui({ platform = 'android', autoplay, loader = async () => serverPodcast(), local = null } = {}) {
  const calls = { prepare: [], play: [], set: 0, loads: 0, toasts: [] }
  const native = { items: [], currentIndex: -1 }
  const holds = {}
  const AbsAudioPlayer = {
    getPlaylistQueue: async () => plain(native),
    setPlaylistQueue: async (queue) => {
      calls.set++
      Object.assign(native, plain(queue))
      await holds.set
    },
    clearPlaylistQueue: async () => Object.assign(native, { items: [], currentIndex: -1 }),
    prepareLibraryItem: async (payload) => {
      calls.prepare.push(plain(payload))
      const isLocal = payload.libraryItemId.startsWith('local')
      state.currentPlaybackSession = isLocal ? { id: 's', libraryItemId: 'p', episodeId: payload.episodeId.replace('local_', ''), localLibraryItem: { id: payload.libraryItemId }, localEpisodeId: payload.episodeId } : { id: 's', libraryItemId: payload.libraryItemId, episodeId: payload.episodeId }
      return {}
    }
  }
  const sandbox = { AbsAudioPlayer, AbsLogger: { info: async () => {} }, CellularPermissionHelpers: {}, ...queueHelpers, ...builder, console: { ...console, log: () => {}, error: () => {} } }
  vm.runInNewContext(containerScript, sandbox)

  const state = storeSandbox.state()
  state.user = { settings: { podcastEpisodesOrderDesc: false, podcastAutoplayNext: autoplay ?? true }, user: { mediaProgress: [] } }
  state.globals = { localMediaProgress: [] }
  state.activeServerConfigId = 'server'
  state.serverState = 'online'
  const subscribers = []
  const store = {
    state,
    subscribe: (fn) => subscribers.push(fn),
    commit(type, payload) {
      storeSandbox.mutations[type].call({ $localStore: { setPlaybackQueue: () => {} } }, state, payload)
      subscribers.forEach((fn) => fn({ type, payload }))
    },
    getters: {
      'user/getUserSetting': (key) => state.user.settings[key] ?? null,
      'user/getUserMediaProgress': (lid, eid) => state.user.user.mediaProgress.find((p) => p.libraryItemId === lid && p.episodeId === eid),
      'globals/getLocalMediaProgressById': (lid, eid) => state.globals.localMediaProgress.find((p) => p.localEpisodeId === eid),
      getIsMediaStreaming: (lid, eid) => storeSandbox.getters.getIsMediaStreaming(state)(lid, eid)
    }
  }
  const toast = (message) => calls.toasts.push(message)
  const ctx = {
    $platform: platform,
    $store: store,
    $localStore: { getPlaybackQueue: async () => null },
    $diag: { debug: () => {} },
    $toast: { error: toast, info: toast, success: toast },
    $strings: {},
    $getString: (key) => key,
    $eventBus: { $emit: () => {} },
    $refs: { audioPlayer: { currentPlaybackRate: 1, play: (options) => calls.play.push(plain(options)), setPlaybackSpeed: () => {}, showStopped: () => {} } },
    $absData: { getLibraryItem: async () => (calls.loads++, { libraryItem: await loader() }) },
    $db: { getLocalLibraryItem: async () => local, getLocalLibraryItemByLId: async () => local }
  }
  Object.assign(ctx, sandbox.component.data())
  Object.defineProperty(ctx, 'currentPlaybackSession', { get: () => state.currentPlaybackSession })
  for (const [name, fn] of Object.entries(sandbox.component.methods)) ctx[name] = fn.bind(ctx)
  ctx.checkCellularPermission = async () => true
  ctx.watchQueueClear()

  const queue = () => state.playbackQueue
  // "A B* C": episode ids in queue order, automatic ones starred
  const shown = () => (queue() ? queue().items.map((item) => item.episodeId + (item.auto ? '*' : '')).join(' ') : '')
  const nativeIds = () => native.items.map((item) => item.episodeId).join(' ')
  const play = async (payload) => {
    await ctx.playLibraryItem(payload)
    await settle()
  }
  return { ctx, state, store, native, calls, holds, shown, nativeIds, play }
}

// Play pressed on a screen without the episode list, with the server answer still pending
async function waitingForList(options = {}) {
  const answer = deferred()
  const app = ui({ loader: () => answer.promise, ...options })
  await app.play(playA())
  return { ...app, arrive: async () => (answer.resolve(serverPodcast()), await settle()) }
}

test('playback starts before the episode list arrives; the list then queues what follows', async () => {
  const app = await waitingForList()
  assert.equal(app.calls.prepare.length, 1)
  assert.equal(app.nativeIds(), 'A')
  await app.arrive()
  assert.equal(app.nativeIds(), 'A B C D')
  assert.equal(app.shown(), 'A B* C* D*')
  assert.equal(app.native.currentIndex, 0)
  assert.equal(app.state.playbackQueue.sourceType, 'podcast')
  assert.equal(app.state.playbackQueue.items[0].displayTitle, 'Episode A')
})

test('the podcast page passes its list, so nothing is loaded', async () => {
  const app = ui()
  await app.play(playA({ queueSource: pageSource() }))
  assert.equal(app.calls.loads, 0)
  assert.equal(app.shown(), 'A B* C* D*')
})

test('a list that arrives after another play, a cleared queue or autoplay switched off writes nothing', async () => {
  const cases = {
    'another play': (app) => app.ctx.playLibraryItem({ libraryItemId: 'book' }),
    'cleared queue': (app) => app.store.commit('clearPlaybackQueue'),
    'switched off': (app) => {
      app.state.user.settings = { ...app.state.user.settings, podcastAutoplayNext: false }
      app.ctx.settingsUpdated(app.state.user.settings)
    },
    'cleared, then a new queue made by hand': (app) => {
      app.store.commit('clearPlaybackQueue')
      app.native.items = [{ libraryItemId: 'p', episodeId: 'A' }]
      app.store.commit('setPlaybackQueue', { sourceType: 'adhoc', sourceId: null, currentIndex: 0, items: [{ libraryItemId: 'p', episodeId: 'A' }] })
    }
  }
  for (const [name, interfere] of Object.entries(cases)) {
    const app = await waitingForList()
    await interfere(app)
    await settle()
    const before = app.shown()
    const writes = app.calls.set
    await app.arrive()
    assert.equal(app.shown(), before, name)
    assert.equal(app.calls.set, writes, name)
    assert.deepEqual(app.calls.toasts, [], name)
  }
})

test('an episode that ends before the list arrives gets nothing; playing it again replays and queues', async () => {
  const app = await waitingForList()
  // Native drops the queue when its last entry ends
  Object.assign(app.native, { items: [], currentIndex: -1 })
  await app.arrive()
  assert.equal(app.shown(), '')
  assert.deepEqual(app.calls.toasts, [])
  await app.play(playA())
  assert.deepEqual(app.calls.play, [{ restartIfEnded: true }])
  assert.equal(app.shown(), 'A B* C* D*')
})

test('an episode finished while the queue waited its turn is left out, unless finished ones are being replayed', async () => {
  for (const [filter, expected] of [
    ['all', 'A C* D*'],
    ['complete', 'A B* C* D*']
  ]) {
    const app = ui()
    if (filter === 'complete') app.state.user.user.mediaProgress = ['C', 'D'].map(finished).concat({ ...finished('B') })
    const gate = deferred()
    app.ctx.runQueueMutation(() => gate.promise)
    await app.play(playA({ queueSource: pageSource(filter) }))
    app.state.user.user.mediaProgress.push(finished('B'))
    gate.resolve()
    await settle()
    assert.equal(app.shown(), expected, filter)
  }
})

test('Play Next pressed while the list is being written keeps both', async () => {
  const app = await waitingForList()
  const gate = deferred()
  app.holds.set = gate.promise
  await app.arrive()
  const added = app.ctx.playNextSingleItem(manual('X'))
  gate.resolve()
  await added
  await settle()
  assert.equal(app.shown(), 'A X B* C* D*')
  assert.equal(app.nativeIds(), 'A X B C D')
})

test('a queue cleared while the list is being written stays cleared', async () => {
  const app = await waitingForList()
  const gate = deferred()
  app.holds.set = gate.promise
  await app.arrive()
  app.store.commit('clearPlaybackQueue')
  gate.resolve()
  await settle()
  assert.equal(app.state.playbackQueue, null)
})

test('Play Next on an episode before the list arrives queues it once, as the user’s own', async () => {
  const app = await waitingForList()
  await app.ctx.playNextSingleItem({ libraryItemId: 'p', episodeId: 'B', displayTitle: 'B' })
  await app.arrive()
  assert.equal(app.shown(), 'A B C* D*')
})

test('a single-episode request never builds a queue, but keeps what the user queued', async () => {
  const app = ui()
  await app.play(playA({ singleEpisode: true }))
  assert.equal(app.calls.loads, 0)
  assert.equal(app.calls.set, 0)
  assert.equal(app.calls.prepare.length, 1)

  await app.play(playA({ queueSource: pageSource() }))
  await app.ctx.playNextSingleItem(manual('X'))
  await app.play(playA({ singleEpisode: true }))
  assert.equal(app.shown(), 'A X')
  assert.equal(app.nativeIds(), 'A X')
  assert.equal(app.calls.loads, 0)
})

test('with the server unreachable the queue holds the downloads; with no local copy the episode plays alone', async () => {
  const offline = async () => {
    throw new Error('offline')
  }
  const downloaded = ui({ loader: offline, local: localPodcast('A', 'C') })
  await downloaded.play({ libraryItemId: 'local_p', episodeId: 'local_A', serverLibraryItemId: 'p', serverEpisodeId: 'A' })
  assert.equal(downloaded.nativeIds(), 'A C')

  // The catalog on the device still lists every episode; the queue would only wait on the ones not downloaded
  const listed = ui({ local: localPodcast('A', 'C') })
  listed.state.serverState = 'offline'
  await listed.play({ libraryItemId: 'local_p', episodeId: 'local_A', serverLibraryItemId: 'p', serverEpisodeId: 'A' })
  assert.equal(listed.nativeIds(), 'A C')

  // A copy that belongs to another saved server is not this podcast's download
  const foreign = ui({ local: { ...localPodcast('A', 'C'), serverConnectionConfigId: 'other' } })
  await foreign.play(playA())
  assert.ok(foreign.state.playbackQueue.items.every((item) => !item.localLibraryItem))

  const streamed = ui({ loader: offline })
  await streamed.play(playA())
  assert.equal(streamed.nativeIds(), 'A')
  assert.deepEqual(streamed.calls.toasts, [])
})

test('Play on the playing episode keeps queued entries and rebuilds what autoplay added', async () => {
  const app = ui()
  await app.play(playA({ queueSource: pageSource() }))
  await app.ctx.playNextSingleItem(manual('X'))
  app.state.user.user.mediaProgress = [finished('B')]
  await app.play(playA({ queueSource: pageSource('complete') }))
  assert.equal(app.shown(), 'A X B*')
  assert.equal(app.nativeIds(), 'A X B')

  app.state.user.settings = { ...app.state.user.settings, podcastAutoplayNext: false }
  await app.play(playA({ queueSource: pageSource() }))
  assert.equal(app.shown(), 'A X')
  assert.equal(app.calls.prepare.length, 1, 'the loaded episode is not prepared again')
})

test('a replay whose list cannot be loaded drops the automatic entries and keeps the queued ones', async () => {
  let online = true
  const app = ui({
    loader: async () => {
      if (!online) throw new Error('offline')
      return serverPodcast()
    }
  })
  await app.play(playA())
  await app.ctx.playNextSingleItem(manual('X'))
  online = false
  await app.play(playA())
  assert.equal(app.shown(), 'A X')
  assert.equal(app.nativeIds(), 'A X')
})

test('a failed read of the download counts as no list', async () => {
  let online = true
  const app = ui({
    loader: async () => {
      if (!online) throw new Error('offline')
      return serverPodcast()
    }
  })
  await app.play(playA())
  await app.ctx.playNextSingleItem(manual('X'))
  online = false
  app.ctx.$db.getLocalLibraryItemByLId = async () => {
    throw new Error('database')
  }
  await app.play(playA())
  assert.equal(app.shown(), 'A X')
  assert.equal(app.nativeIds(), 'A X')
})

test('progress that changes while the list is being written is applied once it is written', async () => {
  const app = await waitingForList()
  const gate = deferred()
  app.holds.set = gate.promise
  await app.arrive()
  app.state.user.user.mediaProgress = [finished('C')]
  // What the progress watcher does meanwhile: there is nothing on screen to drop yet
  app.ctx.pruneAutoQueue()
  gate.resolve()
  await settle()
  assert.equal(app.shown(), 'A B* D*')
  assert.equal(app.nativeIds(), 'A B D')
})

test('a cast queue keeps server ids and still drops what was heard of the download', async () => {
  const app = ui({ local: localPodcast('A', 'B', 'C') })
  app.state.isCasting = true
  await app.play({ libraryItemId: 'local_p', episodeId: 'local_A', serverLibraryItemId: 'p', serverEpisodeId: 'A' })
  assert.equal(app.nativeIds(), 'A B C D')
  assert.ok(app.native.items.every((item) => item.libraryItemId === 'p'))
  app.state.globals.localMediaProgress = [{ localEpisodeId: 'local_C', isFinished: true }]
  await app.ctx.pruneAutoQueue()
  assert.equal(app.nativeIds(), 'A B D')
})

test('Play on the ended episode after native stopped moving on keeps the queued entry', async () => {
  const app = ui()
  await app.play(playA({ queueSource: pageSource() }))
  await app.ctx.playNextSingleItem(manual('X'))
  // Native tried X, gave up and went back to the ended episode
  app.ctx.$store.commit('setPlaybackQueue', { ...app.state.playbackQueue, currentIndex: 1 })
  app.native.currentIndex = 0
  await app.ctx.onQueueAdvanceStopped({ reason: 'server' })
  await app.play(playA({ queueSource: pageSource() }))
  assert.equal(app.shown(), 'A X B* C* D*')
})

test('Play on the current episode of a playlist, outside the playlist, drops the playlist', async () => {
  const app = ui()
  const items = ['A', 'Z'].map((id) => ({ libraryItemId: 'p', episodeId: id }))
  await app.play({ ...playA(), queueSource: { sourceType: 'playlist', sourceId: 'l', items } })
  assert.equal(app.shown(), 'A Z')
  await app.play(playA())
  assert.equal(app.shown(), 'A B* C* D*')
})

test('while casting the request and the queue use server ids; without them the episode plays alone', async () => {
  const app = ui({ local: localPodcast('A', 'B') })
  app.state.isCasting = true
  await app.play({ libraryItemId: 'local_p', episodeId: 'local_A', serverLibraryItemId: 'p', serverEpisodeId: 'A' })
  assert.equal(app.calls.prepare[0].libraryItemId, 'p')
  assert.equal(app.calls.prepare[0].episodeId, 'A')
  assert.equal(app.nativeIds(), 'A B C D')

  const unlinked = ui({ local: localPodcast('A', 'B') })
  unlinked.state.isCasting = true
  // The confirm dialog for casting a download is not part of this test
  unlinked.ctx.startLibraryItem = async (payload, queue) => assert.deepEqual([payload.libraryItemId, queue], ['local_p', null])
  await unlinked.play({ libraryItemId: 'local_p', episodeId: 'local_A' })
  assert.equal(unlinked.calls.set, 0)
})

test('under the complete filter the finished episodes that follow are queued', async () => {
  const app = ui()
  app.state.user.user.mediaProgress = ['A', 'B', 'D'].map(finished)
  await app.play(playA({ queueSource: pageSource('complete') }))
  assert.equal(app.shown(), 'A B* D*')
})

test('with autoplay off a podcast source is ignored and nothing is queued', async () => {
  const app = ui({ autoplay: false })
  await app.play(playA({ queueSource: pageSource() }))
  assert.equal(app.calls.prepare.length, 1)
  assert.equal(app.calls.set, 0)
  assert.equal(app.calls.loads, 0)
  assert.deepEqual(app.calls.toasts, [])
})

test('iOS and web build no podcast queue', async () => {
  for (const platform of ['ios', 'web']) {
    const app = ui({ platform })
    await app.play(playA({ queueSource: pageSource() }))
    assert.equal(app.shown(), '')
    assert.equal(app.calls.loads, 0)
    assert.equal(app.calls.prepare.length, 1)
  }
})

test('waiting automatic entries heard meanwhile are dropped; queued, playing and replayed ones stay', async () => {
  const app = ui()
  await app.play(playA({ queueSource: pageSource() }))
  await app.ctx.playNextSingleItem(manual('X'))
  const writes = app.calls.set

  app.state.user.user.mediaProgress = [finished('A')]
  await app.ctx.pruneAutoQueue()
  assert.equal(app.calls.set, writes, 'the playing episode changes nothing, so the bridge is not used')

  app.state.user.user.mediaProgress = [finished('A'), finished('C'), { ...finished('X'), libraryItemId: 'other' }]
  await app.ctx.pruneAutoQueue()
  assert.equal(app.shown(), 'A X B* D*')

  app.state.playbackQueue.items.find((item) => item.episodeId === 'D').keepFinished = true
  app.state.user.user.mediaProgress.push(finished('D'))
  await app.ctx.pruneAutoQueue()
  assert.equal(app.shown(), 'A X B* D*')
})

test('switching autoplay off removes only the automatic entries', async () => {
  const app = ui()
  await app.play(playA({ queueSource: pageSource() }))
  await app.ctx.playNextSingleItem(manual('X'))
  app.state.user.settings = { ...app.state.user.settings, podcastAutoplayNext: false }
  app.ctx.settingsUpdated(app.state.user.settings)
  await settle()
  assert.equal(app.shown(), 'A X')
  assert.equal(app.nativeIds(), 'A X')
})

test('adding to the queue lands ahead of autoplay and takes a waiting automatic episode with it', async () => {
  const app = ui()
  await app.play(playA({ queueSource: pageSource() }))
  await app.ctx.addSingleItemToQueue({ libraryItemId: 'p', episodeId: 'C', displayTitle: 'C' })
  assert.equal(app.shown(), 'A C B* D*')
  await app.ctx.addQueueSourceToQueue({ sourceType: 'playlist', sourceId: 'l', items: [manual('X'), { libraryItemId: 'p', episodeId: 'D' }, { libraryItemId: 'p', episodeId: 'A' }] })
  assert.equal(app.shown(), 'A C X D B*')
  await app.ctx.playNextSingleItem({ libraryItemId: 'p', episodeId: 'C', displayTitle: 'C' })
  assert.deepEqual(app.calls.toasts.at(-1), 'MessageQueueAlreadyQueued')
})

test('the saved Up Next copy keeps the autoplay marks; a queue without a copy is all the user’s', async () => {
  const app = ui()
  await app.play(playA({ queueSource: pageSource() }))
  const saved = plain(app.state.playbackQueue)
  const native = plain(app.native)
  const session = app.state.currentPlaybackSession

  const restarted = ui({ autoplay: false })
  restarted.ctx.$localStore = { getPlaybackQueue: async () => saved }
  Object.assign(restarted.native, native)
  await restarted.ctx.restoreQueueDisplay(native, session, restarted.state.playbackQueueGeneration, 'reattach')
  assert.equal(restarted.shown(), 'A B* C* D*')
  await restarted.ctx.pruneAutoQueue(true)
  assert.equal(restarted.shown(), 'A')

  for (const copy of [null, { ...saved, items: saved.items.map(({ auto, ...item }) => item) }]) {
    const unmarked = ui()
    Object.assign(unmarked.native, native)
    unmarked.state.currentPlaybackSession = session
    unmarked.ctx.$localStore = { getPlaybackQueue: async () => copy }
    await unmarked.ctx.addSingleItemToQueue(manual('X'))
    await unmarked.ctx.pruneAutoQueue(true)
    assert.equal(unmarked.shown(), 'A B C D X')
  }
})

// The episode row and the podcast page's Play button, over the same container
const rowScript = await script('../components/tables/podcast/EpisodeRow.vue')
const pageScript = await script('../pages/item/_id/index.vue')

function component(source, context, sandbox = {}) {
  vm.runInNewContext(source, Object.assign(sandbox, { cellularPermissionHelpers: {}, requiresServer: {}, console: { ...console, log: () => {} } }))
  for (const [name, fn] of Object.entries(sandbox.component.methods)) context[name] = fn.bind(context)
  return context
}

test('an episode row hands its list to the player, downloaded or streamed', async () => {
  const queueSource = pageSource()
  for (const downloaded of [false, true]) {
    const emitted = []
    const row = component(rowScript, {
      queueSource,
      libraryItemId: 'p',
      episode: episodes[0],
      localEpisode: downloaded ? { id: 'local_A' } : undefined,
      localLibraryItemId: downloaded ? 'local_p' : null,
      $hapticsImpact: async () => {},
      $store: { commit: () => {} },
      $eventBus: { $emit: (name, payload) => emitted.push(payload) }
    })
    await row.playClick()
    assert.equal(emitted[0].libraryItemId, downloaded ? 'local_p' : 'p')
    assert.equal(emitted[0].queueSource, queueSource)
  }
})

async function pressPagePlay({ filter = 'all', platform = 'android', autoplay, heard = [] } = {}) {
  const app = ui({ autoplay, platform })
  app.state.user.settings.podcastEpisodesFilterBy = filter
  app.state.user.user.mediaProgress = heard.map(finished)
  const emitted = []
  let picks = 0
  const page = component(
    pageScript,
    {
      $platform: platform,
      $store: app.store,
      $eventBus: { $emit: (name, payload) => emitted.push(payload) },
      isPodcast: true,
      isLocal: false,
      hasLocal: false,
      libraryItem: serverPodcast(),
      libraryItemId: 'p',
      serverLibraryItemId: 'p',
      localLibraryItem: null,
      episodes,
      playableEpisodes: episodes
    },
    {
      podcastSortOverrideKey: (item) => item.id,
      resolvePodcastEpisodeSort: () => ({ orderBy: 'publishedAt', desc: false }),
      sortPodcastEpisodes: (list) => [...list],
      pickPodcastEpisode: (params) => (picks++, builder.pickPodcastEpisode(params))
    }
  )
  await page.play()
  await app.play(emitted[0])
  return { app, request: emitted[0], picks }
}

test('the page Play button plays what is visible and lets the player build the queue', async () => {
  const visible = await pressPagePlay({ filter: 'incomplete', heard: ['A', 'C'] })
  assert.equal(visible.request.episodeId, 'B')
  assert.equal(visible.request.queueSource.filter, 'incomplete')
  assert.equal(visible.request.queueSource.items, undefined)
  assert.equal(visible.app.shown(), 'B D*')

  for (const options of [{ filter: 'incomplete', heard: ['A', 'B', 'C', 'D'] }, { autoplay: false }]) {
    const single = await pressPagePlay(options)
    assert.equal(single.request.singleEpisode, true)
    assert.equal(single.request.queueSource, undefined)
    assert.equal(single.app.shown(), '')
    assert.equal(single.app.calls.prepare.length, 1)
  }
})

test('on iOS and web the page Play button picks the first unfinished episode, filter or not', async () => {
  for (const platform of ['ios', 'web']) {
    const { request, picks } = await pressPagePlay({ platform, filter: 'complete', heard: ['A'] })
    assert.equal(request.episodeId, 'B')
    assert.equal(picks, 0)
    assert.deepEqual(Object.keys(request).sort(), ['episodeId', 'libraryItemId'])
  }
})
