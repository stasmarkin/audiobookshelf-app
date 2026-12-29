package app.absplus.android.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.absplus.android.data.*
import app.absplus.android.device.AppStorage
import app.absplus.android.device.FolderScanner
import app.absplus.android.device.StorageTarget
import app.absplus.android.managers.DbManager
import app.absplus.android.models.DownloadItem
import app.absplus.android.models.DownloadItemPart
import io.paperdb.Paper
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A re-download with the sync engine running: the server snapshot merged after the scan loses to newer Paper progress. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScanKeepsPaperProgressTest {
  private val ctx: Context = ApplicationProvider.getApplicationContext()
  private val userData = inMemoryUserData()
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  @After
  fun tearDown() {
    SyncEngine.resetForTest()
    scope.cancel()
    userData.close()
  }

  @Test
  fun newerPaperProgressMissingFromUserDataSurvivesTheServerSnapshot() = runBlocking {
    Paper.init(ctx)
    listOf("localLibraryItems", "localMediaProgress").forEach { Paper.book(it).destroy() }
    val prefs = ctx.getSharedPreferences("scan-import-test", Context.MODE_PRIVATE).also { it.edit().clear().commit() }
    SyncEngine.initForTest(SyncDeps(
            db = userData, http = syncHttp(FakeApi()), activeServer = { null }, serverState = MutableStateFlow(ServerState.OFFLINE),
            onlineEntries = MutableStateFlow(0L), serverId = MutableStateFlow("srv"), isForeground = { true }, clock = { 1L },
            scope = scope, log = {}, notifyWindowMs = 10, mirror = PaperProgressMirror, paperImport = PaperProgressImport(userData, prefs)))
    val paper = DbManager()
    paper.saveLocalMediaProgress(LocalMediaProgress("local_book-1", "local_book-1", null, 60.0, 0.9, 54.0, false, null, null,
            1000L, 1L, null, "srv", "https://srv.test.invalid", "user", "book-1", null))

    FolderScanner(ctx).scanDownloadItem(download()) {}
    SyncEngine.awaitIdleForTest()

    eventually("the listening reached userdata.db") { userData.mediaProgress().get("srv", "book-1", "")?.currentTime == 54.0 }
    val kept = paper.getLocalMediaProgress("local_book-1")!!
    assertEquals(54.0, kept.currentTime, 0.0)
    assertEquals(1000L, kept.lastUpdate)
  }

  private fun download(): DownloadItem {
    val root = File(ctx.filesDir, "downloads/scan-${UUID.randomUUID()}").apply { mkdirs() }
    val track = AudioTrack(1, 0.0, 60.0, "track.mp3", "", "audio/mpeg",
            FileMetadata("track.mp3", "mp3", "/server/track.mp3", "track.mp3", 15), false, null, 1)
    val media = Book(BookMetadata("Book", null, mutableListOf(), mutableListOf(), mutableListOf(), null, null, null, null, null, null, null,
            false, "Author", null, null, null, null), null, emptyList(), emptyList(), emptyList(), mutableListOf(track), null, 15L, 60.0, 1)
    val snapshot = MediaProgress("remote", "book-1", null, 60.0, 0.2, 12.0, false, null, null, 10L, 1L, null)
    val folder = AppStorage.folderFor(StorageTarget.Internal, "book")
    val file = File(root, "track.mp3").apply { writeText("synthetic media") }
    return DownloadItem("book-1", "book-1", null, snapshot, "srv", "https://srv.test.invalid", "user", "book", root.path, folder,
            "Fixture", "", media, mutableListOf()).apply {
      downloadItemParts.add(DownloadItemPart.make("book-1", "track.mp3", 15, File(root, "stage.part"), file, "",
              "/api/items/book-1/file/1/download", folder, null, track, null))
    }
  }
}
