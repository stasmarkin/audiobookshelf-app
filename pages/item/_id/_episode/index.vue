<template>
  <div class="w-full h-full px-3 py-4 overflow-y-auto overflow-x-hidden relative bg-bg">
    <div class="flex mb-2">
      <div class="w-10 min-w-10">
        <covers-preview-cover :src="coverUrl" :width="40" :book-cover-aspect-ratio="bookCoverAspectRatio" :show-resolution="false" class="md:hidden" />
      </div>
      <div class="flex-grow px-2">
        <div class="-mt-0.5 mb-0.5">
          <nuxt-link :to="`/item/${libraryItemId}`" class="text-sm text-fg underline">{{ podcast.metadata.title }}</nuxt-link>
        </div>
        <p v-if="publishedAt" class="text-xs text-fg-muted">{{ $dateDistanceFromNow(publishedAt) }}</p>
      </div>
    </div>

    <p class="text-lg font-semibold">{{ title }}</p>

    <div v-if="episodeNumber || season || episodeType" class="flex py-2 items-center -mx-0.5">
      <div v-if="episodeNumber" class="px-2 pt-px pb-0.5 mx-0.5 bg-primary bg-opacity-60 rounded-full text-xs font-light text-fg">{{ $strings.LabelEpisode }} #{{ episodeNumber }}</div>
      <div v-if="season" class="px-2 pt-px pb-0.5 mx-0.5 bg-primary bg-opacity-60 rounded-full text-xs font-light text-fg">{{ $strings.LabelSeason }} #{{ season }}</div>
      <div v-if="episodeType" class="px-2 pt-px pb-0.5 mx-0.5 bg-primary bg-opacity-60 rounded-full text-xs font-light text-fg capitalize">{{ episodeType }}</div>
    </div>

    <!-- user progress card -->
    <div v-if="progressPercent > 0" class="px-4 py-2 bg-primary text-sm font-semibold rounded-md text-fg mt-4 relative" :class="resettingProgress ? 'opacity-25' : ''">
      <p class="leading-6">{{ $strings.LabelYourProgress }}: {{ Math.round(progressPercent * 100) }}%</p>
      <p v-if="progressPercent < 1" class="text-fg-muted text-xs">{{ $getString('LabelTimeRemaining', [$elapsedPretty($listeningSeconds(userTimeRemaining))]) }}</p>
      <p v-else class="text-fg-muted text-xs">{{ $strings.LabelFinished }} {{ $formatDate(userProgressFinishedAt) }}</p>
    </div>

    <!-- action buttons -->
    <div class="flex mt-4 -mx-1">
      <ui-btn color="success" class="flex items-center justify-center flex-grow mx-1" :loading="playerIsStartingForThisMedia" :disabled="notAvailableOffline && !playerIsPlaying" :padding-x="4" @click="playClick">
        <span class="material-symbols text-2xl fill">{{ playerIsPlaying ? 'pause' : 'play_arrow' }}</span>
        <span class="px-1 text-sm">{{ playerIsPlaying ? $strings.ButtonPause : localEpisodeId ? $strings.ButtonPlay : $strings.ButtonStream }}</span>
      </ui-btn>
      <ui-btn v-if="showDownload" :color="downloadItem ? 'warning' : 'primary'" class="flex items-center justify-center mx-1" :disabled="!isServerOnline" :padding-x="2" @click="downloadClick">
        <span class="material-symbols text-2xl" :class="downloadItem || startingDownload ? 'animate-pulse' : ''">{{ downloadItem || startingDownload ? 'downloading' : 'download' }}</span>
      </ui-btn>
      <ui-btn color="primary" class="flex items-center justify-center mx-1" :padding-x="2" @click="showMoreMenu = true">
        <span class="material-symbols text-2xl">more_vert</span>
      </ui-btn>
    </div>
    <p v-if="notAvailableOffline" class="not-offline-label text-xs text-fg-muted text-center mt-1">{{ notAvailableOfflineLabel() }}</p>
    <p v-if="showDownload && isServerAway" class="requires-server-label text-xs text-fg-muted text-center mt-1">{{ requiresServerLabel() }}</p>

    <p class="text-sm text-fg mt-1.5 mb-0.5 default-style description-container" v-html="transformedDescription"></p>

    <!-- loading overlay -->
    <div v-if="processing" class="absolute top-0 left-0 w-full h-full bg-black bg-opacity-30 flex items-center justify-center">
      <widgets-loading-spinner size="la-lg" />
    </div>

    <modals-dialog v-model="showMoreMenu" :items="moreMenuItems" @action="moreMenuAction" />
  </div>
