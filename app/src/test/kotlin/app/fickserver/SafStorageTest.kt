package app.fickserver

import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsProvider
import androidx.test.core.app.ApplicationProvider
import app.fickserver.engine.finish
import app.fickserver.engine.freeName
import app.fickserver.engine.write
import app.fickserver.service.SafStorage
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/** En lagringsapp som räknar hur många frågor den får. Id är sökvägen, precis som i Androids egen. */
class CountingProvider : DocumentsProvider() {
    companion object {
        lateinit var root: File
        var queries = 0
        var canRename = true

        /** Körs efter att en mapp har lästs, men innan svaret lämnas. */
        var afterListing: (() -> Unit)? = null
    }

    override fun onCreate() = true
    override fun queryRoots(projection: Array<out String>?): Cursor = MatrixCursor(arrayOf())
    override fun isChildDocument(parent: String, child: String) = child.startsWith(parent)
    private fun file(id: String) = File(root, id.removePrefix("rot"))
    private fun id(file: File) = "rot" + file.path.removePrefix(root.path)

    private fun cursor(files: List<File>, projection: Array<out String>?): Cursor {
        queries++
        return MatrixCursor(projection!!).apply {
            files.forEach {
                addRow(projection.map { column ->
                    when (column) {
                        Document.COLUMN_DOCUMENT_ID -> id(it)
                        Document.COLUMN_DISPLAY_NAME -> it.name
                        Document.COLUMN_MIME_TYPE -> if (it.isDirectory) Document.MIME_TYPE_DIR else "application/octet-stream"
                        Document.COLUMN_SIZE -> it.length()
                        else -> it.lastModified()
                    }
                }.toTypedArray())
            }
        }
    }

    override fun queryDocument(id: String, projection: Array<out String>?) =
        cursor(listOf(file(id).also { if (!it.exists()) throw IllegalArgumentException("$id finns inte") }), projection)

