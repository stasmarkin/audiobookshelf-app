<template>
  <div>
    <app-audio-player ref="audioPlayer" :bookmarks="bookmarks" :sleep-timer-running="isSleepTimerRunning" :sleep-time-remaining="sleepTimeRemaining" :serverLibraryItemId="serverLibraryItemId" :bookmarkable="!!bookmarkLibraryItemId" @selectPlaybackSpeed="showPlaybackSpeedModal = true" @nativeSpeedChanged="(rate) => (playbackSpeed = rate)" @updateTime="(t) => (currentTime = t)" @showSleepTimer="showSleepTimer" @showBookmarks="showBookmarks" @showQueue="showQueueModal = true" />

    <modals-playback-speed-modal v-model="showPlaybackSpeedModal" :playback-rate.sync="playbackSpeed" @update:playbackRate="updatePlaybackSpeed" @change="changePlaybackSpeed" />
    <modals-sleep-timer-modal v-model="showSleepTimerModal" :current-time="sleepTimeRemaining" :sleep-timer-running="isSleepTimerRunning" :current-end-of-chapter-time="currentEndOfChapterTime" :is-auto="isAutoSleepTimer" @change="selectSleepTimeout" @cancel="cancelSleepTimer" @increase="increaseSleepTimer" @decrease="decreaseSleepTimer" />
    <modals-bookmarks-modal v-model="showBookmarksModal" :bookmarks="bookmarks" :current-time="currentTime" :library-item-id="bookmarkLibraryItemId" :server-config-id="bookmarkServerConfigId" :playback-rate="playbackSpeed" @select="selectBookmark" />
    <modals-dialog v-model="showQueueActionsModal" :title="queueActionTitle" :items="queueActionItems" @action="queueActionSelected" />
    <modals-queue-modal v-model="showQueueModal" :queue="playbackQueue" @reorder="reorderQueue" @remove="removeFromQueue" />
  </div>
</template>

<script>
import { AbsAudioPlayer, AbsLogger } from '@/plugins/capacitor'
import { Dialog } from '@capacitor/dialog'
import CellularPermissionHelpers from '@/mixins/cellularPermissionHelpers'
import { podcastQueueItems } from '@/utils/podcastQueue'
import { insertQueueItem, isPlayingOrUpcoming, nativeQueueItems, nativeQueueMatches, queueDisplayFromNative, queueEntryKeys, queueFromNativeForSession, queueItemDisplay, queueItemKeyOf, queueItemPayload, resolvePlaybackQueue, resolveQueueSourceAppendItems, sessionToQueueItem, takeAutoItem, pruneAutoItems, withTimeout } from '@/utils/playbackQueue'
import { refocusDisplayTime, refocusServerAction, readRefocusHandled, writeRefocusHandled } from '@/utils/livePosition'

// The entry a play request starts: its server identity, paired with the device copy when that is what plays
function requestQueueItem({ libraryItemId, episodeId, serverLibraryItemId, serverEpisodeId }) {
  const isLocal = libraryItemId.startsWith('local')
  const onServer = isLocal && serverLibraryItemId && serverEpisodeId
  return {
    libraryItemId: onServer ? serverLibraryItemId : libraryItemId,
    episodeId: onServer ? serverEpisodeId : episodeId,
    localLibraryItem: isLocal ? { id: libraryItemId, isLocal: true } : null,
    localEpisode: isLocal ? { id: episodeId } : null
  }
}

function isSameQueueEntry(a, b) {
  if (!a) return false
  const keys = new Set(queueEntryKeys(b))
  return queueEntryKeys(a).some((key) => keys.has(key))
}

