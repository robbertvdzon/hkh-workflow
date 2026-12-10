package nl.vdzon.hkhworkflow.flow

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import nl.vdzon.hkhworkflow.adminlog.internal.AppLogMasker
import nl.vdzon.hkhworkflow.flow.internal.WorkFilesExport
import nl.vdzon.hkhworkflow.settings.SettingsService
import nl.vdzon.hkhworkflow.settings.WorkflowProperties
import nl.vdzon.hkhworkflow.settings.WorkflowSettings
import nl.vdzon.hkhworkflow.settings.internal.DefaultSettingsService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import tools.jackson.databind.ObjectMapper

class WorkFilesExportTest {
    @TempDir
    lateinit var dir: Path

    private lateinit var settings: SettingsService
    private lateinit var export: WorkFilesExport
    private val appender = ListAppender<ILoggingEvent>()
    private val logger = LoggerFactory.getLogger(WorkFilesExport::class.java) as Logger
    private val pauses = mutableListOf<Long>()
    private val contents = mutableMapOf<String, ByteArray>()

    private fun put(relative: String, size: Int) {
        val bytes = Random(relative.hashCode()).nextBytes(size)
        val path = dir.resolve("werkmap/Carla/archief").resolve(relative)
        Files.createDirectories(path.parent)
        Files.write(path, bytes)
        contents["Carla/archief/$relative"] = bytes
    }

    @BeforeEach
    fun setUp() {
        settings = DefaultSettingsService(ObjectMapper(), WorkflowProperties(settingsFile = dir.resolve("s.json").toString()))
        settings.save(WorkflowSettings(collection = "archief", testFolder = dir.resolve("werkmap").toString()))
        export = WorkFilesExport(settings).also { it.pause = { ms -> pauses += ms } }
        appender.start()
        logger.addAppender(appender)
        put("pdf2zcbs/output/ocr/12050.txt", 415)
        put("images/small/12050.jpg", 7_673)
        put("images/large/12050.jpg", 54_814)
        put("images/100pct/12050.jpg", 54_814)
        put("images/images/12050.jpg", 54_819)
        put("pdf2zcbs/output/pdf/12050.pdf", 1_300_000)
        Files.write(dir.resolve("werkmap/Carla/archief/images/images.exe").also { Files.createDirectories(it.parent) }, ByteArray(100))
    }

    @AfterEach
    fun tearDown() = logger.detachAppender(appender).let { }

    /** Zet de logregels weer in elkaar, zoals het script op de Mac dat doet (na het maskeren dat het app-log doet). */
    private fun rebuilt(): Map<String, ByteArray> {
        val line = Regex("""Bestand terughalen \[(.+?)] deel (\d+)/(\d+) bytes=(\d+) sha256=([0-9a-f]{64}) data:(\S+)""")
        val parts = appender.list.mapNotNull { line.matchEntire(AppLogMasker.mask(it.formattedMessage)) }.onEach { assertTrue(it.value.length < 8000) }
        return parts.groupBy { it.groupValues[1] }.mapValues { (_, list) ->
            assertEquals(list.first().groupValues[3].toInt(), list.size)
            Base64.getUrlDecoder().decode(list.sortedBy { it.groupValues[2].toInt() }.joinToString("") { it.groupValues[6] })
        }
    }

    @Test
    fun `sends every work file in pieces that can be put together again, small ones first and paced`() {
        assertEquals(6, export.run())

        val back = rebuilt()
        assertEquals(contents.keys, back.keys)
        contents.forEach { (key, bytes) -> assertContentEquals(bytes, back[key], key) }
        assertEquals("Carla/archief/pdf2zcbs/output/ocr/12050.txt", back.keys.first())
        assertEquals("Carla/archief/pdf2zcbs/output/pdf/12050.pdf", back.keys.last())
        // De pdf is ruim 1,7 miljoen tekens base64: daar zitten pauzes in.
        assertTrue(pauses.size >= 2, pauses.toString())
        assertTrue(pauses.all { it == WorkFilesExport.PAUSE })
    }

    @Test
    fun `a restart continues with what was not sent yet, and a finished export does nothing`() {
        Files.write(export.marker(), listOf("Carla/archief/pdf2zcbs/output/ocr/12050.txt", "Carla/archief/images/small/12050.jpg"))
        assertEquals(4, export.run())
        assertEquals(contents.keys - setOf("Carla/archief/pdf2zcbs/output/ocr/12050.txt", "Carla/archief/images/small/12050.jpg"), rebuilt().keys)

        appender.list.clear()
        assertEquals(0, export.run())
        assertTrue(appender.list.isEmpty())
    }
}
