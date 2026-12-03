package dev.noema.agent

import kotlinx.coroutines.CancellationException

internal enum class RunDiagnostic(val reason: RunFailure, code: String) {
    RequestEncoding(RunFailure.Protocol, "REQUEST-ENCODE"),
    SourceValidation(RunFailure.Verification, "SOURCE-CHECK"),
    CredentialRead(RunFailure.Provider, "CREDENTIAL-READ"),
    StreamDecode(RunFailure.Protocol, "STREAM-DECODE"),
    StreamNetwork(RunFailure.Provider, "STREAM-NETWORK"),
    LedgerRead(RunFailure.Verification, "LEDGER-READ"),
    LedgerWrite(RunFailure.Verification, "LEDGER-WRITE"),
    ToolPrepare(RunFailure.Tool, "TOOL-PREPARE"),
    ToolAuthorization(RunFailure.Tool, "TOOL-AUTH"),
    ToolResult(RunFailure.Verification, "TOOL-RESULT"),
    Delivery(RunFailure.Verification, "DELIVERY-CHECK"),
    State(RunFailure.Verification, "RUN-STATE"),
    ;

    val message = "[$code]"
    fun failed() = AgentTurnState.Failed(reason, message)
}

internal class RunBoundaryFailure(val diagnostic: RunDiagnostic) : RuntimeException(diagnostic.message)
internal class SupersededWriter : RuntimeException()

/** Only fixed local diagnostics leave a boundary. Raw exception details may contain private input. */
internal inline fun <T> atRunBoundary(diagnostic: RunDiagnostic, block: () -> T): T = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (stale: SupersededWriter) {
    throw stale
} catch (failure: RunBoundaryFailure) {
    throw failure
} catch (_: Exception) {
    throw RunBoundaryFailure(diagnostic)
}