export default {
  data() {
    return {
      isReady: false,
      settingsLoaded: false,
      audioPlayerReady: false,
      preparingPlayback: false,
      stream: null,
      download: null,
      showPlaybackSpeedModal: false,
      showBookmarksModal: false,
      showSleepTimerModal: false,
      showQueueModal: false,
      showQueueActionsModal: false,
      queueActionTarget: null,
      playbackSpeed: 1,
      currentTime: 0,
      isSleepTimerRunning: false,
      sleepTimerEndTime: 0,
      sleepTimeRemaining: 0,
      isAutoSleepTimer: false,
      onLocalMediaProgressUpdateListener: null,
      onSleepTimerEndedListener: null,
      onSleepTimerSetListener: null,
      onMediaPlayerChangedListener: null,
      onAwaitingServerListener: null,
      onQueueAdvanceStoppedListener: null,
      sleepInterval: null,
      currentEndOfChapterTime: 0,
      serverLibraryItemId: null,
      serverEpisodeId: null,
      // The streamed session's server progress the refocus check already dealt with (refocusServerAction)
      refocusServerHandled: null
    }
  },
  mixins: [CellularPermissionHelpers],
  computed: {
    /**
     * The server item the bookmarks belong to. Unlike serverLibraryItemId (cast, opening the item: the active server
     * only), a downloaded copy of another saved server has its bookmarks too, kept for that server.
     */
    bookmarkLibraryItemId() {
      if (this.serverLibraryItemId) return this.serverLibraryItemId
      const session = this.currentPlaybackSession
      if (!session?.localLibraryItem?.serverConnectionConfigId) return null
      return session.libraryItemId || session.localLibraryItem.libraryItemId || null
    },
    bookmarks() {
      if (!this.bookmarkLibraryItemId) return []
      // The store holds the active server's bookmarks; the modal reads another server's copy bookmarks itself
      const server = this.bookmarkServerConfigId
      if (server && server !== this.$store.state.activeServerConfigId) return []
      return this.$store.getters['user/getUserBookmarksForItem'](this.bookmarkLibraryItemId)
    },
    bookmarkServerConfigId() {
      // A downloaded copy keeps its own server: its bookmarks are queued for that server, not the active one
      return this.currentPlaybackSession?.localLibraryItem?.serverConnectionConfigId || null
    },
    isIos() {
      return this.$platform === 'ios'
    },
    currentPlaybackSession() {
      return this.$store.state.currentPlaybackSession
    },
    playbackQueue() {
      return this.$store.state.playbackQueue
    },
    queueActionTitle() {
      const entry = this.queueActionTarget?.entry
      return entry ? entry.displayTitle || queueItemDisplay(entry).title : ''
    },
    queueActionItems() {
      const items = [
        { text: this.$strings.LabelPlayNext, value: 'playNext', icon: 'playlist_play' },
        { text: this.$strings.LabelAddToQueue, value: 'queueAdd', icon: 'queue_music' }
      ]
      if (this.queueActionTarget?.playlistItem) {
        // Adding writes to the server: offline the item stays visible, disabled and labeled
        const offline = this.$store.getters.getIsServerOnline ? {} : { disabled: true, subtext: this.$strings.LabelRequiresServer }
        items.push({ text: this.$strings.LabelAddToPlaylist, value: 'playlist', icon: 'playlist_add', ...offline })
      }
      return items
    }
  },
  watch: {
    currentPlaybackSession() {
      // Sessions arrive on native advancement, including after background playback.
      this.onPlaybackEnded()
      this.setSessionServerIds()
    },
    '$store.state.activeServerConfigId'() {
      // Known late on a cold start (or switched): a downloaded copy playing may now be, or no longer be, the active
      // server's. A stream keeps the ids it started with
      if (this.currentPlaybackSession?.localLibraryItem) this.setSessionServerIds()
    },
    '$store.state.user.mediaProgress'() {
      this.pruneAutoQueue()
    },
    '$store.state.globals.localMediaProgress'() {
      this.pruneAutoQueue()
    }
  },
  methods: {
    /** The playing session's server ids; none for a copy of another saved server, which mean nothing to the active one. */
    setSessionServerIds() {
      const session = this.currentPlaybackSession
      const copyServer = session?.localLibraryItem?.serverConnectionConfigId
      const foreignCopy = !!session?.localLibraryItem && copyServer !== this.$store.state.activeServerConfigId
      this.serverLibraryItemId = foreignCopy ? null : session?.libraryItemId || null
      this.serverEpisodeId = foreignCopy ? null : session?.episodeId || null
    },
    /**
     * The server ids of what started playing, both from one source. A downloaded copy of the active server knows its
     * own (the session's ids, from LocalLibraryItem.libraryItemId) when the page could not tell them, e.g. offline on
     * a cold start. A copy of another saved server gets none: its ids mean nothing to the active server.
     */
    setServerIds(libraryItemId, episodeId, serverLibraryItemId, serverEpisodeId) {
      let ids = [null, null]
      if (!libraryItemId.startsWith('local')) {
        ids = [libraryItemId, episodeId && !episodeId.startsWith('local') ? episodeId : serverEpisodeId]
      } else if (serverLibraryItemId) {
        ids = [serverLibraryItemId, serverEpisodeId]
      } else {
        const session = this.currentPlaybackSession
        const copy = session?.localLibraryItem
        const ownCopy = copy?.id === libraryItemId && !!copy.serverConnectionConfigId && copy.serverConnectionConfigId === this.$store.state.activeServerConfigId
        if (ownCopy) ids = [session.libraryItemId || null, session.episodeId || null]
      }
      this.serverLibraryItemId = ids[0]
      this.serverEpisodeId = ids[1] || null
    },
    showBookmarks() {
      this.showBookmarksModal = true
    },
    selectBookmark(bookmark) {
      this.showBookmarksModal = false
      if (!bookmark || isNaN(bookmark.time)) return
      const bookmarkTime = Number(bookmark.time)
      if (this.$refs.audioPlayer) {
        this.$refs.audioPlayer.seek(bookmarkTime)
      }
    },
    onSleepTimerEnded({ value: currentPosition }) {
      this.isSleepTimerRunning = false
      if (currentPosition) {
        console.log('Sleep Timer Ended Current Position: ' + currentPosition)
      }
    },
    onSleepTimerSet(payload) {
      const { value: sleepTimeRemaining, isAuto } = payload
      console.log('SLEEP TIMER SET', JSON.stringify(payload))
      if (sleepTimeRemaining === 0) {
        console.log('Sleep timer canceled')
        this.isSleepTimerRunning = false
      } else {
        this.isSleepTimerRunning = true
      }

      this.isAutoSleepTimer = !!isAuto
      this.sleepTimeRemaining = sleepTimeRemaining
    },
    showSleepTimer() {
      if (this.$refs.audioPlayer && this.$refs.audioPlayer.currentChapter) {
        this.currentEndOfChapterTime = Math.floor(this.$refs.audioPlayer.currentChapter.end)
      } else {
        this.currentEndOfChapterTime = 0
      }
      this.showSleepTimerModal = true
    },
    async selectSleepTimeout({ time, isChapterTime }) {
      console.log('Setting sleep timer', time, isChapterTime)
      var res = await AbsAudioPlayer.setSleepTimer({ time: String(time), isChapterTime })
      if (!res.success) {
        return this.$toast.error('Sleep timer did not set, invalid time')
      }
    },
    increaseSleepTimer() {
      // Default time to increase = 5 min
      AbsAudioPlayer.increaseSleepTime({ time: '300000' })
    },
    decreaseSleepTimer() {
      AbsAudioPlayer.decreaseSleepTime({ time: '300000' })
    },
    async cancelSleepTimer() {
      console.log('Canceling sleep timer')
      await AbsAudioPlayer.cancelSleepTimer()
    },
    streamClosed() {
      console.log('Stream Closed')
    },
    streamProgress(data) {
      if (!data.numSegments) return
      const chunks = data.chunks
      if (this.$refs.audioPlayer) {
        this.$refs.audioPlayer.setChunksReady(chunks, data.numSegments)
      }
    },
    streamReady() {
      console.log('[StreamContainer] Stream Ready')
      if (this.$refs.audioPlayer) {
        this.$refs.audioPlayer.setStreamReady()
      }
    },
    streamReset({ streamId, startTime }) {
      console.log('received stream reset', streamId, startTime)
      if (this.$refs.audioPlayer) {
        if (this.stream && this.stream.id === streamId) {
          this.$refs.audioPlayer.resetStream(startTime)
        }
      }
    },
    updatePlaybackSpeed(speed) {
      if (this.$refs.audioPlayer) {
        console.log(`[AudioPlayerContainer] Update Playback Speed: ${speed}`)
        this.$refs.audioPlayer.setPlaybackSpeed(speed)
      }
    },
    changePlaybackSpeed(speed) {
      console.log(`[AudioPlayerContainer] Change Playback Speed: ${speed}`)
      this.$store.dispatch('user/updateUserSettings', { playbackRate: speed })
    },
    settingsUpdated(settings) {
      console.log(`[AudioPlayerContainer] Settings Update | PlaybackRate: ${settings.playbackRate}`)
      this.playbackSpeed = settings.playbackRate
      if (this.$refs.audioPlayer && this.$refs.audioPlayer.currentPlaybackRate !== settings.playbackRate) {
        console.log(`[AudioPlayerContainer] PlaybackRate Updated: ${this.playbackSpeed}`)
        this.$refs.audioPlayer.setPlaybackSpeed(this.playbackSpeed)
      }

      if (settings.podcastAutoplayNext === false) {
        this.dropPendingPodcastQueue()
        this.pruneAutoQueue(true)
      }

      // Settings have been loaded (at least once, so it's safe to kickoff onReady)
      if (!this.settingsLoaded) {
        this.settingsLoaded = true
        this.notifyOnReady()
      }
    },
    closeStreamOnly() {
      // If user logs out or disconnects from server and not playing local
      if (this.$refs.audioPlayer && !this.$refs.audioPlayer.isLocalPlayMethod) {
        this.$refs.audioPlayer.closePlayback()
      }
    },
    castLocalItem() {
      if (!this.serverLibraryItemId) {
        this.$toast.error(`Cannot cast locally downloaded media`)
      } else {
        // Change to server library item
        this.playServerLibraryItemAndCast(this.serverLibraryItemId, this.serverEpisodeId)
      }
    },
    async playServerLibraryItemAndCast(libraryItemId, episodeId) {
      this.$store.commit('clearPlaybackQueue')
      if (this.$platform === 'android') await AbsAudioPlayer.clearPlaylistQueue()
      var playbackRate = 1
      if (this.$refs.audioPlayer) {
        playbackRate = this.$refs.audioPlayer.currentPlaybackRate || 1
      }
      // A cast device cannot play a file on the phone: stream even when the book is downloaded
      AbsAudioPlayer.prepareLibraryItem({ libraryItemId, episodeId, playWhenReady: false, playbackRate, forceStream: true })
        .then((data) => {
          if (data.error) {
            const errorMsg = data.error || 'Failed to play'
            this.$toast.error(errorMsg)
          } else {
            console.log('Library item play response', JSON.stringify(data))
            AbsAudioPlayer.requestSession()
          }
        })
        .catch((error) => {
          console.error('Failed', error)
          this.$toast.error('Failed to play')
        })
    },
    // Up Next display for a queue the native player holds without this UI having set it (queueDisplayFromNative):
    // the saved display copy is reused only if it still describes exactly the native queue (it may have advanced or
    // been restored in the background). `generation` is the store's queue generation when the native state was
    // requested: any queue set or cleared since then (a newer Play, Close, an edit) wins over this older answer.
    async restoreQueueDisplay(native, session, generation, origin) {
      if (this.$store.state.playbackQueue || this.preparingPlayback || !native?.items?.length) return
      const saved = await this.$localStore.getPlaybackQueue()
      if (this.$store.state.playbackQueue || this.preparingPlayback || this.$store.state.playbackQueueGeneration !== generation) return
      const { queue, reason } = queueDisplayFromNative(saved, native, session)
      if (!queue) {
        console.log(`[AudioPlayerContainer] Native queue not shown in Up Next (${origin}): ${reason}`)
        this.$diag.debug('AudioPlayerContainer', `Up Next display not restored (${origin}): ${reason}`)
        return
      }
      console.log('[AudioPlayerContainer] Restored queue display from native queue', queue.currentIndex)
      this.$diag.debug('AudioPlayerContainer', `Up Next display restored from native queue (${origin}, ${native.items.length} items, index ${queue.currentIndex})`)
      this.$store.commit('setPlaybackQueue', queue)
    },
    // The UI started while a native session already existed (AudioPlayer.reattachNativePlayback)
    async nativePlaybackReattached(state) {
      await this.restoreQueueDisplay(state?.queue, state?.playbackSession || null, this.$store.state.playbackQueueGeneration, 'reattach')
    },
    // The native player prepared a session while this UI was open. A Play from this UI sets or clears the queue first,
    // so this only matters for sessions native prepared on its own: a widget, headset or notification Play that
    // restored the last session and its queue after the process had been stopped (e.g. after inactivity or an update).
    async nativePlaybackSessionPrepared(session) {
      if (this.$platform !== 'android' || this.$store.state.playbackQueue || this.preparingPlayback) return
      const generation = this.$store.state.playbackQueueGeneration
      let native
      try {
        native = await AbsAudioPlayer.getPlaylistQueue()
      } catch (error) {
        console.error('[AudioPlayerContainer] Failed to read native queue', error)
        return
      }
      // Another session arrived while the queue was read: that one's own event decides
      if (session?.id && this.$store.state.currentPlaybackSession?.id && this.$store.state.currentPlaybackSession.id !== session.id) return
      await this.restoreQueueDisplay(native, session, generation, 'session')
    },
    async onPlaybackEnded() {
      const queue = this.$store.state.playbackQueue
      if (!queue || this.$platform !== 'android') return
      try {
        const native = await AbsAudioPlayer.getPlaylistQueue()
        // A newer play request must not be overwritten by an old bridge response.
        if (this.$store.state.playbackQueue !== queue) return
        if (!native.items.length) this.$store.commit('clearPlaybackQueue')
        else if (nativeQueueMatches(native.items, queue.items)) {
          this.$store.commit('setPlaybackQueue', { ...queue, currentIndex: native.currentIndex })
        }
      } catch (error) {
        console.error('Failed to read playback queue', error)
      }
    },
    // Queue edits run one at a time. Each reads the native queue and the store when it starts, never when it was asked
    // for, so two quick edits cannot both build on the same old queue and lose one. A failed edit settles the chain too.
    runQueueMutation(task) {
      const run = (this.queueMutationTail || Promise.resolve()).then(task)
      this.queueMutationTail = run.catch(() => {})
      return run
    },
    // The queue an insert builds on when the UI has none: what native holds for the playing session, else a new one
    // made of the playing session alone. `synthesized` queues have nothing in native to compare with.
    async queueForInsert(native, session) {
      if (native?.items?.length) {
        await this.restoreQueueDisplay(native, session, this.$store.state.playbackQueueGeneration, 'queue-action')
        if (this.$store.state.playbackQueue) return { queue: this.$store.state.playbackQueue, synthesized: false }
        const adopted = queueFromNativeForSession(native, session)
        if (adopted) return { queue: adopted, synthesized: false }
      }
      return { queue: { sourceType: 'adhoc', sourceId: null, items: [sessionToQueueItem(session)], currentIndex: 0 }, synthesized: true }
    },
    // Single choke point for reorder/remove/append/insert. `build(queue)` gets the queue as it is right now and returns
    // the new item list, or null for no change. Native is never written with a stale index: if it advanced meanwhile the
    // display is resynced and the edit is refused, or retried once when `retryOnAdvance` (inserts have no stale intent).
    mutateQueue(build, { adoptSession = false, retryOnAdvance = false, silent = false } = {}) {
      return this.runQueueMutation(async () => {
        if (this.$platform !== 'android') return false
        try {
          for (let attempt = 0; ; attempt++) {
            const native = await withTimeout(AbsAudioPlayer.getPlaylistQueue(), this.queueBridgeTimeoutMs)
            let queue = this.$store.state.playbackQueue
            let synthesized = false
            if (!queue && adoptSession && this.currentPlaybackSession) {
              const base = await this.queueForInsert(native, this.currentPlaybackSession)
              queue = base.queue
              synthesized = base.synthesized
            }
            if (!queue) return false
            // A native auto-advance raced this edit - resync instead of writing over it.
            if (!synthesized && (native.currentIndex !== queue.currentIndex || native.items.length <= queue.currentIndex)) {
              await this.onPlaybackEnded()
              if (retryOnAdvance && attempt === 0) continue
              if (!silent) this.$toast.error('Queue changed, try again')
              return false
            }
            const newItems = build(queue)
            if (!newItems) return false
            const stored = this.$store.state.playbackQueue
            await withTimeout(AbsAudioPlayer.setPlaylistQueue({ items: nativeQueueItems(newItems, this.nativeQueueServerConfigId()), currentIndex: queue.currentIndex }), this.queueBridgeTimeoutMs)
            // A play request or Close may have cleared or replaced the queue while native was writing
            if (stored && this.$store.state.playbackQueue?.items !== stored.items) return false
            this.$store.commit('setPlaybackQueue', { ...queue, items: newItems })
            return true
          }
        } catch (error) {
          console.error('[AudioPlayerContainer] Failed to mutate playback queue', error)
          if (!silent) this.$toast.error('Failed to update queue')
          return false
        }
      })
    },
    reorderQueue(newUpcomingOrder) {
      return this.mutateQueue((queue) => queue.items.slice(0, queue.currentIndex + 1).concat(newUpcomingOrder))
    },
    removeFromQueue(item) {
      const key = queueItemKeyOf(item)
      return this.mutateQueue((queue) => queue.items.filter((queueItem, index) => index <= queue.currentIndex || queueItemKeyOf(queueItem) !== key))
    },
    // Play Next ('next') and Add to Queue ('end') for one audiobook or episode. The playing item, its position, speed
    // and session are never touched: only the queue list changes. With nothing playing the item is simply played.
    async queueSingleItem(item, position) {
      // A queue that waits for the server has no session yet, but it is not "nothing playing"
      if (!this.currentPlaybackSession && !(this.playbackQueue && this.$store.state.playerAwaitingServer)) {
        // Nothing playing - a queue with nothing playing isn't a meaningful state, just play it.
        this.$eventBus.$emit('play-item', queueItemPayload(item))
        return false
      }
      const title = item.displayTitle || queueItemDisplay(item).title
      let duplicate = false
      const done = await this.mutateQueue(
        (queue) => {
          // An episode waiting only because of autoplay moves to where the user wants it
          const items = takeAutoItem(queue.items, queue.currentIndex, item)
          if (isPlayingOrUpcoming(items, queue.currentIndex, item, this.currentPlaybackSession)) {
            duplicate = true
            return null
          }
          return insertQueueItem(items, queue.currentIndex, item, position)
        },
        { adoptSession: true, retryOnAdvance: true }
      )
      if (done) this.$toast.success(this.$getString(position === 'next' ? 'MessageQueuePlayNext' : 'MessageQueueAddedToEnd', [title]))
      else if (duplicate) this.$toast.info(this.$getString('MessageQueueAlreadyQueued', [title]))
      return done
    },
    addSingleItemToQueue(item) {
      return this.queueSingleItem(item, 'end')
    },
    playNextSingleItem(item) {
      return this.queueSingleItem(item, 'next')
    },
    // The shared Play Next / Add to Queue / Add to Playlist menu for any row or card: { entry, playlistItem? }
    showQueueActions(target) {
      this.queueActionTarget = target
      this.showQueueActionsModal = true
    },
    async queueActionSelected(action) {
      const target = this.queueActionTarget
      this.showQueueActionsModal = false
      if (!target) return
      if (action === 'playNext') this.playNextSingleItem(target.entry)
      else if (action === 'queueAdd') this.addSingleItemToQueue(target.entry)
      else if (action === 'playlist' && target.playlistItem && this.$store.getters.getIsServerOnline) {
        // A function resolves the playlist item only when it is chosen (it may need the server)
        const playlistItem = typeof target.playlistItem === 'function' ? await target.playlistItem() : target.playlistItem
        if (!playlistItem) return
        this.$store.commit('globals/setSelectedPlaylistItems', [playlistItem])
        this.$store.commit('globals/setShowPlaylistsAddCreateModal', true)
      }
    },
    async addQueueSourceToQueue(source) {
      if (!this.currentPlaybackSession) {
        this.$eventBus.$emit('play-item', { queueSource: source })
        return
      }
      const queue = this.$store.state.playbackQueue
      const existingItems = queue ? queue.items.filter((item, index) => index <= queue.currentIndex || !item.auto) : [sessionToQueueItem(this.currentPlaybackSession)]
      try {
        const appendItems = await resolveQueueSourceAppendItems(this, source, existingItems)
        if (!appendItems.length) {
          this.$toast.info('Nothing new to add to the queue')
          return
        }
        // Dedupe again against the queue as it is when this edit runs: other edits may have come in meanwhile
        await this.mutateQueue(
          (current) => {
            const have = new Set(current.items.filter((item, index) => index <= current.currentIndex || !item.auto).flatMap(queueEntryKeys))
            const fresh = appendItems.filter((item) => !queueEntryKeys(item).some((key) => have.has(key)))
            if (!fresh.length) return null
            return insertQueueItem(takeAutoItem(current.items, current.currentIndex, fresh), current.currentIndex, fresh, 'end')
          },
          { adoptSession: true, retryOnAdvance: true }
        )
      } catch (error) {
        console.error('[AudioPlayerContainer] Failed to add source to queue', error)
        this.$toast.error(error.message || 'Failed to add to queue')
      }
    },
    async playLibraryItem(payload) {
      if (this.preparingPlayback) return
      this.preparingPlayback = true
      this.dropPendingPodcastQueue()
      try {
        // A podcast source only describes the list to continue with; other sources resolve to ready queue items
        const source = payload.queueSource
        if (source?.sourceType === 'podcast') payload = { ...payload, queueSource: null }
        if (this.$platform === 'android' && payload.episodeId && (!source || source.sourceType === 'podcast')) {
          await this.playPodcastEpisode(payload, source)
        } else {
          // Explicit source context is required, even if the item also occurs in an old queue.
          await this.clearQueues()
          const resolved = await resolvePlaybackQueue(this, payload)
          await this.startLibraryItem(resolved.payload, resolved.queue)
        }
      } catch (error) {
        this.$store.commit('clearPlaybackQueue')
        if (this.$platform === 'android') await AbsAudioPlayer.clearPlaylistQueue().catch((clearError) => console.error('Failed to clear playback queue', clearError))
        this.$store.commit('setPlayerDoneStartingPlayback')
        this.$toast.error(error.message || 'Failed to prepare playback queue')
      } finally {
        this.preparingPlayback = false
      }
    },
    async clearQueues() {
      this.$store.commit('clearPlaybackQueue')
      if (this.$platform === 'android') await AbsAudioPlayer.clearPlaylistQueue()
    },
    async playPodcastEpisode(payload, source) {
      let autoplay = !payload.singleEpisode && this.isPodcastAutoplayOn()
      let request = payload
      if (autoplay && this.$store.state.isCasting && payload.libraryItemId.startsWith('local')) {
        // Only server items can be cast; without both server ids the request stays as it is and plays alone
        const { serverLibraryItemId, serverEpisodeId } = payload
        if (serverLibraryItemId && serverEpisodeId) request = { ...payload, libraryItemId: serverLibraryItemId, episodeId: serverEpisodeId }
        else autoplay = false
      }
      const item = requestQueueItem(request)
      const queue = this.$store.state.playbackQueue
      // Play on the episode already loaded keeps what the user queued after it
      const isCurrent = ['podcast', 'adhoc'].includes(queue?.sourceType) && this.$store.getters.getIsMediaStreaming(request.libraryItemId, request.episodeId) && isSameQueueEntry(queue.items[queue.currentIndex], item)
      if (!isCurrent) await this.clearQueues()

      const token = this.podcastQueueToken
      const start = !isCurrent && autoplay ? { sourceType: 'podcast', sourceId: source?.sourceId || item.libraryItemId, items: [item], currentIndex: 0 } : null
      await this.startLibraryItem(request, start, () => {
        // Not awaited: playback never waits for the episode list
        if (autoplay) this.startPodcastQueue(request, source, token)
        else if (isCurrent) this.pruneAutoQueue(true)
      })
    },
    isPodcastAutoplayOn() {
      return this.$store.getters['user/getUserSetting']('podcastAutoplayNext') !== false
    },
    // Every new play request, queue clear and switching autoplay off makes a list still being loaded stale
    dropPendingPodcastQueue() {
      this.podcastQueueToken = (this.podcastQueueToken || 0) + 1
    },
    watchQueueClear() {
      return this.$store.subscribe(({ type }) => {
        if (type === 'clearPlaybackQueue') this.dropPendingPodcastQueue()
      })
    },
    // The podcast with its episodes, for screens that do not have them; offline only the downloads are known
    async loadPodcastForQueue({ libraryItemId, localLibraryItemId }) {
      const serverId = libraryItemId && !libraryItemId.startsWith('local') ? libraryItemId : null
      const read = (args) =>
        this.$absData
          .getLibraryItem({ id: serverId, ...args })
          .then((answer) => answer?.libraryItem || null)
          .catch(() => null)
      let server = serverId ? await read({}) : null
      if (serverId && !server?.media?.episodes && this.$store.getters.getIsServerOnline) server = await read({ refresh: true, force: true })
      let local = null
      try {
        if (localLibraryItemId) local = await this.$db.getLocalLibraryItem(localLibraryItemId)
        else if (serverId) {
          const copy = await this.$db.getLocalLibraryItemByLId(serverId)
          local = copy && copy.serverConnectionConfigId === this.$store.state.activeServerConfigId ? copy : null
        }
      } catch (error) {
        console.error('[AudioPlayerContainer] Failed to read the downloaded podcast', error)
      }
      if (server?.media?.episodes) return { libraryItem: server, localLibraryItem: local || null, isLocal: false }
      return local ? { libraryItem: local, localLibraryItem: local, isLocal: true } : null
    },
    // Rebuilds what plays after the requested episode; entries the user queued stay ahead of it
    async startPodcastQueue(payload, source, token) {
      const log = (message) => this.$diag.debug('AudioPlayerContainer', `Podcast queue (${source?.libraryItem ? 'page' : 'loaded'}): ${message}`)
      try {
        const isLocal = payload.libraryItemId.startsWith('local')
        const data = source?.libraryItem ? source : await this.loadPodcastForQueue({ libraryItemId: isLocal ? payload.serverLibraryItemId : payload.libraryItemId, localLibraryItemId: isLocal ? payload.libraryItemId : null })
        if (token !== this.podcastQueueToken) return log('dropped, superseded')
        const [selected, ...tail] = data
          ? podcastQueueItems({
              ...data,
              settings: this.$store.state.user.settings,
              getServerProgress: (libraryItemId, episodeId) => this.$store.getters['user/getUserMediaProgress'](libraryItemId, episodeId),
              getLocalProgress: (libraryItemId, episodeId) => this.$store.getters['globals/getLocalMediaProgressById'](libraryItemId, episodeId),
              selectedEpisodeId: payload.serverEpisodeId || payload.episodeId,
              useLocal: !this.$store.state.isCasting
            })
          : []
        const item = requestQueueItem(payload)
        const added = await this.appendAutoItems(token, (queue) => {
          const index = queue.currentIndex
          const current = queue.items[index]
          if (!this.isPodcastAutoplayOn() || !isSameQueueEntry(current, item)) return null
          // The episode's place in the list is unknown: what an earlier list queued no longer applies
          if (!selected) return pruneAutoItems(queue.items, index, { dropAll: true })
          const manual = queue.items.slice(index + 1).filter((entry) => !entry.auto)
          const waiting = new Set([current, ...manual].flatMap(queueEntryKeys))
          // Away from the server only the downloads can follow: the queue would wait on anything else
          const serverAway = ['offline', 'unauthorized'].includes(this.$store.state.serverState)
          const auto = tail.filter((entry) => (!serverAway || entry.localLibraryItem) && !queueEntryKeys(entry).some((key) => waiting.has(key)) && (entry.keepFinished || !this.isQueueItemFinished(entry)))
          // The entry playback started with has only ids; the list supplies its title and cover
          const described = { ...current, displayTitle: current.displayTitle || selected.displayTitle, displayAuthor: current.displayAuthor || selected.displayAuthor, libraryItem: current.libraryItem || selected.libraryItem, localLibraryItem: current.localLibraryItem && (selected.localLibraryItem || current.localLibraryItem) }
          return [...queue.items.slice(0, index), described, ...manual, ...auto]
        })
        log(!data ? 'podcast unavailable' : added ? `${tail.length} episodes follow` : 'nothing written')
        // Progress may have changed while the list was being written
        if (added) await this.pruneAutoQueue()
      } catch (error) {
        console.error('[AudioPlayerContainer] Failed to build the podcast queue', error)
        log(`failed: ${error.message}`)
      }
    },
    appendAutoItems(token, build) {
      return this.mutateQueue((queue) => (token === this.podcastQueueToken ? build(queue) : null), { retryOnAdvance: true, silent: true })
    },
    isQueueItemFinished(item) {
      const key = item.localProgressKey || (item.localLibraryItem && item.localEpisode && { libraryItemId: item.localLibraryItem.id, episodeId: item.localEpisode.id })
      const local = key && this.$store.getters['globals/getLocalMediaProgressById'](key.libraryItemId, key.episodeId)
      const server = item.episodeId && this.$store.getters['user/getUserMediaProgress'](item.libraryItemId, item.episodeId)
      return !!(local?.isFinished || server?.isFinished)
    },
    // Drops waiting automatic entries that were heard meanwhile, or all of them
    pruneAutoQueue(dropAll = false) {
      const queue = this.$store.state.playbackQueue
      if (!queue || this.$platform !== 'android') return
      const build = (current) => pruneAutoItems(current.items, current.currentIndex, { isFinished: (item) => this.isQueueItemFinished(item), dropAll })
      // Progress changes every few seconds: the bridge is only used when there is something to drop
      if (!dropAll && !build(queue)) return
      return this.mutateQueue(build, { retryOnAdvance: true, silent: true })
    },
    async startLibraryItem(payload, queue, onStart) {
      await AbsLogger.info({ tag: 'AudioPlayerContainer', message: `playLibraryItem: Received play request for library item ${payload.libraryItemId} ${payload.episodeId ? `episode ${payload.episodeId}` : ''}` })
      const libraryItemId = payload.libraryItemId
      const episodeId = payload.episodeId
      const startTime = payload.startTime
      const startWhenReady = !payload.paused

      // Native plays a downloaded copy of a server id too; only a stream needs the cellular permission
      const source = await this.resolvePlaybackSource(libraryItemId, episodeId, payload.ino, payload.expectedTracks)
      if (source === 'stream') {
        const hasPermission = await this.checkCellularPermission('streaming')
        if (!hasPermission) {
          this.$store.commit('setPlayerDoneStartingPlayback')
          return
        }
      }

      // When playing local library item and can also play this item from the server
      //   then store the server library item id so it can be used if a cast is made
      const serverLibraryItemId = payload.serverLibraryItemId || null
      const serverEpisodeId = payload.serverEpisodeId || null

      if (source === 'local' && this.$store.state.isCasting) {
        const { value } = await Dialog.confirm({
          title: 'Warning',
          message: `Cannot cast downloaded media items. Confirm to close cast and play on your device.`
        })
        if (!value) {
          this.$store.commit('setPlayerDoneStartingPlayback')
          return
        }
      }

      if (queue) {
        await AbsAudioPlayer.setPlaylistQueue({ items: nativeQueueItems(queue.items, this.nativeQueueServerConfigId()), currentIndex: queue.currentIndex })
        this.$store.commit('setPlaybackQueue', queue)
      }
      onStart?.()

      // if already playing this item then jump to start time
      if (this.$store.getters['getIsMediaStreaming'](libraryItemId, episodeId)) {
        console.log('Already streaming item', startTime)
        if (startTime !== undefined && startTime !== null) {
          // seek to start time
          try {
            await AbsAudioPlayer.seek({ value: startTime })
          } catch (error) {
            console.error('Failed to seek to start time', error)
          }
          // A History entry means "continue from here", so a paused book also starts
          if (payload.playAfterSeek && this.$refs.audioPlayer && !this.$refs.audioPlayer.isPlaying) {
            this.$refs.audioPlayer.play()
          }
        } else if (this.$refs.audioPlayer) {
          // Choosing an ended episode replays it, rather than continuing the queue
          this.$refs.audioPlayer.play({ restartIfEnded: !!episodeId })
        }
        this.$store.commit('setPlayerDoneStartingPlayback')
        return
      }

      this.serverLibraryItemId = null
      this.serverEpisodeId = null

      let playbackRate = 1
      if (this.$refs.audioPlayer) {
        playbackRate = this.$refs.audioPlayer.currentPlaybackRate || 1
      }

      console.log('Called playLibraryItem', libraryItemId)
      const preparePayload = { libraryItemId, episodeId, playWhenReady: startWhenReady, playbackRate }
      if (payload.ino) preparePayload.ino = payload.ino
      if (payload.expectedTracks) preparePayload.expectedTracks = payload.expectedTracks
      if (startTime !== undefined && startTime !== null) preparePayload.startTime = startTime
      return AbsAudioPlayer.prepareLibraryItem(preparePayload)
        .then((data) => {
          if (data.error) {
            this.$store.commit('clearPlaybackQueue')
            if (this.$platform === 'android') AbsAudioPlayer.clearPlaylistQueue()
            const errorMsg = data.error || 'Failed to play'
            this.$toast.error(errorMsg)
          } else if (data.awaitingServer) {
            // The queue waits on this item; what is open (paused) keeps its ids, so its bookmarks stay its own
            this.setSessionServerIds()
            if (data.display) {
              this.$store.commit('setPlayerAwaitingServer', true)
              this.$store.commit('setPlayerAwaitingDisplay', data.display)
            } else if (!this.currentPlaybackSession) {
              this.$toast.info(this.$strings.ToastWaitingForServer)
            }
          } else {
            console.log('Library item play response', JSON.stringify(data))
            this.setServerIds(libraryItemId, episodeId, serverLibraryItemId, serverEpisodeId)
          }
        })
        .catch((error) => {
          this.$store.commit('clearPlaybackQueue')
          if (this.$platform === 'android') AbsAudioPlayer.clearPlaylistQueue()
          console.error('Failed', error)
          this.$toast.error('Failed to play')
        })
        .finally(() => {
          this.$store.commit('setPlayerDoneStartingPlayback')
        })
    },
    // The server a queue item streams from when it names none (no downloaded copy)
    nativeQueueServerConfigId() {
      return this.$store.state.activeServerConfigId || this.$store.getters['user/getServerConnectionConfigId'] || null
    },
    /** 'local', 'stream' or 'broken' as native would play it; without an answer the id decides, as before. */
    async resolvePlaybackSource(libraryItemId, episodeId, ino, expectedTracks) {
      try {
        const request = { libraryItemId, episodeId: episodeId || null, ino: ino || null }
        if (expectedTracks) request.expectedTracks = expectedTracks
        const { source } = await AbsAudioPlayer.resolvePlaybackSource(request)
        if (source) return source
      } catch (error) {
        console.error('[AudioPlayerContainer] Failed to resolve the playback source', error)
      }
      return libraryItemId.startsWith('local') ? 'local' : 'stream'
    },
    pauseItem() {
      if (this.$refs.audioPlayer && this.$refs.audioPlayer.isPlaying) {
        this.$refs.audioPlayer.pause()
      }
    },
    onLocalMediaProgressUpdate(localMediaProgress) {
      console.log('Got local media progress update', localMediaProgress.progress, JSON.stringify(localMediaProgress))
      this.$store.commit('globals/updateLocalMediaProgress', localMediaProgress)
    },
    // Native paused a stream whose server went away and resumes it itself: a label, not an error, and the player stays.
    // A queue that waits on a book sends it as the display; native keeps it while it starts that book
    onAwaitingServer(data) {
      this.$store.commit('setPlayerAwaitingServer', !!data?.awaiting)
      this.$store.commit('setPlayerAwaitingDisplay', data?.display || null)
    },
    // Native stayed on the ended item: the queue index went back, or the queue was dropped
    async onQueueAdvanceStopped({ reason }) {
      if (reason === 'cellular') this.$toast.error(this.$strings.ToastStreamingNotAllowedOnCellular)
      // A seek in the ended item only moved the queue back: the player may well be playing
      if (reason !== 'seek') this.$refs.audioPlayer?.showStopped()
      await this.onPlaybackEnded()
    },
    onMediaPlayerChanged(data) {
      this.$store.commit('setMediaPlayer', data.value)
    },
    onReady() {
      // The UI is reporting elsewhere we are ready
      this.isReady = true
      this.notifyOnReady()
    },
    notifyOnReady() {
      // TODO: was used on iOS to open last played media. May be removed
      if (!this.isIos) return

      // If settings aren't loaded yet, native player will receive incorrect settings
      console.log('Notify on ready... settingsLoaded:', this.settingsLoaded, 'isReady:', this.isReady)
      if (this.settingsLoaded && this.isReady && this.$store.state.isFirstAudioLoad) {
        this.$store.commit('setIsFirstAudioLoad', false) // Only run this once on app launch
        AbsAudioPlayer.onReady()
      }
    },
    playbackTimeUpdate(currentTime) {
      this.$refs.audioPlayer?.seek(currentTime)
    },
    /**
     * Fetch the current user's media progress from the server for a given library item / episode.
     * Returns the server media progress object, or null if the request fails, times out, or the
     * response doesn't match the requested library item.
     *
     * The audio player's loading state is shown while the request is in flight so the user
     * doesn't tap play before we have a chance to update the timestamps. The request timeout
     * is 7 seconds so a slow/unresponsive server doesn't block the user for long.
     */
    async getServerMediaProgressForCurrentSession() {
      if (!this.$store.state.user.user || !this.$store.state.networkConnected) return null
      const libraryItemId = this.currentPlaybackSession?.libraryItemId
      const episodeId = this.currentPlaybackSession?.episodeId
      if (!libraryItemId) return null

      if (this.$refs.audioPlayer?.isCheckingServerProgress) {
        console.log('[AudioPlayerContainer] getServerMediaProgressForCurrentSession: already checking server progress')
        return null
      }

      const url = episodeId ? `/api/me/progress/${libraryItemId}/${episodeId}` : `/api/me/progress/${libraryItemId}`

      this.$refs.audioPlayer?.setIsCheckingServerProgress(true)
      try {
        const data = await this.$nativeHttp.get(url, { connectTimeout: 7000, readTimeout: 7000 })
        if (!data || data.libraryItemId !== libraryItemId) return null
        return data
      } catch (error) {
        console.error('[AudioPlayerContainer] Failed to get server media progress', error)
        return null
      } finally {
        this.$refs.audioPlayer?.setIsCheckingServerProgress(false)
      }
    },
    // The native player's loaded session and live position (AbsAudioPlayer.getCurrentPlaybackState), or null when the
    // platform has none or the call fails, so callers fall back to their previous behaviour
    async getNativePlaybackState() {
      try {
        return (await AbsAudioPlayer.getCurrentPlaybackState()) || null
      } catch (error) {
        return null
      }
    },
    getLocalMediaProgressForCurrentSession() {
      if (!this.currentPlaybackSession) return null
      return this.$store.getters['globals/getLocalMediaProgressById'](this.currentPlaybackSession.localLibraryItem?.id, this.currentPlaybackSession.localEpisodeId)
    },
    /**
     * The server's progress of the downloaded item open in the player, merged natively by the one rule (its Paper copy
     * follows). The paused player moves to the position native holds afterwards, which may come from an earlier sync,
     * unless the device keeps its own (an unsent change or listening session).
     */
    async checkSyncServerProgressWithLocalProgress(localMediaProgress) {
      if (!localMediaProgress) return
      console.log('[AudioPlayerContainer] checkSyncServerProgressWithLocalProgress: checking server media progress for local media item open in player')
      const serverMediaProgress = await this.getServerMediaProgressForCurrentSession()
      if (!serverMediaProgress?.lastUpdate) return

      let result = null
      try {
        result = await this.$absData.applyServerProgress({ progress: serverMediaProgress })
      } catch (error) {
        console.error('[AudioPlayerContainer] Failed to apply the server progress', error)
      }
      if (!result || result.protected) return
      const target = result.applied ? serverMediaProgress.currentTime : result.currentTime
      if (typeof target !== 'number') return
      const shown = this.$refs.audioPlayer?.currentTime ?? localMediaProgress.currentTime
      console.log('[AudioPlayerContainer] checkSyncServerProgressWithLocalProgress: position after the merge', target, 'vs shown', shown, `(applied=${result.applied})`)
      // Under a second apart is the same place (the last tick and the paused player's own position)
      if (!this.$refs.audioPlayer?.isPlaying && Math.abs(target - shown) >= 1) {
        // Use seek() so the native audio player's current session is updated
        this.$refs.audioPlayer.seek(target)
      }
    },
    /**
     * When socket is reconnected after a delay, if a local media item is open in the player (paused)
     * we fetch the server media progress and sync it if it is more recent than the local progress
     *
     * If there is no socket connection we may have missed external progress updates
     */
    async socketReconnected() {
      if (!this.currentPlaybackSession) return
      // dont update timestamps if player is playing
      if (this.$refs.audioPlayer?.isPlaying) return

      if (this.$refs.audioPlayer.isLocalPlayMethod) {
        const localMediaProgress = this.getLocalMediaProgressForCurrentSession()
        if (!localMediaProgress) {
          console.error('[AudioPlayerContainer] socket reconnected: Local media progress not found')
          return
        }

        await this.checkSyncServerProgressWithLocalProgress(localMediaProgress)
      }
    },
    /**
     * When device re-gains focus then refresh the timestamps in the audio player
     * if local item is open then fetch the server media progress and update if more recent
     */
    async deviceFocused(hasFocus) {
      if (hasFocus) await this.onPlaybackEnded()
      if (!this.currentPlaybackSession || !hasFocus) return
      // dont update timestamps if player is playing
      if (this.$refs.audioPlayer?.isPlaying) return

      if (this.$refs.audioPlayer.isLocalPlayMethod) {
        const localMediaProgress = this.getLocalMediaProgressForCurrentSession()
        if (!localMediaProgress) {
          console.error('[AudioPlayerContainer] device visibility: Local media progress not found')
          return
        }

        // Show the native player's live position when it holds this session (it may have moved while the UI was in the
        // background); otherwise the saved local progress as before. Display only: no seek, no progress write
        const { time, source } = refocusDisplayTime(this.currentPlaybackSession, await this.getNativePlaybackState(), localMediaProgress.currentTime)
        console.log('[AudioPlayerContainer] device visibility: found local media progress', localMediaProgress.currentTime, 'showing', source, 'position', time, 'last time in player is', this.currentTime)
        this.$refs.audioPlayer.currentTime = time
        this.$refs.audioPlayer.timeupdate()

        await this.checkSyncServerProgressWithLocalProgress(localMediaProgress)
      } else {
        // server item so fetch server media progress and update player time
        console.log('[AudioPlayerContainer] device visibility: checking server media progress for server media item open in player')
        const data = await this.getServerMediaProgressForCurrentSession()
        if (!data) return
        if (!this.$refs.audioPlayer?.isPlaying) {
          // Another device's newer progress is applied as before; the server position this phone wrote itself is not, so
          // a position the native player moved to while paused (not yet synced) stands and is displayed
          if (!this.refocusServerHandled) this.refocusServerHandled = readRefocusHandled(globalThis.localStorage)
          const decision = refocusServerAction(this.currentPlaybackSession, await this.getNativePlaybackState(), data, this.currentTime, this.refocusServerHandled)
          if (decision.handled) {
            this.refocusServerHandled = decision.handled
            writeRefocusHandled(globalThis.localStorage, decision.handled)
          }
          console.log('[AudioPlayerContainer] device visibility: got server media progress', data.currentTime, 'last time in player is', this.currentTime, 'decision', decision.action, decision.origin || '')
          if (decision.action === 'seek') {
            // Use seek() so the native audio player's current session is updated
            this.$refs.audioPlayer.seek(decision.time)
          } else if (decision.action === 'display') {
            this.$refs.audioPlayer.currentTime = decision.time
            this.$refs.audioPlayer.timeupdate()
          }
        }
      }
    }
  },
  async mounted() {
    // Registered before any await: the child audio player emits this from its own init right after mount
    this.unwatchQueueClear = this.watchQueueClear()
    this.$eventBus.$on('native-playback-reattached', this.nativePlaybackReattached)
    this.$eventBus.$on('native-playback-session', this.nativePlaybackSessionPrepared)
    this.onLocalMediaProgressUpdateListener = await AbsAudioPlayer.addListener('onLocalMediaProgressUpdate', this.onLocalMediaProgressUpdate)
    this.onSleepTimerEndedListener = await AbsAudioPlayer.addListener('onSleepTimerEnded', this.onSleepTimerEnded)
    this.onSleepTimerSetListener = await AbsAudioPlayer.addListener('onSleepTimerSet', this.onSleepTimerSet)
    this.onMediaPlayerChangedListener = await AbsAudioPlayer.addListener('onMediaPlayerChanged', this.onMediaPlayerChanged)
    this.onAwaitingServerListener = await AbsAudioPlayer.addListener('onAwaitingServer', this.onAwaitingServer)
    this.onQueueAdvanceStoppedListener = await AbsAudioPlayer.addListener('onQueueAdvanceStopped', this.onQueueAdvanceStopped)

    this.playbackSpeed = this.$store.getters['user/getUserSetting']('playbackRate')
    console.log(`[AudioPlayerContainer] Init Playback Speed: ${this.playbackSpeed}`)

    this.$eventBus.$on('abs-ui-ready', this.onReady)
    this.$eventBus.$on('play-item', this.playLibraryItem)
    this.$eventBus.$on('pause-item', this.pauseItem)
    this.$eventBus.$on('close-stream', this.closeStreamOnly)
    this.$eventBus.$on('cast-local-item', this.castLocalItem)
    this.$eventBus.$on('user-settings', this.settingsUpdated)
    this.$eventBus.$on('playback-time-update', this.playbackTimeUpdate)
    this.$eventBus.$on('device-focus-update', this.deviceFocused)
    this.$eventBus.$on('socket-reconnected', this.socketReconnected)
    this.$eventBus.$on('playback-ended', this.onPlaybackEnded)
    this.$eventBus.$on('add-to-queue', this.addSingleItemToQueue)
    this.$eventBus.$on('play-next', this.playNextSingleItem)
    this.$eventBus.$on('show-queue-actions', this.showQueueActions)
    this.$eventBus.$on('add-queue-source-to-queue', this.addQueueSourceToQueue)
  },
  beforeDestroy() {
    this.unwatchQueueClear?.()
    this.onLocalMediaProgressUpdateListener?.remove()
    this.onSleepTimerEndedListener?.remove()
    this.onSleepTimerSetListener?.remove()
    this.onMediaPlayerChangedListener?.remove()
    this.onAwaitingServerListener?.remove()
    this.onQueueAdvanceStoppedListener?.remove()

    this.$eventBus.$off('abs-ui-ready', this.onReady)
    this.$eventBus.$off('play-item', this.playLibraryItem)
    this.$eventBus.$off('pause-item', this.pauseItem)
    this.$eventBus.$off('close-stream', this.closeStreamOnly)
    this.$eventBus.$off('cast-local-item', this.castLocalItem)
    this.$eventBus.$off('user-settings', this.settingsUpdated)
    this.$eventBus.$off('playback-time-update', this.playbackTimeUpdate)
    this.$eventBus.$off('device-focus-update', this.deviceFocused)
    this.$eventBus.$off('socket-reconnected', this.socketReconnected)
    this.$eventBus.$off('playback-ended', this.onPlaybackEnded)
    this.$eventBus.$off('add-to-queue', this.addSingleItemToQueue)
    this.$eventBus.$off('play-next', this.playNextSingleItem)
    this.$eventBus.$off('show-queue-actions', this.showQueueActions)
    this.$eventBus.$off('add-queue-source-to-queue', this.addQueueSourceToQueue)
    this.$eventBus.$off('native-playback-reattached', this.nativePlaybackReattached)
    this.$eventBus.$off('native-playback-session', this.nativePlaybackSessionPrepared)
  }
}
</script>
