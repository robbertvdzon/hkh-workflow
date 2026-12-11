package nl.vdzon.hkhworkflow.adminlog

/** Hoe een opdracht van hkh-admin is afgelopen; [message] is voor de beheerder daar. */
data class RemoteCommandResult(val ok: Boolean, val message: String)

/**
 * Een opdracht die de beheerder van hkh-admin op afstand kan geven. De app voert alleen opdrachten uit waar een module zo'n bean voor aanbiedt:
 * een vaste lijst, geen vrije commando's. Wat een opdracht mag, bepaalt de module zelf; hij doet hetzelfde als de knop in de app.
 */
interface RemoteCommandHandler {
    /** De naam waaronder hkh-admin de opdracht geeft, in hoofdletters (bijvoorbeeld `UPDATE`). */
    val command: String

    fun execute(arguments: Map<String, String>): RemoteCommandResult
}