</template>

<script>
import { deleteFailureMessage } from '@/utils/deleteResult'
import { Capacitor } from '@capacitor/core'
import { Dialog } from '@capacitor/dialog'
import { AbsAudioPlayer, AbsFileSystem, AbsDownloader } from '@/plugins/capacitor'
import { endPlaybackOf } from '@/utils/finishPlaying'
import cellularPermissionHelpers from '@/mixins/cellularPermissionHelpers'
import requiresServer from '@/mixins/requiresServer'
import { progressTarget, isCopyOfActiveServer } from '@/utils/progressTarget'
import { appStorageFolderFor, safFoldersFor } from '@/utils/appStorage'
import { queueEntryForItem } from '@/utils/playbackQueue'
import { findLocalCopy } from '@/utils/localCopy'
import { createDebouncer } from '@/utils/catalogRefresh'

/** The podcast from the replica; an episode it does not have yet (newer than the last reconcile) asks the server. */
async function readPodcastWithEpisode(app, store, libraryItemId, episodeId) {
  const read = (args) =>
    app.$absData.getLibraryItem({ id: libraryItemId, ...args }).catch((error) => {
      console.error('[episode] Could not read the podcast', error)
      return null
    })
  const episodeOf = (item) => (item?.media?.episodes || []).find((ep) => ep.id === episodeId) || null
  let libraryItem = (await read({}))?.libraryItem || null
  if (!episodeOf(libraryItem) && store.getters.getIsServerOnline) {
    // force: the podcast's copy is usually expanded already, which a plain refresh would leave as it is
    libraryItem = (await read({ refresh: true, force: true }))?.libraryItem || null
  }
  return { libraryItem, episode: episodeOf(libraryItem) }
}

