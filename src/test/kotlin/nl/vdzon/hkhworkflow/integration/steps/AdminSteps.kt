package nl.vdzon.hkhworkflow.integration.steps

import com.github.tomakehurst.wiremock.client.WireMock
import io.cucumber.java.After
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import nl.vdzon.hkhworkflow.integration.Api
import nl.vdzon.hkhworkflow.integration.TestEnvironment
import nl.vdzon.hkhworkflow.integration.ZcbsServer

class AdminSteps {
    private val admin by lazy { Api(World.baseUrl) }

    @Given("the administrator is logged in")
    fun adminLoggedIn() { assertEquals(204, admin.post("/api/admin-session", mapOf("password" to TestEnvironment.ADMIN_PASSWORD)).status) }

    @When("someone tries the administrator password {string}")
    fun adminTries(password: String) { admin.post("/api/admin-session", mapOf("password" to password)) }

    @Then("the settings are closed for this person")
    fun settingsClosed() = admin.read("/api/settings").let {
        assertEquals(403, it.status, it.toString())
        assertEquals("admin-required", it.code)
    }

    @Then("the administrator sees {string}")
    fun adminSees(text: String) = assertTrue(admin.last.body.contains(text), "\"$text\" niet in ${admin.last}")

    @When("the administrator opens the settings")
    fun opensSettings() { admin.get("/api/settings") }

    @Then("the settings do not contain the ftp password")
    fun noPassword() = assertFalse(admin.read("/api/settings").body.contains(ZcbsServer.FTP_PASSWORD))

    @When("the administrator tests the ftp connection")
    fun ftpTest() { admin.post("/api/settings/ftp-test") }

    @When("the administrator changes the folder for leftovers to {string}")
    fun changesLeftovers(folder: String) {
        val settings = admin.read("/api/settings").obj + ("leftoversFolder" to folder)
        assertEquals(200, admin.put("/api/settings", settings).status, admin.last.toString())
    }

    @When("the administrator stops the session of {word}")
    fun stopsSession(name: String) {
        assertEquals(204, admin.delete("/api/sessions/flows/archief/${World.encoded(World.actor(name).account)}").status, admin.last.toString())
    }

    @Then("the administrator sees {word} among the sessions")
    fun seesSession(name: String) = assertTrue(flowUsers().contains(World.actor(name).account), flowUsers().toString())

    @Then("the administrator does not see {word} among the sessions any more")
    fun seesNoSession(name: String) = assertFalse(flowUsers().contains(World.actor(name).account), flowUsers().toString())

    @Suppress("UNCHECKED_CAST")
    private fun aborted(): List<Map<String, Any?>> {
        adminLoggedIn()
        return admin.read("/api/sessions")["aborted"] as List<Map<String, Any?>>
    }

    @Then("the administrator sees that {word} stopped after images with record {word}")
    fun seesAborted(name: String, number: String) {
        val row = aborted().firstOrNull { it["user"] == World.actor(name).account } ?: error("Geen afgebroken doorloop van $name: ${aborted()}")
        assertEquals(number, row["numbers"], row.toString())
        assertEquals("gebruiker", row["by"], row.toString())
    }

    @Then("the administrator sees no flow of {word} that stopped after images")
    fun seesNoAborted(name: String) = assertTrue(aborted().none { it["user"] == World.actor(name).account }, aborted().toString())

    @Suppress("UNCHECKED_CAST")
    private fun flowUsers() = (admin.read("/api/sessions")["flows"] as List<Map<String, Any?>>).map { it["user"] }

    @When("the administrator deletes all program logs")
    fun deletesLogs() { assertEquals(200, admin.delete("/api/program-logs").status, admin.last.toString()) }

    @Then("there are no program logs left")
    fun noLogs() = assertEquals(emptyList(), admin.read("/api/program-logs").list)

    @When("the administrator checks for a new version")
    fun checksVersion() { admin.post("/api/version/check") }

    @Then("the settings show {string} as the folder for leftovers")
    fun leftoversShown(folder: String) = assertEquals(folder, admin.read("/api/settings")["leftoversFolder"])

    @Then("the workflow log hears that the folder for leftovers changed to {string}")
    fun reportedChange(folder: String) = Await.until("melding van de gewijzigde instellingen") {
        TestEnvironment.outside.findAll(WireMock.postRequestedFor(WireMock.urlPathEqualTo("/api/workflow-log/settings-changes"))).any { it.bodyAsString.contains(folder) }
    }

    /** Zet één verzoek klaar zoals hkh-admin dat doet; de app haalt het bij zijn volgende ronde op (daarna is er weer niets). */
    private fun adminAsks(id: String, kind: String, paths: List<String>) {
        val body = """[{"id":"$id","kind":"$kind","recursive":false,"paths":[${paths.joinToString(",") { "\"" + it.replace("\\", "\\\\") + "\"" }}]}]"""
        TestEnvironment.outside.stubFor(
            WireMock.get(WireMock.urlPathEqualTo("/api/workflow-log/file-requests")).inScenario(id).whenScenarioStateIs(com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED)
                .willReturn(WireMock.okJson(body)).willSetStateTo("opgehaald"),
        )
        TestEnvironment.outside.stubFor(WireMock.get(WireMock.urlPathEqualTo("/api/workflow-log/file-requests")).inScenario(id).whenScenarioStateIs("opgehaald").willReturn(WireMock.okJson("[]")))
    }

