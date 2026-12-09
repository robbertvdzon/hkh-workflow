package nl.vdzon.hkhworkflow.flow

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import nl.vdzon.hkhworkflow.flow.internal.DiagnosedFile
import nl.vdzon.hkhworkflow.flow.internal.UploadDiagnosis
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class UploadDiagnosisTest {
    @TempDir
    lateinit var dir: Path

    /** Een bestand van [size] bytes met op [ctrlZ] de eerste byte 1A (of geen bij -1). */
    private fun file(name: String, size: Int, ctrlZ: Int): Path {
        val bytes = ByteArray(size) { 0x41 }
        if (ctrlZ >= 0) { bytes[ctrlZ] = 0x1A; if (ctrlZ + 5 < size) bytes[ctrlZ + 5] = 0x1A }
        return Files.write(dir.resolve(name), bytes)
    }

    private fun diagnosed(name: String, size: Int, ctrlZ: Int) = DiagnosedFile(name, "small", file("$name.jpg", size, ctrlZ), "/public_html/archief/small/$name.jpg")

    @Test
    fun `finds the first byte 1A, also beyond the first block`() {
        assertEquals(180, UploadDiagnosis.firstCtrlZ(file("a.jpg", 7000, 180)))
        assertEquals(70_000, UploadDiagnosis.firstCtrlZ(file("b.jpg", 80_000, 70_000)))
        assertEquals(-1, UploadDiagnosis.firstCtrlZ(file("c.jpg", 7000, -1)))
        assertEquals(-1, UploadDiagnosis.firstCtrlZ(dir.resolve("bestaat-niet.jpg")))
    }

    @Test
    fun `tells per file whether the server has the same, a truncated or no file`() {
        val files = listOf(diagnosed("12049", 7000, 180), diagnosed("12050", 7000, 180), diagnosed("12051", 7000, 400), diagnosed("12052", 7000, -1), diagnosed("12053", 7000, 10))
        val sizes = mapOf<String, Long?>(
            files[0].remotePath to 180L, files[1].remotePath to 7000L, files[2].remotePath to 300L, files[3].remotePath to null, files[4].remotePath to 9000L,
        )

        val lines = UploadDiagnosis.lines(files, sizes, perlio = true, exitCode = 0)

        assertEquals(6, lines.size)
        assertTrue("exitcode 0, PERLIO=:unix aan" in lines[0], lines[0])
        assertTrue("5 bestanden vergeleken met de ftp-server, 2 afgekapt (waarvan 1 precies op de eerste byte 1A), 1 niet gevonden, 1 groter" in lines[0], lines[0])
        assertTrue(lines[1].endsWith("server /public_html/archief/small/12049.jpg: 180 bytes => AFGEKAPT precies op de eerste byte 1A"), lines[1])
        assertTrue("lokaal 7000 bytes, eerste byte 1A op positie 180" in lines[1], lines[1])
        assertTrue(lines[2].endsWith("=> gelijk"), lines[2])
        assertTrue(lines[3].endsWith("=> AFGEKAPT, niet op de eerste byte 1A"), lines[3])
        assertTrue("eerste byte 1A op positie geen" in lines[4] && lines[4].endsWith("niet gevonden => NIET OP DE SERVER"), lines[4])
        assertTrue(lines[5].endsWith("=> GROTER op de server"), lines[5])
    }

    @Test
    fun `says so when the server could not be reached`() {
        val lines = UploadDiagnosis.lines(listOf(diagnosed("12049", 100, -1)), null, perlio = false, exitCode = 9)

        assertEquals(1, lines.size)
        assertTrue("exitcode 9, PERLIO=:unix uit" in lines[0] && "niet te bereiken" in lines[0], lines[0])
    }
}
