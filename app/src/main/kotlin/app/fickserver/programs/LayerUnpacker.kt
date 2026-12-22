package app.fickserver.programs

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import kotlin.io.path.readSymbolicLink


private val noFollow = arrayOf(LinkOption.NOFOLLOW_LINKS)

/** Tar bort allt utan att följa länkar, som kan peka på filer utanför mappen. */
fun deleteTree(path: Path) {
    if (!Files.exists(path, *noFollow)) return
    Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
            // Program kan ha gjort sina mappar skrivskyddade.
            dir.toFile().run { setReadable(true); setWritable(true); setExecutable(true) }
            return FileVisitResult.CONTINUE
        }

        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            Files.delete(file)
            return FileVisitResult.CONTINUE
        }

        override fun postVisitDirectory(dir: Path, e: IOException?): FileVisitResult {
            Files.delete(dir)
            return FileVisitResult.CONTINUE
        }
    })
}

/**
 * Följer länkar som om [root] vore hela filsystemet. Resultatet ligger alltid i [root],
 * även om en länk pekar på en absolut adress eller försöker ta sig ut med "..".
 */
fun resolveInRoot(root: Path, path: String, followLast: Boolean = true): Path {
    val left = ArrayDeque(path.split('/').filter { it.isNotEmpty() && it != "." })
    var here = root
    var links = 0
    while (left.isNotEmpty()) {
        val part = left.removeFirst()
        if (part == "..") {
            if (here != root) here = here.parent
            continue
        }
        val next = here.resolve(part)
        if ((left.isNotEmpty() || followLast) && Files.isSymbolicLink(next)) {
            if (++links > 40) throw IOException("Länkar i cirkel: $path")
            val target = next.readSymbolicLink().toString()
            if (target.startsWith("/")) here = root
            left.addAll(0, target.split('/').filter { it.isNotEmpty() && it != "." })
        } else {
            here = next
        }
    }
    return here
}

/** Packar upp ett lager (tar) ovanpå de tidigare, med samma regler som Docker. */
class LayerUnpacker(root: File) {
    private val root = root.toPath().also { Files.createDirectories(it) }.toRealPath()

    private class Header(val name: String, val mode: Int, val size: Long, val type: Char, val link: String)

    fun unpack(input: InputStream) {
        val fromThisLayer = HashSet<Path>()
        var longName: String? = null
        var longLink: String? = null
        var pax = emptyMap<String, String>()
        val block = ByteArray(512)
        while (true) {
            if (!input.readBlock(block)) break
            if (block.all { it == 0.toByte() }) break
            val raw = parse(block)
            when (raw.type) {
                'L' -> { longName = input.readText(raw.size); continue }
                'K' -> { longLink = input.readText(raw.size); continue }
                'x' -> { pax = parsePax(input.readContent(raw.size)); continue }
                'g' -> { input.readContent(raw.size); continue }
            }
            val header = Header(
                pax["path"] ?: longName ?: raw.name, raw.mode, pax["size"]?.toLongOrNull() ?: raw.size, raw.type,
                pax["linkpath"] ?: longLink ?: raw.link,
            )
            longName = null; longLink = null; pax = emptyMap()
            place(header, input, fromThisLayer)
        }
    }

    private fun place(header: Header, input: InputStream, fromThisLayer: HashSet<Path>) {
        val path = header.name.trim('/').removePrefix("./")
        val folderPath = path.substringBeforeLast('/', "")
        val name = path.substringAfterLast('/')
        if (name.isEmpty() || name == "." || name == "..") return input.skipContent(header.size)
        val folder = resolveInRoot(root, folderPath)
        if (!Files.isDirectory(folder)) {
            if (Files.exists(folder, *noFollow)) deleteTree(folder)
            Files.createDirectories(folder)
        }

        // .wh.namn betyder att filen togs bort i det här lagret, .wh..wh..opq att allt tidigare i mappen gjorde det.
        if (name == ".wh..wh..opq") {
            Files.newDirectoryStream(folder).use { all -> all.filter { it !in fromThisLayer }.forEach(::deleteTree) }
            return input.skipContent(header.size)
        }
        if (name.startsWith(".wh.")) {
            val gone = name.removePrefix(".wh.")
            if (gone.isNotEmpty() && gone != "." && gone != "..") deleteTree(folder.resolve(gone))
            return input.skipContent(header.size)
        }

        val target = folder.resolve(name)
        generateSequence(target) { it.parent }.takeWhile { it != root }.forEach { fromThisLayer.add(it) }
        val isFolder = Files.isDirectory(target, *noFollow)
        when (header.type) {
            '0', '\u0000', '7' -> {
                if (Files.exists(target, *noFollow)) deleteTree(target)
                Files.newOutputStream(target).use { out -> input.copyContent(header.size) { bytes, n -> out.write(bytes, 0, n) } }
                setMode(target, header.mode or 0b110_000_000)
            }
            '5' -> {
                if (!isFolder) {
                    // En länk till en mapp ska vara kvar, som /lib som pekar på /usr/lib.
                    if (Files.isSymbolicLink(target) && Files.isDirectory(resolveInRoot(root, path))) return
                    deleteTree(target)
                    Files.createDirectory(target)
                }
                setMode(target, header.mode or 0b111_000_000)
            }
            '2' -> {
                deleteTree(target)
                Files.createSymbolicLink(target, File(header.link).toPath())
            }
            '1' -> {
                val source = resolveInRoot(root, header.link, followLast = false)
                if (source == target) return
                deleteTree(target)
                // Android tillåter inte hårda länkar, så en vanlig länk får göra samma jobb.
                Files.createSymbolicLink(target, target.parent.relativize(source))
            }
            // Enheter och rör går inte att skapa utan rot, och /dev kommer ändå från telefonen.
            else -> input.skipContent(header.size)
        }
    }

