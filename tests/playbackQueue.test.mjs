import test from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import vm from 'node:vm'
// Load the Nuxt ES module without changing this project's CommonJS package type.
const helperSource = await readFile(new URL('../utils/playbackQueue.js', import.meta.url), 'utf8')
const helpers = await import(`data:text/javascript;base64,${Buffer.from(helperSource).toString('base64')}`)
const queueItemPayloadOf = helpers.queueItemPayload
const { buildQueueSourceItems, downloadedBookItems, fetchSeriesBooks, insertQueueItem, isPlayingOrUpcoming, nativeQueueItems, queueEntryForItem, queueItemDisplay, resolvePlaybackQueue, resolveQueueSourceAppendItems, sessionToQueueItem, takeAutoItem: takeAuto, pruneAutoItems: prune, queueDisplayFromNative, queueEntryKeys, withTimeout } = helpers

const book = (id) => ({ id, mediaType: 'book', media: { numTracks: 1 } })
// Queue entry as the Play controls build it: server identity plus the local copy when one is complete.
const queueEntry = (libraryItemId, localId = null) => ({ libraryItemId, episodeId: null, localLibraryItem: localId ? { id: localId } : null })
const local = (id, overrides = {}) => ({ id: `local_device_${id}`, libraryItemId: id, serverConnectionConfigId: 'server', mediaType: 'book', media: { tracks: [{}] }, ...overrides })
function context(localItems = []) {
  return {
    $platform: 'android',
    $encode: (value) => Buffer.from(value).toString('base64'),
    $db: { getLocalLibraryItems: async () => localItems },
    $store: { state: { activeServerConfigId: 'server' }, getters: { 'user/getServerConnectionConfigId': 'server', 'globals/getLocalMediaProgressById': () => null, 'user/getUserMediaProgress': () => null } }
  }
}

// Since "stream past download gaps" (15ec49ec), every playable book in the source stays in the queue. Native gets server
// IDs for all of them and plays the complete local copy itself (PlaybackSourceResolver); the display item keeps the copy.
test('queue items preserve source order, carry server IDs for downloads and stream the gaps', () => {
  const books = ['c', 'b', 'a', 'notdownloaded', 'invalid', 'ebookonly', 'foreign', 'badlocal', 'missing'].map(book)
  books[4].isInvalid = true
  books[5].media = { numTracks: 0 }
  books[8].isMissing = true
  const items = downloadedBookItems(books, [local('a'), local('c'), local('invalid'), local('ebookonly'), local('foreign', { serverConnectionConfigId: 'other' }), local('badlocal', { media: { tracks: [] } })], 'server')
  assert.deepEqual(nativeQueueItems(items, 'server'), [
    { libraryItemId: 'c', episodeId: null, serverConnectionConfigId: 'server', expectedTracks: 1 },
    { libraryItemId: 'b', episodeId: null, serverConnectionConfigId: 'server', expectedTracks: 1 },
    { libraryItemId: 'a', episodeId: null, serverConnectionConfigId: 'server', expectedTracks: 1 },
    { libraryItemId: 'notdownloaded', episodeId: null, serverConnectionConfigId: 'server', expectedTracks: 1 },
    // Another server's download, or a local record with no tracks, is never used - the book streams
    { libraryItemId: 'foreign', episodeId: null, serverConnectionConfigId: 'server', expectedTracks: 1 },
    { libraryItemId: 'badlocal', episodeId: null, serverConnectionConfigId: 'server', expectedTracks: 1 }
  ])
  assert.deepEqual(
    items.map((item) => item.localLibraryItem?.id || null),
    ['local_device_c', null, 'local_device_a', null, null, null]
  )
  // Streamed entries carry the server book so Up Next can show a title/cover
  assert.equal(items[1].libraryItem, books[1])
  assert.equal(items[0].libraryItem, null)
})

test('partial downloads stream instead of playing the incomplete local copy', () => {
  const partial = { ...book('a'), media: { numTracks: 3 } }
  const items = downloadedBookItems([partial], [local('a')], 'server')
  assert.equal(items.length, 1)
  assert.equal(items[0].localLibraryItem, null)
  assert.deepEqual(nativeQueueItems(items), [{ libraryItemId: 'a', episodeId: null, expectedTracks: 3 }])
  const complete = downloadedBookItems([partial], [local('a', { media: { tracks: [{}, {}, {}] } })], 'server')
  assert.equal(complete[0].localLibraryItem.id, 'local_device_a')
})

test('a book downloaded through another library is matched by ino', () => {
  const items = downloadedBookItems([{ ...book('server-b'), ino: '42' }], [local('other-library-id', { ino: '42' })], 'server')
  assert.equal(items[0].localLibraryItem.id, 'local_device_other-library-id')
  // Native finds that copy again by ino and the copy's server
  assert.deepEqual(nativeQueueItems(items), [{ libraryItemId: 'server-b', episodeId: null, ino: '42', serverConnectionConfigId: 'server', expectedTracks: 1 }])
  assert.equal(downloadedBookItems([book('server-b')], [local('other-library-id', { ino: '42' })], 'server')[0].localLibraryItem, null)
})

test('queue items carry server ids', () => {
  const books = [{ ...book('s1'), ino: '101' }, { ...book('s2'), ino: '102' }, book('s3')]
  const items = downloadedBookItems(books, [local('s1', { ino: '101' }), local('other-lib', { ino: '102' })], 'server')
  assert.deepEqual(nativeQueueItems(items, 'server'), [
    { libraryItemId: 's1', episodeId: null, ino: '101', serverConnectionConfigId: 'server', expectedTracks: 1 },
    { libraryItemId: 's2', episodeId: null, ino: '102', serverConnectionConfigId: 'server', expectedTracks: 1 },
    { libraryItemId: 's3', episodeId: null, serverConnectionConfigId: 'server', expectedTracks: 1 }
  ])
  // The server's track count lets native stream a partial download instead of playing it
  const partial = downloadedBookItems([{ ...book('s4'), media: { numTracks: 3 } }], [local('s4')], 'server')
  assert.equal(nativeQueueItems(partial)[0].expectedTracks, 3)
  assert.equal(queueItemPayloadOf(partial[0]).expectedTracks, 3)
  // Without the active server known, a streamed item carries none
  assert.deepEqual(nativeQueueItems([items[2]]), [{ libraryItemId: 's3', episodeId: null, expectedTracks: 1 }])
})

// The series' books come from the catalog replica through $absData (offline-first 4b), 100 a call
const seriesReader = (answer) => {
  const calls = []
  return { calls, getLibraryItems: async (args) => (calls.push(args), answer(args)) }
}

test('before native names the active server, copies of the signed-in server count', async () => {
  const ctx = context([local('1')])
  ctx.$store.state.activeServerConfigId = null
  ctx.$absData = seriesReader(() => ({ results: [book('1')], total: 1 }))
  const result = await resolvePlaybackQueue(ctx, { libraryItemId: '1', queueSource: { sourceType: 'series', sourceId: 's', libraryId: 'l' } })
  assert.equal(result.queue.items[0].localLibraryItem?.id, 'local_device_1')
})

