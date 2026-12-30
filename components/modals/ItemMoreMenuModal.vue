<template>
  <div>
    <modals-dialog v-model="show" :items="moreMenuItems" @action="moreMenuAction" />
    <modals-item-details-modal v-model="showDetailsModal" :library-item="libraryItem" />
    <modals-podcast-auto-download-modal v-model="showPodcastAutoDownloadModal" :library-item-id="libraryItem && libraryItem.id" />
    <modals-dialog v-model="showSendEbookDevicesModal" :title="$strings.LabelSelectADevice" :items="ereaderDeviceItems" @action="sendEbookToDeviceAction" />
  </div>
</template>

<script>
import { deleteFailureMessage } from '@/utils/deleteResult'
import { Dialog } from '@capacitor/dialog'
import { AbsAudioPlayer, AbsFileSystem } from '@/plugins/capacitor'
import { progressTarget, isCopyOfActiveServer } from '@/utils/progressTarget'
import requiresServer from '@/mixins/requiresServer'
import { endPlaybackOf } from '@/utils/finishPlaying'

export default {
  mixins: [requiresServer],
  props: {
    value: Boolean,
    processing: Boolean,
    libraryItem: {
      type: Object,
      default: () => {}
    },
    episode: {
      type: Object,
      default: () => {}
    },
    rssFeed: {
      type: Object,
      default: () => null
    },
    playlist: {
      type: Object,
      default: () => null
    },
    hideRssFeedOption: Boolean
  },
  data() {
    return {
      showDetailsModal: false,
      showPodcastAutoDownloadModal: false,
      showSendEbookDevicesModal: false
    }
  },
  computed: {
    show: {
      get() {
        return this.value
      },
      set(val) {
        this.$emit('input', val)
      }
    },
    userIsAdminOrUp() {
      return this.$store.getters['user/getIsAdminOrUp']
    },
    moreMenuItems() {
      const items = []

      // TODO: Implement on iOS
      if (this.$platform !== 'ios' && !this.isPodcast) {
        items.push({
          text: this.$strings.ButtonHistory,
          value: 'history',
          icon: 'history'
        })
      }

      if (!this.isPodcast || this.episode) {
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
      }

      if ((!this.isPodcast && (this.serverLibraryItemId || this.localLibraryItemId)) || (this.episode && (this.serverEpisodeId || this.localEpisodeId))) {
        items.push({
          text: this.$strings.LabelPlayNext,
          value: 'playNext',
          icon: 'playlist_play'
        })
        items.push({
          text: this.$strings.LabelAddToQueue,
          value: 'queueAdd',
          icon: 'queue_music'
        })
      }

      if ((!this.isPodcast && this.serverLibraryItemId) || (this.episode && this.serverEpisodeId)) {
        items.push({
          text: this.$strings.LabelAddToPlaylist,
          value: 'playlist',
          icon: 'playlist_add',
          ...this.serverOnlyItem
        })

        if (this.ereaderDeviceItems.length) {
          items.push({
            text: this.$strings.ButtonSendEbookToDevice,
            value: 'sendEbook',
            icon: 'send',
            ...this.serverOnlyItem
          })
        }
      }

      // If on playlist page show remove from playlist option
      if (this.playlist) {
        items.push({
          text: this.$strings.LabelRemoveFromPlaylist,
          value: 'removeFromPlaylist',
          icon: 'playlist_remove',
          ...this.serverOnlyItem
        })
      }

      if (this.showRSSFeedOption) {
        items.push({
          text: this.rssFeed ? this.$strings.HeaderRSSFeed : this.$strings.HeaderOpenRSSFeed,
          value: 'rssFeed',
          icon: 'rss_feed',
          ...this.serverOnlyItem
        })
      }

      if (this.showPodcastAutoDownloadOption) {
        items.push({
          text: this.$strings.ButtonAutoDownloadSettings,
          value: 'podcastAutoDownload',
          icon: 'download_for_offline'
        })
      }

      if (this.localLibraryItemId) {
        items.push({
          text: this.$strings.ButtonManageLocalFiles,
          value: 'manageLocal',
          icon: 'folder'
        })

        if (!this.isPodcast) {
          items.push({
            text: this.$strings.ButtonDeleteLocalItem,
            value: 'deleteLocal',
            icon: 'delete'
          })
        } else if (this.localEpisodeId) {
          items.push({
            text: this.$strings.ButtonDeleteLocalEpisode,
            value: 'deleteLocalEpisode',
            icon: 'delete'
          })
        }
      }

      if (this.isConnectedToServer) {
        items.push({
          text: this.$strings.ButtonGoToWebClient,
          value: 'openWebClient',
          icon: 'language',
          ...this.serverOnlyItem
        })
      }

      if (!this.episode) {
        items.push({
          text: this.$strings.LabelMoreInfo,
          value: 'details',
          icon: 'info'
        })
      }

      return items
    },
    ereaderDeviceItems() {
      // A minified item (the catalog replica) names the e-book's format, not its file; sending goes by the item id
      if (!(this.ebookFile || this.media.ebookFormat) || !this.$store.state.libraries.ereaderDevices?.length) return []
      return this.$store.state.libraries.ereaderDevices.map((d) => {
        return {
          text: d.name,
          value: d.name
        }
      })
    },
    isConnectedToServer() {
      if (!this.isLocal) return true
      return isCopyOfActiveServer(this.libraryItem, this.$store.state.activeServerConfigId)
    },
    isLocal() {
      return !!this.libraryItem?.isLocal
    },
    // The item as the queue stores it (see utils/playbackQueue.js): server identity plus the local copy when there is one
    queueEntry() {
      return {
        libraryItemId: this.serverLibraryItemId || this.localLibraryItemId,
        episodeId: this.serverEpisodeId || this.localEpisodeId,
        localLibraryItem: this.localLibraryItem,
        localEpisode: this.localEpisode,
        libraryItem: this.isLocal ? null : this.libraryItem,
        displayTitle: this.episode?.title || this.title,
        displayAuthor: this.mediaMetadata.authorName
      }
    },
    localLibraryItem() {
      if (this.isLocal) return this.libraryItem
      return this.libraryItem?.localLibraryItem || null
    },
    localLibraryItemId() {
      return this.localLibraryItem?.id || null
    },
    serverLibraryItemId() {
      if (!this.isLocal) return this.libraryItem?.id
      if (this.isConnectedToServer) {
        return this.libraryItem.libraryItemId
      }
      return null
    },
    localEpisode() {
      if (this.isLocal) return this.episode
      return this.episode?.localEpisode
    },
    localEpisodeId() {
      return this.localEpisode?.id || null
    },
    serverEpisodeId() {
      if (!this.isLocal) return this.episode?.id
      if (this.isConnectedToServer) {
        return this.episode.serverEpisodeId
      }
      return null
    },
    mediaType() {
      return this.libraryItem?.mediaType
    },
    isPodcast() {
      return this.mediaType == 'podcast'
    },
    media() {
      return this.libraryItem?.media || {}
    },
    mediaMetadata() {
      return this.media.metadata || {}
    },
    title() {
      return this.mediaMetadata.title
    },
    tracks() {
      return this.media.tracks || []
    },
    episodes() {
      return this.media.episodes || []
    },
    ebookFile() {
      return this.media.ebookFile
    },
    localItemProgress() {
      if (this.isPodcast) {
        if (!this.localEpisodeId) return null
        return this.$store.getters['globals/getLocalMediaProgressById'](this.localLibraryItemId, this.localEpisodeId)
      }
      return this.$store.getters['globals/getLocalMediaProgressById'](this.localLibraryItemId)
    },
    serverItemProgress() {
      if (this.isPodcast) {
        if (!this.serverEpisodeId) return null
        return this.$store.getters['user/getUserMediaProgress'](this.serverLibraryItemId, this.serverEpisodeId)
      }
      return this.$store.getters['user/getUserMediaProgress'](this.serverLibraryItemId)
    },
    userItemProgress() {
      if (this.isLocal) return this.localItemProgress
      return this.serverItemProgress
    },
    userIsFinished() {
      return !!this.userItemProgress?.isFinished
    },
    useEBookProgress() {
      if (!this.userItemProgress || this.userItemProgress.progress) return false
      return this.userItemProgress.ebookProgress > 0
    },
    progressPercent() {
      if (this.useEBookProgress) return Math.max(Math.min(1, this.userItemProgress.ebookProgress), 0)
      return Math.max(Math.min(1, this.userItemProgress?.progress || 0), 0)
    },
    showRSSFeedOption() {
      if (this.hideRssFeedOption) return false
      if (!this.serverLibraryItemId) return false
      if (!this.rssFeed && !this.episodes.length && !this.tracks.length) return false // Cannot open RSS feed with no episodes/tracks

      // If rss feed is open then show feed url to users otherwise just show to admins
      return this.userIsAdminOrUp || this.rssFeed
    },
    showPodcastAutoDownloadOption() {
      return this.$platform === 'android' && this.isPodcast && !this.isLocal && !this.episode && !!this.$store.getters['user/getServerConnectionConfigId']
    },
    mediaId() {
      if (this.isPodcast) return null
      // The journal of a downloaded book lives under its server id, also while that server is not connected
      if (this.isLocal) return this.libraryItem?.libraryItemId || this.localLibraryItemId
      return this.serverLibraryItemId || this.localLibraryItemId
    }
  },
  methods: {
    moreMenuAction(action) {
      this.show = false
      if (action === 'manageLocal') {
        this.$nextTick(() => {
          this.$router.push(`/localMedia/item/${this.localLibraryItemId}`)
        })
      } else if (action === 'details') {
        this.showDetailsModal = true
      } else if (action === 'queueAdd') {
        this.$eventBus.$emit('add-to-queue', this.queueEntry)
      } else if (action === 'playNext') {
        this.$eventBus.$emit('play-next', this.queueEntry)
      } else if ((action === 'playlist' || action === 'removeFromPlaylist') && !this.isServerOnline) {
        return
      } else if (action === 'playlist') {
        this.$store.commit('globals/setSelectedPlaylistItems', [{ libraryItem: this.libraryItem, episode: this.episode }])
        this.$store.commit('globals/setShowPlaylistsAddCreateModal', true)
      } else if (action === 'removeFromPlaylist') {
        this.removeFromPlaylistClick()
      } else if (action === 'markFinished') {
        if (this.episode) this.toggleEpisodeFinished()
        else this.toggleFinished()
      } else if (action === 'history') {
        this.$router.push(`/media/${this.mediaId}/history?title=${this.title}`)
      } else if (action === 'discardProgress') {
        this.clearProgressClick()
      } else if (action === 'deleteLocal') {
        this.deleteLocalItem()
      } else if (action === 'deleteLocalEpisode') {
        this.deleteLocalEpisode()
      } else if (action === 'rssFeed') {
        this.clickRSSFeed()
      } else if (action === 'sendEbook') {
        this.showSendEbookDevicesModal = true
      } else if (action === 'podcastAutoDownload') {
        this.showPodcastAutoDownloadModal = true
      } else if (action === 'openWebClient') {
        this.openWebClient()
      }
    },
    openWebClient() {
      if (!this.isServerOnline) return
      this.$store.dispatch('user/openWebClient', `/item/${this.serverLibraryItemId}`)
    },
    async toggleFinished() {
      await this.$hapticsImpact()
      const isFinished = !this.userIsFinished

      // Show confirm if item has progress since it will reset
      if (this.userItemProgress && this.userItemProgress.progress > 0 && isFinished) {
        const { value } = await Dialog.confirm({
          title: this.$strings.HeaderConfirm,
          message: this.$strings.MessageConfirmMarkAsFinished
        })
        if (!value) return
      }

      this.$emit('update:processing', true)
      if (isFinished) {
        const ids = { libraryItemId: this.serverLibraryItemId, localLibraryItemId: this.localLibraryItemId }
        await endPlaybackOf(this.$store.state.currentPlaybackSession, ids, () => AbsAudioPlayer.endCurrentItem())
      }
      await this.setFinished(progressTarget(this.libraryItem), { localLibraryItemId: this.localLibraryItemId }, isFinished)
      this.$emit('update:processing', false)
    },
    async toggleEpisodeFinished() {
      await this.$hapticsImpact()
      const isFinished = !this.userIsFinished

      this.$emit('update:processing', true)
      if (isFinished) {
        const ids = { libraryItemId: this.serverLibraryItemId, episodeId: this.serverEpisodeId, localLibraryItemId: this.localLibraryItemId, localEpisodeId: this.localEpisodeId }
        await endPlaybackOf(this.$store.state.currentPlaybackSession, ids, () => AbsAudioPlayer.endCurrentItem())
      }
      await this.setFinished(progressTarget(this.libraryItem, this.episode), { localLibraryItemId: this.localLibraryItemId, localEpisodeId: this.localEpisodeId }, isFinished)
      this.$emit('update:processing', false)
    },
    /**
     * A server item (or a copy linked to one) goes through $absData: it works offline, and native updates the copy's
     * own progress. Only a copy without a server keeps the Paper-only path.
     */
    async setFinished(target, local, isFinished) {
      if (target) {
        await this.$absData.markFinished({ ...target, isFinished }).catch((error) => console.error('[ItemMoreMenuModal] Could not save finished', error))
        return
      }
      const payload = await this.$db.updateLocalMediaProgressFinished({ ...local, isFinished })
      if (payload?.error) {
        this.$toast.error(payload?.error || 'Unknown error')
      } else if (payload?.localMediaProgress) {
        this.$store.commit('globals/updateLocalMediaProgress', payload.localMediaProgress)
      }
    },
    async clearProgressClick() {
      await this.$hapticsImpact()

      const { value } = await Dialog.confirm({
        title: this.$strings.HeaderConfirm,
        message: this.$strings.MessageConfirmDiscardProgress
      })
      if (value) {
        this.$emit('update:processing', true)
        const target = progressTarget(this.libraryItem, this.episode)
        if (target) {
          // Native deletes the server record (now or once the server is back) and the copy's own progress
          await this.$absData
            .resetProgress(target)
            .then(() => this.$toast.success(`Your progress was reset`))
            .catch((error) => console.error('Progress reset failed', error))
        } else if (this.localItemProgress) {
          await this.$db.removeLocalMediaProgress(this.localItemProgress.id)
          this.$store.commit('globals/removeLocalMediaProgressForItem', this.localItemProgress.id)
        }

        this.$emit('update:processing', false)
      }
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
          this.$eventBus.$emit('local-library-items-changed')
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
    async deleteLocalItem() {
      await this.$hapticsImpact()

      const { value } = await Dialog.confirm({
        title: this.$strings.HeaderConfirm,
        message: this.$strings.MessageConfirmDeleteLocalFiles
      })
      if (value) {
        const res = await AbsFileSystem.deleteItem(this.localLibraryItem)
        if (res?.success) {
          this.$eventBus.$emit('local-library-items-changed')
          if (this.isLocal) {
            // If local then redirect to server version when available
            if (this.serverLibraryItemId) {
              this.$router.replace(`/item/${this.serverLibraryItemId}`)
            } else {
              this.$router.replace('/bookshelf')
            }
          } else {
            // Remove localLibraryItem
            this.$delete(this.libraryItem, 'localLibraryItem')
          }
        } else this.$toast.error(deleteFailureMessage(res, this.$strings))
      }
    },
    clickRSSFeed() {
      if (!this.isServerOnline) return
      this.$store.commit('globals/setRSSFeedOpenCloseModal', {
        id: this.serverLibraryItemId,
        name: this.title,
        type: 'item',
        feed: this.rssFeed,
        hasEpisodesWithoutPubDate: this.episodes.some((ep) => !ep.pubDate)
      })
    },
    sendEbookToDeviceAction(deviceName) {
      if (!this.isServerOnline) return
      this.showSendEbookDevicesModal = false

      const payload = {
        libraryItemId: this.serverLibraryItemId,
        deviceName
      }
      this.$emit('update:processing', true)
      this.$nativeHttp
        .post(`/api/emails/send-ebook-to-device`, payload)
        .then(() => {
          this.$toast.success('Ebook sent successfully')
        })
        .catch((error) => {
          console.error('Failed to send ebook to device', error)
          this.$toast.error('Failed to send ebook to device')
        })
        .finally(() => {
          this.$emit('update:processing', false)
        })
    },
    removeFromPlaylistClick() {
      if (!this.playlist) {
        this.$toast.error('Invalid: No Playlist')
        return
      }

      this.$emit('update:processing', true)
      let url = `/api/playlists/${this.playlist.id}/item/${this.serverLibraryItemId}`
      if (this.serverEpisodeId) url += `/${this.serverEpisodeId}`
      this.$nativeHttp
        .delete(url)
        .then(() => {
          this.$toast.success('Item removed from playlist')
          // The page drops it at once: during a catalog pass native's notice comes only after it
          this.$emit('removedFromPlaylist', { libraryItemId: this.serverLibraryItemId, episodeId: this.serverEpisodeId || null })
        })
        .catch((error) => {
          const errorMsg = error.response?.data || 'Unknown error'
          console.error('Failed to remove item from playlist', error)
          this.$toast.error('Failed to remove from playlist: ' + errorMsg)
        })
        .finally(() => {
          this.$emit('update:processing', false)
        })
    }
  },
  mounted() {}
}
</script>