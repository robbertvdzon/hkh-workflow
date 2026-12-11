package nl.vdzon.hkhworkflow.flow

import java.nio.file.Files
import nl.vdzon.hkhworkflow.zcbs.StubZcbs
import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import nl.vdzon.hkhworkflow.exerunner.ExeRunner
import nl.vdzon.hkhworkflow.exerunner.RunMode
import nl.vdzon.hkhworkflow.exerunner.internal.ProcessExeRunner
import nl.vdzon.hkhworkflow.ftp.TestFtpServer
import nl.vdzon.hkhworkflow.ftp.internal.DefaultFtpService
import nl.vdzon.hkhworkflow.items.internal.ItemEditService
import nl.vdzon.hkhworkflow.settings.SettingsService
import nl.vdzon.hkhworkflow.settings.WorkflowProperties
import nl.vdzon.hkhworkflow.settings.WorkflowSettings
import nl.vdzon.hkhworkflow.settings.internal.DefaultSettingsService
import nl.vdzon.hkhworkflow.flow.internal.AbortedLog
import nl.vdzon.hkhworkflow.flow.internal.FlowSession
import nl.vdzon.hkhworkflow.flow.internal.ProcessedLog
import nl.vdzon.hkhworkflow.flow.internal.ProgramFiles
import nl.vdzon.hkhworkflow.flow.internal.SourceFilesService
import nl.vdzon.hkhworkflow.flow.internal.StepType
import nl.vdzon.hkhworkflow.flow.internal.StepView
import nl.vdzon.hkhworkflow.flow.internal.WorkFolders

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.ObjectMapper

/** De volledige stappenketen, met nep-programma's (shellscripts uit de testresources), een nep-ZCBS en een ftp-server in het geheugen. */
@EnabledOnOs(OS.MAC, OS.LINUX)
class FlowServiceTest {
    @TempDir
    lateinit var dir: Path

    /** De werkmap uit de instellingen; de gebruiker "Test Beheerder" heeft daarin zijn eigen mappen voor de collectie archief. */
    private lateinit var workBase: Path
    private lateinit var inbox: Path
    private lateinit var werk: Path
    private lateinit var backupPdf: Path
    private lateinit var backup: Path

    /** De mappen van de programma's in de instellingen (de hoofdmap) en de kopieën in de map van de gebruiker waar ze draaien. */
    private lateinit var p2zMaster: Path
    private lateinit var imgMaster: Path
    private lateinit var p2zDir: Path
    private lateinit var imgDir: Path
    private lateinit var serverRoot: Path
    private lateinit var server: TestFtpServer
    private lateinit var settings: SettingsService
    private lateinit var service: FlowSession
    private lateinit var items: ItemEditService
    private lateinit var zcbs: StubZcbs
    private lateinit var runner: ExeRunner
    private lateinit var processed: ProcessedLog
    private lateinit var input: WorkFolders
    private lateinit var sources: SourceFilesService

    /** Een echte jpg met [text] erachter: de app ziet een geldige afbeelding en de test ziet welke het is. */
    private fun jpg(text: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        javax.imageio.ImageIO.write(java.awt.image.BufferedImage(40, 30, java.awt.image.BufferedImage.TYPE_INT_RGB), "jpg", out)
        return out.toByteArray() + "\n$text\n".toByteArray()
    }

    private fun textIn(jpg: Path): String = Files.readString(jpg, Charsets.ISO_8859_1).trim().substringAfterLast('\n')