export default {
  async asyncData({ store, params, redirect, app }) {
    const libraryItemId = params.id
    const episodeId = params.episode

    let libraryItem = null
    let episode = null

    if (libraryItemId.startsWith('local')) {
      libraryItem = await app.$db.getLocalLibraryItem(libraryItemId)
      episode = libraryItem?.media?.episodes?.find((ep) => ep.id === episodeId) || null
      if (!libraryItem) return redirect('/')
      if (!episode) return redirect(`/item/${libraryItemId}`)
    } else if (store.getters.getHasActiveServer) {
      const found = await readPodcastWithEpisode(app, store, libraryItemId, episodeId)
      libraryItem = found.libraryItem
      episode = found.episode
      if (!episode) return redirect(`/item/${libraryItemId}?error=episode`)
      const localItems = await app.$db.getLocalLibraryItems().catch(() => [])
      libraryItem.localLibraryItem = findLocalCopy(localItems, libraryItem, store.state.activeServerConfigId)
      const localEpisode = libraryItem.localLibraryItem?.media?.episodes?.find((ep) => ep.serverEpisodeId === episodeId)
      if (localEpisode) episode.localEpisode = localEpisode
    } else {
      return redirect('/')
    }

    return {
      libraryItem,
      episode
    }
  },
  data() {
    return {
      showMoreMenu: false,
      processing: false,
      resettingProgress: false,
      startingDownload: false,
      itemMovedListener: null,
      stopDataChanged: null,
      refreshDebouncer: null
    }
  },
  mixins: [cellularPermissionHelpers, requiresServer],
  computed: {
    transformedDescription() {
      return this.parseDescription(this.description)
    },
    bookCoverAspectRatio() {
      return this.$store.getters['libraries/getBookCoverAspectRatio']
    },
    isAdminOrUp() {
      return this.$store.getters['user/getIsAdminOrUp']
    },
    isIos() {
      return this.$platform === 'ios'
    },
    mediaType() {
      return 'podcast'
    },
    userCanDownload() {
      return this.$store.getters['user/getUserCanDownload']
    },
    isLocal() {
      return this.libraryItem.isLocal
    },
    localLibraryItem() {
      if (this.isLocal) return this.libraryItem
      return this.libraryItem.localLibraryItem
    },
    libraryItemId() {
      return this.libraryItem.id
    },
    // The episode as the queue stores it (utils/playbackQueue.js)
    queueEntry() {
      return queueEntryForItem(this.libraryItem, this.episode, this.isConnectedToServer)
    },
    isConnectedToServer() {
      if (!this.isLocal) return true
      return isCopyOfActiveServer(this.libraryItem, this.$store.state.activeServerConfigId)
    },
    serverLibraryItemId() {
      if (!this.isLocal) return this.libraryItemId
      // Check if local library item is connected to the current server
      if (!this.libraryItem.libraryItemId) return null
      if (this.isConnectedToServer) {
        return this.libraryItem.libraryItemId
      }
      return null
    },
    localLibraryItemId() {
      return this.localLibraryItem?.id || null
    },
    localEpisode() {
      if (this.isLocal) return this.episode
      return this.episode.localEpisode
    },
    localEpisodeId() {
      if (this.localEpisode) return this.localEpisode.id
      return null
    },
    serverEpisodeId() {
      if (!this.isLocal) return this.episode.id
      if (this.isConnectedToServer) {
        return this.episode.serverEpisodeId
      }
      return null
    },
    podcast() {
      return this.libraryItem.media
    },
    audioFile() {
      return this.episode.audioFile
    },
    title() {
      return this.episode.title || ''
    },
    description() {
      return this.episode.description || ''
    },
    episodeNumber() {
      return this.episode.episode
    },
    season() {
      return this.episode.season
    },
    episodeType() {
      if (this.episode.episodeType === 'full') return null // only show Trailer/Bonus
      return this.episode.episodeType
    },
    duration() {
      return this.$secondsToTimestamp(Math.round(this.$listeningSeconds(this.episode.duration)))
    },
    coverUrl() {
      if (this.isLocal) {
        if (!this.libraryItem.coverContentUrl) return '/book_placeholder.jpg'
        return Capacitor.convertFileSrc(this.libraryItem.coverContentUrl)
      }
      return this.$store.getters['globals/getLibraryItemCoverSrcById'](this.libraryItemId)
    },
    isPlaying() {
      return this.$store.getters['getIsMediaStreaming'](this.libraryItemId, this.episode.id)
    },
    playerIsPlaying() {
      return this.$store.state.playerIsPlaying && this.isPlaying
    },
    playerIsStartingPlayback() {
      // Play has been pressed and waiting for native play response
      return this.$store.state.playerIsStartingPlayback
    },
    playerIsStartingForThisMedia() {
      const mediaId = this.$store.state.playerStartingPlaybackMediaId
      if (!mediaId) return false

      return mediaId === this.localEpisodeId || mediaId === this.serverEpisodeId
    },
    userItemProgress() {
      if (this.isLocal) return this.localItemProgress
      return this.serverItemProgress
    },
    localItemProgress() {
      if (!this.localLibraryItemId || !this.localEpisodeId) return null
      return this.$store.getters['globals/getLocalMediaProgressById'](this.localLibraryItemId, this.localEpisodeId)
    },
    serverItemProgress() {
      if (!this.serverLibraryItemId || !this.serverEpisodeId) return null
      return this.$store.getters['user/getUserMediaProgress'](this.serverLibraryItemId, this.serverEpisodeId)
    },
    progressPercent() {
      return this.userItemProgress?.progress || 0
    },
    userIsFinished() {
      return !!this.userItemProgress?.isFinished
    },
    userProgressFinishedAt() {
      return this.userItemProgress?.finishedAt || 0
    },
    userTimeRemaining() {
      if (!this.userItemProgress) return 0
      const duration = this.userItemProgress.duration || this.episode.duration
      return duration - this.userItemProgress.currentTime
    },
    timeRemaining() {
      if (this.playerIsPlaying) return 'Playing'
      if (!this.progressPercent) return this.$elapsedPretty(this.$listeningSeconds(this.episode.duration))
      if (this.userIsFinished) return 'Finished'
      const remaining = Math.floor(this.userItemProgress.duration - this.userItemProgress.currentTime)
      return `${this.$elapsedPretty(this.$listeningSeconds(remaining))} left`
    },
    publishedAt() {
      return this.episode.publishedAt
    },
    downloadItem() {
      return this.$store.getters['globals/getDownloadItem'](this.libraryItemId, this.episode.id)
    },
    showDownload() {
      return this.userCanDownload && !this.localEpisode
    },
    notAvailableOffline() {
      return this.isNotAvailableOffline(this.libraryItem, this.localLibraryItem, this.episode.id)
    },
    moreMenuItems() {
      const items = []

      if (this.queueEntry.libraryItemId && this.queueEntry.episodeId) {
        items.push({ text: this.$strings.LabelPlayNext, value: 'playNext', icon: 'playlist_play' })
        items.push({ text: this.$strings.LabelAddToQueue, value: 'queueAdd', icon: 'queue_music' })
      }

      if (!this.userIsFinished) {
        items.push({
          text: this.$strings.MessageMarkAsFinished,
          value: 'markFinished',
          icon: 'beenhere'
        })
      }

      if (this.progressPercent > 0) {
        items.push({
          text: this.$strings.MessageDiscardProgress,
          value: 'discardProgress',
          icon: 'backspace'
        })
      }

      if (!this.isLocal) {
        // Adding writes to the server: offline the item stays visible, disabled and labeled
        items.push({
          text: this.$strings.LabelAddToPlaylist,
          value: 'playlist',
          icon: 'playlist_add',
          ...this.serverOnlyItem
        })
      }

      if (this.localEpisodeId) {
        items.push({
          text: this.$strings.ButtonDeleteLocalEpisode,
          value: 'deleteLocal',
          icon: 'delete'
        })
      }

      if (this.isAdminOrUp && this.serverEpisodeId) {
        items.push({
          text: this.$strings.ButtonRemoveFromServer,
          value: 'remove_from_server',
          icon: 'delete_forever',
          ...this.serverOnlyItem
        })
      }

      return items
    }
  },
  methods: {
    parseDescription(description) {
      const timeMarkerLinkRegex = /<a href="#([^"]*?\b\d{1,2}:\d{1,2}(?::\d{1,2})?)">(.*?)<\/a>/g
      const timeMarkerRegex = /\b\d{1,2}:\d{1,2}(?::\d{1,2})?\b/g

      function convertToSeconds(time) {
        const timeParts = time.split(':').map(Number)
        return timeParts.reduce((acc, part, index) => acc * 60 + part, 0)
      }

      return description
        .replace(timeMarkerLinkRegex, (match, href, displayTime) => {
          const time = displayTime.match(timeMarkerRegex)[0]
          const seekTimeInSeconds = convertToSeconds(time)
          return `<span class="time-marker cursor-pointer text-blue-400 hover:text-blue-300" data-time="${seekTimeInSeconds}">${displayTime}</span>`
        })
        .replace(timeMarkerRegex, (match) => {
          const seekTimeInSeconds = convertToSeconds(match)
          return `<span class="time-marker cursor-pointer text-blue-400 hover:text-blue-300" data-time="${seekTimeInSeconds}">${match}</span>`
        })
    },
    async deleteLocalEpisode() {
      await this.$hapticsImpact()

      const localEpisodeAudioTrack = this.localEpisode.audioTrack
      const localFile = this.localLibraryItem.localFiles.find((lf) => lf.id === localEpisodeAudioTrack.localFileId)
      if (!localFile) {
        this.$toast.error('Audio track does not have matching local file..')
        return
      }

      const { value } = await Dialog.confirm({
        title: this.$strings.HeaderConfirm,
        message: this.$getString('MessageConfirmDeleteLocalEpisode', [localFile.basePath])
      })
      if (value) {
        const res = await AbsFileSystem.deleteTrackFromItem({ id: this.localLibraryItemId, trackLocalFileId: localFile.id, trackContentUrl: localEpisodeAudioTrack.contentUrl, localEpisodeId: this.localEpisode.id })
        if (res?.id) {
          if (this.isLocal) {
            // If this is local episode then redirect to server episode when available
            if (this.serverEpisodeId) {
              this.$router.replace(`/item/${this.serverLibraryItemId}/${this.serverEpisodeId}`)
            } else {
              this.$router.replace(`/item/${this.localLibraryItemId}`)
            }
          } else {
            // Update local library item and local episode
            this.libraryItem.localLibraryItem = res
            this.$delete(this.episode, 'localEpisode')
          }
        } else this.$toast.error(deleteFailureMessage(res, this.$strings))
      }
    },
    async playClick() {
      if (this.playerIsStartingPlayback || (this.notAvailableOffline && !this.playerIsPlaying)) return

      await this.$hapticsImpact()
      if (this.playerIsPlaying) {
        this.$eventBus.$emit('pause-item')
      } else {
        this.$store.commit('setPlayerIsStartingPlayback', this.episode.id)

        const playbackData = this.generatePlaybackData()
        this.emitPlayItemEvent(playbackData)
      }
    },
    async clickPlaybackTime(event) {
      const startTime = event.target.getAttribute('data-time')
      if (this.playerIsStartingPlayback || this.notAvailableOffline) return

      await this.$hapticsImpact()

      this.$store.commit('setPlayerIsStartingPlayback', this.episode.id)

      const playbackData = this.generatePlaybackData(startTime)
      this.emitPlayItemEvent(playbackData)
    },
    generatePlaybackData(startTime) {
      const playbackData = {
        libraryItemId: this.libraryItemId,
        episodeId: this.episode.id,
        serverLibraryItemId: this.serverLibraryItemId,
        serverEpisodeId: this.serverEpisodeId,
        startTime
      }

      if (this.localEpisodeId && this.localLibraryItemId && !this.isLocal) {
        playbackData.libraryItemId = this.localLibraryItemId
        playbackData.episodeId = this.localEpisodeId
      }

      return playbackData
    },
    emitPlayItemEvent(playbackData) {
      this.$eventBus.$emit('play-item', playbackData)
    },
    bindTimeMarkerEvents() {
      const container = document.querySelector('.description-container')
      if (container) {
        container.addEventListener('click', (event) => {
          if (event.target.classList.contains('time-marker')) {
            this.clickPlaybackTime(event)
          }
        })
      }
    },
    async downloadClick() {
      if (!this.isServerOnline) return
      if (this.downloadItem || this.startingDownload) return

      const hasPermission = await this.checkCellularPermission('download')
      if (!hasPermission) return

      this.startingDownload = true
      setTimeout(() => {
        this.startingDownload = false
      }, 1000)

      await this.$hapticsImpact()
      if (this.isIos) {
        // no local folders on iOS
        this.startDownload()
      } else {
        this.download()
      }
    },
    async download(selectedLocalFolder = null) {
      let localFolder = selectedLocalFolder
      if (!localFolder) {
        const saf = safFoldersFor((await this.$db.getLocalFolders()) || [], this.mediaType)
        if (!saf.length) {
          localFolder = await appStorageFolderFor(this, this.mediaType)
        } else {
          this.$store.commit('globals/showSelectLocalFolderModal', {
            mediaType: this.mediaType,
            callback: (folder) => {
              this.download(folder)
            }
          })
          return
        }
      }

      this.startDownload(localFolder)
    },
    async selectFolder() {
      const folderObj = await AbsFileSystem.selectFolder({ mediaType: this.mediaType })
      if (folderObj.error) {
        return this.$toast.error(`Error: ${folderObj.error || 'Unknown Error'}`)
      }
      return folderObj
    },
    async startDownload(localFolder) {
      const payload = {
        libraryItemId: this.libraryItemId,
        episodeId: this.episode.id
      }
      if (localFolder) {
        payload.localFolderId = localFolder.id
      }
      const downloadRes = await AbsDownloader.downloadLibraryItem(payload)
      if (downloadRes && downloadRes.error) {
        const errorMsg = downloadRes.error || 'Unknown error'
        console.error('Download error', errorMsg)
        this.$toast.error(errorMsg)
      }
    },
    moreMenuAction(action) {
      this.showMoreMenu = false
      if (action === 'playNext') {
        this.$eventBus.$emit('play-next', this.queueEntry)
      } else if (action === 'queueAdd') {
        this.$eventBus.$emit('add-to-queue', this.queueEntry)
      } else if (action === 'markFinished') {
        this.toggleFinished()
      } else if (action === 'discardProgress') {
        this.discardProgress()
      } else if (action === 'playlist' && !this.isLocal && this.isServerOnline) {
        this.$store.commit('globals/setSelectedPlaylistItems', [{ libraryItem: this.libraryItem, episode: this.episode }])
        this.$store.commit('globals/setShowPlaylistsAddCreateModal', true)
      } else if (action === 'remove_from_server' && this.serverEpisodeId && this.isAdminOrUp) {
        this.deleteEpisodeFromServerClick()
      } else if (action === 'deleteLocal') {
        this.deleteLocalEpisode()
      }
    },
    async discardProgress() {
      await this.$hapticsImpact()

      const { value } = await Dialog.confirm({
        title: this.$strings.HeaderConfirm,
        message: this.$strings.MessageConfirmDiscardProgress
      })
      if (value) {
        this.resettingProgress = true

        const target = progressTarget(this.libraryItem, this.episode)
        if (target) {
          // Native deletes the server record (now or once the server is back) and the copy's own progress
          await this.$absData
            .resetProgress(target)
            .then(() => this.$toast.success(`Your progress was reset`))
            .catch((error) => console.error('Progress reset failed', error))
        } else if (this.localItemProgress) {
          await this.$db.removeLocalMediaProgress(this.localItemProgress.id)
          this.$store.commit('globals/removeLocalMediaProgress', this.localItemProgress.id)
        }

        this.resettingProgress = false
      }
    },
    async toggleFinished() {
      await this.$hapticsImpact()
      const isFinished = !this.userIsFinished

      if (isFinished) {
        const ids = { libraryItemId: this.libraryItemId, episodeId: this.episode.id, localLibraryItemId: this.localLibraryItemId, localEpisodeId: this.localEpisodeId }
        await endPlaybackOf(this.$store.state.currentPlaybackSession, ids, () => AbsAudioPlayer.endCurrentItem())
      }

      const target = progressTarget(this.libraryItem, this.episode)
      if (target) {
        // Works offline; native also updates the downloaded copy's own progress
        await this.$absData.markFinished({ ...target, isFinished }).catch((error) => console.error('[episode] Could not save finished', error))
      } else {
        const localLibraryItemId = this.localLibraryItemId
        const localEpisodeId = this.localEpisodeId
        const payload = await this.$db.updateLocalMediaProgressFinished({ localLibraryItemId, localEpisodeId, isFinished })
        console.log('toggleFinished payload', JSON.stringify(payload))

        if (payload?.error) {
          this.$toast.error(payload?.error || 'Unknown error')
        } else {
          const localMediaProgress = payload.localMediaProgress
          console.log('toggleFinished localMediaProgress', JSON.stringify(localMediaProgress))
          if (localMediaProgress) {
            this.$store.commit('globals/updateLocalMediaProgress', localMediaProgress)
          }
        }
      }
    },
    async deleteEpisodeFromServerClick() {
      if (!this.isServerOnline) return
      await this.$hapticsImpact()

      const { value } = await Dialog.confirm({
        title: this.$strings.HeaderConfirm,
        message: this.$getString('MessageConfirmDeleteServerEpisode', [this.title])
      })

      if (value) {
        this.processing = true
        this.$nativeHttp
          .delete(`/api/podcasts/${this.serverLibraryItemId}/episode/${this.serverEpisodeId}?hard=1`)
          .then(() => {
            this.$router.replace(`/item/${this.serverLibraryItemId}`)
          })
          .catch((error) => {
            const errorMsg = error.response?.data || 'Failed to delete episode'
            console.error('Failed to delete episode', error)
            this.$toast.error(errorMsg)
          })
          .finally(() => {
            this.processing = false
          })
      }
    },
    newLocalLibraryItem(item) {
      if (item.libraryItemId == this.libraryItemId) {
        console.log('New local library item', item.id)
        this.$set(this.libraryItem, 'localLibraryItem', item)

        const episode = item.media.episodes.find((ep) => ep.serverEpisodeId === this.episode.id)
        if (episode) {
          this.$set(this.episode, 'localEpisode', episode)
        }
      }
    },
    /** The podcast's library changed (an edit, new or removed episodes): read it again, a second later. */
    dataChanged(change) {
      const libraryId = this.libraryItem?.libraryId
      if (change?.scope !== 'catalog' || !libraryId) return
      if (![`items:${libraryId}`, `episodes:${libraryId}`].some((topic) => (change.ids || []).includes(topic))) return
      if (Array.isArray(change.itemIds) && !change.itemIds.includes(this.libraryItemId)) return
      if (!this.refreshDebouncer) this.refreshDebouncer = createDebouncer({ delayMs: 1000 })
      this.refreshDebouncer.schedule(() => this.readEpisode())
    },
    async readEpisode() {
      const answer = await this.$absData.getLibraryItem({ id: this.libraryItemId }).catch((error) => {
        console.error('[episode] Could not read the podcast', error)
        return undefined
      })
      if (answer === undefined || this._isDestroyed) return
      const episode = (answer?.libraryItem?.media?.episodes || []).find((ep) => ep.id === this.episode.id)
      if (!episode) return this.$router.replace(`/item/${this.libraryItemId}?error=episode`)
      answer.libraryItem.localLibraryItem = this.libraryItem.localLibraryItem
      if (this.episode.localEpisode) episode.localEpisode = this.episode.localEpisode
      this.libraryItem = answer.libraryItem
      this.episode = episode
    },
    onLocalLibraryItemMoved(item) {
      if (this.isLocal && item.id === this.libraryItem.id) {
        const episode = item.media?.episodes?.find((ep) => ep.id === this.episode.id)
        this.libraryItem = item
        if (episode) this.episode = episode
      } else if (!this.isLocal && this.libraryItem.localLibraryItem?.id === item.id) {
        this.$set(this.libraryItem, 'localLibraryItem', item)
        if (this.episode.localEpisode) {
          const localEpisode = item.media?.episodes?.find((ep) => ep.serverEpisodeId === this.episode.id)
          if (localEpisode) this.$set(this.episode, 'localEpisode', localEpisode)
        }
      }
    }
  },
  async mounted() {
    if (!this.isLocal) this.stopDataChanged = this.$absData.onDataChanged(this.dataChanged)
    this.$eventBus.$on('new-local-library-item', this.newLocalLibraryItem)
    this.bindTimeMarkerEvents()
    const listener = await AbsFileSystem.addListener('onLocalLibraryItemMoved', this.onLocalLibraryItemMoved)
    // Left the page before the listener was registered
    if (this._isDestroyed) {
      listener?.remove()
      return
    }
    this.itemMovedListener = listener
  },
  beforeDestroy() {
    this.itemMovedListener?.remove()
    this.$eventBus.$off('new-local-library-item', this.newLocalLibraryItem)
    if (this.stopDataChanged) this.stopDataChanged()
    this.stopDataChanged = null
    if (this.refreshDebouncer) this.refreshDebouncer.cancel()
    document.querySelectorAll('.time-marker').forEach((marker) => {
      marker.removeEventListener('click', this.clickPlaybackTime)
    })
  }
}
</script>
