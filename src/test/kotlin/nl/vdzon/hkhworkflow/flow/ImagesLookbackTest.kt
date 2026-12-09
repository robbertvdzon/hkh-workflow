package nl.vdzon.hkhworkflow.flow

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import nl.vdzon.hkhworkflow.flow.internal.ImagesLookback
import nl.vdzon.hkhworkflow.flow.internal.ProcessedFile
import nl.vdzon.hkhworkflow.flow.internal.ProcessedLog
import nl.vdzon.hkhworkflow.ftp.TestFtpServer
import nl.vdzon.hkhworkflow.ftp.internal.DefaultFtpService
import nl.vdzon.hkhworkflow.settings.CollectionSettings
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

class ImagesLookbackTest {
    @TempDir
    lateinit var dir: Path

    private lateinit var server: TestFtpServer
    private lateinit var settings: SettingsService
    private lateinit var lookback: ImagesLookback
    private lateinit var processed: ProcessedLog
    private val appender = ListAppender<ILoggingEvent>()
    private val logger = LoggerFactory.getLogger(ImagesLookback::class.java) as Logger

    /** Een bestand van [size] bytes met op [ctrlZ] de eerste byte 1A. */
    private fun jpg(path: Path, size: Int, ctrlZ: Int): Path {
        Files.createDirectories(path.parent)
        return Files.write(path, ByteArray(size) { 0x41 }.also { if (ctrlZ >= 0) it[ctrlZ] = 0x1A })
    }

    @BeforeEach
    fun setUp() {
        val root = Files.createDirectories(dir.resolve("server"))
        listOf("public_html/archief/small", "public_html/archief/large", "public_html/cgi-bin/archief/100pct").forEach { Files.createDirectories(root.resolve(it)) }
        server = TestFtpServer(root)
        val props = WorkflowProperties(settingsFile = dir.resolve("s.json").toString())
        settings = DefaultSettingsService(ObjectMapper(), props)
        settings.save(
            WorkflowSettings(
                collection = "archief", testFolder = dir.resolve("werkmap").toString(),
                ftpHost = "localhost", ftpPort = server.port, ftpUser = TestFtpServer.USER, ftpBaseDir = "/public_html",
                collections = mapOf("archief" to CollectionSettings(backup100pctFolder = dir.resolve("backup").toString())),
            ).withFtpPassword(TestFtpServer.PASSWORD),
        )
        processed = ProcessedLog(settings, props)
        lookback = ImagesLookback(settings, DefaultFtpService(settings), processed, dir.resolve("logs").toString())
        appender.start()
        logger.addAppender(appender)

        // De werkmap van Carla: 12050 staat er nog, afgekapt op de server precies op de eerste byte 1A.
        val images = dir.resolve("werkmap/Carla/archief/images")
        jpg(images.resolve("small/12050.jpg"), 7000, 180)
        jpg(images.resolve("large/12050.jpg"), 50_000, 900)
        jpg(images.resolve("images/12050.jpg"), 50_000, 900)
        Files.writeString(images.resolve("log-261209-2140.txt"), "upload van 12050.jpg met wachtwoord ${TestFtpServer.PASSWORD}")
        Files.writeString(images.resolve("images.ini"), "Echo : 1")
        jpg(root.resolve("public_html/archief/small/12050.jpg"), 180, -1)
        jpg(root.resolve("public_html/archief/large/12050.jpg"), 50_000, -1)
        // 12047 is al opgeruimd: alleen de back-up van de 100pct is er nog.
        jpg(dir.resolve("backup/12047.jpg"), 40_000, 300)
        jpg(root.resolve("public_html/cgi-bin/archief/100pct/12047.jpg"), 300, -1)
        jpg(root.resolve("public_html/archief/small/12047.jpg"), 663, -1)
        processed.add(listOf(ProcessedFile("r1", LocalDateTime.now().minusHours(2), "Carla", "archief", "12047", "Ria", "map", "a.pdf")))
        Files.createDirectories(dir.resolve("logs/archief/Carla"))
        Files.writeString(dir.resolve("logs/archief/Carla/run-20261209-214009-4-images.exe_2_bestanden.log"), "EXIT code=9 dataconn.pm line 54")
        Files.writeString(dir.resolve("logs/archief/Carla/run-20261209-213906-3-pdf2zcbs.exe_2_bestanden.log"), "pdf2zcbs")
    }

    @AfterEach
    fun tearDown() {
        logger.detachAppender(appender)
        server.close()
    }

    @Test
    fun `reports the files and logs that are still there, once`() {
        lookback.run()
        val lines = appender.list.map { it.formattedMessage }
        fun has(vararg parts: String) = assertTrue(lines.any { l -> parts.all { it in l } }, "geen regel met ${parts.toList()} in:\n" + lines.joinToString("\n"))

        has("12050 small: lokaal 7000 bytes, eerste byte 1A op positie 180", "small/12050.jpg: 180 bytes => AFGEKAPT precies op de eerste byte 1A")
        has("12050 large", "=> gelijk")
        has("bron voor images.exe 12050.jpg: 50000 bytes, eerste byte 1A op positie 900")
        has("12047 100pct (lokaal: de back-up): lokaal 40000 bytes, eerste byte 1A op positie 300", "300 bytes => AFGEKAPT precies op de eerste byte 1A")
        has("12047 small", "663 bytes => lokaal bestand ontbreekt, niet te vergelijken")
        has("log-261209-2140.txt", "upload van 12050.jpg met wachtwoord ***")
        has("images.ini", "Echo : 1")
        has("run-20261209-214009-4-images.exe_2_bestanden.log", "EXIT code=9 dataconn.pm line 54")
        assertFalse(lines.any { TestFtpServer.PASSWORD in it }, "het ftp-wachtwoord staat in het log")
        assertFalse(lines.any { "pdf2zcbs.exe_2_bestanden.log" in it && "deel" in it }, "alleen de runlogs van images.exe")
        assertTrue(Files.exists(lookback.marker()))

        // De tweede start doet niets meer.
        val before = appender.list.size
        lookback.started()
        Thread.sleep(300)
        assertEquals(before, appender.list.size)
    }

    @Test
    fun `an unreachable server or an empty work folder does not break it`() {
        server.close()
        settings.save(settings.get().copy(ftpPort = 1))
        lookback.run()
        val lines = appender.list.map { it.formattedMessage }
        assertTrue(lines.any { "de ftp-server was niet te bereiken" in it }, lines.joinToString("\n"))
        assertTrue(lines.last().contains("klaar"), lines.last())
    }
}
