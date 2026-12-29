import test from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'

// Both modules as one data URL: the builder's only import is the shared episode helpers
const read = async (path) => readFile(new URL(path, import.meta.url), 'utf8')
const load = async (source) => import(`data:text/javascript;base64,${Buffer.from(source).toString('base64')}`)
const helpers = await read('../utils/podcastEpisodes.js')
const builder = (await read('../utils/podcastQueue.js')).replace(/^import .*$/m, '')
const { episodeMatchesFilter, podcastQueueItems, pickPodcastEpisode } = await load(`${helpers}\n${builder}`)
const { nativeQueueItems } = await load(await read('../utils/playbackQueue.js'))

// e1 is the oldest, eN the newest
const episodes = (count) => Array.from({ length: count }, (_, i) => ({ id: `e${i + 1}`, title: `Episode ${i + 1}`, publishedAt: 1000 + i, description: 'd'.repeat(50000) }))
const podcast = (count = 5, metadata = {}) => ({ id: 'p', updatedAt: 1, media: { coverPath: '/cover.jpg', metadata: { title: 'Pod', author: 'Host', ...metadata }, episodes: episodes(count) } })
// Device copy holding the given server episodes
const localCopy = (...ids) => ({ id: 'local_p', libraryItemId: 'p', isLocal: true, coverContentUrl: 'content://cover', media: { metadata: { title: 'Pod' }, episodes: ids.map((id) => ({ ...episodes(200).find((e) => e.id === id), id: `local_${id}`, serverEpisodeId: id })) } })
const ids = (items) => items.map((item) => item.episodeId)

function params({ server = [], local = [], ...rest } = {}) {
  return {
    libraryItem: podcast(),
    localLibraryItem: null,
    isLocal: false,
    settings: {},
    getServerProgress: (libraryItemId, episodeId) => server.find((p) => p.episodeId === episodeId) || null,
    getLocalProgress: (libraryItemId, episodeId) => local.find((p) => p.episodeId === episodeId) || null,
    ...rest
  }
}
const done = (episodeId) => ({ episodeId, isFinished: true })
const started = (episodeId) => ({ episodeId, isFinished: false })

test('the filter answers as the episode table always did, progress or not', () => {
  const cases = [null, { isFinished: false }, { isFinished: true }]
  const answers = (key) => cases.map((progress) => episodeMatchesFilter(key, { progress, isDownloaded: false }))
  assert.deepEqual(answers('all'), [true, true, true])
  assert.deepEqual(answers('incomplete'), [true, true, false])
  assert.deepEqual(answers('complete'), [false, false, true])
  assert.deepEqual(answers('inProgress'), [false, true, false])
  assert.deepEqual(answers('downloaded'), [false, false, false])
  assert.equal(episodeMatchesFilter('downloaded', { progress: null, isDownloaded: true }), true)
})

test('the queue follows the list order: global sort, the per-podcast override, both directions and serial podcasts', () => {
  const from = (extra) => ids(podcastQueueItems(params({ selectedEpisodeId: 'e3', ...extra })))
  assert.deepEqual(from(), ['e3', 'e2', 'e1'], 'newest first by default: the next one is older')
  assert.deepEqual(from({ settings: { podcastEpisodesOrderDesc: false } }), ['e3', 'e4', 'e5'])
  assert.deepEqual(from({ settings: { podcastEpisodesOrderDesc: true, podcastEpisodesOrderOverrides: { p: { orderBy: 'publishedAt', desc: false } } } }), ['e3', 'e4', 'e5'])
  assert.deepEqual(from({ libraryItem: podcast(5, { type: 'serial' }) }), ['e3', 'e4', 'e5'])
})

test('finished episodes are skipped by local or server progress, but the selected one plays', () => {
  const local = localCopy('e2')
  const items = podcastQueueItems(params({ selectedEpisodeId: 'e4', localLibraryItem: local, server: [done('e4'), done('e3')], local: [done('local_e2')] }))
  assert.deepEqual(ids(items), ['e4', 'e1'])
})

test('the complete filter plays finished episodes and marks them to be kept', () => {
  const items = podcastQueueItems(params({ selectedEpisodeId: 'e5', filter: 'complete', server: [done('e5'), done('e3'), done('e1')] }))
  assert.deepEqual(ids(items), ['e5', 'e3', 'e1'])
  assert.ok(items.every((item) => item.keepFinished))
})

