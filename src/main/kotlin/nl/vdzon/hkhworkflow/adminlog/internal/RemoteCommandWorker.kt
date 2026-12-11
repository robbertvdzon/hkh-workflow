package nl.vdzon.hkhworkflow.adminlog.internal

import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import nl.vdzon.hkhworkflow.adminlog.RemoteCommandHandler
import nl.vdzon.hkhworkflow.adminlog.RemoteCommandResult
import nl.vdzon.hkhworkflow.settings.SettingsService
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper

/**
 * Opdrachten uitvoeren die de beheerder van hkh-admin op afstand geeft (Robbert kan niet bij de server van de HKH). De app vraagt elke minuut of er
 * een opdracht klaarstaat voor deze computer. Hij voert alleen de vaste opdrachten uit waar een module een [RemoteCommandHandler] voor aanbiedt;
 * een onbekende opdracht wordt geweigerd. Elke opdracht komt met zijn afloop in het app-log. De beheerder van de app kan het uitzetten
 * (`remoteCommands`). Een fout of een onbereikbare server mag de app nooit hinderen.
 */
@Component
class RemoteCommandWorker(
    private val settingsService: SettingsService,
    private val client: AdminLogClient,
    private val mapper: ObjectMapper,
    handlers: List<RemoteCommandHandler>,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val handlers = handlers.associateBy { it.command.uppercase() }
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    @Scheduled(fixedDelayString = "\${hkh.workflow.remote-command-interval-ms:60000}", initialDelayString = "\${hkh.workflow.remote-command-initial-ms:50000}")
    fun scheduled() {
        runCatching { poll() }.onFailure { log.debug("Opdrachten van hkh-admin ophalen mislukt: {}", it.message) }
    }

    /** Haalt de openstaande opdrachten op en voert ze uit, één voor één. Geeft het aantal afgehandelde opdrachten terug. */
    internal fun poll(): Int {
        if (!settingsService.get().remoteCommands) return 0
        val response = send(HttpRequest.newBuilder(uri("?source=${enc(client.source())}&computer=${enc(client.computer)}")).GET(), 15)
        if (response.statusCode() != 200) return 0
        val commands = mapper.readTree(response.body()).takeIf { it.isArray } ?: return 0
        commands.forEach { command ->
            val id = command.path("id").asString("")
            val name = command.path("command").asString("").uppercase()
            val arguments = command.path("arguments").let { node -> node.propertyNames().associateWith { node.path(it).asString("") } }
            val by = command.path("createdBy").asString("hkh-admin")
            log.info("Opdracht van hkh-admin ({}): {} {}", by, name, arguments)
            val result = runCatching {
                handlers[name]?.execute(arguments) ?: RemoteCommandResult(false, "Deze versie van de app kent de opdracht $name niet (wel: ${handlers.keys.sorted().joinToString()}).")
            }.getOrElse { RemoteCommandResult(false, "Mislukt in de app: ${it.message ?: it.javaClass.simpleName}") }
            if (result.ok) log.info("Opdracht {} uitgevoerd: {}", name, result.message) else log.warn("Opdracht {} niet uitgevoerd: {}", name, result.message)
            val body = mapper.createObjectNode().put("source", client.source()).put("computer", client.computer).put("ok", result.ok).put("message", result.message.take(4000))
            val sent = send(HttpRequest.newBuilder(uri("/$id/result")).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(body))), 30)
            if (sent.statusCode() !in 200..299) log.warn("hkh-admin nam de afloop van opdracht {} niet aan (status {})", id, sent.statusCode())
        }
        return commands.size()
    }

    private fun send(builder: HttpRequest.Builder, seconds: Long): HttpResponse<String> = http.send(
        builder.timeout(Duration.ofSeconds(seconds)).header(AdminLogClient.KEY_HEADER, AdminLogClient.INGEST_KEY).header("User-Agent", "hkh-workflow/${client.appVersion}").build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun uri(rest: String) = URI.create("${client.baseUrl}/api/workflow-log/commands$rest")

    private fun enc(value: String) = URLEncoder.encode(value, Charsets.UTF_8)
}