test('fetchSeriesBooks pages through $absData in server sequence order and never collapses', async () => {
  const books = Array.from({ length: 230 }, (_, i) => book(String(230 - i)))
  const absData = seriesReader(({ page }) => ({ results: books.slice(page * 100, page * 100 + 100), total: 230 }))
  assert.deepEqual(await fetchSeriesBooks(absData, 'library', 'series', () => 'encoded'), books)
  assert.deepEqual(
    absData.calls,
    [0, 1, 2].map((page) => ({ libraryId: 'library', filter: 'series.encoded', sort: 'sequence', desc: false, limit: 100, page }))
  )
})

test('incomplete, failed or repeated series pages fail instead of playing a partial queue', async () => {
  await assert.rejects(fetchSeriesBooks(seriesReader(() => ({ results: [], total: 5 })), 'l', 's', String))
  await assert.rejects(
    fetchSeriesBooks(
      seriesReader(() => {
        throw new Error('offline')
      }),
      'l',
      's',
      String
    ),
    /offline/
  )
  await assert.rejects(fetchSeriesBooks(seriesReader(() => ({ results: [book('a')], total: 5 })), 'l', 's', String), /Series changed while loading/)
})

test('series queue offline recognizes downloaded copies', async () => {
  // Offline there is no signed-in connection; the copies belong to the active saved server
  const ctx = context([local('1'), local('3')])
  ctx.$store.getters['user/getServerConnectionConfigId'] = null
  ctx.$absData = seriesReader(() => ({ results: ['1', '2', '3'].map(book), total: 3 }))
  const result = await resolvePlaybackQueue(ctx, { libraryItemId: '1', queueSource: { sourceType: 'series', sourceId: 's', libraryId: 'l' } })
  assert.deepEqual(
    result.queue.items.map((item) => item.localLibraryItem?.id || null),
    ['local_device_1', null, 'local_device_3']
  )
  assert.equal(result.payload.libraryItemId, 'local_device_1')
  assert.equal(result.payload.startTime, undefined, 'native picks where a book starts')
})

test('collection play builds the queue from replica books', async () => {
  // Offline: no signed-in connection, the books are minified replica items (numTracks, no tracks)
  const ctx = context([local('1', { serverConnectionConfigId: 'a', media: { tracks: [{}, {}] } })])
  ctx.$store.state.activeServerConfigId = 'a'
  ctx.$store.getters['user/getServerConnectionConfigId'] = null
  const books = ['1', '2'].map((id) => ({ id, mediaType: 'book', media: { numTracks: 2, metadata: { title: id } } }))
  const items = await buildQueueSourceItems(ctx, { sourceType: 'collection', sourceId: 'c', books })
  assert.equal(items[0].localLibraryItem?.id, 'local_device_1', 'the downloaded copy of the active server plays')
  assert.deepEqual(
    { localLibraryItem: items[1].localLibraryItem, libraryItem: items[1].libraryItem?.id, expectedTracks: items[1].expectedTracks },
    { localLibraryItem: null, libraryItem: '2', expectedTracks: 2 },
    'the book that is not downloaded streams'
  )
})

test('Play All starts at the first unfinished book, local progress taking precedence over server progress', async () => {
  const ctx = context([local('a'), local('c'), local('d')])
  // a: finished locally even though the server still thinks it is in progress
  ctx.$store.getters['globals/getLocalMediaProgressById'] = (id) => ({ isFinished: id === 'local_device_a' })
  // b (streamed, no local copy) is finished according to the server
  ctx.$store.getters['user/getUserMediaProgress'] = (id) => ({ isFinished: id === 'b' })
  const result = await resolvePlaybackQueue(ctx, { queueSource: { sourceType: 'collection', sourceId: 'c', books: ['a', 'b', 'c', 'd'].map(book) } })
  assert.equal(result.queue.currentIndex, 2)
  assert.equal(result.payload.libraryItemId, 'local_device_c')
  assert.equal(result.payload.serverLibraryItemId, 'c')
  assert.equal(result.payload.episodeId, null)
  assert.deepEqual(
    result.queue.items.map((item) => item.libraryItemId),
    ['a', 'b', 'c', 'd']
  )
})

test('Play All streams an unfinished gap before later downloads', async () => {
  const ctx = context([local('a'), local('c')])
  ctx.$store.getters['globals/getLocalMediaProgressById'] = (id) => ({ isFinished: id === 'local_device_a' })
  const result = await resolvePlaybackQueue(ctx, { queueSource: { sourceType: 'collection', sourceId: 'c', books: ['a', 'b', 'c'].map(book) } })
  assert.equal(result.queue.currentIndex, 1)
  assert.equal(result.payload.libraryItemId, 'b')
  assert.deepEqual(nativeQueueItems(result.queue.items).slice(result.queue.currentIndex), [
    { libraryItemId: 'b', episodeId: null, expectedTracks: 1 },
    { libraryItemId: 'c', episodeId: null, serverConnectionConfigId: 'server', expectedTracks: 1 }
  ])
})

test('Play All with everything finished, or nothing playable, reports it instead of playing', async () => {
  const ctx = context([local('a')])
  ctx.$store.getters['globals/getLocalMediaProgressById'] = () => ({ isFinished: true })
  ctx.$store.getters['user/getUserMediaProgress'] = () => ({ isFinished: true })
  await assert.rejects(resolvePlaybackQueue(ctx, { queueSource: { sourceType: 'collection', sourceId: 'c', books: ['a', 'b'].map(book) } }), /finished/)
  await assert.rejects(resolvePlaybackQueue(context(), { queueSource: { sourceType: 'collection', sourceId: 'c', books: [{ ...book('e'), media: { numTracks: 0 } }] } }), /No downloaded audiobooks/)
})

test('starting a middle series book constructs the full queue and points at that book', async () => {
  const ctx = context(['1', '2', '3', '4'].map((id) => local(id)))
  ctx.$absData = seriesReader(() => ({ results: ['1', '2', '3', '4'].map(book), total: 4 }))
  const result = await resolvePlaybackQueue(ctx, { libraryItemId: '3', queueSource: { sourceType: 'series', sourceId: 's', libraryId: 'l' } })
  assert.equal(result.queue.currentIndex, 2)
  assert.equal(result.queue.items[result.queue.currentIndex + 1].localLibraryItem.id, 'local_device_4')
  assert.equal(nativeQueueItems(result.queue.items)[result.queue.currentIndex + 1].libraryItemId, '4')
})

test('collection middle start follows collection order; a missing download streams in its place', async () => {
  const result = await resolvePlaybackQueue(context([local('1'), local('3'), local('4')]), { libraryItemId: 'local_device_3', queueSource: { sourceType: 'collection', sourceId: 'c', books: ['4', '3', '2', '1'].map(book) } })
  assert.equal(result.queue.currentIndex, 1)
  assert.deepEqual(nativeQueueItems(result.queue.items).slice(2), [
    { libraryItemId: '2', episodeId: null, expectedTracks: 1 },
    { libraryItemId: '1', episodeId: null, serverConnectionConfigId: 'server', expectedTracks: 1 }
  ])
})