    override fun queryChildDocuments(parent: String, projection: Array<out String>?, order: String?) =
        cursor(file(parent).listFiles()!!.toList(), projection).also { afterListing?.let { after -> afterListing = null; after() } }
    override fun openDocument(id: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor =
        ParcelFileDescriptor.open(file(id), ParcelFileDescriptor.parseMode(mode))

    override fun createDocument(parent: String, type: String, name: String): String =
        id(File(file(parent), name).also { if (type == Document.MIME_TYPE_DIR) it.mkdir() else it.createNewFile() })

    override fun deleteDocument(id: String) {
        file(id).deleteRecursively()
    }

    override fun renameDocument(id: String, name: String): String {
        if (!canRename) throw UnsupportedOperationException("Går inte")
        val to = File(file(id).parentFile, name)
        check(!to.exists() && file(id).renameTo(to))
        return id(to)
    }

    override fun moveDocument(id: String, from: String, to: String): String {
        if (!canRename) throw UnsupportedOperationException("Går inte")
        val target = File(file(to), file(id).name)
        check(file(id).renameTo(target))
        return id(target)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SafStorageTest {
    @get:Rule val temp = TemporaryFolder()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val tree = DocumentsContract.buildTreeDocumentUri("test.lagring", "rot")
    private var now = 0L
    private lateinit var storage: SafStorage

    @Before fun setUp() {
        CountingProvider.root = temp.root
        CountingProvider.canRename = true
        CountingProvider.afterListing = null
        val info = ProviderInfo().apply {
            authority = "test.lagring"
            exported = true
            grantUriPermissions = true
            readPermission = "android.permission.MANAGE_DOCUMENTS"
            writePermission = "android.permission.MANAGE_DOCUMENTS"
        }
        Robolectric.buildContentProvider(CountingProvider::class.java).create(info)
        storage = SafStorage(context, tree) { now }
        CountingProvider.queries = 0
    }

    private fun queries(block: () -> Unit): Int {
        val before = CountingProvider.queries
        block()
        return CountingProvider.queries - before
    }

    @Test fun aFileThatVanishedElsewhereIsJustGone() {
        File(temp.root, "a.txt").writeText("a")
        assertNotNull(storage.stat("a.txt"))
        File(temp.root, "a.txt").delete()
        assertEquals(null, storage.stat("a.txt"))
        storage.write("a.txt") { it.write("ny".toByteArray()) }
        assertEquals("ny", storage.open("a.txt").use { it.readBytes().decodeToString() })
    }

    /** En långsam läsning av mappen får inte gömma en fil som skapades under tiden. */
    @Test fun aSlowListingDoesNotHideNewFiles() {
        File(temp.root, "borta.txt").writeText("x")
        storage.list("")
        CountingProvider.afterListing = {
            storage.create("på väg.del").use { it.write("hej".toByteArray()) }
            storage.delete("borta.txt")
        }
        storage.list("")
        assertEquals(0, queries { assertNotNull(storage.peek("på väg.del")) })
        assertEquals(null, storage.peek("borta.txt"))
        storage.rename("på väg.del", "framme.txt")
        assertEquals(listOf("framme.txt"), temp.root.list()!!.toList())
    }

    @Test fun aGalleryAsksAndroidOnce() {
        repeat(500) { File(temp.root, "bild$it.jpg").writeText("x") }
        assertEquals(1, queries { storage.list("") })
        assertEquals(0, queries { repeat(500) { assertNotNull(storage.peek("bild$it.jpg")); storage.uri("bild$it.jpg") } })
        // En färsk kontroll av en känd fil är en fråga, inte en hel mapp.
        assertEquals(1, queries { storage.stat("bild7.jpg") })
    }

    @Test fun manyUploadsDoNotRereadTheFolder() {
        repeat(300) { File(temp.root, "gammal$it").writeText("x") }
        val count = queries {
            repeat(50) { n ->
                val name = storage.freeName("", "image.jpg")
                storage.write(name) { it.write("nr $n".toByteArray()) }
            }
        }
        assertTrue("$count frågor", count < 10)
        assertEquals("nr 0", File(temp.root, "image.jpg").readText())
        assertEquals("nr 49", File(temp.root, "image (49).jpg").readText())
        assertEquals(350, temp.root.list()!!.size)
    }

    @Test fun changesFromOutsideAreNoticed() {
        File(temp.root, "a.txt").writeText("ett")
        assertEquals(3L, storage.stat("a.txt")!!.size)
        File(temp.root, "a.txt").writeText("längre")
        assertEquals(7L, storage.stat("a.txt")!!.size)
        File(temp.root, "a.txt").delete()
        assertNull(storage.stat("a.txt"))
        assertNull(storage.stat("b.txt"))
        File(temp.root, "b.txt").writeText("ny")
        now += 5_000
        assertNotNull(storage.stat("b.txt"))
    }

    @Test fun renameMoveAndDelete() {
        File(temp.root, "mapp").mkdir()
        File(temp.root, "a.txt").writeText("ett")
        storage.rename("a.txt", "mapp/b.txt")
        assertEquals("ett", File(temp.root, "mapp/b.txt").readText())
        assertNull(storage.stat("a.txt"))
        assertEquals("ett", storage.open("mapp/b.txt").use { it.readBytes().decodeToString() })
        storage.rename("mapp", "ny mapp")
        assertEquals(listOf("b.txt"), storage.list("ny mapp").map { it.name })
        assertThrows(IOException::class.java) { storage.rename("ny mapp/b.txt", "ny mapp/b.txt") }
        storage.delete("ny mapp")
        assertNull(storage.stat("ny mapp/b.txt"))
    }

    @Test fun overwritingKeepsTheOldFileUntilTheNewIsReady() {
        File(temp.root, "index.html").writeText("gammal")
        assertThrows(IOException::class.java) {
            storage.write("index.html") {
                it.write("halv".toByteArray())
                throw IOException("Avbrott")
            }
        }
        assertEquals("gammal", File(temp.root, "index.html").readText())
        storage.write("index.html") { it.write("ny".toByteArray()) }
        assertEquals("ny", File(temp.root, "index.html").readText())
        assertEquals(listOf("index.html"), temp.root.list()!!.toList())
    }

    @Test fun appsThatCannotRenameStillWork() {
        CountingProvider.canRename = false
        File(temp.root, "a.txt").writeText("gammal")
        storage.write("a.txt") { it.write("ny".toByteArray()) }
        storage.write("b.txt") { it.write("två".toByteArray()) }
        assertEquals("ny", File(temp.root, "a.txt").readText())
        assertEquals("två", File(temp.root, "b.txt").readText())
        assertEquals(setOf("a.txt", "b.txt"), temp.root.list()!!.toSet())
    }

    @Test fun papperskorgenFungerarMedEnValdMapp() {
        File(temp.root, "Resor/2024").mkdirs()
        File(temp.root, "Resor/2024/a.txt").writeText("ett")
        val trash = app.fickserver.engine.Trash(storage)
        val id = trash.put("Resor/2024/a.txt")
        assertNull(storage.stat("Resor/2024/a.txt"))
        assertEquals("Resor/2024/a.txt", trash.list().items.single().path)
        assertEquals("Resor/2024/a.txt", trash.restore(id))
        assertEquals("ett", File(temp.root, "Resor/2024/a.txt").readText())

        // Kan mappen inte flytta filer ska filen ligga kvar orörd, och inget skräp bli över.
        CountingProvider.canRename = false
        assertThrows(IOException::class.java) { trash.put("Resor/2024/a.txt") }
        assertEquals("ett", File(temp.root, "Resor/2024/a.txt").readText())
        assertNull(storage.stat(".papperskorg"))
    }
}
