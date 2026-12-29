<template>
  <div class="flex h-full px-1 overflow-hidden">
    <covers-book-cover class="card-artwork" :class="{ 'opacity-50': notAvailableOffline }" :library-item="libraryItem" :width="coverWidth" :book-cover-aspect-ratio="bookCoverAspectRatio" />
    <div class="grow px-2 audiobookSearchCardContent">
      <p class="truncate text-sm">{{ title }}</p>
      <p v-if="subtitle" class="truncate text-xs text-gray-300">{{ subtitle }}</p>
      <p class="text-xs text-gray-200 truncate">{{ $getString('LabelByAuthor', [authorName]) }}</p>
      <p v-if="notAvailableOffline" class="not-offline-badge text-xs text-warning truncate">{{ $strings.LabelNotAvailableOffline }}</p>
    </div>
    <button v-if="canQueue" type="button" class="flex items-center justify-center w-12 min-w-12 h-12 rounded-full self-center" :aria-label="moreLabel" @click.stop.prevent="showMore">
      <span class="material-symbols text-2xl" aria-hidden="true">more_vert</span>
    </button>
  </div>
</template>

<script>
import queueActions from '@/mixins/queueActions'
import requiresServer from '@/mixins/requiresServer'

export default {
  mixins: [requiresServer, queueActions],
  props: {
    libraryItem: {
      type: Object,
      default: () => {}
    },
    search: String,
    /** The downloaded copy of this server item on the active server, if any. */
    localLibraryItem: {
      type: Object,
      default: null
    }
  },
  data() {
    return {}
  },
  computed: {
    bookCoverAspectRatio() {
      return this.$store.getters['libraries/getBookCoverAspectRatio']
    },
    coverWidth() {
      if (this.bookCoverAspectRatio === 1) return 50 * 1.2
      return 50
    },
    media() {
      return this.libraryItem ? this.libraryItem.media || {} : {}
    },
    mediaMetadata() {
      return this.media.metadata || {}
    },
    mediaType() {
      return this.libraryItem ? this.libraryItem.mediaType : null
    },
    isPodcast() {
      return this.mediaType === 'podcast'
    },
    moreLabel() {
      return this.$getString('LabelMoreOptionsFor', [this.title])
    },
    canQueue() {
      return !!this.libraryItem?.id && !this.isPodcast && (this.media.numTracks === undefined || this.media.numTracks > 0)
    },
    title() {
      return this.mediaMetadata.title || 'No Title'
    },
    subtitle() {
      return this.mediaMetadata.subtitle
    },
    authorName() {
      if (this.isPodcast) return this.mediaMetadata.author
      return this.mediaMetadata.authorName
    },
    /** Offline, a server item without a downloaded copy cannot be played (its page opens from the replica). */
    notAvailableOffline() {
      return this.isNotAvailableOffline(this.libraryItem, this.localLibraryItem)
    }
  },
  methods: {
    // Play Next / Add to Queue / Add to Playlist for this audiobook (a podcast here is a series, not one episode)
    showMore() {
      this.openQueueActions(this.libraryItem)
    }
  },
  mounted() {}
}
</script>

<style>
.audiobookSearchCardContent {
  width: calc(100% - 80px);
  display: flex;
  flex-direction: column;
  justify-content: center;
}
</style>
