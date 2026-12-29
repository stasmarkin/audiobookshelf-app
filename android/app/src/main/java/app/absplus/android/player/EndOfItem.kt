package app.absplus.android.player

import app.absplus.android.data.StreamingUsingCellularSetting

enum class EndOfItemAction { ADVANCE, ADVANCE_PAUSED, STOP, ANDROID_AUTO_NEXT, NONE }

fun endOfItemAction(queueSize: Int, queueIndex: Int, sleepAtItemEnd: Boolean, isAndroidAuto: Boolean, isPodcastEpisode: Boolean): EndOfItemAction = when {
  sleepAtItemEnd -> if (queueIndex + 1 < queueSize) EndOfItemAction.ADVANCE_PAUSED else EndOfItemAction.STOP
  // Android Auto's own next episode only without a queue, or two items would start
  queueSize > 0 -> EndOfItemAction.ADVANCE
  isAndroidAuto && isPodcastEpisode -> EndOfItemAction.ANDROID_AUTO_NEXT
  else -> EndOfItemAction.NONE
}

/** Whether a queued item may be streamed without asking; nobody can be asked while the screen is off. */
fun mayStreamNext(isCellular: Boolean, setting: StreamingUsingCellularSetting, endedWasStreamed: Boolean): Boolean =
  !isCellular || when (setting) {
    StreamingUsingCellularSetting.ALWAYS -> true
    StreamingUsingCellularSetting.NEVER -> false
    StreamingUsingCellularSetting.ASK -> endedWasStreamed
  }
