package nl.vdzon.hkhworkflow.adminlog.internal

import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import nl.vdzon.hkhworkflow.settings.SettingsService
import nl.vdzon.hkhworkflow.settings.WorkflowSettings
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

/**
 * De mappen waar een verzoek van hkh-admin over mag gaan, en wat daarbinnen nooit wordt verstuurd. Deze grens ligt hier, in de app: wat hkh-admin
 * ook vraagt, een pad daarbuiten wordt geweigerd. Paden worden eerst echt gemaakt (`..` en koppelingen opgelost) en dan pas vergeleken.
 */
internal class AllowedFiles(roots: List<Path>, private val forbidden: Set<Path> = emptySet()) {
    val roots: List<Path> = roots.filter { it.isAbsolute }.mapNotNull { real(it) }.filter { it.isDirectory() }.distinct()

    /** Het echte pad als [path] bestaat en in een toegestane map ligt, anders null. */
    fun resolve(path: String): Path? {
        val real = runCatching { Path.of(path.trim()) }.getOrNull()?.takeIf { it.isAbsolute }?.let(::real) ?: return null
        return real.takeIf { roots.any { root -> it.startsWith(root) } }
    }

    /** Een bestand dat een wachtwoord of sleutel kan bevatten: de instellingen van de app en van de programma's. */
    fun secret(file: Path): Boolean {
        val name = file.name.lowercase()
        return real(file) in forbidden || SECRET_EXTENSIONS.any { name.endsWith(it) } || SECRET_WORDS.any { it in name }
    }

    private fun real(path: Path): Path? = runCatching { path.toRealPath() }.getOrNull()

    companion object {
        private val SECRET_EXTENSIONS = listOf(".ini", ".cfg", ".conf", ".env", ".key", ".pem", ".pfx", ".p12", ".kdbx")
        private val SECRET_WORDS = listOf("settings", "instellingen", "password", "wachtwoord", "secret", "credential")

        /** De werkmap, de back-upmappen, de mappen met scans, de map voor resten en het eigen logboek. */
        fun of(settings: WorkflowSettings, logDir: Path, settingsFile: Path): AllowedFiles {
            val folders = listOf(settings.testFolder, settings.leftoversFolder) +
                settings.collections.values.flatMap { listOf(it.backup100pctFolder, it.backupPdfFolder) } +
                settings.sourceRoots().map { it.path }
            val paths = folders.map { it.trim() }.filter { it.isNotEmpty() }.mapNotNull { runCatching { Path.of(it) }.getOrNull() }.filter { it.isAbsolute }
            // Let op: een Path is zelf een reeks van zijn delen, dus `paths + pad` zou de losse mapnamen toevoegen.
            return AllowedFiles(paths + listOf(logDir.toAbsolutePath()), setOfNotNull(runCatching { settingsFile.toRealPath() }.getOrNull()))
        }
    }
}

/**
 * Bestanden opsturen op verzoek van hkh-admin, voor onderzoek op afstand (Robbert kan niet bij de server van de HKH). De app vraagt elke minuut of
 * er een verzoek klaarstaat voor deze computer: de inhoud van een map, of een aantal bestanden. Hij leest alleen, alleen uit [AllowedFiles], en stuurt
 * nooit een bestand dat een wachtwoord kan bevatten. Elk verzoek komt in het app-log. De beheerder van de app kan het uitzetten (`remoteFileRequests`).
 * Een fout of een onbereikbare server mag de app nooit hinderen.
 */
