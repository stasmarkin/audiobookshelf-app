import { queueEntryForItem } from '@/utils/playbackQueue'
import { isCopyOfActiveServer } from '@/utils/progressTarget'

// Play Next / Add to Queue / Add to Playlist for a card or row. The menu itself lives in AudioPlayerContainer, which owns
// the queue, so a surface only says which item was picked. `playlistItem` (an object, or a function returning one) is
// given only where the item can go to a playlist: the server item and episode, never a download alone.
export default {
  methods: {
    isConnectedToItemServer(libraryItem) {
      if (!libraryItem?.isLocal) return true
      // By saved server, not by session address: that one is empty after a cold start offline
      return isCopyOfActiveServer(libraryItem, this.$store.state.activeServerConfigId)
    },
    openQueueActions(libraryItem, episode = null, playlistItem = undefined) {
      const entry = queueEntryForItem(libraryItem, episode, this.isConnectedToItemServer(libraryItem))
      if (!entry.libraryItemId) return
      if (playlistItem === undefined) playlistItem = libraryItem && !libraryItem.isLocal ? { libraryItem, episode } : null
      this.$eventBus.$emit('show-queue-actions', { entry, playlistItem })
    }
  }
}
