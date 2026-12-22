package app.fickserver.programs

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/** Ett namn som `nginx`, `gitea/gitea:1` eller `ghcr.io/namn/avbild@sha256:…`. */
data class ImageName(val registry: String, val path: String, val reference: String) {
    companion object {
        private val valid = Regex("[a-z0-9]+(?:(?:[./]|_{1,2}|-+)[a-z0-9]+)*")
        private val validRegistry = Regex("[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?(?::[0-9]{1,5})?")
        private val validReference = Regex("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}|sha256:[0-9a-f]{64}")

        /** Null om det inte är ett giltigt namn. */
        fun parse(text: String): ImageName? {
            val name = text.trim().removePrefix("docker://").removePrefix("https://")
            val first = name.substringBefore('/', "")
            val hasRegistry = '.' in first || ':' in first || first == "localhost"
            val rest = if (hasRegistry) name.substringAfter('/') else name
            val beforeDigest = rest.substringBefore('@')
            val path = beforeDigest.substringBefore(':')
            val reference = if ('@' in rest) rest.substringAfter('@') else beforeDigest.substringAfter(':', "latest")
            if (!valid.matches(path) || !validReference.matches(reference) || hasRegistry && !validRegistry.matches(first)) return null
            val hub = !hasRegistry || first == "docker.io"
            return ImageName(
                if (hub) "registry-1.docker.io" else first,
                if (hub && '/' !in path) "library/$path" else path, reference,
            )
        }
    }
}

/** Hur programmet i avbilden ska startas, enligt den som gjorde den. */
data class ImageConfig(
    val command: List<String> = emptyList(),
    val entrypoint: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    val workDir: String = "/",
    val user: String = "",
    val volumes: List<String> = emptyList(),
    val ports: List<Int> = emptyList(),
)

data class Layer(val digest: String, val size: Long)

class Image(val config: ImageConfig, val layers: List<Layer>) {
    val size get() = layers.sumOf { it.size }
}

class NoSuchImageException : IOException("Avbilden finns inte, eller så kräver den inloggning")
class WrongProcessorException : IOException("Avbilden finns inte för den här telefonens processor")
class TooManyDownloadsException : IOException("För många hämtningar")
class UnsupportedImageException(message: String) : IOException(message)

/** Hämtar avbilder från Docker Hub och andra register som följer OCI-standarden. */
class Registry(private val name: ImageName, private val architecture: String) {
    private val base = "${if (name.registry.startsWith("localhost") || name.registry.startsWith("127.0.0.1")) "http" else "https"}://${name.registry}/v2/${name.path}"
    private var token: String? = null

    fun image(): Image {
        var manifest = manifest(name.reference)
        manifest["manifests"]?.jsonArray?.let { all ->
            val match = all.map { it.jsonObject }.firstOrNull { entry ->
                val platform = entry["platform"]?.jsonObject ?: return@firstOrNull false
                val variant = platform.text("variant")
                platform.text("os") == "linux" && platform.text("architecture") == architecture &&
                    (architecture != "arm" || variant == null || variant == "v7")
            } ?: throw WrongProcessorException()
            manifest = manifest(match.text("digest")!!)
        }
        val layers = manifest["layers"]?.jsonArray?.map { it.jsonObject } ?: throw UnsupportedImageException("Avbilden har ett för gammalt format")
        if (layers.any { it.text("mediaType").orEmpty().endsWith("zstd") }) throw UnsupportedImageException("Avbilden är packad med zstd, som appen inte stöder")
        val digest = manifest["config"]!!.jsonObject.text("digest")!!
        val config = json.parseToJsonElement(blob(digest).use { it.readBytes() }.also { verify(it, digest) }.decodeToString()).jsonObject
        // En avbild utan plattformslista kan vara gjord för en annan processor.
        if (config.text("architecture") != null && config.text("architecture") != architecture) throw WrongProcessorException()
        return Image(
            parseConfig(config["config"] as? JsonObject ?: JsonObject(emptyMap())),
            layers.map { Layer(it.text("digest")!!, it["size"]!!.jsonPrimitive.longOrNull ?: 0) },
        )
    }

