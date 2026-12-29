package app.absplus.android.player

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import app.absplus.android.data.*
import app.absplus.android.device.DeviceManager
import app.absplus.android.managers.DbManager
import com.google.android.exoplayer2.ui.PlayerNotificationManager
import java.security.Provider
import java.security.Security
import java.time.Duration
import org.junit.rules.ExternalResource
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController

/** The real playback service with its real ExoPlayer, created through onCreate. Synthetic data only. */
class PlaybackServiceFixture : ExternalResource() {
  private lateinit var controller: ServiceController<PlayerNotificationService>
  val service: PlayerNotificationService get() = controller.get()

  override fun before() {
    Security.addProvider(object : Provider("PlaybackServiceFixture", 1.0, "Empty test-only keystore") {
      init { put("KeyStore.AndroidKeyStore", SeekProgressPersistenceTest.EmptyKeyStore::class.java.name) }
    })
    DbManager.initialize(ApplicationProvider.getApplicationContext<Context>())
    DeviceManager.deviceData = DeviceData(mutableListOf(), null, DeviceSettings.default(), null)
    DeviceManager.serverConnectionConfig = null
    controller = Robolectric.buildService(PlayerNotificationService::class.java).create()
    // Robolectric's MediaController returns no metadata, which the notification's description adapter requires
    PlayerNotificationService::class.java.getDeclaredField("playerNotificationManager").apply { isAccessible = true }
            .let { it.get(service) as PlayerNotificationManager }.setPlayer(null)
  }

  override fun after() {
    controller.destroy()
    DeviceManager.serverConnectionConfig = null
    DeviceManager.widgetUpdater = null
    Security.removeProvider("PlaybackServiceFixture")
  }

  /** Runs the main looper while the player's own threads work; the condition is asserted by the caller. */
  fun waitUntil(condition: () -> Boolean) {
    val deadline = System.nanoTime() + 10_000_000_000L
    while (!condition() && System.nanoTime() < deadline) {
      shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
      Thread.sleep(5)
    }
  }

  /** Tracks of 100 s each, whatever the files hold. */
  fun session(playMethod: Int, urls: List<String>, currentTime: Double, serverAddress: String? = null, mimeType: String = "audio/mpeg") =
          PlaybackSession("s1", "user", "item", null, "book", MediaTypeMetadata("Synthetic", false), DeviceInfo("d", "m", "x", 35, "0"),
                  emptyList(), "Synthetic", null, null, 100.0 * urls.size, playMethod, 1L, 1L, 0L,
                  urls.mapIndexed { i, url -> AudioTrack(i + 1, 100.0 * i, 100.0, "t$i", url, mimeType, null, playMethod == PLAYMETHOD_LOCAL, null, i + 1) }.toMutableList(),
                  currentTime, null, null, null, null, serverAddress, null)
}