test('selecting an undownloaded book streams it and continues through the source', async () => {
  const payload = { libraryItemId: '2', queueSource: { sourceType: 'collection', sourceId: 'c', books: ['1', '2', '3'].map(book) } }
  const result = await resolvePlaybackQueue(context([local('1'), local('3')]), payload)
  assert.equal(result.queue.currentIndex, 1)
  assert.equal(result.payload.libraryItemId, '2')
  assert.equal(result.queue.items[2].localLibraryItem.id, 'local_device_3')
})

test('no source never acquires a queue; an item that is not a playable member of its source plays alone', async () => {
  assert.equal((await resolvePlaybackQueue(context([local('1')]), { libraryItemId: '1' })).queue, null)
  const outside = { libraryItemId: 'elsewhere', queueSource: { sourceType: 'collection', sourceId: 'c', books: ['1', '2'].map(book) } }
  const result = await resolvePlaybackQueue(context([local('1')]), outside)
  assert.equal(result.queue, null)
  assert.equal(result.payload, outside)
  const audioless = { libraryItemId: 'e', queueSource: { sourceType: 'collection', sourceId: 'c', books: [book('1'), { ...book('e'), media: { numTracks: 0 } }] } }
  assert.equal((await resolvePlaybackQueue(context(), audioless)).queue, null)
})

test('adding a source to a playing queue skips finished and already-queued items (by queue identity)', async () => {
  const ctx = context([local('1'), local('3')])
  ctx.$store.getters['user/getUserMediaProgress'] = (id) => ({ isFinished: id === '2' })
  const existing = [queueEntry('1', 'local_device_1')]
  const added = await resolveQueueSourceAppendItems(ctx, { sourceType: 'collection', sourceId: 'c', books: ['1', '2', '3', '4'].map(book) }, existing)
  assert.deepEqual(
    added.map((item) => [item.libraryItemId, item.localLibraryItem?.id || null]),
    [
      ['3', 'local_device_3'],
      ['4', null]
    ]
  )
})

test('session-synthesized, playlist, streamed and downloaded queue items all display a title', () => {
  const session = { libraryItemId: 's', episodeId: null, localLibraryItem: { id: 'local_s' }, localEpisodeId: null, displayTitle: 'Session', displayAuthor: 'Author', coverPath: '/c' }
  assert.deepEqual(nativeQueueItems([sessionToQueueItem(session)]), [{ libraryItemId: 's', episodeId: null }])
  // A Local Media item has no server id: native gets the device id
  assert.deepEqual(nativeQueueItems([sessionToQueueItem({ ...session, libraryItemId: null })]), [{ libraryItemId: 'local_s', episodeId: null }])
  assert.equal(queueItemDisplay(sessionToQueueItem(session)).title, 'Session')
  assert.equal(queueItemDisplay({ libraryItem: { media: { metadata: { title: 'Streamed', authorName: 'A' } } } }).title, 'Streamed')
  assert.equal(queueItemDisplay({ localLibraryItem: { media: { metadata: { title: 'Downloaded' } } } }).title, 'Downloaded')
  assert.equal(queueItemDisplay({}).title, 'Unknown')
})

test('iOS and web do not build Android queues or call the database', async () => {
  for (const platform of ['ios', 'web']) {
    const result = await resolvePlaybackQueue({ $platform: platform }, { libraryItemId: '1', queueSource: { sourceType: 'series' } })
    assert.equal(result.queue, null)
  }
})

test('podcast playlist sends server episode identity for downloads and streaming entries', async () => {
  const items = [
    { libraryItemId: 'p', episodeId: 'e1', localLibraryItem: { id: 'local_p' }, localEpisode: { id: 'local_e1' } },
    { libraryItemId: 'p', episodeId: 'e2' }
  ]
  const result = await resolvePlaybackQueue(context(), { libraryItemId: 'local_p', episodeId: 'local_e1', queueSource: { sourceType: 'playlist', sourceId: 'p1', items } })
  assert.equal(result.queue.currentIndex, 0)
  assert.deepEqual(nativeQueueItems(result.queue.items), [
    { libraryItemId: 'p', episodeId: 'e1' },
    { libraryItemId: 'p', episodeId: 'e2' }
  ])
  // An episode only on the device (no server episode id) keeps the device ids
  const deviceOnly = [{ libraryItemId: 'p', episodeId: 'local_e9', localLibraryItem: { id: 'local_p' }, localEpisode: { id: 'local_e9' } }]
  assert.deepEqual(nativeQueueItems(deviceOnly), [{ libraryItemId: 'local_p', episodeId: 'local_e9' }])
  assert.equal(result.payload.serverEpisodeId, 'e1')
})

// Exercise the real container methods with a mocked Capacitor boundary.
async function container(native) {
  const source = (await readFile(new URL('../components/app/AudioPlayerContainer.vue', import.meta.url), 'utf8')).replace(/\r\n/g, '\n')
  const script = source
    .match(/<script>([\s\S]*?)<\/script>/)[1]
    .replace(/^import .*$/gm, '')
    .replace('export default', 'globalThis.component =')
  const sandbox = { ...helpers, AbsAudioPlayer: native, AbsLogger: { info: async () => {} }, CellularPermissionHelpers: {}, console: { ...console, log: () => {} } }
  vm.runInNewContext(script, sandbox)
  const ctx = context([local('1'), local('2')])
  ctx.$diag = { debug: () => {} }
  ctx.savedQueue = null
  ctx.$localStore = { getPlaybackQueue: async () => ctx.savedQueue }
  ctx.$store.state = { playbackQueue: null, activeServerConfigId: 'server' }
  ctx.$store.commit = (name, payload) => {
    if (name === 'setPlaybackQueue') ctx.$store.state.playbackQueue = payload
    if (name === 'clearPlaybackQueue') ctx.$store.state.playbackQueue = null
  }
  ctx.$toast = {
    error: (message) => {
      ctx.error = message
    },
    info: (message) => {
      ctx.info = message
    },
    success: (message) => {
      ctx.success = message
    }
  }
  ctx.$strings = { LabelPlayNext: 'Play Next', LabelAddToQueue: 'Add to Queue', LabelAddToPlaylist: 'Add to Playlist' }
  ctx.$getString = (key, args = []) => `${key}:${args.join(',')}`
  ctx.emitted = []
  ctx.$eventBus = { $emit: (name, payload) => ctx.emitted.push([name, payload]) }
  ctx.$refs = {}
  ctx.$store.getters.getIsMediaStreaming = () => false
  Object.assign(ctx, sandbox.component.data())
  for (const [name, fn] of Object.entries(sandbox.component.methods)) ctx[name] = fn.bind(ctx)
  return ctx
}

test('unrelated playback clears both queues before starting; failed queue fetch does not play', async () => {
  const calls = []
  const ctx = await container({ clearPlaylistQueue: async () => calls.push('clear') })
  ctx.$store.state.playbackQueue = { sourceType: 'series' }
  ctx.startLibraryItem = async (_, queue) => {
    assert.equal(queue, null)
    calls.push('play')
  }
  await ctx.playLibraryItem({ libraryItemId: 'unrelated' })
  assert.deepEqual(calls, ['clear', 'play'])
  assert.equal(ctx.$store.state.playbackQueue, null)
  ctx.$absData = {
    getLibraryItems: async () => {
      throw new Error('offline')
    }
  }
  await ctx.playLibraryItem({ queueSource: { sourceType: 'series', sourceId: 's' } })
  assert.equal(ctx.error, 'offline')
  assert.equal(calls.filter((call) => call === 'play').length, 1)
})