@Component
class FileRequestWorker(
    private val settingsService: SettingsService,
    private val client: AdminLogClient,
    private val mapper: ObjectMapper,
    @Value("\${hkh.workflow.log-dir:logs}") logDir: String,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val logDir = Path.of(logDir)
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    /** Wachten na "te veel meldingen"; de tests slaan het over. */
    internal var pause: (Long) -> Unit = { Thread.sleep(it) }

    @Scheduled(fixedDelayString = "\${hkh.workflow.file-request-interval-ms:60000}", initialDelayString = "\${hkh.workflow.file-request-initial-ms:45000}")
    fun scheduled() {
        runCatching { poll() }.onFailure { log.debug("Verzoeken om bestanden ophalen mislukt: {}", it.message) }
    }

    /** Haalt de openstaande verzoeken op en voert ze uit. Geeft het aantal afgehandelde verzoeken terug. */
    internal fun poll(): Int {
        val settings = settingsService.get()
        if (!settings.remoteFileRequests) return 0
        val response = send(HttpRequest.newBuilder(uri("?source=${enc(client.source())}&computer=${enc(client.computer)}")).GET(), 15)
        if (response.statusCode() != 200) return 0
        val requests = mapper.readTree(response.body()).takeIf { it.isArray } ?: return 0
        if (requests.isEmpty) return 0
        val allowed = AllowedFiles.of(settings, logDir, settingsService.settingsFile())
        requests.forEach { request ->
            val id = request.path("id").asString("")
            val paths = request.path("paths").let { node -> (0 until node.size()).map { node.get(it).asString("") } }
            val result = runCatching {
                if (request.path("kind").asString("") == "LIST") list(allowed, paths.firstOrNull().orEmpty(), request.path("recursive").asBoolean(false)) else files(allowed, id, paths)
            }.getOrElse { e ->
                log.warn("Verzoek van hkh-admin {} mislukt: {}", id, e.message)
                mapper.createObjectNode().put("failed", true).put("message", "Mislukt in de app: ${e.message}".take(500))
            }
            result.put("source", client.source()).put("computer", client.computer)
            val sent = send(HttpRequest.newBuilder(uri("/$id/result")).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(result))), 30)
            if (sent.statusCode() !in 200..299) log.warn("hkh-admin nam het resultaat van verzoek {} niet aan (status {})", id, sent.statusCode())
        }
        return requests.size()
    }

    /** De inhoud van een map; een leeg pad geeft de mappen waar de app bij mag. */
    private fun list(allowed: AllowedFiles, path: String, recursive: Boolean): ObjectNode {
        val result = mapper.createObjectNode()
        val entries = result.putArray("entries")
        fun add(p: Path) {
            val directory = p.isDirectory()
            entries.addObject().apply {
                put("path", p.toString())
                put("directory", directory)
                if (!directory) runCatching { Files.size(p) }.getOrNull()?.let { put("size", it) }
                runCatching { Files.getLastModifiedTime(p).toInstant().toString() }.getOrNull()?.let { put("modified", it) }
            }
        }
        if (path.isBlank()) {
            log.info("Verzoek van hkh-admin: welke mappen mag de app tonen ({} mappen)", allowed.roots.size)
            allowed.roots.forEach(::add)
            return result
        }
        val dir = allowed.resolve(path)?.takeIf { it.isDirectory() }
            ?: return result.put("failed", true).put("message", "Deze map bestaat niet of ligt buiten de mappen waar de app bij mag: $path")
        log.info("Verzoek van hkh-admin: de inhoud van {}{}", dir, if (recursive) " met submappen" else "")
        var truncated = false
        fun walk(folder: Path, depth: Int) {
            val children = runCatching { Files.list(folder).use { s -> s.sorted().toList() } }.getOrDefault(emptyList())
            for (child in children) {
                if (entries.size() >= MAX_ENTRIES) { truncated = true; return }
                add(child)
                if (recursive && depth < MAX_DEPTH && child.isDirectory() && !Files.isSymbolicLink(child)) walk(child, depth + 1)
            }
        }
        walk(dir, 1)
        return result.put("truncated", truncated)
    }

    /** Stuurt de gevraagde bestanden in stukken; wat niet kan of mag, komt met de reden in het resultaat. */
    private fun files(allowed: AllowedFiles, id: String, paths: List<String>): ObjectNode {
        val result = mapper.createObjectNode()
        val outcomes = result.putArray("files")
        fun outcome(path: String, status: String, message: String) {
            outcomes.addObject().put("path", path).put("status", status).put("message", message)
            log.info("Verzoek van hkh-admin: {} niet verstuurd ({})", path, message)
        }
        for (path in paths) {
            val file = allowed.resolve(path)
            when {
                file == null && runCatching { Files.exists(Path.of(path)) }.getOrDefault(false) -> outcome(path, "REFUSED", "Ligt buiten de mappen waar de app bij mag")
                file == null || !file.isRegularFile() -> outcome(path, "MISSING", "Bestaat niet (of is een map)")
                allowed.secret(file) -> outcome(path, "REFUSED", "Kan een wachtwoord bevatten; zulke bestanden stuurt de app nooit")
                Files.size(file) > MAX_FILE_BYTES -> outcome(path, "TOO_LARGE", "Groter dan ${MAX_FILE_BYTES / 1_000_000} MB")
                Files.size(file) == 0L -> outcome(path, "FAILED", "Het bestand is leeg")
                else -> upload(id, path, file)?.let { outcome(path, "FAILED", it) } ?: log.info("Verzoek van hkh-admin: {} verstuurd ({} bytes)", file, Files.size(file))
            }
        }
        return result
    }

    /** null als het bestand is aangekomen, anders de reden. */
    private fun upload(id: String, path: String, file: Path): String? {
        val bytes = Files.readAllBytes(file)
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(bytes.size, offset + CHUNK)
            val query = "/$id/files?source=${enc(client.source())}&path=${enc(path)}&offset=$offset&total=${bytes.size}&sha256=$sha"
            var attempts = 0
            while (true) {
                val response = send(HttpRequest.newBuilder(uri(query)).header("Content-Type", "application/octet-stream").PUT(HttpRequest.BodyPublishers.ofByteArray(bytes, offset, end - offset)), 120)
                if (response.statusCode() in 200..299) break
                if (response.statusCode() == 429 && ++attempts <= MAX_WAITS) {
                    pause((response.headers().firstValue("Retry-After").map { it.toLongOrNull() ?: 60L }.orElse(60L)).coerceIn(1, 120) * 1000)
                    continue
                }
                return "hkh-admin nam het niet aan (status ${response.statusCode()}): ${response.body().take(200)}"
            }
            offset = end
        }
        return null
    }

    private fun send(builder: HttpRequest.Builder, seconds: Long): HttpResponse<String> = http.send(
        builder.timeout(Duration.ofSeconds(seconds)).header(AdminLogClient.KEY_HEADER, AdminLogClient.INGEST_KEY).header("User-Agent", "hkh-workflow/${client.appVersion}").build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun uri(rest: String) = URI.create("${client.baseUrl}/api/workflow-log/file-requests$rest")

    private fun enc(value: String) = URLEncoder.encode(value, Charsets.UTF_8)

    companion object {
        /** Onder de grens van 1 MB per bericht van het meldpunt (en van de nginx ervoor). */
        internal const val CHUNK = 900_000
        private const val MAX_FILE_BYTES = 50L * 1000 * 1000
        private const val MAX_ENTRIES = 3000
        private const val MAX_DEPTH = 8
        private const val MAX_WAITS = 5
    }
}
