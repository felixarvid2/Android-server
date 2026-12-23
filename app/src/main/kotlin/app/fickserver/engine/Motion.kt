package app.fickserver.engine

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs

/**
 * Upptäcker att något rör sig framför kameran. Bilden delas i rutor och varje ruta jämförs med hur den brukar se
 * ut. Att hela bilden ändras lika mycket, som när en lampa tänds eller solen går i moln, räknas inte.
 */
class MotionDetector(private val cells: Int) {
    private var usual: FloatArray? = null
    private var inRow = 0

    /** [light] är medelljuset i varje ruta, 0 till 255. Returnerar sant när en rörelse är säker. */
    fun feed(light: FloatArray): Boolean {
        val before = usual ?: return false.also { usual = light.copyOf() }
        val changes = FloatArray(cells) { light[it] - before[it] }
        val overall = changes.sorted()[cells / 2]
        val moved = changes.count { abs(it - overall) > THRESHOLD }
        // Bilden glider långsamt mot det nya, så att en flyttad stol slutar räknas efter ett tag.
        for (i in 0 until cells) before[i] += changes[i] * LEARNING
        // Kamerans autofokus kan störa en enstaka bild.
        inRow = if (moved >= maxOf(2, cells / 100)) inRow + 1 else 0
        return inRow >= 2
    }

    private companion object {
        const val THRESHOLD = 14f
        const val LEARNING = 0.12f
    }
}

/** Bilder från rörelsevakten. Bara de senaste sparas. */
class MotionLog(private val folder: File, private val keep: Int = 200) {
    private val times = CopyOnWriteArrayList(folder.apply { mkdirs() }.listFiles().orEmpty().mapNotNull { it.name.removeSuffix(".jpg").toLongOrNull() }.sorted())

    @Synchronized
    fun add(picture: ByteArray, time: Long = System.currentTimeMillis()) {
        File(folder, "$time.jpg").writeBytes(picture)
        times += time
        while (times.size > keep) File(folder, "${times.removeAt(0)}.jpg").delete()
    }

    /** Nyast först. */
    fun all(): List<Long> = times.toList().asReversed()
    fun get(time: Long): ByteArray? = if (time in times) runCatching { File(folder, "$time.jpg").readBytes() }.getOrNull() else null

    @Synchronized
    fun clear() {
        times.forEach { File(folder, "$it.jpg").delete() }
        times.clear()
    }
}
