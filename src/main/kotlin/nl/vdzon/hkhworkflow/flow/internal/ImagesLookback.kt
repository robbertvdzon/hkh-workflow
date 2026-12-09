package nl.vdzon.hkhworkflow.flow.internal

import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDateTime
import kotlin.io.path.extension
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import nl.vdzon.hkhworkflow.ftp.FtpService
import nl.vdzon.hkhworkflow.settings.SettingsService
import nl.vdzon.hkhworkflow.settings.WorkflowSettings
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component

/**
 * Eenmalige terugblik op de test bij HKH van 9 december 2026, waarbij de afbeeldingen afgekapt op de ftp-server kwamen. Robbert kan niet bij
 * de server en er komt voorlopig geen nieuwe test, dus de app meldt bij de eerste start met deze versie zelf wat er nog staat: per
 * afbeelding in de werkmappen van images.exe de grootte en de positie van de eerste byte 1A, vergeleken met de ftp-server; hetzelfde voor
 * de pas verwerkte nummers (met de back-up van de 100pct als lokaal bestand); en de tekst van de logbestanden van images.exe, zijn ini en
 * de runlogs van die dag. Alles gaat als logregels naar het app-log en zo naar hkh-admin. Dit leest alleen. Een bestandje naast de
 * instellingen onthoudt dat het gedaan is. Mag weg zodra het onderzoek klaar is.
 */