    private fun results(id: String) = TestEnvironment.outside.findAll(WireMock.postRequestedFor(WireMock.urlPathEqualTo("/api/workflow-log/file-requests/$id/result"))).map { it.bodyAsString }

    @When("hkh-admin asks for the contents of the folder with the scans of Jelly")
    fun asksListing() = adminAsks(LIST_ID, "LIST", listOf(TestEnvironment.scans.resolve("Jelly").toString()))

    @Then("hkh-admin receives a list with {string}")
    fun receivesListing(name: String) = Await.until("de maplijst voor hkh-admin", seconds = 30) { results(LIST_ID).any { it.contains(name) && it.contains("\"entries\"") } }

    @When("hkh-admin asks for the file {string} of Jelly and for the settings file")
    fun asksFiles(name: String) {
        TestEnvironment.outside.stubFor(WireMock.put(WireMock.urlPathEqualTo("/api/workflow-log/file-requests/$FILES_ID/files")).willReturn(WireMock.okJson("""{"received":1}""")))
        adminAsks(FILES_ID, "FILES", listOf(TestEnvironment.scans.resolve("Jelly").resolve(name).toString(), TestEnvironment.settingsFile.toString()))
    }

    @Then("hkh-admin receives the contents of {string}")
    fun receivesFile(name: String) {
        val expected = java.nio.file.Files.readAllBytes(TestEnvironment.scans.resolve("Jelly").resolve(name))
        Await.until("het bestand voor hkh-admin", seconds = 30) {
            TestEnvironment.outside.findAll(WireMock.putRequestedFor(WireMock.urlPathEqualTo("/api/workflow-log/file-requests/$FILES_ID/files")))
                .any { it.queryParameter("path").firstValue().endsWith(name) && it.body.contentEquals(expected) }
        }
    }

    @Then("hkh-admin hears that the settings file is refused")
    fun settingsRefused() = Await.until("de weigering voor hkh-admin", seconds = 30) {
        results(FILES_ID).any { it.contains("REFUSED") && it.contains(TestEnvironment.settingsFile.fileName.toString()) } &&
            TestEnvironment.outside.findAll(WireMock.putRequestedFor(WireMock.urlPathEqualTo("/api/workflow-log/file-requests/$FILES_ID/files"))).none { it.queryParameter("path").firstValue().contains("settings") }
    }

    /** Zet één opdracht klaar zoals hkh-admin dat doet; de app haalt hem bij zijn volgende ronde op (daarna is er weer niets). */
    private fun adminCommands(id: String, command: String, arguments: Map<String, String>) {
        val body = """[{"id":"$id","command":"$command","createdBy":"beheerder","arguments":{${arguments.entries.joinToString(",") { "\"${it.key}\":\"${it.value}\"" }}}}]"""
        val path = WireMock.urlPathEqualTo("/api/workflow-log/commands")
        TestEnvironment.outside.stubFor(
            WireMock.get(path).inScenario(id).whenScenarioStateIs(com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED).willReturn(WireMock.okJson(body)).willSetStateTo("opgehaald"),
        )
        TestEnvironment.outside.stubFor(WireMock.get(path).inScenario(id).whenScenarioStateIs("opgehaald").willReturn(WireMock.okJson("[]")))
        TestEnvironment.outside.stubFor(WireMock.post(WireMock.urlPathEqualTo("/api/workflow-log/commands/$id/result")).willReturn(WireMock.noContent()))
    }

    private fun commandResults(id: String) = TestEnvironment.outside.findAll(WireMock.postRequestedFor(WireMock.urlPathEqualTo("/api/workflow-log/commands/$id/result"))).map { it.bodyAsString }

    @When("hkh-admin tells the app to finish the flow of {word}")
    fun finishFlow(name: String) = adminCommands(java.util.UUID.randomUUID().toString().also { commandId = it }, "FINISH_FLOW", mapOf("user" to World.actor(name).account, "collection" to "archief"))

    @When("hkh-admin gives the app the unknown command {string}")
    fun unknownCommand(command: String) = adminCommands(java.util.UUID.randomUUID().toString().also { commandId = it }, command, emptyMap())

    @Then("hkh-admin hears that it is done: {string}")
    fun commandDone(text: String) = Await.until("de afloop van de opdracht", seconds = 60) { commandResults(commandId).any { it.contains("\"ok\":true") && it.contains(text) } }

    @Then("hkh-admin hears that it is not done: {string}")
    fun commandRefused(text: String) = Await.until("de weigering van de opdracht", seconds = 60) { commandResults(commandId).any { it.contains("\"ok\":false") && it.contains(text) } }

    private var commandId = ""

    @After("@wijzigt-instellingen")
    fun restoreSettings() {
        adminLoggedIn()
        changesLeftovers("")
    }

    private companion object {
        const val LIST_ID = "0a000000-0000-4000-8000-000000000001"
        const val FILES_ID = "0a000000-0000-4000-8000-000000000002"
    }
}
