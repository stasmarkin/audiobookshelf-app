package app.absplus.android.device

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.absplus.android.data.*
import app.absplus.android.managers.DbManager
import app.absplus.android.models.DownloadItem
import app.absplus.android.models.DownloadItemPart
import app.absplus.android.sync.SyncEngine
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.paperdb.Paper
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A scan (or re-download) of an item that already has local listening progress never writes over it: an older server
 * snapshot cannot replace it, and neither can a save by the player that lands while the scan is deciding (the player
 * saves without the item lock and Paper has no lock of its own). A newer server record reaches the local one through the
 * progress sync (ApiHandler.syncLocalMediaProgressForUser), not through the scan. The scan creates the record when none exists.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FolderScannerProgressTest {
  private lateinit var ctx: Context
  private lateinit var root: File
  private val mapper = jacksonObjectMapper()
  private val db get() = DbManager()

  @Before fun setup() {
    // Without the engine only the scan itself writes progress
    SyncEngine.resetForTest()
    ctx = ApplicationProvider.getApplicationContext()
    Paper.init(ctx)
    listOf("localLibraryItems", "localMediaProgress").forEach { Paper.book(it).destroy() }
    root = File(ctx.filesDir, "downloads/progress-${UUID.randomUUID()}").apply { mkdirs() }
  }

  private fun track() = AudioTrack(1, 0.0, 60.0, "track.mp3", "", "audio/mpeg",
          FileMetadata("track.mp3", "mp3", "/server/track.mp3", "track.mp3", 15), false, null, 1)

  private fun server(episode: String? = null, currentTime: Double = 12.0, lastUpdate: Long = 10L, finished: Boolean = false) =
          MediaProgress("remote", if (episode == null) "book-1" else "show", episode, 60.0, currentTime / 60.0, currentTime, finished, null, null, lastUpdate, 1L, null)

  private fun download(podcast: Boolean = false, server: MediaProgress? = server(if (podcast) "ep" else null), user: String = "user"): DownloadItem {
    val media: MediaType = if (podcast) Podcast(PodcastMetadata("Show", null, null, mutableListOf(), false), null, mutableListOf(), mutableListOf(), false, 0)
    else Book(BookMetadata("Book", null, mutableListOf(), mutableListOf(), mutableListOf(), null, null, null, null, null, null, null, false, "Author", null, null, null, null), null, emptyList(), emptyList(), emptyList(), mutableListOf(track()), null, 15L, 60.0, 1)
    val id = if (podcast) "show" else "book-1"
    val ep = if (podcast) PodcastEpisode("ep", 1, null, null, "Episode", null, null, null, 1L, null, track(), null, 60.0, 15L, null, null) else null
    val folder = AppStorage.folderFor(StorageTarget.Internal, if (podcast) "podcast" else "book")
    val download = DownloadItem(id, id, ep?.id, server, "server", "https://fixture.invalid", user,
            if (podcast) "podcast" else "book", root.path, folder, "Fixture", "", media, mutableListOf())
    val destination = File(root, "track.mp3").apply { writeText("synthetic media") }
    download.downloadItemParts.add(DownloadItemPart.make(id, "track.mp3", 15, File(root, "stage.part"), destination,
            "", "/api/items/$id/file/1/download", folder, null, track(), ep))
    return download
  }

  private fun scan(d: DownloadItem, afterProgressRead: () -> Unit = {}): FolderScanner.DownloadItemScanResult {
    var result: FolderScanner.DownloadItemScanResult? = null
    FolderScanner(ctx, afterProgressRead).scanDownloadItem(d) { result = it }
    return requireNotNull(result)
  }

  /** Listening on this device: [currentTime] at [lastUpdate], for the book or (with [episode]) the podcast episode. */
  private fun local(localId: String, episode: String? = null, currentTime: Double = 54.0, lastUpdate: Long = 1000L, finished: Boolean = false,
                    user: String = "user") = LocalMediaProgress(
          if (episode == null) localId else "$localId-$episode", localId, episode, 60.0, currentTime / 60.0, currentTime, finished, null, null,
          lastUpdate, 1L, if (finished) lastUpdate else null, "server", "https://fixture.invalid", user,
          if (episode == null) "book-1" else "show", if (episode == null) null else "ep")

  private fun bytes(progress: LocalMediaProgress?) = mapper.writeValueAsString(progress)

  // --- first scan and normal behavior ---

  @Test fun aFirstScanWithNoLocalProgressSeedsItFromTheServer() {
    val result = scan(download())
    val seeded = result.localMediaProgress!!
    assertEquals("local_book-1", seeded.id)
    assertEquals(12.0, seeded.currentTime, 0.0)
    assertEquals(10L, seeded.lastUpdate)
    assertEquals("book-1", seeded.libraryItemId)
    assertEquals("server", seeded.serverConnectionConfigId)
    assertEquals(bytes(seeded), bytes(db.getLocalMediaProgress("local_book-1")))
  }

  @Test fun anItemWithoutServerProgressStaysWithoutProgress() {
    val result = scan(download(server = null))
    assertNull(result.localMediaProgress)
    assertNull(db.getLocalMediaProgress("local_book-1"))
  }

  // --- the protection ---

  @Test fun newerLocalListeningIsKeptByEveryRescanAndRedownload() {
    scan(download()) // the item exists, seeded from the server
    val local = local("local_book-1", currentTime = 54.0, lastUpdate = 1000L)
    db.saveLocalMediaProgress(local)
    val before = bytes(local)
    repeat(3) {
      val result = scan(download())
      assertEquals("local_book-1", result.localLibraryItem.id)
      assertEquals("book-1", result.localLibraryItem.libraryItemId)
      assertEquals(before, bytes(db.getLocalMediaProgress(local.id)))
      assertEquals("the UI is told the progress that is really kept", before, bytes(result.localMediaProgress))
    }
  }

  @Test fun aFinishedLocalRecordIsNotClearedByAnOlderUnfinishedServerSnapshot() {
    scan(download())
    val local = local("local_book-1", currentTime = 60.0, lastUpdate = 2000L, finished = true)
    db.saveLocalMediaProgress(local)
    scan(download())
    val kept = db.getLocalMediaProgress(local.id)!!
    assertTrue(kept.isFinished)
    assertEquals(60.0, kept.currentTime, 0.0)
    assertEquals(2000L, kept.lastUpdate)
    assertEquals(2000L, kept.finishedAt)
  }

  @Test fun anIntentionalRewindOrResetIsNewerListeningNotAPositionToBeOverwritten() {
    scan(download())
    val rewound = local("local_book-1", currentTime = 3.0, lastUpdate = 2000L)
    db.saveLocalMediaProgress(rewound)
    scan(download())
    assertEquals(3.0, db.getLocalMediaProgress(rewound.id)!!.currentTime, 0.0)
    val reset = local("local_book-1", currentTime = 0.0, lastUpdate = 3000L)
    db.saveLocalMediaProgress(reset)
    scan(download())
    val kept = db.getLocalMediaProgress(reset.id)!!
    assertEquals(0.0, kept.currentTime, 0.0)
    assertEquals(3000L, kept.lastUpdate)
  }

  @Test fun aNewerServerRecordIsLeftToTheProgressSyncWhateverItsPositionOrCompletion() {
    scan(download())
    val local = local("local_book-1", currentTime = 50.0, lastUpdate = 500L)
    val before = bytes(local)
    listOf(
            server(currentTime = 40.0, lastUpdate = 9000L), // newer and behind
            server(currentTime = 55.0, lastUpdate = 9000L), // newer and further along
            server(currentTime = 8.0, lastUpdate = 9000L, finished = true) // newer and finished
    ).forEach { newer ->
      db.saveLocalMediaProgress(local)
      val result = scan(download(server = newer))
      assertEquals("the scan does not apply it; the sync does", before, bytes(db.getLocalMediaProgress(local.id)))
      assertEquals(before, bytes(result.localMediaProgress))
    }
  }

  @Test fun progressOfAnotherAccountIsNeverTouchedOrShown() {
    scan(download())
    val other = local("local_book-1", currentTime = 54.0, lastUpdate = 1000L, user = "someone-else")
    db.saveLocalMediaProgress(other)
    val before = bytes(other)
    val result = scan(download())
    assertEquals(before, bytes(db.getLocalMediaProgress(other.id)))
    assertNull("another owner's listening is not reported as this account's", result.localMediaProgress)
  }

  @Test fun anEpisodeKeepsItsOwnProgressAndIdentityWithoutDuplicates() {
    val first = scan(download(podcast = true))
    val episodeId = (first.localLibraryItem.media as Podcast).episodes!!.single().id
    val progressId = "${first.localLibraryItem.id}-$episodeId"
    assertEquals(progressId, first.localMediaProgress!!.id)
    val local = local(first.localLibraryItem.id, episode = episodeId, currentTime = 44.0, lastUpdate = 1000L)
    db.saveLocalMediaProgress(local)
    val before = bytes(local)
    repeat(2) {
      val result = scan(download(podcast = true))
      assertEquals(listOf(episodeId), (result.localLibraryItem.media as Podcast).episodes!!.map { it.id })
      assertEquals(progressId, result.localMediaProgress!!.id)
      assertEquals(episodeId, result.localMediaProgress!!.localEpisodeId)
      assertEquals("ep", result.localMediaProgress!!.episodeId)
      assertEquals(before, bytes(db.getLocalMediaProgress(progressId)))
    }
    assertEquals("one progress record, not a second one", 1, db.getAllLocalMediaProgress().size)
  }

  // --- concurrency: the player saves between the scan reading and the scan writing ---

  @Test fun aPlayerSaveBetweenTheScansReadAndItsDecisionSurvivesWhenARecordExisted() {
    scan(download())
    // An older record the server snapshot is newer than and ahead of: the case in which a scan could have written the seed
    db.saveLocalMediaProgress(local("local_book-1", currentTime = 20.0, lastUpdate = 500L))
    val played = local("local_book-1", currentTime = 33.0, lastUpdate = 8000L)
    val result = scan(download(server = server(currentTime = 40.0, lastUpdate = 9000L))) { db.saveLocalMediaProgress(played) }
    val kept = db.getLocalMediaProgress("local_book-1")!!
    assertEquals(33.0, kept.currentTime, 0.0)
    assertEquals(8000L, kept.lastUpdate)
    assertEquals(bytes(played), bytes(kept))
    assertEquals("the UI is told what is there now", bytes(played), bytes(result.localMediaProgress))
  }

  @Test fun aPlayerSaveThatAppearsWhileTheScanWasAboutToCreateTheRecordIsNotReplacedByTheSeed() {
    val played = local("local_book-1", currentTime = 33.0, lastUpdate = 8000L)
    assertNull(db.getLocalMediaProgress("local_book-1"))
    val result = scan(download()) { db.saveLocalMediaProgress(played) }
    assertEquals(bytes(played), bytes(db.getLocalMediaProgress("local_book-1")))
    assertEquals("the UI is told what is really there", bytes(played), bytes(result.localMediaProgress))
  }

  @Test fun aPlayerSaveFromAnotherThreadAfterTheReadIsNotLost() {
    scan(download())
    db.saveLocalMediaProgress(local("local_book-1", currentTime = 20.0, lastUpdate = 500L))
    val played = local("local_book-1", currentTime = 33.0, lastUpdate = 8000L)
    // The save is made by the player's thread while the scan waits for it, with no timing involved: the scan resumes
    // only once the save has returned
    val error = AtomicReference<Throwable?>()
    scan(download(server = server(currentTime = 40.0, lastUpdate = 9000L))) {
      val t = Thread { try { db.saveLocalMediaProgress(played) } catch (e: Throwable) { error.set(e) } }
      t.start()
      t.join()
    }
    error.get()?.let { throw AssertionError(it) }
    assertEquals(bytes(played), bytes(db.getLocalMediaProgress("local_book-1")))
  }
}
