import { registerPlugin, WebPlugin } from '@capacitor/core'

class AbsDownloaderWeb extends WebPlugin {
  constructor() {
    super()
  }

  async getDownloadQueue() {
    return { items: [] }
  }

  async retryDownload() {
    return { errorCode: 'notFound' }
  }

  async removeDownload() {
    return { errorCode: 'notFound' }
  }

  async checkAutoDownloads(_options) {
    return { status: 'disabled' }
  }

  async getDownloadsStorage() {
    return { usedBytes: 0, skippedForLimit: 0, skippedAtLimitGb: null, olderEpisodes: 0, olderBytes: 0 }
  }

  async previewOlderDownloads() {
    return { token: '', episodes: 0, removeCount: 0, removeBytes: 0, missingOnServer: 0, inPlayback: 0, failedPodcasts: 0 }
  }

  async cleanUpOlderDownloads(_options) {
    return { removed: 0, removedBytes: 0, failedPodcasts: 0, adopted: 0, notRemoved: 0 }
  }

  async getPodcastAutoDownload() {
    return { enabled: 'DEFAULT', keepCount: null }
  }

  async setPodcastAutoDownload() {
    return {}
  }

  async getAutoDownloadedEpisodes() {
    return { episodeIds: [] }
  }
}

const AbsDownloader = registerPlugin('AbsDownloader', {
  web: () => new AbsDownloaderWeb()
})

export { AbsDownloader }
