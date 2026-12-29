<template>
  <div class="w-full py-4 overflow-hidden relative border-b border-white border-opacity-10" @click.stop="goToEpisodePage">
    <div v-if="episode" class="w-full px-1">
      <!-- Help debug for testing -->
      <!-- <template>
        <p class="text-xs mb-1">{{ isLocal ? 'LOCAL' : 'NOT LOCAL' }}</p>
        <p class="text-xs mb-4">Lid:{{ libraryItemId }}<br />Eid:{{ episode.id }}<br />LLid:{{ localLibraryItemId }}<br />LEid:{{ localEpisodeId }}</p>
        <p v-if="itemProgress">Server Media Progress {{ Math.round(itemProgress.progress * 100) }}</p>
        <p v-else>No Server Media Progress</p>
        <p v-if="localMediaProgress">Local Media Progress {{ Math.round(localMediaProgress.progress * 100) }}</p>
        <p v-else>No Local Media Progress</p>
      </template>-->

      <p v-if="publishedAt" class="text-xs text-fg-muted mb-1">{{ $getString('LabelPublishedDate', [$formatDate(publishedAt, 'MMM do, yyyy')]) }}</p>

      <p class="text-sm font-semibold">{{ title }}</p>

      <p class="text-sm text-fg episode-subtitle mt-1.5 mb-0.5" v-html="subtitle" />

      <p v-if="sortKey === 'audioFile.metadata.filename'" class="text-xs text-fg-muted truncate mt-2 mb-0.5">
        <span class="font-semibold">{{ $getString('LabelFilename') }}</span
        >: <span class="font-light">{{ episode.audioFile.metadata.filename }}</span>
      </p>

      <div v-if="episodeNumber || season || episodeType" class="flex py-2 items-center -mx-0.5">
        <div v-if="episodeNumber" class="px-2 pt-px pb-0.5 mx-0.5 bg-primary bg-opacity-50 rounded-full text-xs font-light text-fg">Episode #{{ episodeNumber }}</div>
        <div v-if="season" class="px-2 pt-px pb-0.5 mx-0.5 bg-primary bg-opacity-50 rounded-full text-xs font-light text-fg">Season #{{ season }}</div>
        <div v-if="episodeType" class="px-2 pt-px pb-0.5 mx-0.5 bg-primary bg-opacity-50 rounded-full text-xs font-light text-fg capitalize">{{ episodeType }}</div>
      </div>

      <div class="flex items-center pt-2">
        <!-- Play/Pause Button -->
        <div class="episode-play-control h-10 px-4 border border-border rounded-full flex items-center justify-center cursor-pointer" :class="[userIsFinished ? 'text-white text-opacity-40' : '', notAvailableOffline && !streamIsPlaying ? 'opacity-50' : '']" :aria-disabled="notAvailableOffline && !streamIsPlaying" @click.stop="playClick">
          <span v-if="!playerIsStartingForThisMedia" class="material-symbols text-2xl fill leading-none" :class="streamIsPlaying ? '' : 'text-success'">
            {{ streamIsPlaying ? 'pause' : 'play_arrow' }}
          </span>
          <svg v-else class="animate-spin" style="width: 28px; height: 28px" viewBox="0 0 24 24">
            <path fill="currentColor" d="M12,4V2A10,10 0 0,0 2,12H4A8,8 0 0,1 12,4Z" />
          </svg>
          <p class="pl-2 pr-1 text-sm font-semibold">{{ notAvailableOffline && !streamIsPlaying ? notAvailableOfflineLabel() : timeRemaining }}</p>
        </div>

        <!-- Read Status Button -->
        <ui-read-icon-btn :disabled="isProcessingReadUpdate" :is-read="userIsFinished" borderless class="mx-1" @click="toggleFinished" />

        <!-- More: Play Next, Add to Queue, Add to Playlist -->
        <button class="flex items-center justify-center w-12 h-12 -my-1 rounded-full shrink-0" :aria-label="$getString('LabelMoreOptionsFor', [title])" @click.stop="showMore">
          <span class="material-symbols text-2xl leading-none" aria-hidden="true">more_vert</span>
        </button>

        <!-- Download Section -->
        <div v-if="userCanDownload" class="flex items-center">
          <span v-if="isLocal" class="material-symbols px-2 text-success text-2xl leading-none">audio_file</span>
          <template v-else-if="!localEpisode">
            <span class="material-symbols mx-1.5 text-2xl leading-none" :class="[downloadWaitingText ? 'text-fg-muted' : downloadItem || startingDownload ? 'animate-bounce text-warning text-opacity-75' : '', { 'opacity-50': !isServerOnline }]" :aria-disabled="!isServerOnline" :aria-label="isServerOnline ? null : requiresServerLabel()" @click.stop="downloadClick">
              {{ downloadWaitingText ? 'schedule' : downloadItem || startingDownload ? 'downloading' : 'download' }}
            </span>
            <span v-if="downloadWaitingText" class="text-xs text-fg-muted">{{ downloadWaitingText }}</span>
          </template>
          <template v-else>
            <span class="material-symbols px-2 text-success text-2xl leading-none">download_done</span>
            <span v-if="autoDownloaded" class="text-xs text-fg-muted">{{ $strings.LabelDownloadAuto }}</span>
          </template>
        </div>

        <!-- Spacer to push elements left -->
        <div class="flex-grow" />
        <p v-if="isServerAway && !isLocal" class="requires-server-label text-xs text-fg-muted">{{ requiresServerLabel() }}</p>
      </div>
    </div>

    <div v-if="processing" class="absolute top-0 left-0 w-full h-full bg-black bg-opacity-30 flex items-center justify-center">
      <widgets-loading-spinner size="la-lg" />
    </div>

    <div v-if="!userIsFinished" class="absolute bottom-0 left-0 h-0.5 bg-warning" :style="{ width: itemProgressPercent * 100 + '%' }" />
  </div>