test('native queue installation completes before local book preparation', async () => {
  const calls = []
  const ctx = await container({
    clearPlaylistQueue: async () => calls.push('clear'),
    setPlaylistQueue: async (queue) => {
      await Promise.resolve()
      assert.equal(queue.items[1].libraryItemId, '2')
      assert.equal(queue.items[1].serverConnectionConfigId, 'server')
      assert.equal(queue.items[1].episodeId, null)
      calls.push('queue')
    },
    prepareLibraryItem: async (payload) => {
      calls.push('play')
      assert.equal(payload.libraryItemId, 'local_device_1')
      assert.equal(payload.episodeId, null)
      return {}
    }
  })
  await ctx.playLibraryItem({ queueSource: { sourceType: 'collection', sourceId: 'c', books: [book('1'), book('2')] } })
  assert.deepEqual(calls, ['clear', 'queue', 'play'])
  assert.equal(ctx.$store.state.playbackQueue.sourceType, 'collection')
})

test('failed native queue installation prevents playback', async () => {
  let played = false
  const ctx = await container({
    clearPlaylistQueue: async () => {},
    setPlaylistQueue: async () => {
      throw new Error('bridge failure')
    },
    prepareLibraryItem: async () => {
      played = true
    }
  })
  await ctx.playLibraryItem({ queueSource: { sourceType: 'collection', sourceId: 'c', books: [book('1')] } })
  assert.equal(played, false)
  assert.equal(ctx.$store.state.playbackQueue, null)
  assert.equal(ctx.error, 'bridge failure')
})

test('delayed ENDED reads authoritative native index; stale responses cannot replace a new queue', async () => {
  let resolve
  const ctx = await container({
    getPlaylistQueue: () =>
      new Promise((done) => {
        resolve = done
      })
  })
  const queue = { sourceType: 'collection', sourceId: 'c', items: [{ libraryItemId: 'a' }, { libraryItemId: 'b' }, { libraryItemId: 'c' }], currentIndex: 0 }
  ctx.$store.state.playbackQueue = queue
  const sync = ctx.onPlaybackEnded()
  resolve({ items: nativeQueueItems(queue.items), currentIndex: 2 })
  await sync
  assert.equal(ctx.$store.state.playbackQueue.currentIndex, 2)
  const stale = ctx.onPlaybackEnded()
  const replacement = { ...queue, sourceId: 'new' }
  ctx.$store.state.playbackQueue = replacement
  resolve({ items: [], currentIndex: -1 })
  await stale
  assert.equal(ctx.$store.state.playbackQueue, replacement)
  const ended = ctx.onPlaybackEnded()
  resolve({ items: [], currentIndex: -1 })
  await ended
  assert.equal(ctx.$store.state.playbackQueue, null)
})

// Mirrors the approved device scenario: the UI is removed while a 12-item queue keeps playing (or is
// rebuilt by a media-button restore), then a restarted UI reattaches to the native session.
// Objects built inside the vm sandbox have another realm's prototypes; compare them as plain data.
const plain = (value) => JSON.parse(JSON.stringify(value))
// removeFromQueue/reorderQueue start mutateQueue without returning its promise.
const settle = () => new Promise((resolve) => setImmediate(resolve))
const twelve = Array.from({ length: 12 }, (_, i) => queueEntry(`b${i}`, `local_device_b${i}`))
const nativeTwelve = (currentIndex) => ({ queue: { items: nativeQueueItems(twelve), currentIndex } })

test('reattached UI restores the Up Next display from the native queue and its current index', async () => {
  const ctx = await container({})
  ctx.savedQueue = { sourceType: 'series', sourceId: 's', items: twelve, currentIndex: 3 }
  await ctx.nativePlaybackReattached(nativeTwelve(7))
  assert.equal(ctx.$store.state.playbackQueue.items.length, 12)
  assert.equal(ctx.$store.state.playbackQueue.currentIndex, 7)
  assert.equal(ctx.$store.state.playbackQueue.sourceId, 's')
})

test('reattach never shows a saved display copy that no longer matches the native queue', async () => {
  const ctx = await container({})
  ctx.savedQueue = { sourceType: 'series', sourceId: 's', items: twelve.slice(0, 11), currentIndex: 3 }
  await ctx.nativePlaybackReattached(nativeTwelve(7))
  assert.equal(ctx.$store.state.playbackQueue, null)
  const reordered = [twelve[1], twelve[0], ...twelve.slice(2)]
  ctx.savedQueue = { sourceType: 'series', sourceId: 's', items: reordered, currentIndex: 0 }
  await ctx.nativePlaybackReattached(nativeTwelve(7))
  assert.equal(ctx.$store.state.playbackQueue, null)
})

test('reattach tolerates missing native or saved queue data and never replaces a newer queue', async () => {
  const ctx = await container({})
  ctx.savedQueue = { sourceType: 'series', sourceId: 's', items: twelve, currentIndex: 0 }
  await ctx.nativePlaybackReattached(null)
  await ctx.nativePlaybackReattached({ queue: { items: [], currentIndex: -1 } })
  assert.equal(ctx.$store.state.playbackQueue, null)
  ctx.savedQueue = null
  await ctx.nativePlaybackReattached(nativeTwelve(2))
  assert.equal(ctx.$store.state.playbackQueue, null)
  ctx.savedQueue = { items: null }
  await ctx.nativePlaybackReattached(nativeTwelve(2))
  assert.equal(ctx.$store.state.playbackQueue, null)
  const newer = { sourceType: 'collection', sourceId: 'new', items: [twelve[0]], currentIndex: 0 }
  ctx.$store.state.playbackQueue = newer
  ctx.savedQueue = { sourceType: 'series', sourceId: 's', items: twelve, currentIndex: 0 }
  await ctx.nativePlaybackReattached(nativeTwelve(2))
  assert.equal(ctx.$store.state.playbackQueue, newer)
})

test('queue edits that race a native auto-advance resync instead of overwriting native', async () => {
  const writes = []
  const ctx = await container({
    getPlaylistQueue: async () => ({ items: nativeQueueItems(twelve), currentIndex: 4 }),
    setPlaylistQueue: async (queue) => writes.push(queue)
  })
  // Vue still thinks item 3 is current, but native already advanced to 4
  ctx.$store.state.playbackQueue = { sourceType: 'series', sourceId: 's', items: twelve, currentIndex: 3 }
  ctx.removeFromQueue(twelve[10])
  await settle()
  assert.equal(writes.length, 0)
  assert.equal(ctx.error, 'Queue changed, try again')
  assert.equal(ctx.$store.state.playbackQueue.currentIndex, 4)
  // Once in sync the edit goes through, keeping native's index
  ctx.removeFromQueue(twelve[10])
  await settle()
  assert.equal(writes.length, 1)
  assert.equal(writes[0].currentIndex, 4)
  assert.equal(writes[0].items.length, 11)
  assert.ok(!writes[0].items.some((item) => item.libraryItemId === 'b10'))
  // Already played items (index <= current) are never removed
  ctx.removeFromQueue(twelve[1])
  await settle()
  assert.equal(writes[1].items.length, 11)
})