    private fun fake(name: String, into: Path, asName: String): Path {
        Files.createDirectories(into)
        val target = into.resolve(asName)
        javaClass.getResourceAsStream("/fake-exes/$name")!!.use { Files.copy(it, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
        target.toFile().setExecutable(true)
        return target
    }

    @BeforeEach
    fun setUp() {
        zcbs = StubZcbs()
        zcbs.numberWidth = 8
        workBase = Files.createDirectories(dir.resolve("werkmap"))
        val root = workBase.resolve("Test Beheerder").resolve("archief")
        inbox = Files.createDirectories(root.resolve("invoer"))
        werk = root.resolve("werk")
        p2zDir = root.resolve("pdf2zcbs")
        imgDir = root.resolve("images")
        backupPdf = Files.createDirectories(dir.resolve("backup_invoer_org"))
        backup = Files.createDirectories(dir.resolve("backup_100pct"))
        Files.createDirectories(dir.resolve("k-scans"))
        p2zMaster = dir.resolve("pdf2zcbs-hoofdmap")
        imgMaster = dir.resolve("images-hoofdmap")
        Files.writeString(inbox.resolve("xx02.pdf"), "b")
        Files.writeString(inbox.resolve("xx01.pdf"), "a")
        Files.writeString(inbox.resolve("notes.txt"), "genegeerd")
        fake("pdf2zcbs.sh", p2zMaster, "pdf2zcbs.sh")
        Files.write(p2zMaster.resolve("sample.bin"), jpg("voorbeeld"))
        fake("images.sh", imgMaster, "images.sh")

        serverRoot = Files.createDirectories(dir.resolve("server"))
        Files.createDirectories(serverRoot.resolve("public_html/archief/ocr"))
        Files.createDirectories(serverRoot.resolve("public_html/archief/pdf"))
        server = TestFtpServer(serverRoot)

        val properties = WorkflowProperties(settingsFile = dir.resolve("s.json").toString(), processedLog = dir.resolve("verwerkt.tsv").toString())
        settings = DefaultSettingsService(ObjectMapper(), properties)
        save { it }
        items = ItemEditService(settings, zcbs.factory)
        runner = ProcessExeRunner("UTF-8", dir.resolve("logs").toString())
        processed = ProcessedLog(settings, properties)
        input = WorkFolders(settings, "Test Beheerder", "archief")
        sources = SourceFilesService(settings, processed, input)
        service = FlowSession(settings, runner, DefaultFtpService(settings), items, sources, processed, input, "archief")
        input.ensureAll()
        // Zoals bij het begin van de flow: de programma's staan in de map van de gebruiker.
        ProgramFiles.sync(p2zMaster.resolve("pdf2zcbs.sh").toString(), p2zDir)
        ProgramFiles.sync(imgMaster.resolve("images.sh").toString(), imgDir)
    }

    @AfterEach
    fun tearDown() {
        service.reset()
        server.close()
        zcbs.close()
    }

    private fun base() = WorkflowSettings(
        testFolder = workBase.toString(),
        imagesExe = imgMaster.resolve("images.sh").toString(), pdf2zcbsExe = p2zMaster.resolve("pdf2zcbs.sh").toString(),
        collection = "archief", sourceFolders = "Ria=${dir.resolve("k-scans")}",
        ftpHost = "localhost", ftpPort = server.port, ftpUser = TestFtpServer.USER,
        ftpBaseDir = "/public_html", zcbsBaseUrl = zcbs.baseUrl,
    ).withBackups(pct = backup.toString(), pdf = backupPdf.toString()).withFtpPassword(TestFtpServer.PASSWORD)

    private fun save(change: (WorkflowSettings) -> WorkflowSettings) {
        settings.save(change(if (this::service.isInitialized) settings.get() else base()))
    }

    // ---- hulpjes ----

    private fun next(): StepView = service.view()!!.next!!

    private fun stepView(id: Int): StepView = service.view()!!.rows.flatMap { it.cells }.first { it.id == id }

    /** Voert de volgende stap uit en wacht tot een programma klaar is. */
    private fun runNext(auto: Boolean = false): StepView {
        val step = next()
        service.execute(step.id, RunMode.IN_APP, auto)
        val deadline = System.currentTimeMillis() + 15_000
        while (stepView(step.id).status == "RUNNING" && System.currentTimeMillis() < deadline) Thread.sleep(50)
        return stepView(step.id)
    }

    /** Voert stappen uit tot de volgende stap van het gegeven type aan de beurt is (die wordt zelf niet uitgevoerd). */
    private fun runUntil(type: String) {
        while (next().type != type) {
            val result = runNext()
            assertEquals("DONE", result.status, "${result.type}: ${result.message}")
        }
    }

    /** De invoermap van de gebruiker waar de test zijn bestanden neerzet (elke doorloop werkt in zijn eigen map). */
    private fun useUserFolder(): Path = inbox

    /** De submappen van de back-upmap van de 100pct met de small, large en tekst. */
    private val EXTRA_BACKUPS = setOf("small", "large", "tekst")

    private fun filesIn(path: Path): List<String> =
        if (Files.isDirectory(path)) path.listDirectoryEntries().map { it.name }.sorted() else emptyList()

    private fun remote(path: String): Path = serverRoot.resolve(path.trimStart('/'))

    private fun states(row: Int, group: String): List<String> =
        service.view()!!.rows[row].checks.first { it.label == group }.items.map { it.state }

    // ---- opzet van de stappen ----

    @Test
    fun `creates one step per file for renaming and one per run for the rest`() {
        service.start("0100")
        val view = service.view()!!
        assertEquals(listOf("0100.pdf", "0101.pdf"), view.rows.map { it.newName })
        assertEquals(listOf("xx01.pdf", "xx02.pdf"), view.rows.map { it.originalName })
        assertEquals(6, view.totalCount, "2 x hernoemen, pdf2zcbs, images, upload, back-up en opruimen")
        assertEquals(listOf("Hernoemen", "pdf2zcbs.exe", "images.exe", "Upload (ftp)", "Back-up en opruimen"), view.stepTypes)
        assertEquals("Hernoem xx01.pdf naar 0100.pdf?", view.next!!.question)
    }

    @Test
    fun `only the next step may run`() {
        service.start("1")
        val later = service.view()!!.rows[1].cells[0]
        assertThrows<IllegalStateException> { service.execute(later.id, RunMode.IN_APP) }
    }

    @Test
    fun `a new test replaces the previous one`() {
        service.start("1")
        runNext()
        service.start("5")
        val view = service.view()!!
        assertEquals("5", view.startNumber)
        assertEquals(0, view.doneCount)
    }

    // ---- de volledige keten ----

    @Test
    fun `the whole chain runs step by step and leaves everything in its place`() {
        service.start("90000000")

        runUntil("PDF2ZCBS")
        assertEquals(listOf("90000000.pdf", "90000001.pdf"), filesIn(werk))
        assertEquals(listOf("notes.txt", "xx01.pdf", "xx02.pdf"), filesIn(inbox), "originelen blijven staan")
        assertTrue(next().plan.any { it.contains("één keer") }, "de stap toont vooraf wat hij gaat doen")

        // pdf2zcbs: één run, vier bestanden per pdf, en de vinkjes zeggen dat ze er zijn.
        assertEquals(listOf("PENDING", "PENDING", "PENDING", "PENDING"), states(0, "pdf2zcbs"))
        assertEquals("DONE", runNext().status)
        assertEquals(listOf("90000000.txt", "90000001.txt"), filesIn(p2zDir.resolve("output/ocr")))
        assertEquals(listOf("90000000.pdf", "90000001.pdf"), filesIn(p2zDir.resolve("output/pdf")))
        assertEquals(listOf("OK", "OK", "OK", "OK"), states(0, "pdf2zcbs"))

        // images: krijgt de large-jpg's van pdf2zcbs en geen pdf's.
        assertEquals("DONE", runNext().status)
        assertEquals(listOf("90000000.jpg", "90000001.jpg"), filesIn(imgDir.resolve("images")))
        assertEquals("large 90000000", textIn(imgDir.resolve("images/90000000.jpg")))
        assertEquals(listOf("90000000.jpg", "90000001.jpg"), filesIn(imgDir.resolve("100pct")))
        assertEquals(listOf("OK", "OK", "OK"), states(1, "images"))

        // upload: tekst en pdf staan op de server, en de pagina weet dat.
        assertEquals("DONE", runNext().status)
        assertEquals("tekst van 90000000", Files.readString(remote("/public_html/archief/ocr/90000000.txt")).trim())
        assertTrue(Files.exists(remote("/public_html/archief/pdf/90000001.pdf")))
        assertEquals(listOf("OK", "OK"), states(0, "server"))

        // back-up en opruimen: eerst de back-up van 100pct en pdf, dan weg; de originelen op de bron blijven staan.
        assertTrue(next().plan.any { it.contains("verwerkt-log") })
        assertEquals("DONE", runNext().status)
        assertEquals(listOf("90000000.jpg", "90000001.jpg"), filesIn(backup) - EXTRA_BACKUPS)
        // Ook de rest van wat naar de website gaat staat in de back-up, in submappen.
        assertEquals(listOf("90000000.jpg", "90000001.jpg"), filesIn(backup.resolve("small")))
        assertEquals(listOf("90000000.jpg", "90000001.jpg"), filesIn(backup.resolve("large")))
        assertEquals(listOf("90000000.txt", "90000001.txt"), filesIn(backup.resolve("tekst")))
        assertEquals(listOf("90000000.pdf", "90000001.pdf"), filesIn(backupPdf))
        assertFalse(Files.exists(p2zDir.resolve("output")))
        assertFalse(Files.exists(imgDir.resolve("small")))
        assertFalse(Files.exists(imgDir.resolve("100pct")))
        assertEquals(emptyList(), filesIn(imgDir.resolve("images")))
        assertEquals(listOf("images", "images.sh"), filesIn(imgDir), "het logbestand is weg; het programma en de lege invoermap blijven")
        assertEquals(listOf("pdf2zcbs.sh", "sample.bin"), filesIn(p2zDir), "ook de pdf's die pdf2zcbs kreeg zijn weg")
        assertEquals(listOf("notes.txt"), filesIn(inbox), "de kopieën in de invoermap en de werkmap zijn opgeruimd")
        assertEquals(listOf("server", "back-up"), service.view()!!.rows[0].checks.map { it.label })
        assertEquals(listOf("OK", "OK"), states(0, "back-up"))
        assertNull(service.view()!!.next)
    }

    @Test
    fun `een afbeelding slaat pdf2zcbs en de upload over en gaat rechtstreeks naar images`() {
        Files.write(inbox.resolve("xx03.jpg"), jpg("oorspronkelijke jpg"))
        service.start("90000000")
        assertEquals(listOf("90000000.pdf", "90000001.pdf", "90000002.jpg"), service.view()!!.rows.map { it.newName })
        assertEquals(listOf("pdf2zcbs", "images", "server", "back-up"), service.view()!!.rows[0].checks.map { it.label })
        assertEquals(listOf("images", "back-up"), service.view()!!.rows[2].checks.map { it.label }, "een afbeelding heeft geen tekst, pdf of upload")

        runUntil("PDF2ZCBS")
        assertEquals(listOf("90000000.pdf", "90000001.pdf", "90000002.jpg"), filesIn(werk))
        val pdf2zcbs = runNext()
        assertEquals("DONE", pdf2zcbs.status)
        assertTrue(pdf2zcbs.message!!.contains("1 afbeelding is overgeslagen"), pdf2zcbs.message)
        assertEquals(listOf("90000000.txt", "90000001.txt"), filesIn(p2zDir.resolve("output/ocr")), "alleen voor de pdf's")
        assertEquals(listOf("90000000.pdf", "90000001.pdf"), filesIn(p2zDir.resolve("output/pdf")))
        assertFalse(filesIn(p2zDir).any { it.endsWith(".jpg") }, "de jpg is nooit naar pdf2zcbs gegaan")
        assertEquals(8, service.producedFiles(StepType.PDF2ZCBS).size, "twee pdf's, vier bestanden elk")

        assertEquals("DONE", runNext().status)
        assertEquals(listOf("90000000.jpg", "90000001.jpg", "90000002.jpg"), filesIn(imgDir.resolve("images")))
        assertEquals("oorspronkelijke jpg", textIn(imgDir.resolve("images/90000002.jpg")), "de afbeelding zelf gaat naar images.exe")
        assertEquals("large 90000000", textIn(imgDir.resolve("images/90000000.jpg")), "een pdf geeft de large-jpg van pdf2zcbs door")
        assertEquals(9, service.producedFiles(StepType.IMAGES).size)

        val upload = runNext()
        assertEquals("DONE", upload.status)
        assertEquals(listOf("90000000.txt", "90000001.txt"), filesIn(remote("/public_html/archief/ocr")), "alleen voor de pdf's")
        assertEquals(listOf("90000000.pdf", "90000001.pdf"), filesIn(remote("/public_html/archief/pdf")))

        assertEquals("DONE", runNext().status)
        assertEquals(listOf("90000000.jpg", "90000001.jpg", "90000002.jpg"), filesIn(backup) - EXTRA_BACKUPS)
        assertEquals(listOf("90000000.pdf", "90000001.pdf"), filesIn(backupPdf), "een afbeelding heeft geen pdf om te bewaren")
        assertEquals(listOf("notes.txt"), filesIn(inbox))
        assertEquals(3, processed.all().size)
        val summary = service.summary().map { it.kind to it.count }
        assertEquals(listOf("small" to 3, "large" to 3, "100pct" to 3, "tekst (ocr)" to 2, "pdf" to 2, "100pct" to 3, "pdf" to 2), summary)
    }

    @Test
    fun `alleen afbeeldingen, dan worden pdf2zcbs en de upload overgeslagen`() {
        Files.delete(inbox.resolve("xx01.pdf"))
        Files.delete(inbox.resolve("xx02.pdf"))
        Files.write(inbox.resolve("a.jpg"), jpg("plaatje a"))
        Files.write(inbox.resolve("b.jpeg"), jpg("plaatje b"))
        service.start("90000000")
        assertEquals(listOf("90000000.jpg", "90000001.jpg"), service.view()!!.rows.map { it.newName })
        runUntil("PDF2ZCBS")
        val skipped = runNext()
        assertEquals("SKIPPED", skipped.status)
        assertTrue(skipped.message!!.contains("alleen afbeeldingen"), skipped.message)
        assertFalse(Files.exists(p2zDir.resolve("output")), "pdf2zcbs is niet gestart")
        assertEquals("DONE", runNext().status)
        assertEquals(listOf("90000000.jpg", "90000001.jpg"), filesIn(imgDir.resolve("images")))
        assertEquals("plaatje b", textIn(imgDir.resolve("images/90000001.jpg")))
        assertEquals("SKIPPED", runNext().status, "geen tekst of pdf om te uploaden")
        assertEquals(emptyList(), filesIn(remote("/public_html/archief/pdf")))
        assertEquals("DONE", runNext().status)
        assertEquals(listOf("90000000.jpg", "90000001.jpg"), filesIn(backup) - EXTRA_BACKUPS)
        assertEquals(emptyList(), filesIn(backupPdf))
        assertEquals(listOf("small" to 2, "large" to 2, "100pct" to 2, "100pct" to 2), service.summary().map { it.kind to it.count }, "geen regels voor tekst en pdf")
    }

    @Test
    fun `de chain zet de bestanden in het verwerkt-log`() {
        service.start("90000000")
        runUntil("CLEANUP")
        assertEquals(emptyList(), processed.all())
        assertEquals("DONE", runNext().status)
        val logged = processed.all()
        assertEquals(listOf("90000000", "90000001"), logged.map { it.number })
        assertEquals(listOf("xx01.pdf", "xx02.pdf"), logged.map { it.name })
        assertEquals(1, processed.all().map { it.runId }.distinct().size)
        assertEquals("archief", logged[0].collection)
    }

    // ---- de flow van Carla ----

    @Test
    fun `de flow loopt in zeven fasen met een controle na pdf2zcbs en na images`() {
        assertEquals(1, service.flowView().current, "eerst de omgeving controleren")
        assertTrue(service.startFlow()!!.contains("Niet ingelogd"), "niet ingelogd")
        assertEquals(null, items.login("Test Beheerder", "Beheer1"))
        val mine = useUserFolder()
        service.acceptInput()
        assertEquals(1, service.flowView().current)
        assertNull(service.startFlow())
        assertEquals(2, service.flowView().current, "dan de bestanden kiezen")
        assertNull(service.confirmFiles())
        assertEquals(3, service.flowView().current, "dan de nummers")

        // een reeks die niet aaneengesloten past (11 bestaat al) wordt geweigerd; er is dan niets gekopieerd
        zcbs.addRecord("edit-leeg.html", "90000011")
        assertTrue(service.prepare("90000010")!!.contains("passen niet"))
        assertTrue(service.prepare("abc")!!.contains("alleen cijfers"))
        assertEquals(3, service.flowView().current)
        assertFalse(Files.exists(werk))

        // 12 en 13 zijn vrij en sluiten aan
        assertEquals(null, service.prepare("90000012"))
        assertEquals(listOf("90000012.pdf", "90000013.pdf"), filesIn(werk))
        // eerst het overzicht van welk bestand welk nummer kreeg; pas daarna de programma's
        assertEquals(3, service.flowView().current)
        assertTrue(service.flowView().review, "het overzicht van de nummers staat klaar")
        assertTrue(service.prepare("90000012")!!.contains("hebben hun nummers al"))
        assertEquals(null, service.confirmNumbers())
        assertFalse(service.flowView().imagesStarted)
        assertEquals(4, service.flowView().current)
        assertEquals(listOf("done", "done", "done", "now", "todo", "todo", "todo"), service.flowView().phases.map { it.state })
        assertEquals("90000012 t/m 90000013", service.flowView().phases[2].note)

        // pdf2zcbs draait (ook automatisch); daarna moet Carla controleren voordat images mag
        assertEquals("DONE", runNext(auto = true).status)
        var flow = service.flowView()
        assertEquals(4, flow.current)
        assertTrue(flow.review, "de uitvoer van pdf2zcbs wacht op controle")
        assertTrue(next().problems.any { it.contains("Controleer eerst") }, next().problems.toString())
        assertEquals("FAILED", runNext().status, "images start niet voor de controle")
        assertFalse(Files.exists(imgDir.resolve("images/90000012.jpg")))
        service.retry(next().id)
        assertTrue(service.confirmReview(StepType.IMAGES)!!.contains("nog niet klaar"))
        assertEquals(null, service.confirmReview(StepType.PDF2ZCBS))
        flow = service.flowView()
        assertEquals(5, flow.current)
        assertFalse(flow.review)

        assertEquals("DONE", runNext().status)
        flow = service.flowView()
        assertEquals(5, flow.current)
        assertTrue(flow.review, "de uitvoer van images wacht op controle")
        assertTrue(next().problems.any { it.contains("Controleer eerst") })
        assertEquals(null, service.confirmReview(StepType.IMAGES))
        assertEquals(6, service.flowView().current)

        assertEquals("DONE", runNext().status)
        assertEquals(7, service.flowView().current)
        assertEquals("DONE", runNext().status)
        val done = service.flowView()
        assertTrue(done.finished)
        assertEquals(8, done.current)
        assertEquals(listOf("90000012.jpg", "90000013.jpg"), filesIn(backup) - EXTRA_BACKUPS)
        assertEquals(listOf("90000012.pdf", "90000013.pdf"), filesIn(backupPdf))
        assertEquals(listOf("notes.txt"), filesIn(mine), "de kopieën en de werkmap zijn opgeruimd")
        assertEquals(listOf("Test Beheerder", "Test Beheerder"), processed.all().map { it.user })
    }

    @Test
    fun `de nummers moeten allemaal in een vrije reeks passen`() {
        assertEquals(null, items.login("Test Beheerder", "Beheer1"))
        val mine = useUserFolder()
        service.acceptInput()
        zcbs.addRecord("edit-leeg.html", "00000003")
        // de vrije nummers zijn 1-2 en 4 en hoger: twee bestanden passen op 1 en 2, maar niet op 2 en 3
        assertTrue(service.prepare("00000002")!!.contains("passen niet"))
        assertEquals(null, service.prepare("00000001"))
        assertEquals(listOf("00000001.pdf", "00000002.pdf"), filesIn(werk), "voorloopnullen blijven staan")
    }

    @Test
    fun `images start niet als iemand anders intussen een van de nummers heeft gebruikt, en daarna kan het opnieuw`() {
        assertEquals(null, items.login("Test Beheerder", "Beheer1"))
        service.start("00000001")
        runUntil("IMAGES")
        // Een andere gebruiker maakt in de tussentijd record 2 aan.
        zcbs.addRecord("edit-leeg.html", "00000002")
        val step = next()
        service.execute(step.id, RunMode.IN_APP)
        val failed = stepView(step.id)
        assertEquals("FAILED", failed.status)
        assertTrue(failed.message!!.contains("Voordat images.exe"), failed.message)
        assertTrue(failed.message!!.contains("Opnieuw beginnen"), failed.message)
        assertTrue(!Files.exists(imgDir.resolve("images")) || filesIn(imgDir.resolve("images")).isEmpty(), "er is niets naar images.exe gekopieerd")
    }

    @Test
    fun `zonder lijst met vrije nummers uit ZCBS start er niets`() {
        service.acceptInput()
        assertTrue(service.prepare("90000000")!!.contains("vrije nummers"), "niet ingelogd")
        assertFalse(Files.exists(werk))
    }

    @Test
    fun `de uitvoer die Carla controleert wordt alleen getoond voor nummers van deze run`() {
        service.start("90000000")
        runUntil("IMAGES")
        assertNotNull(service.resultFile("pdf", "90000000"))
        assertNotNull(service.resultFile("p2z-small", "90000001"))
        assertNull(service.resultFile("pdf", "12345"), "geen nummer van deze run")
        assertNull(service.resultFile("../../etc/passwd", "90000000"))
        assertNull(service.resultFile("100pct", "90000000"), "images draaide nog niet")
    }

    @Test
    fun `de back-up kan pas als de stappen ervoor klaar zijn`() {
        service.start("90000020")
        assertTrue(next().type != "CLEANUP")
        assertThrows<IllegalStateException> { service.execute(service.view()!!.rows[0].cells[4].id, RunMode.IN_APP) }
    }

    // ---- een stap is pas klaar als de bestanden er zijn ----

    @Test
    fun `a program that exits 0 without making the files is a failure`() {
        fake("pdf2zcbs-broken.sh", p2zMaster, "pdf2zcbs.sh")
        service.start("10")
        runUntil("PDF2ZCBS")

        val result = runNext()

        assertEquals("FAILED", result.status)
        assertTrue(result.message!!.contains("er ontbreken bestanden"), result.message)
        assertTrue(result.message!!.contains("small"), result.message)
        assertEquals(listOf("OK", "OK", "MISSING", "MISSING"), states(0, "pdf2zcbs"))
    }

    // ---- voorzichtigheid: niets starten of verwijderen als er iets niet klopt ----

    @Test
    fun `pdf2zcbs does not start while output holds results of another run`() {
        Files.createDirectories(p2zDir.resolve("output/ocr"))
        Files.writeString(p2zDir.resolve("output/ocr/555.txt"), "oud")
        service.start("10")
        runUntil("PDF2ZCBS")

        assertTrue(next().problems.any { it.contains("vorige run") && it.contains("555.txt") }, next().problems.toString())
        assertEquals("FAILED", runNext().status)
        assertEquals(listOf("555.txt"), filesIn(p2zDir.resolve("output/ocr")), "niets is gewist of toegevoegd")
        assertFalse(Files.exists(p2zDir.resolve("10.pdf")), "er is niets naar de map van het programma gekopieerd")
    }

    @Test
    fun `pdf2zcbs does not start while other pdfs wait in its folder`() {
        Files.writeString(p2zDir.resolve("777.pdf"), "van iemand anders")
        service.start("10")
        runUntil("PDF2ZCBS")
        assertTrue(next().problems.any { it.contains("andere pdf's") && it.contains("777.pdf") })
    }

    @Test
    fun `images does not start while old derived files wait`() {
        service.start("10")
        runUntil("PDF2ZCBS")
        assertEquals("DONE", runNext().status)
        Files.createDirectories(imgDir.resolve("small"))
        Files.writeString(imgDir.resolve("small/555.jpg"), "oud")

        assertTrue(next().problems.any { it.contains("vorige run") && it.contains("555.jpg") }, next().problems.toString())
        assertEquals("FAILED", runNext().status)
        assertEquals(emptyList(), filesIn(imgDir.resolve("images")), "er is niets naar images gekopieerd")
    }

    @Test
    fun `cleanup deletes nothing without a backup folder`() {
        service.start("10")
        runUntil("PDF2ZCBS")
        repeat(3) { assertEquals("DONE", runNext().status) }
        save { it.withBackups(pct = "") }

        assertTrue(next().problems.any { it.contains("back-upmap") })
        assertEquals("FAILED", runNext().status)
        assertTrue(Files.exists(p2zDir.resolve("output/ocr/10.txt")), "de tekst is er nog")
        assertTrue(Files.exists(imgDir.resolve("100pct/10.jpg")))
    }

    @Test
    fun `cleanup warns when the upload was skipped`() {
        service.start("10")
        runUntil("PDF2ZCBS")
        repeat(2) { assertEquals("DONE", runNext().status) }
        service.skip(next().id)
        assertTrue(next().warnings.any { it.contains("upload is overgeslagen") })
    }

    @Test
    fun `an upload never overwrites and can be retried after the clash is gone`() {
        Files.writeString(remote("/public_html/archief/pdf/11.pdf"), "ORIGINEEL")
        service.start("10")
        runUntil("PDF2ZCBS")
        repeat(2) { assertEquals("DONE", runNext().status) }

        val failed = runNext()
        assertEquals("FAILED", failed.status)
        assertTrue(failed.message!!.contains("Bestaat al op de server"), failed.message)
        assertEquals("ORIGINEEL", Files.readString(remote("/public_html/archief/pdf/11.pdf")))
        assertEquals(emptyList(), filesIn(remote("/public_html/archief/ocr")), "ook de rest is niet geüpload")
        assertTrue(Files.exists(p2zDir.resolve("output/ocr/10.txt")), "lokaal staat alles nog")

        Files.delete(remote("/public_html/archief/pdf/11.pdf"))
        service.retry(failed.id)
        assertEquals("DONE", runNext().status)
        assertEquals(listOf("10.txt", "11.txt"), filesIn(remote("/public_html/archief/ocr")))
    }

    @Test
    fun `opnieuw beginnen maakt de invoermap leeg en laat de originelen staan`() {
        Files.writeString(dir.resolve("k-scans/a.pdf"), "scan a")
        sources.copy("Ria", "", listOf("a.pdf"))
        service.acceptInput()
        assertEquals(listOf("a.pdf", "notes.txt", "xx01.pdf", "xx02.pdf", "herkomst.tsv").sorted(), filesIn(inbox))

        service.reset()

        assertEquals(emptyList(), filesIn(inbox), "alles in de invoermap gaat weg, zodat er daarna niets te kiezen valt")
        assertTrue(Files.exists(dir.resolve("k-scans/a.pdf")), "het origineel blijft staan")
        assertEquals(1, service.flowView().current)
        assertEquals(emptyList(), service.leftovers())
        assertEquals(emptyList(), AbortedLog(settings).all(), "er was nog niets in ZCBS gedaan")
    }

    @Test
    fun `opnieuw beginnen na pdf2zcbs ruimt alles op zonder melding aan de beheerder`() {
        assertNull(items.login("Test Beheerder", "Beheer1"))
        service.acceptInput()
        assertNull(service.confirmFiles())
        assertEquals(null, service.prepare("90000012"))
        assertEquals(null, service.confirmNumbers())
        assertEquals("DONE", runNext(auto = true).status)
        assertTrue(Files.exists(p2zDir.resolve("output/ocr/90000012.txt")), "pdf2zcbs heeft zijn uitvoer gemaakt")

        service.reset()

        assertEquals(1, service.flowView().current)
        assertEquals(emptyList(), service.leftovers(), "niets meer om over te kiezen")
        assertEquals(emptyList(), filesIn(inbox))
        assertFalse(Files.exists(werk.resolve("90000012.pdf")))
        assertEquals(emptyList(), AbortedLog(settings).all())
    }

    @Test
    fun `opnieuw beginnen na images ruimt alles op en komt in het log voor de beheerder`() {
        assertNull(items.login("Test Beheerder", "Beheer1"))
        service.acceptInput()
        assertNull(service.confirmFiles())
        assertEquals(null, service.prepare("90000012"))
        assertEquals(null, service.confirmNumbers())
        assertEquals("DONE", runNext(auto = true).status)
        assertEquals(null, service.confirmReview(StepType.PDF2ZCBS))
        assertEquals("DONE", runNext(auto = true).status)
        assertTrue(service.flowView().imagesStarted)

        service.reset()

        assertEquals(1, service.flowView().current)
        assertEquals(emptyList(), service.leftovers())
        val entry = AbortedLog(settings).all().single()
        assertEquals("90000012 t/m 90000013", entry.numbers)
        assertEquals(2, entry.fileCount)
        assertEquals("gebruiker", entry.by)
        assertTrue(entry.steps.contains("images.exe: klaar"), entry.steps)
        assertTrue(entry.steps.contains("Upload (ftp): wacht"), entry.steps)
    }

    @Test
    fun `de tijden van de controles en de stappen worden bijgehouden`() {
        assertNull(items.login("Test Beheerder", "Beheer1"))
        val checks = service.environment()
        assertTrue(checks.all { it.millis >= 0 })
        service.acceptInput()
        assertNull(service.confirmFiles())
        assertEquals(null, service.prepare("90000012"))
        val what = service.timings.all().map { it.what }
        assertTrue("Controleren (fase 1)" in what, what.toString())
        assertTrue("Vrije nummers ophalen uit ZCBS" in what, what.toString())
        assertTrue(what.count { it == "Hernoemen" } == 2, what.toString())
        assertTrue(service.timings.all().first { it.what == "Controleren (fase 1)" }.detail.contains("ftp-server"))
    }

    // ---- fase 1: de omgeving controleren ----

    private fun check(id: String) = service.environment().first { it.id == id }

    @Test
    fun `de omgeving is in orde als alles klaarstaat`() {
        assertNull(items.login("Test Beheerder", "Beheer1"))
        useUserFolder()
        service.acceptInput()
        assertTrue(service.environment().all { it.ok }, service.environment().filter { !it.ok }.toString())
        assertEquals("Ingelogd bij ZCBS als Test Beheerder", service.environment().first().label)
    }

    @Test
    fun `wat niet klopt krijgt een uitleg en houdt de flow tegen`() {
        service.acceptInput()
        // niet ingelogd
        assertFalse(check("login").ok)
        assertFalse(check("numbers").ok)
        assertNull(items.login("Test Beheerder", "Beheer1"))
        useUserFolder()
        service.acceptInput()

        save { it.copy(sourceFolders = "Ria=${dir.resolve("K-weg")}") }
        assertTrue(check("scans").detail.contains("K-weg"))
        assertTrue(service.startFlow()!!.contains("mappen met scans"))
        save { it.copy(sourceFolders = "") }
        assertEquals("Er zijn geen mappen met scans ingesteld", check("scans").label)
        save { it.copy(sourceFolders = "Ria=${dir.resolve("k-scans")}", imagesExe = "/bestaat/niet.exe").withBackups(pdf = "").withFtpPassword("") }
        assertTrue(check("exes").detail.contains("/bestaat/niet.exe"))
        assertTrue(check("backup").detail.contains("(niet ingesteld)"))
        assertFalse(check("ftp").ok)
        assertEquals("De ftp-gegevens voor de upload zijn niet ingesteld", check("ftp").label)
        assertEquals(1, service.flowView().current)
    }

    @Test
    fun `een fout noemt wat er niet klopt, niet wat zou moeten kloppen`() {
        assertNull(items.login("Test Beheerder", "Beheer1"))
        useUserFolder()
        service.acceptInput()
        save { it.withBackups(pct = dir.resolve("K-weg").toString()).copy(imagesExe = "/bestaat/niet.exe") }
        assertEquals("De back-upmappen zijn niet bereikbaar", check("backup").label)
        assertEquals("pdf2zcbs.exe of images.exe is niet gevonden", check("exes").label)
        assertEquals("Er staat geen werk van een eerdere keer", check("leftovers").label)
        assertTrue(service.environment().filter { !it.ok }.none { it.label.contains("zijn bereikbaar") || it.label.contains("zijn gevonden") }, "een rood punt zegt nooit dat het wel klopt")

        // de ftp-server: een map die ontbreekt, en een server die uit staat
        save { it.copy(imagesExe = imgMaster.resolve("images.sh").toString(), collection = "bestaatniet").withBackups(pct = backup.toString(), pdf = backupPdf.toString()) }
        assertEquals("Op de ftp-server ontbreken mappen", check("ftp").label)
        save { it.copy(collection = "archief") }
        assertTrue(check("ftp").ok)
        server.close()
        assertEquals("De ftp-server is niet bereikbaar", check("ftp").label)
    }

    @Test
    fun `werk van een eerdere keer houdt de flow in fase 1`() {
        assertNull(items.login("Test Beheerder", "Beheer1"))
        useUserFolder()
        assertFalse(check("leftovers").ok, "de gekozen bestanden zijn niet in deze doorloop gekozen")
        assertTrue(service.startFlow()!!.contains("nog werk"))
        service.acceptInput()
        assertNull(service.startFlow())
        assertEquals(2, service.flowView().current)
    }

    // ---- wat de programma's gemaakt hebben ----

    @Test
    fun `de gemaakte bestanden staan met soort en grootte in de lijst`() {
        service.start("90000000")
        runUntil("IMAGES")
        val produced = service.producedFiles(StepType.PDF2ZCBS)
        assertEquals(8, produced.size, "vier bestanden per pdf")
        assertEquals(listOf("tekst", "pdf", "small", "large"), produced.take(4).map { it.label })
        assertEquals(listOf("p2z-small", "p2z-large"), produced.take(4).map { it.kind }.drop(2))
        assertTrue(produced.all { it.size.endsWith(" B") }, produced.map { it.size }.toString())
        assertEquals(listOf("", "", "40 × 30 px", "40 × 30 px"), produced.take(4).map { it.resolution })
        assertEquals(emptyList(), service.producedFiles(StepType.IMAGES), "images draaide nog niet")
        assertEquals("DONE", runNext().status)
        assertEquals(listOf("small", "large", "100pct"), service.producedFiles(StepType.IMAGES).take(3).map { it.label })
    }

    @Test
    fun `een tekst zonder herkende tekst is geen fout, maar valt op`() {
        fake("pdf2zcbs-leeg.sh", p2zMaster, "pdf2zcbs.sh")
        service.start("90000000")
        runUntil("PDF2ZCBS")
        assertEquals("DONE", runNext().status, "een lege tekst laat de stap niet mislukken")
        val text = service.producedFiles(StepType.PDF2ZCBS).first { it.label == "tekst" }
        assertEquals("0 B", text.size)
        assertTrue(text.note.contains("leeg"), text.note)
        assertEquals(listOf("OK", "OK", "OK", "OK"), states(0, "pdf2zcbs"))
        assertNotNull(service.resultFile("tekst", "90000000"), "ook een lege tekst is te openen")
    }

    @Test
    fun `de afmeting van een afbeelding wordt gelezen`() {
        service.start("90000000")
        runUntil("PDF2ZCBS")
        val out = p2zDir.resolve("output/small")
        // een echte jpg van 40 x 30, zoals pdf2zcbs hem zou maken
        assertEquals("DONE", runNext().status)
        val file = out.resolve("90000000.jpg")
        javax.imageio.ImageIO.write(java.awt.image.BufferedImage(40, 30, java.awt.image.BufferedImage.TYPE_INT_RGB), "jpg", file.toFile())
        val small = service.producedFiles(StepType.PDF2ZCBS).first { it.number == "90000000" && it.label == "small" }
        assertEquals("40 × 30 px", small.resolution)
    }

    // ---- resten van een eerdere run ----

    private fun makeLeftovers() {
        Files.createDirectories(p2zDir.resolve("output/ocr"))
        Files.writeString(p2zDir.resolve("output/ocr/555.txt"), "oud")
        Files.createDirectories(p2zDir.resolve("output/log"))
        Files.writeString(p2zDir.resolve("output/log/pdf2zcbs.log"), "blijft")
        Files.writeString(p2zDir.resolve("output/updates.txt"), "blijft")
        Files.writeString(p2zDir.resolve("777.pdf"), "pdf van iemand anders")
        Files.createDirectories(imgDir.resolve("images"))
        Files.writeString(imgDir.resolve("images/555.jpg"), "bron")
        Files.createDirectories(imgDir.resolve("small"))
        Files.writeString(imgDir.resolve("small/555.jpg"), "klein")
    }

    @Test
    fun `een schone werkplek heeft geen resten, en logs en het programma zelf tellen niet`() {
        service.acceptInput()
        Files.writeString(imgDir.resolve("log-261019-2000.txt"), "log")
        assertEquals(emptyList(), service.leftovers())
    }

    @Test
    fun `resten van een eerdere run worden gevonden, behalve de logs`() {
        service.acceptInput()
        makeLeftovers()
        val found = service.leftovers()
        assertEquals(
            listOf("pdf2zcbs: pdf's in de map van het programma", "pdf2zcbs: de map output", "images.exe: bronbestanden in de map images", "images.exe: de map small"),
            found.map { it.label },
        )
        assertEquals(listOf("output/ocr/555.txt"), found[1].names, "output/log en updates.txt blijven buiten beschouwing")
    }

    @Test
    fun `zolang er resten zijn gaat de flow niet verder`() {
        service.acceptInput()
        makeLeftovers()
        assertTrue(service.confirmFiles()!!.contains("eerdere run"))
        assertEquals(1, service.flowView().current)
        assertTrue(service.prepare("10")!!.contains("eerdere run"))
        assertFalse(Files.exists(werk))
    }

    @Test
    fun `resten verplaatsen zet ze in een submap met dezelfde indeling en laat de rest met rust`() {
        service.acceptInput()
        makeLeftovers()
        val message = service.clearLeftovers(move = true)
        assertTrue(message.contains("4 bestanden") || message.contains("bestanden verplaatst"), message)
        assertEquals(emptyList(), service.leftovers())
        val target = input.resten()!!.listDirectoryEntries().single()
        assertEquals("oud", Files.readString(target.resolve("pdf2zcbs/output/ocr/555.txt")))
        assertEquals("pdf van iemand anders", Files.readString(target.resolve("pdf2zcbs/777.pdf")))
        assertEquals("bron", Files.readString(target.resolve("images/images/555.jpg")))
        assertEquals("klein", Files.readString(target.resolve("images/small/555.jpg")))
        assertTrue(Files.exists(p2zDir.resolve("output/log/pdf2zcbs.log")), "het log van pdf2zcbs blijft staan")
        assertTrue(Files.exists(p2zDir.resolve("output/updates.txt")))
        assertTrue(Files.exists(p2zDir.resolve("pdf2zcbs.sh")), "het programma zelf blijft staan")
        assertFalse(Files.exists(imgDir.resolve("small")), "lege mappen verdwijnen")
        assertTrue(Files.isDirectory(imgDir.resolve("images")), "de invoermap van images.exe blijft")
        assertNull(service.confirmFiles())
        assertTrue(check("leftovers").ok, "geen werk van een eerdere keer meer")
    }

    @Test
    fun `resten verplaatsen gaat naar de ingestelde map voor resten`() {
        service.acceptInput()
        makeLeftovers()
        val custom = dir.resolve("k-resten")
        save { it.copy(leftoversFolder = custom.toString()) }
        service.clearLeftovers(move = true)
        assertEquals(1, custom.listDirectoryEntries().size)
        assertEquals(listOf("Test Beheerder"), filesIn(custom), "een submap per gebruiker en collectie")
        assertFalse(Files.exists(input.root()!!.resolve("resten")), "de standaardmap is niet gebruikt")
    }

    @Test
    fun `resten verwijderen wist alleen die bestanden`() {
        service.acceptInput()
        makeLeftovers()
        assertTrue(service.clearLeftovers(move = false).contains("verwijderd"))
        assertEquals(emptyList(), service.leftovers())
        assertFalse(Files.exists(input.resten()!!))
        assertTrue(Files.exists(p2zDir.resolve("pdf2zcbs.sh")))
        assertTrue(Files.exists(p2zDir.resolve("output/updates.txt")))
    }

    @Test
    fun `bestanden die al in de invoermap staan zijn ook een rest, tot ze erbij horen`() {
        val found = service.leftovers().single()
        assertEquals("invoer", found.area)
        assertEquals(listOf("notes.txt", "xx01.pdf", "xx02.pdf"), found.names)
        assertTrue(service.confirmFiles()!!.contains("eerdere run"))
        assertTrue(service.prepare("10")!!.contains("eerdere run"))

        service.acceptInput()
        assertEquals(emptyList(), service.leftovers())
        assertNull(service.confirmFiles())
    }

    @Test
    fun `bevestigen zonder bestanden in de invoermap kan niet`() {
        Files.list(inbox).use { it.toList() }.forEach { Files.delete(it) }
        service.acceptInput()
        assertTrue(service.confirmFiles()!!.contains("geen bestanden"))
        assertEquals(1, service.flowView().current)
    }

    @Test
    fun `de resten opruimen verplaatst alles uit je map, ook de kopieën met recordnummer, en vraagt daarna niets meer`() {
        Files.createDirectories(werk)
        Files.writeString(werk.resolve("1.pdf"), "kopie")
        service.clearLeftovers(move = true)
        assertEquals(emptyList(), service.leftovers())
        assertEquals(emptyList(), filesIn(inbox), "de invoermap is leeg")
        assertFalse(Files.exists(werk))
        val target = input.resten()!!.listDirectoryEntries().single()
        assertEquals(listOf("notes.txt", "xx01.pdf", "xx02.pdf"), filesIn(target.resolve("invoer")))
        assertEquals("kopie", Files.readString(target.resolve("werk/1.pdf")))
    }

    @Test
    fun `elke gebruiker heeft per collectie eigen mappen en ziet niets van de bestanden van een ander`() {
        val first = input.ensure()
        assertEquals(workBase.resolve("Test Beheerder/archief/invoer"), first)
        Files.writeString(first.resolve("a.pdf"), "van de eerste")
        assertEquals(listOf("a.pdf", "xx01.pdf", "xx02.pdf"), service.filesInInputFolder().map { it.name }.sorted())
        assertEquals(workBase.resolve("Test Beheerder/archief/resten"), service.leftoversTarget())

        val otherFolders = WorkFolders(settings, "Test Bewerker", "archief")
        val other = FlowSession(settings, ProcessExeRunner("UTF-8", dir.resolve("logs-b").toString()), DefaultFtpService(settings), items, SourceFilesService(settings, processed, otherFolders), processed, otherFolders, "archief")
        assertEquals(workBase.resolve("Test Bewerker/archief/invoer"), otherFolders.invoer())
        assertEquals(emptyList(), other.filesInInputFolder(), "de bestanden van de ander zijn niet de mijne")
        assertEquals(workBase.resolve("Test Bewerker/archief/resten"), other.leftoversTarget())
        assertTrue(Files.exists(first.resolve("a.pdf")))

        // Een tweede collectie van dezelfde gebruiker is weer een eigen map.
        assertEquals(workBase.resolve("Test Beheerder/beeldbank/invoer"), WorkFolders(settings, "Test Beheerder", "beeldbank").invoer())
    }

    @Test
    fun `opruimen weigert tijdens een doorloop`() {
        service.start("10")
        makeLeftovers()
        assertTrue(service.clearLeftovers(move = true).contains("al een doorloop"))
        assertEquals(4, service.leftovers().size)
    }

    // ---- de antwoorden die images.exe krijgt ----

    private fun useQuestionsImages() {
        fake("images-questions.sh", imgMaster, "images.sh")
    }

    private fun answers(): Map<String, String> =
        Files.readAllLines(imgDir.resolve("answers.txt")).associate { it.substringBefore("=") to it.substringAfter("=") }

    /** Typt de antwoorden voor een handmatige run: wacht tot het programma een vraag stelt waar een antwoord voor is en antwoordt erop. Wat de app zelf beantwoordt, slaat het over. */
    private fun answerManually(answers: Map<String, String>, seen: MutableList<String> = mutableListOf()) {
        var handledAt = -1
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline) {
            val snap = runner.snapshot() ?: break
            if (!snap.running) break
            val question = snap.question
            if (question != null && question in answers && snap.inputsSent != handledAt) {
                seen += "$question => ${snap.suggestion}"
                handledAt = snap.inputsSent
                runner.sendInput(answers.getValue(question))
            } else Thread.sleep(30)
        }
    }

    private fun waitFor(step: StepView): StepView {
        val deadline = System.currentTimeMillis() + 15_000
        while (stepView(step.id).status == "RUNNING" && System.currentTimeMillis() < deadline) Thread.sleep(50)
        return stepView(step.id)
    }

    @Test
    fun `automatisch geeft images de vaste antwoorden`() {
        useQuestionsImages()
        service.start("10")
        runUntil("PDF2ZCBS")
        assertEquals("DONE", runNext().status)

        assertEquals("DONE", runNext(auto = true).status)

        assertEquals(
            mapOf(
                "type" to "a", "resolutie" to "6", "upload" to "j", "instelling" to "4", "wachtwoord" to TestFtpServer.PASSWORD,
                "collectie" to "archief", "overschrijven" to "n", "records" to "j", "verwijdermappen" to "n", "verwijderbron" to "n",
            ),
            answers(),
        )
        assertFalse(stepView(service.view()!!.rows[0].cells[2].id).message!!.contains("niet naar de server geüpload"))
    }

    @Test
    fun `de resolutie komt uit de instellingen van de collectie`() {
        useQuestionsImages()
        save { it.withCollection("archief") { c -> c.copy(imagesResolution = "7") }.withCollection("beeldbank") { c -> c.copy(imagesResolution = "2") } }
        service.start("10")
        runUntil("PDF2ZCBS")
        assertEquals("DONE", runNext().status)
        assertEquals("DONE", runNext(auto = true).status)
        assertEquals("7", answers()["resolutie"], "die van het archief, niet die van een andere collectie")
    }

    @Test
    fun `handmatig stelt images de vaste antwoorden voor, geeft het wachtwoord vanzelf en leert niets`() {
        useQuestionsImages()
        service.start("10")
        runUntil("PDF2ZCBS")
        assertEquals("DONE", runNext().status)
        val images = next()

        service.execute(images.id, RunMode.IN_APP, auto = false)
        val seen = mutableListOf<String>()
        answerManually(
            mapOf(
                "Type ENTER/RETURN indien OK" to "a", "Kies 1,2,3" to "7", "UPLOADEN aangemaakte images" to "j",
                "Nummer, naam of plaats instelling" to "4", "Kies de ZCBS-toepassing" to "archief",
                "AANMAKEN en UPLOADEN van de bijbehorende" to "j",
            ),
            seen,
        )
        assertEquals("DONE", waitFor(images).status)
        // de vragen over overschrijven en verwijderen beantwoordt de app zelf met nee, ook bij handmatig uitvoeren
        assertEquals("n", runner.givenAnswers()["OVERSCHRIJVEN"])
        assertEquals("n", runner.givenAnswers()["VERWIJDEREN (tijdelijk) aangemaakte mappen"])
        assertEquals("n", runner.givenAnswers()["VERWIJDEREN inhoud van de map [images]"])
        assertTrue(runner.typedAnswers().keys.none { it.startsWith("VERWIJDEREN") || it == "OVERSCHRIJVEN" }, "die onthoudt de app niet als getypt")
        assertTrue(seen.contains("Kies 1,2,3 => 6"), "het voorstel is de resolutie van de collectie: $seen")
        assertTrue(seen.contains("UPLOADEN aangemaakte images => j"), "het voorstel is het vaste antwoord: $seen")
        assertTrue(seen.contains("AANMAKEN en UPLOADEN van de bijbehorende => j"), seen.toString())
        assertTrue(seen.none { it.startsWith("FTP wachtwoord") }, "het ingestelde wachtwoord geeft de app zelf, er hoeft niets getypt: $seen")
        assertEquals(TestFtpServer.PASSWORD, answers()["wachtwoord"], "het ingestelde wachtwoord is gebruikt")
        assertFalse(runner.snapshot()!!.output.contains(TestFtpServer.PASSWORD), "een wachtwoord staat nooit leesbaar in de console")
        assertFalse(runner.logText()!!.contains(TestFtpServer.PASSWORD), "en niet in het log")
        assertEquals("7", answers()["resolutie"], "wat getypt wordt, gaat naar het programma")
        assertEquals("6", settings.get().imagesResolution(), "maar de app leert het niet: de instelling blijft zoals ze was")
    }

    @Test
    fun `een wachtwoord dat bij handmatig uitvoeren wordt getypt, wordt de instelling, nooit getoond en de volgende keer vanzelf gegeven`() {
        useQuestionsImages()
        settings.save(settings.get().withFtpPassword(""))
        service.start("10")
        runUntil("PDF2ZCBS")
        assertEquals("DONE", runNext().status)
        val images = next()
        assertEquals("", settings.get().ftpPassword, "nog geen wachtwoord ingesteld")

        service.execute(images.id, RunMode.IN_APP, auto = false)
        answerManually(
            mapOf(
                "Type ENTER/RETURN indien OK" to "a", "Kies 1,2,3" to "6", "UPLOADEN aangemaakte images" to "j", "Nummer, naam of plaats instelling" to "4",
                "FTP wachtwoord" to "getypt-pw", "Kies de ZCBS-toepassing" to "archief", "AANMAKEN en UPLOADEN van de bijbehorende" to "n",
            ),
        )
        assertEquals("DONE", waitFor(images).status)
        assertEquals("getypt-pw", answers()["wachtwoord"])
        assertFalse(runner.snapshot()!!.output.contains("getypt-pw"), "niet in de console")
        assertFalse(runner.logText()!!.contains("getypt-pw"), "niet in het log")
        assertEquals("getypt-pw", settings.get().ftpPassword, "overgenomen als instelling")

        // volgende keer, weer handmatig: het wachtwoord gaat vanzelf en er hoeft niets getypt
        service.retry(images.id)
        service.execute(images.id, RunMode.IN_APP, auto = false)
        val seen = mutableListOf<String>()
        answerManually(
            mapOf(
                "Type ENTER/RETURN indien OK" to "a", "Kies 1,2,3" to "6", "UPLOADEN aangemaakte images" to "j", "Nummer, naam of plaats instelling" to "4",
                "Kies de ZCBS-toepassing" to "archief", "AANMAKEN en UPLOADEN van de bijbehorende" to "n",
            ),
            seen,
        )
        assertEquals("DONE", waitFor(images).status)
        assertTrue(seen.none { it.startsWith("FTP wachtwoord") }, seen.toString())
        assertEquals("getypt-pw", answers()["wachtwoord"])
    }

    @Test
    fun `automatisch uitvoeren zonder ftp-wachtwoord wordt geweigerd`() {
        useQuestionsImages()
        save { it.withFtpPassword("") }
        service.start("10")
        runUntil("PDF2ZCBS")
        assertEquals("DONE", runNext().status)

        val noPassword = runNext(auto = true)
        assertEquals("FAILED", noPassword.status)
        assertTrue(noPassword.message!!.contains("FTP-wachtwoord"), noPassword.message)
        assertFalse(Files.exists(imgDir.resolve("answers.txt")), "het programma is niet gestart")
    }
}