    private fun setMode(path: Path, mode: Int) {
        val all = listOf(
            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE,
            PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_WRITE, PosixFilePermission.GROUP_EXECUTE,
            PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_WRITE, PosixFilePermission.OTHERS_EXECUTE,
        )
        Files.setPosixFilePermissions(path, all.filterIndexedTo(HashSet()) { i, _ -> mode and (0b100_000_000 shr i) != 0 })
    }

    private fun parse(block: ByteArray): Header {
        fun text(from: Int, length: Int): String {
            var end = from
            while (end < from + length && block[end] != 0.toByte()) end++
            return String(block, from, end - from, Charsets.UTF_8)
        }

        fun number(from: Int, length: Int): Long {
            // Stora tal lagras binärt med översta biten satt.
            if (block[from].toInt() and 0x80 != 0) {
                return (from + 1 until from + length).fold((block[from].toInt() and 0x7f).toLong()) { sum, i -> (sum shl 8) or (block[i].toLong() and 0xff) }
            }
            return text(from, length).trim().ifEmpty { "0" }.toLongOrNull(8) ?: throw IOException("Trasigt arkiv")
        }

        val prefix = if (text(257, 5) == "ustar" && block[263] == '0'.code.toByte()) text(345, 155) else ""
        val name = text(0, 100)
        val size = number(124, 12)
        if (size < 0) throw IOException("Trasigt arkiv")
        return Header(if (prefix.isEmpty()) name else "$prefix/$name", number(100, 8).toInt(), size, block[156].toInt().toChar(), text(157, 100))
    }

    private fun parsePax(bytes: ByteArray): Map<String, String> = buildMap {
        var at = 0
        while (at < bytes.size) {
            val space = (at until bytes.size).firstOrNull { bytes[it] == ' '.code.toByte() } ?: break
            val length = String(bytes, at, space - at).toIntOrNull()?.takeIf { it > space - at && at + it <= bytes.size } ?: break
            val line = String(bytes, space + 1, at + length - space - 2, Charsets.UTF_8)
            put(line.substringBefore('='), line.substringAfter('=', ""))
            at += length
        }
    }

    private fun InputStream.readBlock(block: ByteArray): Boolean {
        var got = 0
        while (got < block.size) {
            val n = read(block, got, block.size - got)
            if (n < 0) return if (got == 0) false else throw IOException("Arkivet är avklippt")
            got += n
        }
        return true
    }

    private inline fun InputStream.copyContent(size: Long, use: (ByteArray, Int) -> Unit) {
        val buffer = ByteArray(64 * 1024)
        var left = size
        while (left > 0) {
            val n = read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (n < 0) throw IOException("Arkivet är avklippt")
            use(buffer, n)
            left -= n
        }
        var padding = ((512 - size % 512) % 512).toInt()
        while (padding > 0) {
            val n = read(buffer, 0, padding)
            if (n < 0) throw IOException("Arkivet är avklippt")
            padding -= n
        }
    }

    private fun InputStream.skipContent(size: Long) = copyContent(size) { _, _ -> }

    private fun InputStream.readContent(size: Long): ByteArray {
        if (size > 1_000_000) throw IOException("Trasigt arkiv")
        val out = java.io.ByteArrayOutputStream()
        copyContent(size) { bytes, n -> out.write(bytes, 0, n) }
        return out.toByteArray()
    }

    private fun InputStream.readText(size: Long) = readContent(size).decodeToString().trimEnd('\u0000')
}