</template>

<script>
import { AbsAudioPlayer, AbsFileSystem, AbsDownloader } from '@/plugins/capacitor'
import { endPlaybackOf } from '@/utils/finishPlaying'
import cellularPermissionHelpers from '@/mixins/cellularPermissionHelpers'
import { appStorageFolderFor, safFoldersFor } from '@/utils/appStorage'
import { WAITING_LABEL_KEYS } from '@/utils/downloadState'
import requiresServer from '@/mixins/requiresServer'

export default {
  props: {
    libraryItemId: String,
    episode: {
      type: Object,
      default: () => {}
    },
    localLibraryItemId: String,
    localEpisode: {
      type: Object,
      default: () => {}
    },
    isLocal: Boolean,
    // For a downloaded podcast (isLocal): its server item and saved server, so "finished" reaches that server
    serverLibraryItemId: String,
    serverConfigId: String,
    queueSource: Object,
    sortKey: String,
    autoDownloaded: Boolean
  },
  mixins: [cellularPermissionHelpers, requiresServer],
  data() {
    return {
      isProcessingReadUpdate: false,
      processing: false,
      startingDownload: false
    }
  },
  computed: {
    isIos() {
      return this.$platform === 'ios'
    },
    /** Where "finished" goes: the server episode (also for a linked copy), or null for a copy without a server. */
    progressTarget() {
      if (!this.isLocal) return { libraryItemId: this.libraryItemId, episodeId: this.episode.id, serverConfigId: null }
      if (!this.serverLibraryItemId || !this.serverConfigId || !this.episode?.serverEpisodeId) return null
      return { libraryItemId: this.serverLibraryItemId, episodeId: this.episode.serverEpisodeId, serverConfigId: this.serverConfigId }
    },
    mediaType() {
      return 'podcast'
    },
    userCanDownload() {
      return this.$store.getters['user/getUserCanDownload']
    },
    audioFile() {
      return this.episode.audioFile
    },
    title() {
      return this.episode.title || ''
    },
    subtitle() {
      return this.episode.subtitle || this.episode.description || ''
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
    isStreaming() {
      return this.$store.getters['getIsMediaStreaming'](this.libraryItemId, this.episode.id)
    },
    streamIsPlaying() {
      return this.$store.state.playerIsPlaying && this.isStreaming
    },
    playerIsStartingPlayback() {
      // Play has been pressed and waiting for native play response
      return this.$store.state.playerIsStartingPlayback
    },
    playerIsStartingForThisMedia() {
      const mediaId = this.$store.state.playerStartingPlaybackMediaId
      if (!mediaId) return false

      return mediaId === this.episode?.id
    },
    itemProgress() {
      if (this.isLocal) return this.$store.getters['globals/getLocalMediaProgressById'](this.libraryItemId, this.episode.id)
      return this.$store.getters['user/getUserMediaProgress'](this.libraryItemId, this.episode.id)
    },
    localMediaProgress() {
      if (this.isLocal) return this.$store.getters['globals/getLocalMediaProgressById'](this.libraryItemId, this.episode.id)
      else if (this.localLibraryItemId && this.localEpisode) {
        return this.$store.getters['globals/getLocalMediaProgressById'](this.localLibraryItemId, this.localEpisode.id)
      } else {
        return null
      }
    },
    itemProgressPercent() {
      return this.itemProgress?.progress || 0
    },
    userIsFinished() {
      return !!this.itemProgress?.isFinished
    },
    timeRemaining() {
      if (this.streamIsPlaying) return 'Playing'
      if (!this.itemProgressPercent) return this.$elapsedPretty(this.$listeningSeconds(this.episode.duration))
      if (this.userIsFinished) return 'Finished'
      var remaining = Math.floor(this.itemProgress.duration - this.itemProgress.currentTime)
      return `${this.$elapsedPretty(this.$listeningSeconds(remaining))} left`
    },
    publishedAt() {
      return this.episode.publishedAt
    },
    downloadItem() {
      return this.$store.getters['globals/getDownloadItem'](this.libraryItemId, this.episode.id)
    },
    // A queued download that waits for a condition (Wi-Fi, charging, network, SD card) says which, instead of bouncing
    downloadWaitingText() {
      const key = WAITING_LABEL_KEYS[this.downloadItem?.waitingFor]
      return key ? this.$strings[key] : null
    },
    localEpisodeId() {
      return this.localEpisode?.id || null
    },
    /** Offline only this episode downloaded plays (the row knows the episode's copy, not the podcast's). */
    notAvailableOffline() {
      return this.isNotAvailableOffline({ isLocal: this.isLocal }, this.localEpisode ? { media: { episodes: [this.localEpisode] } } : null, this.episode.id)
    }
  },
  methods: {
    goToEpisodePage() {
      this.$router.push(`/item/${this.libraryItemId}/${this.episode.id}`)
    },
    showMore() {
      this.$emit('showMore', this.episode)
    },
    async selectFolder() {
      var folderObj = await AbsFileSystem.selectFolder({ mediaType: this.mediaType })
      if (folderObj.error) {
        return this.$toast.error(`Error: ${folderObj.error || 'Unknown Error'}`)
      }
      return folderObj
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
    async startDownload(localFolder) {
      var payload = {
        libraryItemId: this.libraryItemId,
        episodeId: this.episode.id
      }
      if (localFolder) {
        payload.localFolderId = localFolder.id
      }
      var downloadRes = await AbsDownloader.downloadLibraryItem(payload)
      if (downloadRes && downloadRes.error) {
        var errorMsg = downloadRes.error || 'Unknown error'
        console.error('Download error', errorMsg)
        this.$toast.error(errorMsg)
      }
    },
    async playClick() {
      if (this.playerIsStartingPlayback || (this.notAvailableOffline && !this.streamIsPlaying)) return

      await this.$hapticsImpact()
      if (this.streamIsPlaying) {
        this.$eventBus.$emit('pause-item')
      } else {
        this.$store.commit('setPlayerIsStartingPlayback', this.episode.id)

        if (this.localEpisode && this.localLibraryItemId) {
          console.log('Play local episode', this.localEpisode.id, this.localLibraryItemId)

          this.$eventBus.$emit('play-item', {
            libraryItemId: this.localLibraryItemId,
            episodeId: this.localEpisode.id,
            serverLibraryItemId: this.libraryItemId,
            serverEpisodeId: this.episode.id,
            queueSource: this.queueSource
          })
        } else {
          this.$eventBus.$emit('play-item', {
            libraryItemId: this.libraryItemId,
            episodeId: this.episode.id,
            queueSource: this.queueSource
          })
        }
      }
    },
    async toggleFinished() {
      await this.$hapticsImpact()
      const isFinished = !this.userIsFinished

      this.isProcessingReadUpdate = true
      if (isFinished) {
        const ids = {
          libraryItemId: this.libraryItemId,
          episodeId: this.episode.id,
          localLibraryItemId: this.isLocal ? this.libraryItemId : this.localLibraryItemId,
          localEpisodeId: this.isLocal ? this.episode.id : this.localEpisode?.id
        }
        await endPlaybackOf(this.$store.state.currentPlaybackSession, ids, () => AbsAudioPlayer.endCurrentItem())
      }
      if (this.progressTarget) {
        // Works offline; native also updates the downloaded copy's own progress
        await this.$absData.markFinished({ ...this.progressTarget, isFinished }).catch((error) => console.error('[EpisodeRow] Could not save finished', error))
        this.isProcessingReadUpdate = false
      } else {
        const localLibraryItemId = this.isLocal ? this.libraryItemId : this.localLibraryItemId
        const localEpisodeId = this.isLocal ? this.episode.id : this.localEpisode.id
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
        this.isProcessingReadUpdate = false
      }
    }
  }
}
</script>
