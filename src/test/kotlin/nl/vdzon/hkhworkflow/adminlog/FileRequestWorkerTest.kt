package nl.vdzon.hkhworkflow.adminlog

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import nl.vdzon.hkhworkflow.adminlog.internal.AdminLogClient
import nl.vdzon.hkhworkflow.adminlog.internal.AllowedFiles
import nl.vdzon.hkhworkflow.adminlog.internal.FileRequestWorker
import nl.vdzon.hkhworkflow.settings.SettingsService
import nl.vdzon.hkhworkflow.settings.WorkflowProperties
import nl.vdzon.hkhworkflow.settings.WorkflowSettings
import nl.vdzon.hkhworkflow.settings.internal.DefaultSettingsService
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

/** De app haalt verzoeken van hkh-admin op en stuurt een maplijst of bestanden, maar alleen uit zijn eigen mappen en nooit iets met een wachtwoord. */
class FileRequestWorkerTest {
    @TempDir
    lateinit var dir: Path

    private val mapper = ObjectMapper()
    private var open = "[]"
    private var tooManyOnce = false
    private val polls = CopyOnWriteArrayList<String>()
    private val results = CopyOnWriteArrayList<JsonNode>()
    private val chunks = CopyOnWriteArrayList<Triple<Map<String, String>, ByteArray, String?>>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/api/workflow-log/file-requests") { ex ->
            val body = ex.requestBody.readAllBytes()
            val query = ex.requestURI.rawQuery.orEmpty().split('&').filter { it.contains('=') }.associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8) }
            when {
                ex.requestMethod == "GET" -> { polls.add(query["source"].orEmpty()); val out = open.toByteArray(); open = "[]"; ex.sendResponseHeaders(200, out.size.toLong()); ex.responseBody.write(out) }
                ex.requestMethod == "PUT" && tooManyOnce -> { tooManyOnce = false; ex.responseHeaders.add("Retry-After", "7"); ex.sendResponseHeaders(429, -1) }
                ex.requestMethod == "PUT" -> { chunks.add(Triple(query, body, ex.requestHeaders.getFirst("X-HKH-Workflow-Key"))); ex.sendResponseHeaders(200, -1) }
                else -> { results.add(mapper.readTree(body)); ex.sendResponseHeaders(204, -1) }
            }
            ex.close()
        }
        start()
    }
    private lateinit var settings: SettingsService
    private lateinit var worker: FileRequestWorker
    private lateinit var work: Path
    private val pauses = mutableListOf<Long>()

    @BeforeTest
    fun setUp() {
        work = Files.createDirectories(dir.resolve("werkmap/Carla/archief/images/small")).parent.parent.parent.parent
        Files.createDirectories(dir.resolve("logs"))
        Files.createDirectories(dir.resolve("geheim"))
        settings = DefaultSettingsService(mapper, WorkflowProperties(settingsFile = dir.resolve("werkmap/hkh-workflow-settings.json").toString()))
        settings.save(WorkflowSettings(testFolder = work.toString(), ftpPassword = "geheim"))
        worker = FileRequestWorker(settings, AdminLogClient(mapper, "http://127.0.0.1:${server.address.port}"), mapper, dir.resolve("logs").toString()).also { it.pause = { ms -> pauses += ms } }
    }

    @AfterTest
    fun stop() = server.stop(0)

    private fun request(kind: String, paths: List<String>, recursive: Boolean = false) {
        open = mapper.writeValueAsString(listOf(mapOf("id" to "11111111-2222-3333-4444-555555555555", "kind" to kind, "paths" to paths, "recursive" to recursive)))
    }

    private fun JsonNode.paths(name: String) = (0 until path(name).size()).map { path(name).get(it) }

    @Test
    fun `zonder verzoek gebeurt er niets, en met de schakelaar uit vraagt de app het niet eens`() {
        assertEquals(0, worker.poll())
        assertEquals(1, polls.size)
        assertTrue(polls.single().isNotEmpty())
        settings.save(settings.get().copy(remoteFileRequests = false))
        request("LIST", emptyList())
        assertEquals(0, worker.poll())
        assertEquals(1, polls.size)
        assertTrue(results.isEmpty())
    }

    @Test
    fun `een leeg pad geeft de mappen waar de app bij mag, een map geeft zijn inhoud`() {
        request("LIST", emptyList())
        assertEquals(1, worker.poll())
        val roots = results.single().paths("entries").map { it.path("path").asString() }
        assertEquals(setOf(work.toRealPath().toString(), dir.resolve("logs").toRealPath().toString()), roots.toSet())

        Files.write(work.resolve("Carla/archief/images/small/12050.jpg"), ByteArray(7673))
        Files.write(work.resolve("Carla/notitie.txt"), ByteArray(5))
        results.clear()
        request("LIST", listOf(work.resolve("Carla").toString()))
        worker.poll()
        val flat = results.single().paths("entries")
        assertEquals(listOf("archief", "notitie.txt"), flat.map { Path.of(it.path("path").asString()).fileName.toString() })
        assertTrue(flat[0].path("directory").asBoolean())
        assertEquals(5, flat[1].path("size").asInt())
        assertTrue(flat[1].path("modified").asString().isNotEmpty())

        results.clear()
        request("LIST", listOf(work.resolve("Carla").toString()), recursive = true)
        worker.poll()
        val deep = results.single()
        assertTrue(deep.paths("entries").any { it.path("path").asString().endsWith("12050.jpg") && it.path("size").asInt() == 7673 })
        assertFalse(deep.path("truncated").asBoolean())
        assertFalse(deep.path("failed").asBoolean(false))
    }

    @Test
    fun `een map buiten de eigen mappen wordt geweigerd, ook via een omweg`() {
        Files.write(dir.resolve("geheim/x.txt"), ByteArray(3))
        for (path in listOf(dir.resolve("geheim").toString(), work.resolve("..").resolve("geheim").toString(), "geheim", "")) {
            if (path.isEmpty()) continue
            results.clear()
            request("LIST", listOf(path))
            worker.poll()
            assertTrue(results.single().path("failed").asBoolean(), path)
            assertEquals(0, results.single().path("entries").size(), path)
        }
    }

    @Test
    fun `een bestand gaat in stukken met de sha256, en wat niet mag of niet bestaat krijgt een reden`() {
        val good = work.resolve("Carla/archief/images/small/12050.jpg")
        val bytes = Random(3).nextBytes(FileRequestWorker.CHUNK + 1234).also { it[180] = 0x1A }
        Files.write(good, bytes)
        val ini = work.resolve("Carla/archief/images/images.ini").also { Files.write(it, "ftp wachtwoord".toByteArray()) }
        val outside = dir.resolve("geheim/x.txt").also { Files.write(it, ByteArray(3)) }
        val settingsFile = settings.settingsFile()
        val missing = work.resolve("weg.jpg")
        val empty = work.resolve("leeg.txt").also { Files.write(it, ByteArray(0)) }
        tooManyOnce = true

        request("FILES", listOf(good, ini, outside, settingsFile, missing, empty).map { it.toString() })
        assertEquals(1, worker.poll())

        assertEquals(2, chunks.size)
        assertEquals(listOf(7000L), pauses)
        assertContentEquals(bytes, chunks[0].second + chunks[1].second)
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        chunks.forEach { (query, _, key) ->
            assertEquals(good.toString(), query["path"])
            assertEquals(bytes.size.toString(), query["total"])
            assertEquals(sha, query["sha256"])
            assertEquals(AdminLogClient.INGEST_KEY, key)
        }
        assertEquals(listOf("0", FileRequestWorker.CHUNK.toString()), chunks.map { it.first["offset"] })

        val outcomes = results.single().paths("files").associate { it.path("path").asString() to it.path("status").asString() }
        assertEquals(
            mapOf(ini.toString() to "REFUSED", outside.toString() to "REFUSED", settingsFile.toString() to "REFUSED", missing.toString() to "MISSING", empty.toString() to "FAILED"),
            outcomes,
        )
        assertTrue(results.single().path("source").asString().isNotEmpty())
    }

    @Test
    fun `de toegestane mappen volgen uit de instellingen en bestanden met geheimen vallen af`() {
        val scans = Files.createDirectories(dir.resolve("scans"))
        val backup = Files.createDirectories(dir.resolve("backup"))
        val s = WorkflowSettings(testFolder = work.toString(), sourceFolders = "Ria=$scans\nWeg=${dir.resolve("bestaat-niet")}").withBackups(pct = backup.toString())
        val allowed = AllowedFiles.of(s, dir.resolve("logs"), dir.resolve("s.json"))
        assertEquals(setOf(work, scans, backup, dir.resolve("logs")).map { it.toRealPath() }.toSet(), allowed.roots.toSet())
        assertNotNull(allowed.resolve(Files.write(scans.resolve("a.pdf"), ByteArray(1)).toString()))
        assertNull(allowed.resolve(dir.resolve("geheim").toString()))
        assertNull(allowed.resolve("a.pdf"))
        assertTrue(allowed.secret(Path.of("images.ini")))
        assertTrue(allowed.secret(Path.of("hkh-workflow-settings.json")))
        assertFalse(allowed.secret(Path.of("12050.jpg")))
        assertFalse(allowed.secret(Path.of("log-261209-2140.txt")))
    }
}