test('reordering keeps the played prefix and current item fixed', async () => {
  const writes = []
  const ctx = await container({ getPlaylistQueue: async () => ({ items: nativeQueueItems(twelve), currentIndex: 2 }), setPlaylistQueue: async (queue) => writes.push(queue) })
  ctx.$store.state.playbackQueue = { sourceType: 'series', sourceId: 's', items: twelve, currentIndex: 2 }
  ctx.reorderQueue(twelve.slice(3).reverse())
  await settle()
  assert.deepEqual(
    writes[0].items.map((item) => item.libraryItemId),
    [
      'b0',
      'b1',
      'b2',
      ...twelve
        .slice(3)
        .reverse()
        .map((item) => item.libraryItemId)
    ]
  )
  assert.equal(writes[0].currentIndex, 2)
})

test('adding to the queue while nothing is queued synthesizes one from the playing session', async () => {
  const writes = []
  const ctx = await container({ getPlaylistQueue: async () => ({ items: [], currentIndex: -1 }), setPlaylistQueue: async (queue) => writes.push(queue) })
  ctx.currentPlaybackSession = { libraryItemId: 'p', episodeId: null, localLibraryItem: { id: 'local_p' }, displayTitle: 'Playing' }
  await ctx.addSingleItemToQueue(queueEntry('n', 'local_device_n'))
  assert.deepEqual(plain(writes[0]), {
    items: [
      { libraryItemId: 'p', episodeId: null, serverConnectionConfigId: 'server' },
      { libraryItemId: 'n', episodeId: null, serverConnectionConfigId: 'server' }
    ],
    currentIndex: 0
  })
  assert.equal(ctx.$store.state.playbackQueue.sourceType, 'adhoc')
})

// Up Next display copy persistence (plugins/localStore.js) with a mocked Capacitor Preferences.
async function localStoreWith(prefs) {
  const source = (await readFile(new URL('../plugins/localStore.js', import.meta.url), 'utf8')).replace(/^import .*$/gm, '').replace('export default', 'globalThis.plugin =')
  const sandbox = { Preferences: prefs, console: { ...console, error: () => {}, log: () => {} } }
  vm.runInNewContext(source, sandbox)
  let store
  sandbox.plugin({ app: {}, store: {} }, (name, value) => (store = value))
  return store
}

test('Up Next display copy round-trips, clears, and survives malformed or missing saved data', async () => {
  const data = {}
  const store = await localStoreWith({
    set: async ({ key, value }) => (data[key] = value),
    get: async ({ key }) => ({ value: data[key] ?? null }),
    remove: async ({ key }) => delete data[key]
  })
  assert.equal(await store.getPlaybackQueue(), null)
  const queue = { sourceType: 'series', sourceId: 's', items: twelve, currentIndex: 5 }
  await store.setPlaybackQueue(queue)
  assert.deepEqual(plain(await store.getPlaybackQueue()), plain(queue))
  await store.setPlaybackQueue(null)
  assert.equal('playbackQueue' in data, false)
  data.playbackQueue = '{not json'
  assert.equal(await store.getPlaybackQueue(), null)
  const bridgeDown = async () => {
    throw new Error('bridge')
  }
  const failing = await localStoreWith({ get: bridgeDown, set: bridgeDown, remove: bridgeDown })
  assert.equal(await failing.getPlaybackQueue(), null)
  await failing.setPlaybackQueue(queue)
})

// Vuex queue state (store/index.js): mutations persist the display copy; getters expose current/upcoming.
async function storeModule() {
  const source = (await readFile(new URL('../store/index.js', import.meta.url), 'utf8')).replace(/^import .*$/gm, '').replace(/export const (\w+) =/g, 'globalThis.$1 =')
  const sandbox = {}
  vm.runInNewContext(source, sandbox)
  return sandbox
}

test('Vuex queue mutations persist the display copy and getters expose current/upcoming items', async () => {
  const { state, mutations, getters } = await storeModule()
  const s = state()
  const saved = []
  const self = { $localStore: { setPlaybackQueue: (queue) => saved.push(queue) } }
  mutations.setPlaybackQueue.call(self, s, { sourceType: 'series', sourceId: 's', items: twelve, currentIndex: 10 })
  assert.equal(getters.getPlaybackQueueCurrentItem(s), twelve[10])
  assert.deepEqual(plain(getters.getPlaybackQueueUpcomingItems(s)), plain([twelve[11]]))
  mutations.clearPlaybackQueue.call(self, s)
  assert.equal(s.playbackQueue, null)
  assert.deepEqual(
    saved.map((queue) => queue && queue.currentIndex),
    [10, null]
  )
  assert.equal(getters.getPlaybackQueueCurrentItem(s), null)
  assert.deepEqual(plain(getters.getPlaybackQueueUpcomingItems(s)), [])
})

// --- Play Next / Add to Queue (single audiobook or episode) ---

const episodeEntry = (podcastId, episodeId, localEpisodeId = null) => ({
  libraryItemId: podcastId,
  episodeId,
  localLibraryItem: localEpisodeId ? { id: `local_${podcastId}` } : null,
  localEpisode: localEpisodeId ? { id: localEpisodeId } : null,
  displayTitle: `Episode ${episodeId}`
})
// A native queue that stores what the UI writes, as the real bridge does
function liveNative(items, currentIndex, { failWrites = 0 } = {}) {
  const state = { items: nativeQueueItems(items), currentIndex, writes: [], failWrites }
  state.bridge = {
    getPlaylistQueue: async () => ({ items: state.items.map((item) => ({ ...item })), currentIndex: state.currentIndex }),
    setPlaylistQueue: async (queue) => {
      if (state.failWrites > 0) {
        state.failWrites--
        throw new Error('bridge failed')
      }
      state.writes.push(plain(queue))
      state.items = queue.items
      state.currentIndex = queue.currentIndex
    }
  }
  return state
}
// A playing queue of audiobooks b0..b4 with b2 current; the UI and native agree
async function playingQueue(nativeOptions = {}) {
  const items = ['b0', 'b1', 'b2', 'b3', 'b4'].map((id) => queueEntry(id))
  const native = liveNative(items, 2, nativeOptions)
  const ctx = await container(native.bridge)
  ctx.$store.state.playbackQueue = { sourceType: 'series', sourceId: 's', items, currentIndex: 2 }
  ctx.currentPlaybackSession = { libraryItemId: 'b2', episodeId: null, localLibraryItem: null, displayTitle: 'b2' }
  return { ctx, native, items }
}
const ids = (list) => list.map((item) => (item.episodeId ? `${item.libraryItemId}/${item.episodeId}` : item.libraryItemId))

