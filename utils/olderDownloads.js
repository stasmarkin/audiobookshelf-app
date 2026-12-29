// What to ask after a preview: 'confirm' and 'missing' open a dialog, 'failed' and 'none' only say something
export function olderDownloadsDialog(preview, bytesPretty) {
  const failedPodcasts = preview.failedPodcasts || 0
  const extra = { missingOnServer: preview.missingOnServer || 0, failedPodcasts }
  if (preview.episodes > 0) {
    if (preview.removeCount > 0) {
      return { kind: 'confirm', messageKey: 'MessageOlderDownloadsConfirm', args: [preview.removeCount, bytesPretty(preview.removeBytes)], ...extra }
    }
    return { kind: 'confirm', messageKey: 'MessageOlderDownloadsAdoptOnly', args: [preview.episodes], ...extra }
  }
  if (preview.missingOnServer > 0) return { kind: 'missing', messageKey: 'MessageOlderDownloadsMissing', args: [], failedPodcasts }
  if (failedPodcasts > 0) return { kind: 'failed', messageKey: 'ToastOlderDownloadsLoadFailed', args: [failedPodcasts] }
  if (preview.inPlayback > 0) return { kind: 'none', messageKey: 'ToastOlderDownloadsInPlayback', args: [preview.inPlayback] }
  return { kind: 'none', messageKey: 'ToastOlderDownloadsNone', args: [] }
}

export function olderDownloadsResult(result, bytesPretty) {
  const done = () => [result.removed, bytesPretty(result.removedBytes)]
  switch (result.errorCode) {
    case 'offline':
      return { messageKey: 'ToastOlderDownloadsOffline', args: [], isError: true }
    case 'busy':
      return { messageKey: 'ToastOlderDownloadsBusy', args: [], isError: true }
    case 'changed':
      return { messageKey: 'ToastOlderDownloadsChanged', args: [], isError: true }
    case 'interrupted':
      return { messageKey: 'ToastOlderDownloadsInterrupted', args: done(), isError: true }
  }
  // These two leave failedPodcasts to a sentence of its own
  if (result.notRemoved > 0) {
    const failedPodcasts = result.failedPodcasts || 0
    if (!result.removed) return { messageKey: 'ToastOlderDownloadsNoneDeleted', args: [result.notRemoved], isError: true, failedPodcasts }
    return { messageKey: 'ToastOlderDownloadsPartlyDeleted', args: [...done(), result.notRemoved], isError: true, failedPodcasts }
  }
  if (!result.removed && result.adopted > 0) {
    return { messageKey: 'ToastOlderDownloadsAdopted', args: [result.adopted], isError: false, failedPodcasts: result.failedPodcasts || 0 }
  }
  if (result.failedPodcasts > 0) {
    return { messageKey: 'ToastOlderDownloadsRemovedWithFailures', args: [...done(), result.failedPodcasts], isError: true }
  }
  return { messageKey: 'ToastOlderDownloadsRemoved', args: done(), isError: false }
}
