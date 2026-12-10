package nl.vdzon.hkhworkflow.exerunner.internal

/**
 * Haalt de besturingscodes voor een terminal uit de uitvoer van een programma. Het echte images.exe kleurt zijn tekst (`ESC[36m`) en
 * overschrijft zijn voortgangsregel met "cursor onthouden" en "cursor terug" (`ESC[s`, `ESC[u`); in de app stonden die codes als
 * `[36m` en `[u` tussen de tekst. Na "cursor terug" begint de volgende tekst hier op een nieuwe regel, zodat de voortgang leesbaar
 * onder elkaar staat. Een code kan over twee brokken uitvoer verdeeld zijn, daarom onthoudt het filter waar het was.
 */
internal class AnsiFilter {
    private enum class State { TEXT, ESCAPE, SEQUENCE }

    private var state = State.TEXT
    private var newLinePending = false

    fun feed(chunk: String): String {
        val out = StringBuilder(chunk.length)
        for (c in chunk) {
            when (state) {
                State.TEXT -> if (c == ESC) state = State.ESCAPE else text(c, out)
                // ESC [ begint een reeks met parameters; elke andere code na ESC is één teken lang.
                State.ESCAPE -> state = if (c == '[') State.SEQUENCE else State.TEXT
                State.SEQUENCE -> if (c in '@'..'~') {
                    if (c == 'u') newLinePending = true
                    state = State.TEXT
                }
            }
        }
        return out.toString()
    }

    private fun text(c: Char, out: StringBuilder) {
        if (newLinePending) {
            if (c == ' ') return
            newLinePending = false
            if (c != '\n' && c != '\r') out.append('\n')
        }
        out.append(c)
    }

    private companion object {
        const val ESC = '\u001b'
    }
}
