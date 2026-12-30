import { episodeMatchesFilter, podcastSortOverrideKey, resolvePodcastEpisodeSort, sortPodcastEpisodes } from './podcastEpisodes'

// Every episode in list order with its identities, the progress the screen shows and whether it was heard anywhere
function listEpisodes({ libraryItem, localLibraryItem, isLocal, settings, getServerProgress, getLocalProgress }) {
  const { orderBy, desc } = resolvePodcastEpisodeSort(settings, podcastSortOverrideKey(libraryItem, isLocal), libraryItem?.media?.metadata?.type)
  const local = isLocal ? libraryItem : localLibraryItem
  const serverLibraryItemId = (isLocal ? libraryItem?.libraryItemId : libraryItem?.id) || null
  const localEpisodes = local?.media?.episodes || []
  // Same rule as the episode table's "downloaded" filter
  const downloaded = new Set(localEpisodes.map((episode) => episode.serverEpisodeId).filter(Boolean))
  return sortPodcastEpisodes(libraryItem?.media?.episodes || [], orderBy, desc).map((episode) => {
    const localEpisode = isLocal ? episode : (!local?.isInvalid && localEpisodes.find((le) => le.serverEpisodeId === episode.id)) || null
    const serverEpisodeId = (isLocal ? episode.serverEpisodeId : episode.id) || null
    const serverProgress = serverLibraryItemId && serverEpisodeId ? getServerProgress(serverLibraryItemId, serverEpisodeId) : null
    const localProgress = localEpisode ? getLocalProgress(local.id, localEpisode.id) : null
    return {
      episode,
      localEpisode,
      serverLibraryItemId,
      serverEpisodeId,
      progress: isLocal ? localProgress : serverProgress,
      isDownloaded: isLocal || downloaded.has(episode.id),
      isFinished: !!(localProgress?.isFinished || serverProgress?.isFinished)
    }
  })
}

const isVisible = (row, filter) => !filter || episodeMatchesFilter(filter, row)

// A slim queue entry: only what native playback, the Up Next row and its cover need
function queueItem(libraryItem, local, row, useLocal, filter) {
  const paired = useLocal && row.localEpisode
  const onServer = row.serverLibraryItemId && row.serverEpisodeId
  if (!onServer && !paired) return null
  const metadata = libraryItem.media?.metadata || {}
  return {
    libraryItemId: onServer ? row.serverLibraryItemId : local.id,
    episodeId: onServer ? row.serverEpisodeId : row.localEpisode.id,
    localLibraryItem: paired ? { id: local.id, libraryItemId: local.libraryItemId || null, ino: local.ino || null, serverConnectionConfigId: local.serverConnectionConfigId || null, isLocal: true, coverContentUrl: local.coverContentUrl || null, media: { metadata: { title: local.media?.metadata?.title } } } : null,
    localEpisode: paired ? { id: row.localEpisode.id } : null,
    // A cast entry plays from the server, but what was heard of the download still counts
    ...(!paired && row.localEpisode ? { localProgressKey: { libraryItemId: local.id, episodeId: row.localEpisode.id } } : {}),
    libraryItem: onServer ? { id: row.serverLibraryItemId, mediaType: 'podcast', updatedAt: libraryItem.updatedAt, media: { coverPath: libraryItem.media?.coverPath, metadata: { title: metadata.title, author: metadata.author } } } : null,
    displayTitle: row.episode.title,
    displayAuthor: metadata.author,
    ...(filter === 'complete' ? { keepFinished: true } : {})
  }
}

// The selected episode followed by the ones that play after it; empty when its place in the list is unknown
export function podcastQueueItems({ filter = null, selectedEpisodeId, useLocal = true, limit = 100, ...podcast }) {
  const rows = listEpisodes(podcast)
  const start = selectedEpisodeId ? rows.findIndex((row) => [row.episode.id, row.serverEpisodeId, row.localEpisode?.id].includes(selectedEpisodeId)) : -1
  if (start < 0) return []

  const local = podcast.isLocal ? podcast.libraryItem : podcast.localLibraryItem
  const toItem = (row) => queueItem(podcast.libraryItem, local, row, useLocal, filter)
  const selected = toItem(rows[start])
  if (!selected) return []

  const next = rows
    .slice(start + 1)
    .filter((row) => isVisible(row, filter) && (filter === 'complete' || !row.isFinished))
    .map(toItem)
    .filter(Boolean)
    .slice(0, limit)
  return [selected, ...next.map((item) => ({ ...item, auto: true }))]
}

// What the podcast's Play button plays, and whether playback continues from it
export function pickPodcastEpisode({ filter = null, ...podcast }) {
  const rows = listEpisodes(podcast)
  if (!rows.length) return null
  const visible = rows.filter((row) => isVisible(row, filter))
  const unfinished = visible.find((row) => !row.isFinished)
  if (unfinished) return { episodeId: unfinished.episode.id, withQueue: true }
  if (visible.length) return { episodeId: visible[0].episode.id, withQueue: filter === 'complete' }
  // Nothing on screen: the button still plays, but never queues episodes the list does not show
  return { episodeId: (rows.find((row) => !row.isFinished) || rows[0]).episode.id, withQueue: false }
}
