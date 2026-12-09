package nl.vdzon.hkhworkflow.flow.internal

import java.nio.file.Files
import java.nio.file.Path

/** Eén afbeelding die images.exe maakte en uploadde: [kind] is small, large of 100pct. */
data class DiagnosedFile(val number: String, val kind: String, val local: Path, val remotePath: String)

/**
 * Vergelijkt na images.exe wat er lokaal is gemaakt met wat er op de ftp-server staat. Aanleiding (9 december 2026): de afbeeldingen
 * kwamen afgekapt op de server, vermoedelijk omdat images.exe ze met `PERLIO=:unix` als tekst leest en Windows dan stopt bij de eerste
 * byte 1A (Ctrl-Z). Daarom staat bij elk bestand ook waar die byte voor het eerst voorkomt. Dit leest alleen en verandert niets.
 */
internal object UploadDiagnosis {
    private const val CTRL_Z = 0x1A.toByte()

    /** De positie van de eerste byte 1A in het bestand, of -1 als die er niet in zit of het bestand niet te lezen is. */
    fun firstCtrlZ(path: Path): Long = runCatching {
        Files.newInputStream(path).use { input ->
            val buffer = ByteArray(64 * 1024)
            var offset = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) return@use -1L
                for (i in 0 until read) if (buffer[i] == CTRL_Z) return@use offset + i
                offset += read
            }
            @Suppress("UNREACHABLE_CODE")
            -1L
        }
    }.getOrDefault(-1L)

    /**
     * De regels van de diagnose: eerst een samenvatting, dan één regel per bestand. [remoteSizes] is null als de ftp-server niet te bereiken
     * was; een grootte null betekent dat het bestand daar niet staat.
     */
    fun lines(files: List<DiagnosedFile>, remoteSizes: Map<String, Long?>?, perlio: Boolean, exitCode: Int?): List<String> =
        lines(files, remoteSizes, "images.exe exitcode ${exitCode ?: "onbekend"}, PERLIO=:unix ${if (perlio) "aan" else "uit"}")

    /** Als hierboven, met [head] als toelichting in de samenvatting. */
    fun lines(files: List<DiagnosedFile>, remoteSizes: Map<String, Long?>?, head: String): List<String> {
        if (remoteSizes == null) return listOf("Diagnose upload ($head): de ftp-server was niet te bereiken, dus niets vergeleken.")
        var truncated = 0
        var atCtrlZ = 0
        var missing = 0
        var different = 0
        val rows = files.map { f ->
            val local = runCatching { Files.size(f.local) }.getOrNull()
            val ctrlZ = if (local == null) -1L else firstCtrlZ(f.local)
            val remote = remoteSizes[f.remotePath]
            val verdict = when {
                local == null -> if (remote == null) { missing++; "lokaal bestand ontbreekt en NIET OP DE SERVER" } else "lokaal bestand ontbreekt, niet te vergelijken"
                remote == null -> { missing++; "NIET OP DE SERVER" }
                remote == local -> "gelijk"
                remote < local && remote == ctrlZ -> { truncated++; atCtrlZ++; "AFGEKAPT precies op de eerste byte 1A" }
                remote < local -> { truncated++; "AFGEKAPT, niet op de eerste byte 1A" }
                else -> { different++; "GROTER op de server" }
            }
            "${f.number} ${f.kind}: lokaal ${local ?: "?"} bytes, eerste byte 1A op positie ${if (ctrlZ < 0) "geen" else ctrlZ.toString()}; " +
                "server ${f.remotePath}: ${remote?.let { "$it bytes" } ?: "niet gevonden"} => $verdict"
        }
        val summary = "Diagnose upload ($head): ${files.size} bestanden vergeleken met de ftp-server, $truncated afgekapt " +
            "(waarvan $atCtrlZ precies op de eerste byte 1A), $missing niet gevonden, $different groter."
        return listOf(summary) + rows
    }
}
