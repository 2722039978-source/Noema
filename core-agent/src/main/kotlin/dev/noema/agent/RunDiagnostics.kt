package dev.noema.agent

import kotlinx.coroutines.CancellationException

internal enum class RunDiagnostic(val reason: RunFailure, code: String, detail: String) {
    RequestEncoding(RunFailure.Protocol, "REQUEST-ENCODE", "无法构造当前模型请求，请检查所选协议和附件"),
    SourceValidation(RunFailure.Verification, "SOURCE-CHECK", "无法复核本轮数据来源或出站授权"),
    CredentialRead(RunFailure.Provider, "CREDENTIAL-READ", "无法读取当前模型的本机凭据"),
    StreamDecode(RunFailure.Protocol, "STREAM-DECODE", "无法解码模型响应流，请检查模型协议"),
    StreamNetwork(RunFailure.Provider, "STREAM-NETWORK", "读取模型响应流时连接中断"),
    LedgerRead(RunFailure.Verification, "LEDGER-READ", "无法读取本地轮次账本"),
    LedgerWrite(RunFailure.Verification, "LEDGER-WRITE", "无法确认本地轮次账本已写入，请在审计中核对"),
    ToolPrepare(RunFailure.Tool, "TOOL-PREPARE", "无法解析本轮工具的参数或目标"),
    ToolAuthorization(RunFailure.Tool, "TOOL-AUTH", "无法复核本轮工具的本机执行权限"),
    ToolResult(RunFailure.Verification, "TOOL-RESULT", "无法处理已登记的工具结果"),
    Delivery(RunFailure.Verification, "DELIVERY-CHECK", "无法核验本轮交付回执"),
    State(RunFailure.Verification, "RUN-STATE", "无法推进本轮状态"),
    ;

    val message = "[$code] $detail"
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