    /** Hämtar och packar upp ett lager på samma gång, så att det inte tar dubbel plats. */
    fun unpack(layer: Layer, root: File, onRead: (Long) -> Unit) {
        val digest = MessageDigest.getInstance("SHA-256")
        val counted = object : FilterInputStream(DigestInputStream(blob(layer.digest), digest)) {
            var total = 0L
            override fun read() = super.read().also { if (it >= 0) onRead(++total) }
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, len).also { if (it > 0) { total += it; onRead(total) } }
        }
        counted.use { input ->
            LayerUnpacker(root).unpack(GZIPInputStream(input, 64 * 1024))
            // Läs klart det som ligger efter arkivet, annars stämmer inte kontrollsumman.
            val rest = ByteArray(8192)
            while (input.read(rest) >= 0) Unit
        }
        if ("sha256:" + digest.digest().hex() != layer.digest) throw IOException("Hämtningen blev skadad på vägen")
    }

    private fun manifest(reference: String): JsonObject {
        val bytes = open("$base/manifests/$reference", MANIFESTS).use { it.readBytes() }
        if (reference.startsWith("sha256:")) verify(bytes, reference)
        return json.parseToJsonElement(bytes.decodeToString()).jsonObject
    }

    private fun blob(digest: String) = open("$base/blobs/$digest", "*/*")

    private fun open(address: String, accept: String): InputStream {
        var url = URL(address)
        var loggedIn = false
        repeat(8) {
            val connection = url.openConnection() as HttpURLConnection
            connection.connectTimeout = 20_000
            connection.readTimeout = 40_000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept", accept)
            connection.setRequestProperty("Accept-Encoding", "identity")
            // Biljetten gäller bara registret, inte servern som det skickar oss vidare till.
            if (url.host == URI("https://${name.registry}").host) token?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
            when (val status = connection.responseCode) {
                200 -> return connection.inputStream
                301, 302, 303, 307, 308 -> {
                    url = URL(url, connection.getHeaderField("Location") ?: throw IOException("Registret svarade konstigt"))
                    connection.disconnect()
                }
                401 -> {
                    val challenge = connection.getHeaderField("WWW-Authenticate").orEmpty()
                    connection.disconnect()
                    if (loggedIn || !challenge.startsWith("Bearer", ignoreCase = true)) throw NoSuchImageException()
                    loggedIn = true
                    token = fetchToken(challenge)
                }
                403, 404 -> throw NoSuchImageException()
                429 -> throw TooManyDownloadsException()
                else -> throw IOException("Registret svarade $status")
            }
        }
        throw IOException("Registret skickade runt anropet")
    }

    private fun fetchToken(challenge: String): String {
        val parts = Regex("""(\w+)="([^"]*)"""").findAll(challenge).associate { it.groupValues[1] to it.groupValues[2] }
        val realm = parts["realm"]?.takeIf { it.startsWith("https://") || "://127.0.0.1" in it } ?: throw NoSuchImageException()
        val query = listOf("service" to parts["service"].orEmpty(), "scope" to "repository:${name.path}:pull")
            .joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
        val connection = URL("$realm?$query").openConnection() as HttpURLConnection
        connection.connectTimeout = 20_000
        connection.readTimeout = 20_000
        when (connection.responseCode) {
            200 -> Unit
            429 -> throw TooManyDownloadsException()
            else -> throw NoSuchImageException()
        }
        val answer = json.parseToJsonElement(connection.inputStream.use { it.readBytes() }.decodeToString()).jsonObject
        return answer.text("token") ?: answer.text("access_token") ?: throw NoSuchImageException()
    }

    private fun verify(bytes: ByteArray, digest: String) {
        val actual = "sha256:" + MessageDigest.getInstance("SHA-256").digest(bytes).hex()
        if (actual != digest) throw IOException("Hämtningen blev skadad på vägen")
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private val MANIFESTS = listOf(
            "application/vnd.oci.image.index.v1+json", "application/vnd.docker.distribution.manifest.list.v2+json",
            "application/vnd.oci.image.manifest.v1+json", "application/vnd.docker.distribution.manifest.v2+json",
        ).joinToString(", ")

        private fun JsonObject.text(key: String) = this[key]?.jsonPrimitive?.contentOrNull
        private fun JsonElement?.strings() = (this as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
        private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

        private fun parseConfig(config: JsonObject) = ImageConfig(
            command = config["Cmd"].strings(),
            entrypoint = config["Entrypoint"].strings(),
            env = config["Env"].strings().associate { it.substringBefore('=') to it.substringAfter('=', "") },
            workDir = config.text("WorkingDir").orEmpty().ifEmpty { "/" },
            user = config.text("User").orEmpty(),
            volumes = (config["Volumes"] as? JsonObject)?.keys.orEmpty().toList(),
            ports = (config["ExposedPorts"] as? JsonObject)?.keys.orEmpty().filterNot { it.endsWith("/udp") }
                .mapNotNull { it.substringBefore('/').toIntOrNull() },
        )
    }
}