@Component
class ImagesLookback(
    private val settingsService: SettingsService,
    private val ftpService: FtpService,
    private val processed: ProcessedLog,
    @Value("\${hkh.workflow.log-dir:logs}") private val logDir: String,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun marker(): Path = (settingsService.settingsFile().parent ?: Path.of(".")).resolve(MARKER)

    @EventListener(ApplicationReadyEvent::class)
    fun started() {
        if (Files.exists(marker())) return
        Thread({ runCatching { run() }.onFailure { log.warn("Terugblik images.exe mislukt: {}", it.message) } }, "terugblik-images").apply { isDaemon = true }.start()
    }

    /** Doet de terugblik en zet daarna het merkteken. Geeft het aantal logregels terug. */
    internal fun run(now: LocalDateTime = LocalDateTime.now()): Int {
        val s = settingsService.get()
        var count = 0
        fun say(text: String) { count++; log.info("Terugblik images.exe: {}", scrub(text, s)) }
        fun part(what: String, block: () -> Unit) = runCatching(block).onFailure { say("$what mislukt: ${it.message ?: it.javaClass.simpleName}") }

        say("start. Werkmap ${s.testFolder.ifBlank { "(niet ingesteld)" }}, PERLIO=:unix ${if (s.perlioUnbuffered) "aan" else "uit"}, ftp ${s.ftpHost}:${s.ftpPort} basismap ${s.ftpBaseDir}")
        val seen = mutableSetOf<String>()
        part("Werkmappen lezen") {
            imagesFolders(s).forEach { (collection, dir) ->
                val cs = s.copy(collection = collection)
                say("map $dir bevat: " + dir.listDirectoryEntries().sortedBy { it.name }.joinToString { e -> if (e.isDirectory()) "${e.name}/ (${runCatching { e.listDirectoryEntries().size }.getOrDefault(0)})" else "${e.name} (${size(e)} bytes)" })
                part("Bronbestanden in $dir") {
                    jpgs(dir.resolve("images")).forEach { say("bron voor images.exe ${it.name}: ${size(it)} bytes, eerste byte 1A op positie ${ctrlZ(it)}, gewijzigd ${modified(it)}") }
                }
                part("Vergelijken met de ftp-server voor $dir") {
                    val files = KINDS.flatMap { kind -> jpgs(dir.resolve(kind)).map { DiagnosedFile(it.nameWithoutExt(), kind, it, cs.remoteImagesDir(kind) + "/" + it.name) } }
                    files.forEach { seen += "$collection/${it.number}" }
                    if (files.isEmpty()) say("in $dir staan geen small, large of 100pct meer")
                    else UploadDiagnosis.lines(files, ftpService.sizes(files.map { it.remotePath }), "achteraf, werkmap $dir").forEach { say(it) }
                }
                part("Logbestanden van images.exe in $dir") {
                    dir.listDirectoryEntries().filter { it.isRegularFile() && (it.name.startsWith("log-") && it.extension.equals("txt", true) || it.name.equals("images.ini", true)) }
                        .sortedBy { it.name }.takeLast(MAX_OWN_LOGS).forEach { text(it, WINDOWS, ::say) }
                }
            }
        }
        part("Pas verwerkte nummers vergelijken") {
            val recent = processed.all().filter { it.at.isAfter(now.minusDays(RECENT_DAYS)) && "${it.collection}/${it.number}" !in seen }.distinctBy { "${it.collection}/${it.number}" }
            recent.groupBy { it.collection }.forEach { (collection, list) ->
                val cs = s.copy(collection = collection)
                val backup = cs.backup100pctFolder().trim().takeIf { it.isNotEmpty() }?.let { Path.of(it) }
                val files = list.flatMap { f ->
                    KINDS.map { kind ->
                        val local = if (kind == "100pct" && backup != null) backup.resolve("${f.number}.jpg") else Path.of("(al opgeruimd)")
                        DiagnosedFile(f.number, if (kind == "100pct") "100pct (lokaal: de back-up)" else kind, local, cs.remoteImagesDir(kind) + "/${f.number}.jpg")
                    }
                }
                UploadDiagnosis.lines(files, ftpService.sizes(files.map { it.remotePath }), "achteraf, verwerkt in de laatste $RECENT_DAYS dagen in $collection").forEach { say(it) }
            }
            if (recent.isEmpty()) say("geen andere nummers verwerkt in de laatste $RECENT_DAYS dagen")
        }
        part("Runlogs lezen") {
            val root = Path.of(logDir).toAbsolutePath()
            val since = Instant.now().minusSeconds(RECENT_DAYS * 86_400)
            val logs = if (!Files.isDirectory(root)) emptyList() else Files.walk(root, 4).use { w ->
                w.filter { it.isRegularFile() && it.name.startsWith("run-") && it.name.contains("images") && Files.getLastModifiedTime(it).toInstant().isAfter(since) }.toList()
            }.sortedBy { Files.getLastModifiedTime(it) }.takeLast(MAX_RUN_LOGS)
            say("${logs.size} runlogs van images.exe in $root van de laatste $RECENT_DAYS dagen")
            logs.forEach { text(it, Charsets.UTF_8, ::say) }
        }
        say("klaar, $count regels.")
        runCatching { Files.writeString(marker(), "Terugblik gedaan op $now, $count regels in het app-log.\n") }
        return count
    }

    /** De mappen `<werkmap>/<gebruiker>/<collectie>/images` die er zijn, met hun collectie. */
    private fun imagesFolders(s: WorkflowSettings): List<Pair<String, Path>> {
        val base = s.testFolder.trim().takeIf { it.isNotEmpty() }?.let { Path.of(it) }?.takeIf { it.isDirectory() } ?: return emptyList()
        return base.listDirectoryEntries().filter { it.isDirectory() }.flatMap { user ->
            user.listDirectoryEntries().filter { it.isDirectory() && it.resolve("images").isDirectory() }.map { it.name to it.resolve("images") }
        }
    }

    private fun jpgs(dir: Path): List<Path> =
        if (!dir.isDirectory()) emptyList() else dir.listDirectoryEntries().filter { it.isRegularFile() && it.extension.equals("jpg", true) }.sortedBy { it.name }.take(MAX_FILES)

    private fun size(path: Path): Long = runCatching { Files.size(path) }.getOrDefault(-1)
    private fun ctrlZ(path: Path): String = UploadDiagnosis.firstCtrlZ(path).let { if (it < 0) "geen" else it.toString() }
    private fun modified(path: Path): String = runCatching { Files.getLastModifiedTime(path).toString() }.getOrDefault("?")

    /** De tekst van een bestand als logregels, in stukken die in een regel van het app-log passen. */
    private fun text(path: Path, charset: Charset, say: (String) -> Unit) {
        val content = String(Files.readAllBytes(path), charset).replace("\u0000", "").takeLast(MAX_TEXT)
        val chunks = content.chunked(CHUNK).ifEmpty { listOf("(leeg)") }
        chunks.forEachIndexed { i, chunk -> say("bestand $path (${size(path)} bytes, gewijzigd ${modified(path)}), deel ${i + 1} van ${chunks.size}:\n$chunk") }
    }

    /** Het ftp-wachtwoord hoort niet in het app-log, ook niet als een programma het in zijn eigen log zet. */
    private fun scrub(text: String, s: WorkflowSettings): String = if (s.ftpPassword.length >= 3) text.replace(s.ftpPassword, "***") else text

    companion object {
        const val MARKER = "hkh-workflow-terugblik-20261209.txt"
        private val KINDS = listOf("small", "large", "100pct")
        private val WINDOWS: Charset = Charset.forName("windows-1252")
        private const val RECENT_DAYS = 21L
        private const val MAX_FILES = 60
        private const val MAX_OWN_LOGS = 12
        private const val MAX_RUN_LOGS = 12
        private const val MAX_TEXT = 60_000
        private const val CHUNK = 6_000
    }
}