test('Play Next goes right after the current item and nothing else moves', async () => {
  const { ctx, native } = await playingQueue()
  assert.equal(await ctx.playNextSingleItem(episodeEntry('podA', 'e1')), true)
  assert.deepEqual(ids(native.writes[0].items), ['b0', 'b1', 'b2', 'podA/e1', 'b3', 'b4'])
  assert.equal(native.writes[0].currentIndex, 2, 'the current item and its index are untouched')
  assert.deepEqual(ids(ctx.$store.state.playbackQueue.items), ['b0', 'b1', 'b2', 'podA/e1', 'b3', 'b4'])
  assert.equal(ctx.success, 'MessageQueuePlayNext:Episode e1')
})

test('Add to Queue appends after the last item and keeps the order', async () => {
  const { ctx, native } = await playingQueue()
  assert.equal(await ctx.addSingleItemToQueue(queueEntry('book-x')), true)
  assert.deepEqual(ids(native.writes[0].items), ['b0', 'b1', 'b2', 'b3', 'b4', 'book-x'])
  assert.equal(native.writes[0].currentIndex, 2)
  assert.match(ctx.success, /^MessageQueueAddedToEnd:/)
})

test('episodes of different podcasts queue next to an audiobook, each by its own episode identity', async () => {
  const { ctx, native } = await playingQueue()
  await ctx.playNextSingleItem(episodeEntry('podA', 'e1'))
  await ctx.addSingleItemToQueue(episodeEntry('podB', 'e9'))
  await ctx.addSingleItemToQueue(episodeEntry('podA', 'e2'))
  assert.deepEqual(ids(native.items), ['b0', 'b1', 'b2', 'podA/e1', 'b3', 'b4', 'podB/e9', 'podA/e2'])
  // The same podcast with another episode is another item, not a duplicate
  assert.equal(ctx.info, undefined)
})

test('an item already waiting, or playing, is refused with a message and nothing is written', async () => {
  const { ctx, native } = await playingQueue()
  assert.equal(await ctx.addSingleItemToQueue(queueEntry('b4')), false, 'already upcoming')
  assert.match(ctx.info, /^MessageQueueAlreadyQueued:/)
  ctx.info = undefined
  assert.equal(await ctx.playNextSingleItem(queueEntry('b2')), false, 'the item that is playing')
  assert.match(ctx.info, /^MessageQueueAlreadyQueued:/)
  assert.equal(native.writes.length, 0)
})

test('something played earlier in the same queue can be queued again', async () => {
  const { ctx, native } = await playingQueue()
  assert.equal(await ctx.playNextSingleItem(queueEntry('b0')), true)
  assert.deepEqual(ids(native.writes[0].items), ['b0', 'b1', 'b2', 'b0', 'b3', 'b4'])
})

test('a downloaded episode and its streamed original are one queue item', async () => {
  const { ctx, native } = await playingQueue()
  assert.equal(await ctx.addSingleItemToQueue(episodeEntry('podA', 'e1', 'local_ep1')), true)
  assert.deepEqual(plain(native.writes[0].items.at(-1)), { libraryItemId: 'podA', episodeId: 'e1', serverConnectionConfigId: 'server' }, 'queued by its server ids; native plays the downloaded copy')
  assert.equal(await ctx.addSingleItemToQueue(episodeEntry('podA', 'e1')), false, 'the streamed twin is a duplicate')
  assert.equal(native.writes.length, 1)
})

test('two quick queue actions both survive: each builds on the queue the other left', async () => {
  const { ctx, native } = await playingQueue()
  const first = ctx.playNextSingleItem(episodeEntry('podA', 'e1'))
  const second = ctx.addSingleItemToQueue(episodeEntry('podB', 'e2'))
  const third = ctx.playNextSingleItem(episodeEntry('podC', 'e3'))
  await Promise.all([first, second, third])
  assert.deepEqual(ids(native.items), ['b0', 'b1', 'b2', 'podC/e3', 'podA/e1', 'b3', 'b4', 'podB/e2'])
  assert.equal(native.writes.length, 3)
  assert.deepEqual(ids(ctx.$store.state.playbackQueue.items), ids(native.items.map((item) => ({ ...item }))), 'the display matches native')
})

test('a queue action that races a native auto-advance is retried on the advanced queue', async () => {
  const { ctx, native } = await playingQueue()
  native.currentIndex = 3 // native advanced to b3 while the UI still shows b2
  ctx.currentPlaybackSession = { libraryItemId: 'b3', episodeId: null, localLibraryItem: null, displayTitle: 'b3' }
  assert.equal(await ctx.playNextSingleItem(episodeEntry('podA', 'e1')), true)
  assert.deepEqual(ids(native.writes[0].items), ['b0', 'b1', 'b2', 'b3', 'podA/e1', 'b4'])
  assert.equal(native.writes[0].currentIndex, 3, 'native keeps its own index')
  assert.equal(ctx.error, undefined)
})

test('edits made together with a native auto-advance never write a stale index, and a refused edit asks to retry', async () => {
  const { ctx, native } = await playingQueue()
  native.bridge.getPlaylistQueue = async () => ({ items: native.items, currentIndex: ++native.currentIndex })
  assert.equal(await ctx.removeFromQueue(queueEntry('b4')), false)
  assert.equal(ctx.error, 'Queue changed, try again')
  assert.equal(native.writes.length, 0)
})

test('a failed queue edit reports the failure and does not block the edits after it', async () => {
  const { ctx, native } = await playingQueue({ failWrites: 1 })
  const failed = ctx.addSingleItemToQueue(episodeEntry('podA', 'e1'))
  const next = ctx.addSingleItemToQueue(episodeEntry('podB', 'e2'))
  assert.equal(await failed, false)
  assert.equal(ctx.error, 'Failed to update queue')
  assert.equal(await next, true)
  assert.deepEqual(ids(native.items), ['b0', 'b1', 'b2', 'b3', 'b4', 'podB/e2'])
  assert.deepEqual(ids(ctx.$store.state.playbackQueue.items), ids(native.items), 'the failed edit left the display as it was')
})

test('a native call that never answers is abandoned, so later queue edits are not held up', async () => {
  await assert.rejects(withTimeout(new Promise(() => {}), 20, 'stuck'), /stuck/)
  const { ctx, native } = await playingQueue()
  ctx.queueBridgeTimeoutMs = 30
  let reads = 0
  const real = native.bridge.getPlaylistQueue
  native.bridge.getPlaylistQueue = () => (reads++ === 0 ? new Promise(() => {}) : real())
  const hung = ctx.addSingleItemToQueue(episodeEntry('podA', 'e1'))
  const next = ctx.addSingleItemToQueue(episodeEntry('podB', 'e2'))
  assert.equal(await hung, false)
  assert.equal(ctx.error, 'Failed to update queue')
  assert.equal(await next, true)
  assert.deepEqual(ids(native.items), ['b0', 'b1', 'b2', 'b3', 'b4', 'podB/e2'])
})

