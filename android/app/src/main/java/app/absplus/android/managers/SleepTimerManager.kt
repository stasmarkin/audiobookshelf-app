package app.absplus.android.managers

import app.absplus.android.diagnostics.DLog
import android.content.Context
import android.media.MediaPlayer
import android.os.*
import android.util.Log
import app.absplus.android.R
import app.absplus.android.device.DeviceManager
import app.absplus.android.player.PlayerNotificationService
import app.absplus.android.player.SLEEP_TIMER_WAKE_UP_EXPIRATION
import app.absplus.android.plugins.AbsLogger
import java.util.*
import kotlin.concurrent.schedule
import kotlin.math.roundToInt

const val SLEEP_TIMER_CHIME_SOUND_VOLUME = 0.7f
// An end-of-chapter timer this close to the duration stops at the end of the item
private const val ITEM_END_TOLERANCE_MS = 1500L

class SleepTimerManager
constructor(private val playerNotificationService: PlayerNotificationService) {
  private val tag = "SleepTimerManager"

  private var sleepTimerTask: TimerTask? = null
  private var sleepTimerRunning: Boolean = false
  private var sleepTimerEndTime: Long = 0L
  private var sleepTimerLength: Long = 0L
  private var sleepTimerElapsed: Long = 0L
  private var sleepTimerFinishedAt: Long = 0L
  private var isAutoSleepTimer: Boolean = false // When timer was auto-set
  private var autoTimerDisabled: Boolean = false // Disable until out of auto timer period
  private var sleepTimerSessionId: String = ""
  private val warning = SleepTimerWarning()
  // A tick already posted to the main looper still runs after its TimerTask is canceled
  private var timerGeneration = 0
  // Session and end time of an item the timer already stopped at: Play must not arm it on that end again
  private var reachedItemEnd: Pair<String, Long>? = null

  /**
   * Gets the current time from the player notification service.
   * @return Long - the current time in milliseconds.
   */
  private fun getCurrentTime(): Long {
    return playerNotificationService.getCurrentTime()
  }

  /**
   * Gets the duration of the current playback.
   * @return Long - the duration in milliseconds.
   */
  private fun getDuration(): Long {
    return playerNotificationService.getDuration()
  }

  /**
   * Checks if the player is currently playing.
   * @return Boolean - true if the player is playing, false otherwise.
   */
  private fun getIsPlaying(): Boolean {
    return playerNotificationService.currentPlayer.isPlaying
  }

  /**
   * Gets the playback speed of the player.
   * @return Float - the playback speed.
   */
  private fun getPlaybackSpeed(): Float {
    return playerNotificationService.currentPlayer.playbackParameters.speed
  }

  /**
   * Sets the volume of the player.
   * @param volume Float - the volume level to set.
   */
  private fun setVolume(volume: Float) {
    playerNotificationService.currentPlayer.volume = volume
  }

  /** Pauses the player. */
  private fun pause() {
    playerNotificationService.currentPlayer.pause()
  }

  /** Plays the player. */
  private fun play() {
    playerNotificationService.currentPlayer.play()
  }

  /**
   * Gets the remaining time of the sleep timer in seconds.
   * @param speed Float - the playback speed of the player, default value is 1.
   * @return Int - the remaining time in seconds.
   */
  private fun getSleepTimerTimeRemainingSeconds(speed: Float = 1f): Int {
    if (sleepTimerEndTime == 0L && sleepTimerLength > 0) { // For regular timer
      return SleepTimerWarning.remainingSeconds(sleepTimerLength, sleepTimerElapsed)
    }
    // For chapter end timer
    if (sleepTimerEndTime <= 0) return 0
    return SleepTimerWarning.remainingSecondsTo(sleepTimerEndTime, getCurrentTime(), speed)
  }

  /**
   * Sets the sleep timer.
   * @param time Long - the time to set the sleep timer for. When 0L, use end of chapter/track time.
   * @param explicitEnd Long? - end time to use for an end of chapter timer instead of the current chapter end.
   * @return Boolean - true if the sleep timer was set successfully, false otherwise.
   */
  private fun setSleepTimer(time: Long, explicitEnd: Long? = null): Boolean {
    DLog.d(tag, "Setting Sleep Timer for $time")
    sleepTimerTask?.cancel()
    sleepTimerRunning = true
    sleepTimerFinishedAt = 0L
    sleepTimerElapsed = 0L
    warning.reset()
    val generation = ++timerGeneration
    setVolume(1f)

    if (time == 0L) {
      // Get the current chapter time and set the sleep timer to the end of the chapter
      val chapterEndTime = explicitEnd ?: this.getChapterEndTime()

      if (chapterEndTime == null) {
        DLog.e(tag, "Setting sleep timer to end of chapter/track but there is no current session")
        clearSleepTimer()
        return false
      }

      val currentTime = getCurrentTime()
      if (currentTime > chapterEndTime) {
        DLog.d(tag, "Invalid sleep timer - time is already past chapter time $chapterEndTime")
        clearSleepTimer()
        return false
      }

      sleepTimerEndTime = chapterEndTime

      if (sleepTimerEndTime > getDuration()) {
        sleepTimerEndTime = getDuration()
      }
    } else {
      sleepTimerEndTime = 0L
    }

    // Set sleep timer length. Will be 0L if using chapter end time
    sleepTimerLength = time

    // Register shake sensor
    playerNotificationService.registerSensor()

    playerNotificationService.clientEventEmitter?.onSleepTimerSet(
            getSleepTimerTimeRemainingSeconds(getPlaybackSpeed()),
            isAutoSleepTimer
    )

    sleepTimerTask =
            Timer("SleepTimer", false).schedule(0L, 1000L) {
              Handler(Looper.getMainLooper()).post { if (generation == timerGeneration) tick() }
            }
    return true
  }

  /** One second of the running timer. */
  internal fun tick() {
    // A tick posted just before the timer was cleared must not finish it again
    if (!sleepTimerRunning || !getIsPlaying()) return
    sleepTimerElapsed += 1000L

    val sleepTimeSecondsRemaining = getSleepTimerTimeRemainingSeconds(getPlaybackSpeed())
    DLog.v(tag, "Timer Elapsed $sleepTimerElapsed | Sleep TIMER time remaining $sleepTimeSecondsRemaining s")

    if (sleepTimeSecondsRemaining > 0) {
      playerNotificationService.clientEventEmitter?.onSleepTimerSet(sleepTimeSecondsRemaining, isAutoSleepTimer)
    }

    if (sleepTimeSecondsRemaining == 30 && sleepTimerElapsed > 1 && DeviceManager.deviceData.deviceSettings?.enableSleepTimerAlmostDoneChime == true) {
      playChimeSound()
    }

    if (warning.onTick(isHeadsetExtendEnabled(), sleepTimerElapsed, sleepTimeSecondsRemaining) { hasExtensionRoom() }) {
      playChimeSound()
    }

    if (sleepTimeSecondsRemaining <= 0) {
      DLog.d(tag, "Sleep Timer Pausing Player on Chapter")
      playerNotificationService.mediaProgressSyncer.markNextPauseAsSleepTimer()
      pause()
      finishSleepTimer()
    } else if (sleepTimeSecondsRemaining <= 60 && DeviceManager.deviceData.deviceSettings?.disableSleepTimerFadeOut != true) {
      // Start fading out audio down to 10% volume
      val percentToReduce = 1 - (sleepTimeSecondsRemaining / 60F)
      val volume = 1f - (percentToReduce * 0.9f)
      DLog.v(tag, "SLEEP VOLUME FADE $volume | ${sleepTimeSecondsRemaining}s remaining")
      setVolume(volume)
    } else {
      setVolume(1f)
    }
  }

  /** Whether the running timer stops at the end of what is playing. */
  fun isAtItemEnd(): Boolean = sleepTimerRunning && sleepTimerEndTime > 0L && sleepTimerEndTime >= getDuration() - ITEM_END_TOLERANCE_MS

  /** The item ended before a tick could stop at its end. */
  fun finishAtItemEnd() {
    pause()
    finishSleepTimer()
  }

  private fun finishSleepTimer() {
    if (isAtItemEnd()) reachedItemEnd = playerNotificationService.currentPlaybackSession?.id?.let { it to sleepTimerEndTime }
    playerNotificationService.clientEventEmitter?.onSleepTimerEnded(getCurrentTime())
    clearSleepTimer()
    sleepTimerFinishedAt = System.currentTimeMillis()
  }

  private fun isAfterReachedItemEnd() = reachedItemEnd?.first != null && reachedItemEnd?.first == playerNotificationService.currentPlaybackSession?.id

  // An end-of-chapter timer (length 0) set now would stop at the item end that already stopped playback
  private fun wouldStopAtReachedEnd(length: Long): Boolean {
    val end = reachedItemEnd?.second ?: return false
    if (length != 0L || !isAfterReachedItemEnd()) return false
    return (getChapterEndTime() ?: end) >= end - ITEM_END_TOLERANCE_MS
  }

  /**
   * Sets a manual sleep timer.
   * @param playbackSessionId String - the playback session ID.
   * @param time Long - the time to set the sleep timer for.
   * @param isChapterTime Boolean - true if the time is for the end of a chapter, false otherwise.
   * @return Boolean - true if the sleep timer was set successfully, false otherwise.
   */
  fun setManualSleepTimer(playbackSessionId: String, time: Long, isChapterTime: Boolean): Boolean {
    sleepTimerSessionId = playbackSessionId
    reachedItemEnd = null
    isAutoSleepTimer = false
    if (isChapterTime) {
      DLog.d(tag, "Setting manual sleep timer for end of chapter")
      return setSleepTimer(0L)
    } else {
      DLog.d(tag, "Setting manual sleep timer for $time")
      return setSleepTimer(time)
    }
  }

  /** Clears the sleep timer. */
  private fun clearSleepTimer() {
    timerGeneration++
    sleepTimerTask?.cancel()
    sleepTimerTask = null
    sleepTimerEndTime = 0
    sleepTimerRunning = false
    playerNotificationService.unregisterSensor()

    setVolume(1f)
  }

  /**
   * Gets the sleep timer end time.
   * @return Long - the sleep timer end time in milliseconds.
   */
  fun getSleepTimerTime(): Long {
    return sleepTimerEndTime
  }

  /** Cancels the sleep timer. */
  fun cancelSleepTimer() {
    DLog.d(tag, "Canceling Sleep Timer")

    if (isAutoSleepTimer) {
      DLog.i(tag, "Disabling auto sleep timer for this time period")
      autoTimerDisabled = true
    }

    clearSleepTimer()
    playerNotificationService.clientEventEmitter?.onSleepTimerSet(0, false)
  }

  private fun isHeadsetExtendEnabled(): Boolean =
          DeviceManager.deviceData.deviceSettings?.enableSleepTimerHeadsetExtend == true

  /** Whether a headset media button press now should extend the timer instead of acting. */
  fun canExtendFromWarning(): Boolean {
    // Checked before the rest: every hardware media key asks, and the remaining time reads the player
    if (!isHeadsetExtendEnabled() || !sleepTimerRunning) return false
    return warning.canExtend(
            true,
            true,
            getIsPlaying(),
            getSleepTimerTimeRemainingSeconds(getPlaybackSpeed()),
            sleepTimerEndTime == 0L,
            sleepTimerLength
    ) { warningChapterEnd() }
  }

  private fun hasExtensionRoom(): Boolean =
          if (sleepTimerEndTime == 0L) SleepTimerWarning.durationExtendable(sleepTimerLength) else warningChapterEnd() != null

  /**
   * Extends the timer from its warning window without touching playback.
   * @return Boolean - true if the timer was extended.
   */
  fun extendFromWarning(): Boolean {
    if (!canExtendFromWarning()) return false
    if (sleepTimerEndTime == 0L) {
      DLog.d(tag, "Extending sleep timer from warning window to $sleepTimerLength")
      vibrateFeedback()
      return setSleepTimer(sleepTimerLength)
    }
    val end = warningChapterEnd() ?: return false
    DLog.d(tag, "Extending end of chapter sleep timer from warning window to $end")
    vibrateFeedback()
    return setSleepTimer(0L, explicitEnd = end)
  }

  private fun warningChapterEnd(): Long? {
    return SleepTimerWarning.chapterExtensionEnd(
            playerNotificationService.getEndTimeOfChapterOrTrack(),
            playerNotificationService.getEndTimeOfNextChapterOrTrack(),
            sleepTimerEndTime,
            getDuration(),
            getCurrentTime(),
            getPlaybackSpeed()
    )
  }

  /** Provides vibration feedback when resetting the sleep timer. */
  private fun vibrateFeedback() {
    if (DeviceManager.deviceData.deviceSettings?.disableSleepTimerResetFeedback == true) return

    val context = playerNotificationService.getContext()
    val vibrator: Vibrator
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      val vibratorManager =
              context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
      vibrator = vibratorManager.defaultVibrator
    } else {
      @Suppress("DEPRECATION")
      vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
    }

    vibrator.let {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val vibrationEffect = VibrationEffect.createWaveform(longArrayOf(0, 150, 150, 150), -1)
        it.vibrate(vibrationEffect)
      } else {
        @Suppress("DEPRECATION") it.vibrate(10)
      }
    }
  }

  /** Plays chime sound */
  private fun playChimeSound() {
    AbsLogger.info(tag, "playChimeSound: Playing sleep timer chime sound")
    val ctx = playerNotificationService.getContext()
    val mediaPlayer = MediaPlayer.create(ctx, R.raw.bell)
    if (mediaPlayer == null) {
      AbsLogger.error(tag, "playChimeSound: could not create the chime player")
      return
    }
    mediaPlayer.setVolume(SLEEP_TIMER_CHIME_SOUND_VOLUME, SLEEP_TIMER_CHIME_SOUND_VOLUME)
    mediaPlayer.start()
    mediaPlayer.setOnCompletionListener {
      mediaPlayer.release()
    }
  }

  /**
   * Gets the chapter end time for use in End of Chapter timers. If less than 10 seconds remain in
   * the chapter, then use the next chapter.
   * @return Long? - the chapter end time in milliseconds, or null if there is no current session.
   */
  private fun getChapterEndTime(): Long? {
    val currentChapterEndTimeMs = playerNotificationService.getEndTimeOfChapterOrTrack()
    if (currentChapterEndTimeMs == null) {
      DLog.e(tag, "Getting chapter sleep timer end of chapter/track but there is no current session")
      return null
    }

    val timeLeftInChapter = currentChapterEndTimeMs - getCurrentTime()
    // If less than 10 seconds remain in the chapter, set the timer to the next chapter or track
    // This handles the auto-rewind from not playing media for a little bit to select the next
    // chapter
    return if (timeLeftInChapter < 10000L) {
      DLog.i(tag, "Getting chapter sleep timer time and current chapter has less than 10s remaining")
      val nextChapterEndTimeMs = playerNotificationService.getEndTimeOfNextChapterOrTrack()
      if (nextChapterEndTimeMs == null || currentChapterEndTimeMs == nextChapterEndTimeMs) {
        DLog.e(
                tag,
                "Invalid next chapter time. No current session or equal to current chapter. $nextChapterEndTimeMs"
        )
        null
      } else {
        nextChapterEndTimeMs
      }
    } else {
      currentChapterEndTimeMs
    }
  }

  /**
   * Rewind auto sleep timer if setting enabled. To ensure the first rewind of the time period does
   * not take place, make sure to set `isAutoSleepTimer` after calling this function.
   */
  private fun tryRewindAutoSleepTimer() {
    DeviceManager.deviceData.deviceSettings?.let { deviceSettings ->
      if (isAutoSleepTimer && deviceSettings.autoSleepTimerAutoRewind) {
        DLog.i(
                tag,
                "Auto sleep timer auto rewind seeking back ${deviceSettings.autoSleepTimerAutoRewindTime}ms"
        )
        playerNotificationService.seekBackward(playerNotificationService.listeningToMediaMs(deviceSettings.autoSleepTimerAutoRewindTime))
      }
    }
  }

  /** Checks if the sleep timer should be reset. */
  private fun checkShouldResetSleepTimer() {
    if (sleepTimerRunning) {
      // Reset the sleep timer if it has been running for at least 3 seconds or it is an end of
      // chapter/track timer
      // Under 10 s from the item's end there is no next chapter to move to: setting it again would drop it
      val nearItemEnd = sleepTimerSessionId == playerNotificationService.currentPlaybackSession?.id && isAtItemEnd() && sleepTimerEndTime - getCurrentTime() < 10000L
      if (!nearItemEnd && (sleepTimerLength == 0L || sleepTimerElapsed > 3000L)) {
        DLog.d(tag, "Resetting running sleep timer")
        vibrateFeedback()
        setSleepTimer(sleepTimerLength)
        play()
      }
    } else {

      if (sleepTimerFinishedAt <= 0L) return

      val finishedAtDistance = System.currentTimeMillis() - sleepTimerFinishedAt
      if (finishedAtDistance > SLEEP_TIMER_WAKE_UP_EXPIRATION) // 2 minutes
      {
        DLog.d(tag, "Sleep timer finished over 2 mins ago, clearing it")
        sleepTimerFinishedAt = 0L
        return
      }

      // If timer was cleared by going negative on time, clear the sleep timer length so pressing
      // play allows playback to continue without the sleep timer continuously setting for 1 second.
      if (sleepTimerLength == 1000L) {
        DLog.d(tag, "Sleep timer cleared by manually subtracting time, clearing sleep timer")
        sleepTimerFinishedAt = 0L
        return
      }

      if (wouldStopAtReachedEnd(sleepTimerLength)) {
        // A shake still continues playback, only without a timer
        sleepTimerFinishedAt = 0L
        // The service's Play: the item may have ended, with the next one still loading
        playerNotificationService.play()
        return
      }

      // Automatically rewind in the book if settings are enabled
      tryRewindAutoSleepTimer()

      // Set sleep timer
      DLog.d(tag, "Resetting stopped sleep timer")
      vibrateFeedback()
      setSleepTimer(sleepTimerLength)
      play()
    }
  }

  /**
   * Handles the shake event to reset the sleep timer. Shaking to reset only works during the 2
   * minute grace period after the timer ends or while media is playing.
   */
  fun handleShake() {
    if ((sleepTimerRunning && getIsPlaying()) || sleepTimerFinishedAt > 0L) {
      if (DeviceManager.deviceData.deviceSettings?.disableShakeToResetSleepTimer == true) {
        DLog.d(tag, "Shake to reset sleep timer is disabled")
        return
      }
      checkShouldResetSleepTimer()
    }
  }

  /**
   * Increases the sleep timer time.
   * @param time Long - the time to increase the sleep timer by.
   */
  fun increaseSleepTime(time: Long) {
    DLog.d(tag, "Increase Sleep time $time")
    if (!sleepTimerRunning) return

    // Increase the sleep timer time (if using fixed length) or end time (if using chapter end time)
    // and ensure it doesn't go over the duration of the current playback item
    if (sleepTimerEndTime == 0L) {
      // Fixed length
      sleepTimerLength += time
      // With something queued the timer runs on into it, so the item's end does not limit it
      if (!playerNotificationService.hasQueuedNext()) sleepTimerLength = minOf(sleepTimerLength, getDuration() - getCurrentTime())
    } else {
      // Chapter end time
      sleepTimerEndTime =
              minOf(sleepTimerEndTime + (time * getPlaybackSpeed()).roundToInt(), getDuration())
    }

    setVolume(1F)
    playerNotificationService.clientEventEmitter?.onSleepTimerSet(
            getSleepTimerTimeRemainingSeconds(getPlaybackSpeed()),
            isAutoSleepTimer
    )
  }

  /**
   * Decreases the sleep timer time.
   * @param time Long - the time to decrease the sleep timer by.
   */
  fun decreaseSleepTime(time: Long) {
    DLog.d(tag, "Decrease Sleep time $time")
    if (!sleepTimerRunning) return

    // Decrease the sleep timer time (if using fixed length) or end time (if using chapter end time)
    // and ensure it doesn't go below 1 second
    if (sleepTimerEndTime == 0L) {
      // Fixed length
      sleepTimerLength = maxOf(sleepTimerLength - time, 1000L)
    } else {
      // Chapter end time
      sleepTimerEndTime =
              maxOf(
                      sleepTimerEndTime - (time * getPlaybackSpeed()).roundToInt(),
                      getCurrentTime() + 1000
              )
    }

    setVolume(1F)
    playerNotificationService.clientEventEmitter?.onSleepTimerSet(
            getSleepTimerTimeRemainingSeconds(getPlaybackSpeed()),
            isAutoSleepTimer
    )
  }

  /** Checks whether the auto sleep timer should be set, and set up auto sleep timer if so. */
  fun checkAutoSleepTimer() {
    if (sleepTimerRunning) { // Sleep timer already running
      return
    }
    DeviceManager.deviceData.deviceSettings?.let { deviceSettings ->
      if (!deviceSettings.autoSleepTimer) return // Check auto sleep timer is enabled

      val startCalendar = Calendar.getInstance()
      startCalendar.set(Calendar.HOUR_OF_DAY, deviceSettings.autoSleepTimerStartHour)
      startCalendar.set(Calendar.MINUTE, deviceSettings.autoSleepTimerStartMinute)
      val endCalendar = Calendar.getInstance()
      endCalendar.set(Calendar.HOUR_OF_DAY, deviceSettings.autoSleepTimerEndHour)
      endCalendar.set(Calendar.MINUTE, deviceSettings.autoSleepTimerEndMinute)

      val currentCalendar = Calendar.getInstance()

      // In cases where end time is before start time then we shift the time window forward or
      // backward based on the current time.
      //   e.g. start time 22:00 and end time 06:00.
      //          If current time is less than start time (e.g. 00:30) then start time will be the
      // previous day.
      //          If current time is greater than start time (e.g. 23:00) then end time will be the
      // next day.
      if (endCalendar.before(startCalendar)) {
        if (currentCalendar.before(startCalendar)) { // Shift start back a day
          startCalendar.add(Calendar.DAY_OF_MONTH, -1)
        } else { // Shift end forward a day
          endCalendar.add(Calendar.DAY_OF_MONTH, 1)
        }
      }

      val isDuringAutoTime =
              currentCalendar.after(startCalendar) && currentCalendar.before(endCalendar)

      // Determine whether to set the auto sleep timer or not
      if (autoTimerDisabled) {
        if (!isDuringAutoTime) {
          // Check if sleep timer was disabled during the previous period and enable again
          DLog.i(tag, "Leaving disabled auto sleep time period, enabling for next time period")
          autoTimerDisabled = false
        } else {
          // Auto time is disabled, do not set sleep timer
          DLog.i(tag, "Auto sleep timer is disabled for this time period")
        }
      } else {
        if (isDuringAutoTime && !wouldStopAtReachedEnd(deviceSettings.sleepTimerLength)) {
          // Start an auto sleep timer
          val currentHour = currentCalendar.get(Calendar.HOUR_OF_DAY)
          val currentMin = currentCalendar.get(Calendar.MINUTE)
          DLog.i(tag, "Starting auto sleep timer at $currentHour:$currentMin")

          // Automatically rewind in the book if settings is enabled
          tryRewindAutoSleepTimer()

          // Set `isAutoSleepTimer` to true to indicate that the timer was set automatically
          // and to not cause the timer to rewind
          isAutoSleepTimer = true
          setSleepTimer(deviceSettings.sleepTimerLength)
        } else {
          DLog.d(tag, "Not in auto sleep time period")
        }
      }
    }
  }

  /**
   * Handles the media play event and checks if the sleep timer should be reset or set.
   * @param playbackSessionId String - the playback session ID.
   */
  fun handleMediaPlayEvent(playbackSessionId: String) {
    // Check if the playback session has changed
    // If it hasn't changed OR the sleep timer is running then check reset the timer
    //   e.g. You set a manual sleep timer for 10 mins, then decide to change books, the sleep timer
    // will stay on and reset to 10 mins
    if (reachedItemEnd?.first != playbackSessionId) reachedItemEnd = null
    // Moving on inside a queue is not the user choosing something: the timer neither restarts nor vibrates
    val queueAdvance = playerNotificationService.consumeQueueAdvance()
    if (!queueAdvance && (sleepTimerSessionId == playbackSessionId || sleepTimerRunning)) {
      checkShouldResetSleepTimer()
    }
    sleepTimerSessionId = playbackSessionId

    checkAutoSleepTimer()
  }

  /**
   * Sends the current sleep timer state to the client.
   * Called when app resumes from background to sync UI state.
   */
  fun sendCurrentSleepTimerState() {
    if (sleepTimerRunning) {
      val timeRemaining = getSleepTimerTimeRemainingSeconds(getPlaybackSpeed())
      playerNotificationService.clientEventEmitter?.onSleepTimerSet(timeRemaining, isAutoSleepTimer)
    } else {
      // No timer running - send 0 to clear any stale UI state
      playerNotificationService.clientEventEmitter?.onSleepTimerSet(0, false)
    }
  }
}
