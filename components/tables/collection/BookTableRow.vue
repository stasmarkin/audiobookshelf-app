<template>
  <div class="group-row w-full px-2 py-2 overflow-hidden relative">
    <nuxt-link v-if="book" :to="itemLink" class="flex items-center w-full">
      <div class="card-artwork h-full relative" :style="{ width: bookWidth + 'px' }">
        <covers-book-cover :library-item="book" :width="bookWidth" :book-cover-aspect-ratio="bookCoverAspectRatio" />
      </div>
      <div class="book-table-content h-full px-2 flex items-center">
        <div class="max-w-full">
          <p class="truncate block text-sm">{{ bookTitle }} <span v-if="localLibraryItem" class="material-symbols text-success text-base align-text-bottom">download_done</span></p>
          <p class="truncate block text-fg-muted text-xs">{{ bookAuthor }}</p>
          <p v-if="media.duration" class="text-xxs text-fg-muted">{{ bookDuration }}</p>
        </div>
      </div>
      <div class="w-8 min-w-8 flex justify-center">
        <button v-if="showPlayBtn" class="row-play-btn w-8 h-8 rounded-full border border-white border-opacity-20 flex items-center justify-center" @click.stop.prevent="playClick">
          <span class="material-symbols text-2xl fill" :class="streamIsPlaying ? '' : 'text-success'">{{ streamIsPlaying ? 'pause' : 'play_arrow' }}</span>
        </button>
      </div>
      <div v-if="canQueue" class="w-12 min-w-12 flex justify-center">
        <button type="button" class="w-12 h-12 rounded-full flex items-center justify-center" :aria-label="$getString('LabelMoreOptionsFor', [bookTitle])" @click.stop.prevent="showMore">
          <span class="material-symbols text-2xl" aria-hidden="true">more_vert</span>
        </button>
      </div>
    </nuxt-link>
  </div>
</template>

<script>
import queueActions from '@/mixins/queueActions'
import { trackCount } from '@/utils/catalogItem'

export default {
  mixins: [queueActions],
  props: {
    collectionId: String,
    queueBooks: Array,
    book: {
      type: Object,
      default: () => {}
    }
  },
  data() {
    return {
      isProcessingReadUpdate: false,
      processingRemove: false
    }
  },
  computed: {
    libraryItemId() {
      return this.book.id
    },
    canQueue() {
      return !!this.book?.id && (!!this.media.numTracks || this.tracks.length > 0)
    },
    localLibraryItem() {
      return this.book.localLibraryItem
    },
    /** As the library cards: a downloaded book opens with its copy, which the item page reads without the server. */
    itemLink() {
      if (this.localLibraryItem) return `/item/${this.libraryItemId}?localLibraryItemId=${this.localLibraryItem.id}`
      return `/item/${this.libraryItemId}`
    },
    media() {
      return this.book.media || {}
    },
    mediaMetadata() {
      return this.media.metadata || {}
    },
    bookTitle() {
      return this.mediaMetadata.title || ''
    },
    bookAuthor() {
      return this.mediaMetadata.authorName || ''
    },
    bookDuration() {
      return this.$elapsedPretty(this.$listeningSeconds(this.media.duration))
    },
    bookCoverAspectRatio() {
      return this.$store.getters['libraries/getBookCoverAspectRatio']
    },
    bookWidth() {
      if (this.bookCoverAspectRatio === 1) return 50
      return 50
    },
    isMissing() {
      return this.book.isMissing
    },
    isInvalid() {
      return this.book.isInvalid
    },
    showPlayBtn() {
      return !this.isMissing && !this.isInvalid && trackCount(this.book) > 0
    },
    playerIsStartingPlayback() {
      // Play has been pressed and waiting for native play response
      return this.$store.state.playerIsStartingPlayback
    },
    isOpenInPlayer() {
      if (this.localLibraryItem && this.$store.getters['getIsMediaStreaming'](this.localLibraryItem.id)) return true
      return this.$store.getters['getIsMediaStreaming'](this.libraryItemId)
    },
    streamIsPlaying() {
      return this.$store.state.playerIsPlaying && this.isOpenInPlayer
    }
  },
  methods: {
    // Play Next / Add to Queue / Add to Playlist for this audiobook, in the player's shared menu
    showMore() {
      this.openQueueActions(this.book)
    },
    async playClick() {
      if (this.playerIsStartingPlayback) return
      await this.$hapticsImpact()

      if (this.streamIsPlaying) {
        this.$eventBus.$emit('pause-item')
        return
      }

      const queueSource = { sourceType: 'collection', sourceId: this.collectionId, books: this.queueBooks }
      this.$store.commit('setPlayerIsStartingPlayback', this.libraryItemId)
      if (this.localLibraryItem) {
        this.$eventBus.$emit('play-item', {
          queueSource,
          libraryItemId: this.localLibraryItem.id,
          serverLibraryItemId: this.libraryItemId
        })
      } else {
        this.$eventBus.$emit('play-item', {
          queueSource,
          libraryItemId: this.libraryItemId
        })
      }
    }
  },
  mounted() {}
}
</script>

<style>
.book-table-content {
  width: calc(100% - 82px);
  max-width: calc(100% - 82px);
}
</style>
