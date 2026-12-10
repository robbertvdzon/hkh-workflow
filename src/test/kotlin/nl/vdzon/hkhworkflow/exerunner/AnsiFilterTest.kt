package nl.vdzon.hkhworkflow.exerunner

import kotlin.test.assertEquals
import nl.vdzon.hkhworkflow.exerunner.internal.AnsiFilter
import org.junit.jupiter.api.Test

class AnsiFilterTest {
    private val esc = "\u001b"

    @Test
    fun `kleurcodes verdwijnen uit de uitvoer`() {
        val text = AnsiFilter().feed("$esc[36m> Waar wilt u de images geuploaded hebben (kies 0-1)?$esc[0m\n$esc[7m  0. : 146$esc[0m")
        assertEquals("> Waar wilt u de images geuploaded hebben (kies 0-1)?\n  0. : 146", text)
    }

    @Test
    fun `een code die over twee brokken is verdeeld verdwijnt ook`() {
        val filter = AnsiFilter()
        assertEquals("archief ---", filter.feed("archief $esc") + filter.feed("[3") + filter.feed("3m---"))
    }

    @Test
    fun `de voortgang die images over dezelfde regel schrijft komt onder elkaar`() {
        val text = AnsiFilter().feed("- $esc[s1 (van de 2) images geplaatst in submap: \\small $esc[u $esc[s2 (van de 2) images geplaatst in submap: \\small $esc[u\n- klaar")
        assertEquals("- 1 (van de 2) images geplaatst in submap: \\small \n2 (van de 2) images geplaatst in submap: \\small \n- klaar", text)
    }

    @Test
    fun `gewone tekst met een blokhaak blijft staan`() {
        assertEquals("UPLOADEN? [J/N] [... = small]", AnsiFilter().feed("UPLOADEN? [J/N] [... = small]"))
    }
}