test('the downloaded filter queues downloads only; a selected episode outside the filter keeps its place', () => {
  const localLibraryItem = localCopy('e2', 'e5')
  assert.deepEqual(ids(podcastQueueItems(params({ selectedEpisodeId: 'e5', filter: 'downloaded', localLibraryItem }))), ['e5', 'e2'])
  assert.deepEqual(ids(podcastQueueItems(params({ selectedEpisodeId: 'e4', filter: 'downloaded', localLibraryItem }))), ['e4', 'e2'])
})

test('at most 100 episodes follow the selected one; an unknown episode gives nothing', () => {
  assert.equal(podcastQueueItems(params({ libraryItem: podcast(150), selectedEpisodeId: 'e150' })).length, 101)
  assert.deepEqual(podcastQueueItems(params({ selectedEpisodeId: 'gone' })), [])
  assert.deepEqual(podcastQueueItems(params()), [])
})

test('entries are slim, pair a download only when that episode is downloaded, and drop the pair for cast', () => {
  const extra = { selectedEpisodeId: 'local_e3', localLibraryItem: localCopy('e3', 'e2') }
  const items = podcastQueueItems(params(extra))
  assert.deepEqual(nativeQueueItems(items), [
    { libraryItemId: 'p', episodeId: 'e3' },
    { libraryItemId: 'p', episodeId: 'e2' },
    { libraryItemId: 'p', episodeId: 'e1' }
  ])
  assert.deepEqual(items.map((item) => item.localLibraryItem?.id || null), ['local_p', 'local_p', null], 'native plays the copies it finds')
  assert.deepEqual(
    items.map((item) => !!item.auto),
    [false, true, true]
  )
  assert.ok(items.every((item) => JSON.stringify(item).length < 1500))
  assert.deepEqual(nativeQueueItems(podcastQueueItems(params({ ...extra, useLocal: false }))), [
    { libraryItemId: 'p', episodeId: 'e3' },
    { libraryItemId: 'p', episodeId: 'e2' },
    { libraryItemId: 'p', episodeId: 'e1' }
  ])
})

test('a downloaded podcast listed on its own queues local episodes and skips server-finished ones', () => {
  const libraryItem = localCopy('e1', 'e2', 'e3')
  const items = podcastQueueItems(params({ libraryItem, isLocal: true, selectedEpisodeId: 'e3', server: [done('e2')] }))
  assert.deepEqual(nativeQueueItems(items), [
    { libraryItemId: 'p', episodeId: 'e3' },
    { libraryItemId: 'p', episodeId: 'e1' }
  ])
  assert.deepEqual(podcastQueueItems(params({ libraryItem, isLocal: true, selectedEpisodeId: 'e3', useLocal: false }))[0].localLibraryItem, null)
})

test('the Play button: first visible unfinished, complete replay, single episode otherwise', () => {
  const pick = (extra) => pickPodcastEpisode(params(extra))
  assert.deepEqual(pick({ filter: 'incomplete', server: [done('e5')] }), { episodeId: 'e4', withQueue: true })
  assert.deepEqual(pick({ filter: 'complete', server: [done('e3'), done('e1')] }), { episodeId: 'e3', withQueue: true })
  assert.deepEqual(pick({ filter: 'downloaded', localLibraryItem: localCopy('e2'), server: [done('e2')] }), { episodeId: 'e2', withQueue: false })
  assert.deepEqual(pick({ filter: 'inProgress', server: [done('e5')] }), { episodeId: 'e4', withQueue: false })
  assert.deepEqual(pick({ filter: 'inProgress', server: [started('e2')] }), { episodeId: 'e2', withQueue: true })
  assert.deepEqual(pick({ filter: 'incomplete', server: episodes(5).map((e) => done(e.id)) }), { episodeId: 'e5', withQueue: false })
  assert.equal(pick({ libraryItem: podcast(0) }), null)
})

test('every episode of a downloaded podcast counts as downloaded', () => {
  const list = { libraryItem: localCopy('e1', 'e2', 'e3'), isLocal: true, filter: 'downloaded' }
  assert.deepEqual(ids(podcastQueueItems(params({ ...list, selectedEpisodeId: 'local_e3' }))), ['e3', 'e2', 'e1'])
  assert.deepEqual(pickPodcastEpisode(params(list)), { episodeId: 'local_e3', withQueue: true })
})