test('with nothing playing, Play Next and Add to Queue just play the item and write no queue', async () => {
  const writes = []
  const ctx = await container({ setPlaylistQueue: async (queue) => writes.push(queue) })
  assert.equal(await ctx.playNextSingleItem(episodeEntry('podA', 'e1', 'local_ep1')), false)
  assert.equal(await ctx.addSingleItemToQueue(queueEntry('book-x')), false)
  assert.equal(writes.length, 0)
  assert.equal(ctx.emitted.length, 2)
  assert.deepEqual(plain(ctx.emitted[0]), ['play-item', { libraryItemId: 'local_podA', episodeId: 'local_ep1', serverLibraryItemId: 'podA', serverEpisodeId: 'e1' }], 'a downloaded episode plays from the device')
  assert.equal(ctx.emitted[1][0], 'play-item')
})

test('with a queue the UI has no copy of, a queue action keeps what native holds', async () => {
  const native = liveNative(
    ['b0', 'b1', 'b2'].map((id) => queueEntry(id)),
    1
  )
  const ctx = await container(native.bridge)
  ctx.currentPlaybackSession = { libraryItemId: 'b1', episodeId: null, localLibraryItem: null, displayTitle: 'b1' }
  assert.equal(await ctx.playNextSingleItem(episodeEntry('podA', 'e1')), true)
  assert.deepEqual(ids(native.writes[0].items), ['b0', 'b1', 'podA/e1', 'b2'])
  assert.equal(native.writes[0].currentIndex, 1)
})

test('with no display copy, a downloaded book playing by its server ids keeps the rest of the native queue as it was', async () => {
  const native = liveNative([], 1)
  native.items = ['b0', 'b1', 'b2'].map((id, i) => ({ libraryItemId: id, episodeId: null, ino: `10${i}`, serverConnectionConfigId: 'other', expectedTracks: 3 }))
  const ctx = await container(native.bridge)
  ctx.currentPlaybackSession = { libraryItemId: 'b1', episodeId: null, localLibraryItem: { id: 'local_b1', libraryItemId: 'b1', serverConnectionConfigId: 'other' }, displayTitle: 'b1' }
  assert.equal(await ctx.playNextSingleItem(episodeEntry('podA', 'e1')), true)
  assert.deepEqual(ids(native.writes[0].items), ['b0', 'b1', 'podA/e1', 'b2'])
  assert.deepEqual(native.writes[0].items[1], { libraryItemId: 'b1', episodeId: null, ino: '101', serverConnectionConfigId: 'other', expectedTracks: 3 }, 'the playing entry too')
  assert.deepEqual(native.writes[0].items[3], { libraryItemId: 'b2', episodeId: null, ino: '102', serverConnectionConfigId: 'other', expectedTracks: 3 })
})

test('a copy known only by its device ids is the same queue item as its server entry', async () => {
  const { ctx, native } = await playingQueue()
  ctx.currentPlaybackSession = { libraryItemId: 'b2', episodeId: null, localLibraryItem: { id: 'local_b2' }, displayTitle: 'b2' }
  assert.equal(await ctx.addSingleItemToQueue({ libraryItemId: 'local_b2', episodeId: null, localLibraryItem: { id: 'local_b2' } }), false)
  assert.equal(native.writes.length, 0)
  // Played alone, it hands no device id on as a server id
  ctx.currentPlaybackSession = null
  await ctx.addSingleItemToQueue({ libraryItemId: 'local_b2', episodeId: null, localLibraryItem: { id: 'local_b2' } })
  assert.equal(ctx.emitted.at(-1)[1].serverLibraryItemId, null)
})

test('episodes that are not downloaded are separate items even when the podcast has a copy with other episodes', async () => {
  const { ctx, native } = await playingQueue()
  const streamed = (id) => ({ libraryItemId: 'podA', episodeId: id, localLibraryItem: { id: 'local_podA' }, localEpisode: null, displayTitle: id })
  assert.equal(await ctx.addSingleItemToQueue(streamed('e2')), true)
  assert.equal(await ctx.addSingleItemToQueue(streamed('e3')), true)
  assert.deepEqual(ids(native.items).slice(-2), ['podA/e2', 'podA/e3'])
  assert.deepEqual(plain(queueItemPayloadOf(streamed('e2'))), { libraryItemId: 'podA', episodeId: 'e2', serverLibraryItemId: 'podA', serverEpisodeId: 'e2' })
})

test('Play Next into a queue that waits for the server without a session keeps that queue', async () => {
  const { ctx, native } = await playingQueue()
  ctx.currentPlaybackSession = null
  ctx.playbackQueue = ctx.$store.state.playbackQueue
  ctx.$store.state.playerAwaitingServer = true
  assert.equal(await ctx.playNextSingleItem(episodeEntry('podA', 'e1')), true)
  assert.deepEqual(ids(native.items), ['b0', 'b1', 'b2', 'podA/e1', 'b3', 'b4'])
  assert.deepEqual(ctx.emitted, [], 'nothing is played instead')
})

test('Add to Playlist in the shared menu needs the server: offline it is disabled, labeled and does nothing', async () => {
  const source = (await readFile(new URL('../components/app/AudioPlayerContainer.vue', import.meta.url), 'utf8')).replace(/\r\n/g, '\n')
  const sandbox = { CellularPermissionHelpers: {} }
  vm.runInNewContext(source.match(/<script>([\s\S]*?)<\/script>/)[1].replace(/^import .*$/gm, '').replace('export default', 'globalThis.component ='), sandbox)
  for (const online of [true, false]) {
    const commits = []
    const view = { queueActionTarget: { entry: {}, playlistItem: { libraryItem: { id: 'b1' } } }, $strings: { LabelRequiresServer: 'Requires the server' }, $store: { getters: { getIsServerOnline: online }, commit: (...c) => commits.push(c) } }
    const item = sandbox.component.computed.queueActionItems.call(view).find((i) => i.value === 'playlist')
    assert.deepEqual([item.disabled, item.subtext], online ? [undefined, undefined] : [true, 'Requires the server'])
    await sandbox.component.methods.queueActionSelected.call(view, 'playlist')
    assert.equal(commits.length, online ? 2 : 0)
  }
})

test('the queue entry for an item or episode follows the same identity rules as its menu', () => {
  const server = { id: 'pod1', mediaType: 'podcast', media: { metadata: { title: 'Pod', authorName: 'Ann' } }, localLibraryItem: { id: 'local_pod1' } }
  const entryA = queueEntryForItem(server, { id: 'ep1', title: 'One', localEpisode: { id: 'local_ep1' } })
  assert.deepEqual(plain({ ...entryA, libraryItem: undefined }), { libraryItemId: 'pod1', episodeId: 'ep1', localLibraryItem: { id: 'local_pod1' }, localEpisode: { id: 'local_ep1' }, displayTitle: 'One', displayAuthor: 'Ann' })
  const streamed = queueEntryForItem({ id: 'b1', mediaType: 'book', media: { metadata: { title: 'Book' } } })
  assert.equal(streamed.libraryItemId, 'b1')
  assert.equal(streamed.episodeId, null)
  const downloaded = { id: 'local_b1', isLocal: true, libraryItemId: 'b1', serverAddress: 'https://s', mediaType: 'book', media: { metadata: { title: 'Book' } } }
  assert.equal(queueEntryForItem(downloaded, null, true).libraryItemId, 'b1', 'on its own server the server identity is kept')
  assert.equal(queueEntryForItem(downloaded, null, false).libraryItemId, 'local_b1', 'away from it only the device copy can be queued')
  assert.deepEqual(nativeQueueItems([queueEntryForItem(downloaded, null, false)]), [{ libraryItemId: 'local_b1', episodeId: null }])
})

