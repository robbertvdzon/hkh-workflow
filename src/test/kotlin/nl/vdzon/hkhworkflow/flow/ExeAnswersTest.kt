package nl.vdzon.hkhworkflow.flow

import kotlin.test.assertEquals
import nl.vdzon.hkhworkflow.flow.internal.ExeAnswers
import nl.vdzon.hkhworkflow.settings.WorkflowSettings
import org.junit.jupiter.api.Test

class ExeAnswersTest {
    private val question = "> Waar wilt u de images geuploaded hebben (kies 0-1)?\n   ==of==\n   Images naar een nieuwe submap? ==Geef dan alleen een enter/return=="

    @Test
    fun `de vraag naar de submap op de webserver krijgt 0, de root van de collectie`() {
        val matching = ExeAnswers.images(WorkflowSettings()).filter { question.contains(it.pattern, ignoreCase = true) }
        assertEquals(listOf("0"), matching.map { it.answer })
    }
}
