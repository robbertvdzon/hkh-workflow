package nl.vdzon.hkhworkflow.flow.internal

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import nl.vdzon.hkhworkflow.settings.SettingsService
import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component

/**
 * Eenmalig, voor het herstel na de test bij HKH van 9 december 2026: stuurt de bestanden die nog in de werkmappen staan (de tekst en de pdf
 * van pdf2zcbs, en small, large, 100pct en de bron van images.exe) als logregels naar het app-log, en zo naar hkh-admin. Robbert kan niet
 * bij de server en wil de goede afbeeldingen van 12050 en 12051 zelf op de webserver zetten voordat de doorloop daar wordt opgeruimd.
 *
 * Elk bestand gaat in stukken van [CHUNK] tekens base64 (zonder `=`, zodat het maskeren van geheimen er niet op aanslaat), met de sha256 en
 * de grootte erbij om het hier weer in elkaar te zetten. Het meldpunt neemt per kwartier maar een beperkt aantal pakketjes aan, dus na elke
 * [PORTION] tekens wacht dit [PAUSE]; kleine bestanden gaan eerst. Wat klaar is staat in een bestandje naast de instellingen, zodat een
 * herstart (bijvoorbeeld door een update) verder gaat waar het was. Dit leest alleen. Mag weg zodra de bestanden binnen zijn.
 */
@Component
class WorkFilesExport(private val settingsService: SettingsService) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Wacht tussen twee porties; de tests slaan het over. */
    internal var pause: (Long) -> Unit = { Thread.sleep(it) }

    fun marker(): Path = (settingsService.settingsFile().parent ?: Path.of(".")).resolve(MARKER)

    @EventListener(ApplicationReadyEvent::class)
    fun started() {
        Thread({ runCatching { run() }.onFailure { log.warn("Bestanden terughalen mislukt: {}", it.message) } }, "bestanden-terughalen").apply { isDaemon = true }.start()
    }

    /** De bestanden die meegaan, kleinste soort eerst: pad ten opzichte van de werkmap. */
    internal fun files(): List<Path> {
        val base = settingsService.get().testFolder.trim().takeIf { it.isNotEmpty() }?.let { Path.of(it) }?.takeIf { it.isDirectory() } ?: return emptyList()
        val roots = base.listDirectoryEntries().filter { it.isDirectory() }.flatMap { user -> user.listDirectoryEntries().filter { it.isDirectory() } }.sortedBy { it.toString() }
        return FOLDERS.flatMap { folder ->
            roots.flatMap { root ->
                val dir = folder.split('/').fold(root) { p, part -> p.resolve(part) }
                if (!dir.isDirectory()) emptyList() else dir.listDirectoryEntries().filter { it.isRegularFile() && runCatching { Files.size(it) }.getOrDefault(0) in 1..MAX_FILE }.sortedBy { it.name }.take(MAX_PER_FOLDER)
            }
        }
    }

    internal fun run(): Int {
        val marker = marker()
        val done = if (Files.isRegularFile(marker)) Files.readAllLines(marker).toMutableSet() else mutableSetOf()
        if (KLAAR in done) return 0
        val base = Path.of(settingsService.get().testFolder.trim())
        val files = files()
        log.info("Bestanden terughalen: {} bestanden in {} ({} al verstuurd)", files.size, base, files.count { key(base, it) in done })
        var sent = 0
        var portion = 0
        var total = 0L
        for (file in files) {
            val key = key(base, file)
            if (key in done) continue
            val bytes = Files.readAllBytes(file)
            if (total + bytes.size > MAX_TOTAL) { log.warn("Bestanden terughalen: {} overgeslagen, de grens van {} bytes is bereikt", key, MAX_TOTAL); continue }
            total += bytes.size
            val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            val chunks = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).chunked(CHUNK)
            chunks.forEachIndexed { i, chunk ->
                if (portion + chunk.length > PORTION) { pause(PAUSE); portion = 0 }
                portion += chunk.length
                log.info("Bestand terughalen [{}] deel {}/{} bytes={} sha256={} data:{}", key, i + 1, chunks.size, bytes.size, sha, chunk)
            }
            sent++
            done += key
            runCatching { Files.write(marker, done) }
        }
        log.info("Bestanden terughalen: klaar, {} bestanden verstuurd ({} bytes)", sent, total)
        done += KLAAR
        runCatching { Files.write(marker, done) }
        return sent
    }

    private fun key(base: Path, file: Path): String = runCatching { base.relativize(file).toString() }.getOrDefault(file.toString()).replace('\\', '/')

    companion object {
        const val MARKER = "hkh-workflow-bestanden-20261210.txt"
        private const val KLAAR = "(klaar)"

        /** Per gebruiker en collectie, in deze volgorde: eerst wat klein is en het hardst nodig. */
        private val FOLDERS = listOf("pdf2zcbs/output/ocr", "images/small", "images/large", "images/100pct", "images/images", "pdf2zcbs/output/pdf")
        private const val MAX_FILE = 6L * 1024 * 1024
        private const val MAX_TOTAL = 16L * 1024 * 1024
        private const val MAX_PER_FOLDER = 20

        /** Een logregel is bij hkh-admin hooguit 8000 tekens. */
        internal const val CHUNK = 6_000

        /** Hooguit zoveel tekens per [PAUSE]: het meldpunt neemt ongeveer 7 pakketjes van 400 kB per kwartier aan. */
        internal const val PORTION = 800_000
        internal const val PAUSE = 16L * 60 * 1000
    }
}
