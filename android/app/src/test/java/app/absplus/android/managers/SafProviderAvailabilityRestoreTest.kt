package app.absplus.android.managers

import android.content.Context
import android.content.Intent
import android.content.pm.ProviderInfo
import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import app.absplus.android.data.*
import app.absplus.android.device.DeviceManager
import app.absplus.android.device.FolderScanner
import app.absplus.android.models.DownloadItem
import app.absplus.android.models.DownloadItemPart
import com.getcapacitor.JSObject
import io.paperdb.Paper
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowStatFs

/**
 * Startup recovery of a download whose files are already saved in a device folder (SAF) but that was not yet registered
 * as a local item. When the folder's grant is gone or its provider doesn't answer, nothing can be said about the files:
 * the part keeps its record, nothing is downloaded again next to the original, and the item waits for access. When the
 * provider answers and the document really is gone (or is not the recorded file), the part is still reset as before.
 * Against FakeDocumentTreeProvider; synthetic files, ids and accounts only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SafProviderAvailabilityRestoreTest {
  private lateinit var context: Context
  private lateinit var tree: Uri
  private lateinit var folder: LocalFolder
  private lateinit var showDir: File
  private val managers = mutableListOf<DownloadItemManager>()
  private var registered = CountDownLatch(1)
  private lateinit var previousServers: MutableList<ServerConnectionConfig>
  private var previousActive: ServerConnectionConfig? = null
  private val config = ServerConnectionConfig("synthetic-A", 0, "Fixture A", "http://127.0.0.1:1", null, "user-a", "fixture", "token-a", null)
  private val content = "SYNTHETIC-SAF-AVAILABILITY".toByteArray()

  @Before fun setup() {
    context = ApplicationProvider.getApplicationContext()
    Paper.init(context)
    for (book in listOf("downloadItems", "localLibraryItems", "localMediaProgress", "autoDownload", "localFolders")) Paper.book(book).destroy()
    previousServers = DeviceManager.deviceData.serverConnectionConfigs
    previousActive = DeviceManager.serverConnectionConfig
    DeviceManager.deviceData.serverConnectionConfigs = mutableListOf(config)
    DeviceManager.serverConnectionConfig = config
    try { WorkManager.initialize(context, Configuration.Builder().setExecutor { it.run() }.build()) } catch (_: IllegalStateException) {}
    val base = File(context.cacheDir, "saf-tree-availability").apply { deleteRecursively(); mkdirs() }
    showDir = File(base, "R29/Synthetic").apply { mkdirs() }
    FakeDocumentTreeProvider.reset(base)
    FakeDocumentTreeProvider.requireGrant = true // as on Android: no persisted grant, no answer
    Robolectric.buildContentProvider(FakeDocumentTreeProvider::class.java).create(ProviderInfo().apply {
      authority = FakeDocumentTreeProvider.AUTHORITY; exported = true; grantUriPermissions = true
    })
    tree = DocumentsContract.buildTreeDocumentUri(FakeDocumentTreeProvider.AUTHORITY, "primary:R29")
    grant()
    // No file path: only the persisted grant and the provider decide whether the folder can be reached
    folder = LocalFolder("saf-r29", "R29", tree.toString(), "R29", "", "external", "podcast")
    DeviceManager.dbManager.saveLocalFolder(folder)
    ShadowStatFs.registerStats(File(context.filesDir, "saf-staging").apply { mkdirs() }, 1_000_000, 900_000, 900_000)
  }

  @After fun cleanup() {
    managers.forEach { it.destroy() }
    DeviceManager.deviceData.serverConnectionConfigs = previousServers
    DeviceManager.serverConnectionConfig = previousActive
  }

  private fun grant() = context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)

  private fun revokeGrant() = context.contentResolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)

  private fun newManager(): DownloadItemManager = DownloadItemManager(FolderScanner(context), context, object : DownloadItemManager.DownloadEventEmitter {
    override fun onDownloadItem(downloadItem: DownloadItem) {}
    override fun onDownloadItemPartUpdate(downloadItemPart: DownloadItemPart) {}
    override fun onDownloadItemComplete(jsobj: JSObject) { registered.countDown() }
    override fun onQueueChanged(hasWork: Boolean) {}
  }).also { managers.add(it) }

  /** A download that finished and whose one file is saved in the device folder, not yet registered; its record is on disk. */
  private fun savedDownload(name: String = "ep.mp3", documentSize: Int = content.size, recordedSize: Int = content.size): DownloadItem {
    File(showDir, name).writeBytes(ByteArray(documentSize) { content[it % content.size] })
    val metadata = FileMetadata(name, "mp3", "/synthetic/$name", name, recordedSize.toLong())
    val track = AudioTrack(1, 0.0, 60.0, "ep", "", "audio/mpeg", metadata, false, null, 1)
    val episode = PodcastEpisode("ep", 1, null, null, "ep", null, null, null, 1L, AudioFile(1, "ino-ep", metadata), track, null, 60.0, recordedSize.toLong(), null, null)
    val part = DownloadItemPart.make("show-1-ep", name, recordedSize.toLong(), File(context.filesDir, "saf-staging/$name.part"),
            File("${folder.absolutePath}/Synthetic/$name"), "Synthetic", "/api/items/show-1/file/ino-ep/download", folder, null, track, episode)
    part.completed = true
    part.moved = true
    part.completedDestinationUri = DocumentsContract.buildDocumentUriUsingTree(tree, "primary:R29/Synthetic/$name").toString()
    val media = Podcast(PodcastMetadata("Synthetic", "Fixture", null, mutableListOf(), false), null, mutableListOf(), mutableListOf(), false, 0)
    val item = DownloadItem("show-1-ep", "show-1", "ep", null, config.id, config.address, config.userId, "podcast",
            "${folder.absolutePath}/Synthetic", folder, "Synthetic", "Synthetic", media, mutableListOf(part))
    DeviceManager.dbManager.saveDownloadItem(item)
    return item
  }

  private fun restore(): Pair<DownloadItemManager, DownloadItemManager.DownloadEventEmitter?> = newManager().let { it.restoreQueue(); it to null }

  private fun documents() = showDir.listFiles()!!.map { it.name }.sorted()

  private fun waitForRegistration() = registered.await(15, TimeUnit.SECONDS)

  private fun queued(manager: DownloadItemManager) = manager.findDownloadItem("show-1-ep")

  // --- temporarily unreachable: the part and the original are kept, nothing is downloaded again ---

  @Test fun anUnreachableProviderKeepsTheFinalizedPartAndTheItemWaits() {
    val item = savedDownload()
    FakeDocumentTreeProvider.unreachable = true
    val (manager, _) = restore()
    val part = queued(manager)!!.downloadItemParts.single()
    assertTrue("the finalized part is not reset", part.moved && part.completed)
    assertNotNull("its recorded document identity is kept", part.completedDestinationUri)
    assertNull("nothing is transferring again", part.downloadId)
    assertFalse(part.failed)
    assertEquals(listOf("ep.mp3"), documents())
    assertNull("a device folder has no label of its own: it shows as finishing", manager.waitingReason(queued(manager)!!))
    assertNotNull("the stored record is untouched", DeviceManager.dbManager.getDownloadItems().single { it.id == item.id })
  }

  @Test fun aMissingFolderGrantKeepsTheFinalizedPartAndTheItemWaits() {
    savedDownload()
    revokeGrant()
    val (manager, _) = restore()
    val part = queued(manager)!!.downloadItemParts.single()
    assertTrue(part.moved && part.completed)
    assertNotNull(part.completedDestinationUri)
    assertEquals(listOf("ep.mp3"), documents())
  }

  @Test fun aFolderOnARemovedCardIsHeldLikeAnUnreachableProvider() {
    // Storage that is out answers no query at all, with or without a grant
    savedDownload()
    FakeDocumentTreeProvider.unreachable = true
    revokeGrant()
    val part = queued(restore().first)!!.downloadItemParts.single()
    assertTrue(part.moved && part.completed && part.completedDestinationUri != null)
  }

  @Test fun accessThatComesBackFinishesTheItemWithoutAnotherCopy() {
    savedDownload()
    FakeDocumentTreeProvider.unreachable = true
    val (manager, _) = restore()
    assertNotNull(queued(manager))
    assertEquals("still waiting while unreachable", 1, registered.count)
    manager.resumeAwaitingStorage()
    assertEquals("a later attempt while unreachable changes nothing", 1, registered.count)
    FakeDocumentTreeProvider.unreachable = false
    manager.resumeAwaitingStorage()
    assertTrue("the held item is registered once access is back", waitForRegistration())
    val deadline = System.currentTimeMillis() + 10000
    while (queued(manager) != null && System.currentTimeMillis() < deadline) Thread.sleep(10)
    assertNull(queued(manager))
    assertEquals("no duplicate document was ever created", listOf("ep.mp3"), documents())
    assertEquals(1, DeviceManager.dbManager.getLocalLibraryItems().size)
  }

  @Test fun theGrantComingBackAlsoReleasesTheWait() {
    savedDownload()
    revokeGrant()
    val (manager, _) = restore()
    assertNotNull(queued(manager))
    grant()
    manager.resumeAwaitingStorage()
    assertTrue(waitForRegistration())
    assertEquals(listOf("ep.mp3"), documents())
  }

  // --- reachable: recovery behaves as before ---

  @Test fun anAccessibleValidDocumentKeepsTheMovedPartAndIsRegistered() {
    savedDownload()
    val (manager, _) = restore()
    assertTrue(waitForRegistration())
    val deadline = System.currentTimeMillis() + 10000
    while (queued(manager) != null && System.currentTimeMillis() < deadline) Thread.sleep(10)
    assertEquals(listOf("ep.mp3"), documents())
    assertEquals(1, DeviceManager.dbManager.getLocalLibraryItems().size)
  }

  @Test fun aReachableFolderWhoseDocumentIsGoneStillResetsThePartForRecovery() {
    savedDownload()
    File(showDir, "ep.mp3").delete()
    val part = queued(restore().first)!!.downloadItemParts.single()
    assertFalse("a document that is really missing is not kept as finished", part.moved)
    assertFalse(part.completed)
    assertNull(part.completedDestinationUri)
  }

  @Test fun aReachableFolderWhoseDocumentIsNotTheRecordedFileStillResetsThePart() {
    savedDownload(documentSize = content.size + 5)
    val part = queued(restore().first)!!.downloadItemParts.single()
    assertFalse("an accessible document of another size is not the finished download", part.moved)
  }

  @Test fun recoveryIsNotSuppressedForGood() {
    savedDownload()
    FakeDocumentTreeProvider.unreachable = true
    val first = restore().first
    assertTrue(queued(first)!!.downloadItemParts.single().moved)
    first.destroy()
    // Another start with the folder reachable but the document deleted meanwhile: the legitimate reset applies
    FakeDocumentTreeProvider.unreachable = false
    File(showDir, "ep.mp3").delete()
    val part = queued(restore().first)!!.downloadItemParts.single()
    assertFalse(part.moved)
  }
}