test('an episode that is not downloaded is queued by its server id even when its podcast has downloads', () => {
  const podcast = { id: 'pod1', mediaType: 'podcast', localLibraryItem: { id: 'local_pod1' }, media: { metadata: { title: 'Pod' } } }
  const entry = queueEntryForItem(podcast, { id: 'ep3', title: 'Three', localEpisode: null })
  assert.deepEqual(nativeQueueItems([entry]), [{ libraryItemId: 'pod1', episodeId: 'ep3' }])
  assert.equal(entry.localLibraryItem, null)
})

test('every surface sends Play Next and Add to Queue through the shared events and has labeled controls', async () => {
  const read = async (path) => (await readFile(new URL(path, import.meta.url), 'utf8')).replace(/\r\n/g, '\n')
  const container = await read('../components/app/AudioPlayerContainer.vue')
  assert.match(container, /\$eventBus\.\$on\('add-to-queue', this\.addSingleItemToQueue\)/)
  assert.match(container, /\$eventBus\.\$on\('play-next', this\.playNextSingleItem\)/)
  assert.match(container, /\$eventBus\.\$on\('show-queue-actions', this\.showQueueActions\)/)
  assert.match(container, /\$eventBus\.\$off\('play-next', this\.playNextSingleItem\)/)
  assert.match(container, /<modals-dialog v-model="showQueueActionsModal"/)
  const strings = JSON.parse(await read('../strings/en-us.json'))
  for (const key of ['LabelPlayNext', 'LabelAddToQueue', 'LabelAddToPlaylist', 'LabelMore', 'MessageQueuePlayNext', 'MessageQueueAddedToEnd', 'MessageQueueAlreadyQueued']) assert.ok(strings[key], key)
  assert.equal(JSON.stringify(Object.keys(strings)), JSON.stringify(Object.keys(strings).slice().sort()), 'en-us stays alphabetized')
  // Rows, cards and search results open the shared menu with a labeled, keyboard-reachable button (no long press)
  // Accessibility of the new controls: a real button (keyboard and TalkBack reach it), a 48 px touch target, a name that says
  // which item it is for, a decorative icon, and a click that stops here so the card, row or link behind it never fires
  const controls = ['../components/tables/podcast/EpisodeRow.vue', '../components/tables/podcast/LatestEpisodeRow.vue', '../components/tables/collection/BookTableRow.vue', '../components/cards/ItemSearchCard.vue', '../components/cards/EpisodeSearchCard.vue', '../components/cards/LazyBookCard.vue']
  for (const path of controls) {
    const source = await read(path)
    const found = source.match(/<button[^>]*@click\.stop(?:\.prevent)?="(?:showMore|showQueueMenu)"[^>]*>[\s\S]*?<\/button>/)
    assert.ok(found, `${path} has the menu button`)
    const button = found[0]
    const open = button.slice(0, button.indexOf('>', button.indexOf('@click')) + 1)
    assert.ok((/\bw-12\b/.test(open) && /\bh-12\b/.test(open)) || (/width: '48px'/.test(open) && /height: '48px'/.test(open)), `${path}: 48 px touch target`)
    assert.match(open, /:aria-label="(?:\$getString\('LabelMoreOptionsFor'|moreLabel|queueButtonLabel)/, `${path}: names its item`)
    if (!/\$getString/.test(open)) assert.match(source, /(?:moreLabel|queueButtonLabel)\(\) \{\s*return this\.\$getString\('LabelMoreOptionsFor'/, `${path}: label computed`)
    assert.match(button, /aria-hidden="true"/, `${path}: decorative icon`)
    assert.match(button, /more_vert/, path)
  }
  assert.match(await read('../components/cards/LazyBookCard.vue'), /group-focus-visible:ring-2/, 'the card control shows keyboard focus on its visible circle')
  for (const path of ['../components/tables/podcast/EpisodeRow.vue', '../components/tables/podcast/LatestEpisodeRow.vue']) assert.doesNotMatch(await read(path), /addToPlaylist/, `${path} has one menu, not a second playlist button`)
  assert.match(await read('../components/tables/podcast/EpisodesTable.vue'), /@showMore="showEpisodeMenu"/)
  assert.match(await read('../pages/bookshelf/latest.vue'), /@showMore="showEpisodeMenu"/)
  // The item and episode menus, and the playlist rows through the item menu, offer both actions
  const itemMenu = await read('../components/modals/ItemMoreMenuModal.vue')
  assert.match(itemMenu, /value: 'playNext'/)
  assert.match(itemMenu, /return queueEntryForItem\(this\.libraryItem, this\.episode, this\.isConnectedToServer\)/)
  assert.match(itemMenu, /\$emit\('play-next', this\.queueEntry\)/)
  assert.match(itemMenu, /\$emit\('add-to-queue', this\.queueEntry\)/)
  const episodePage = await read('../pages/item/_id/_episode/index.vue')
  assert.match(episodePage, /\$emit\('play-next', this\.queueEntry\)/)
  assert.match(episodePage, /\$emit\('add-to-queue', this\.queueEntry\)/)
  // A podcast series is not an episode: the series cards and the series-level menu never queue
  assert.doesNotMatch(await read('../components/cards/LazySeriesCard.vue'), /show-queue-actions/)
})

test('autoplay entries stay behind what the user queues, and only waiting ones are moved or dropped', () => {
  const entry = (episodeId, extra = {}) => ({ libraryItemId: 'p', episodeId, ...extra })
  const list = (items) => items.map((item) => item.episodeId).join(' ')
  const items = [entry('A'), entry('M'), entry('B', { auto: true }), entry('C', { auto: true, keepFinished: true })]

  assert.equal(list(insertQueueItem(items, 0, entry('X'), 'end')), 'A M X B C')
  assert.equal(list(insertQueueItem([items[0], items[2]], 0, entry('X'), 'end')), 'A X B')
  assert.equal(list(insertQueueItem(items, 0, entry('X'), 'next')), 'A X M B C')
  assert.equal(list(insertQueueItem([entry('A'), entry('M')], 0, entry('X'), 'end')), 'A M X')

  assert.equal(list(insertQueueItem(items, 0, [entry('X'), entry('Y')], 'end')), 'A M X Y B C')
  assert.equal(list(takeAuto(items, 0, [entry('B'), entry('C')])), 'A M')
  assert.equal(list(takeAuto(items, 0, entry('B'))), 'A M C')
  assert.equal(list(takeAuto(items, 2, entry('B'))), 'A M B C', 'the playing entry stays')
  assert.equal(list(takeAuto(items, 0, entry('M'))), 'A M B C', 'the user’s entry stays')

  assert.equal(list(prune(items, 0, { isFinished: () => true })), 'A M C')
  assert.equal(list(prune(items, 0, { isFinished: () => false, dropAll: true })), 'A M')
  assert.equal(prune(items, 0, { isFinished: () => false }), null)
})
