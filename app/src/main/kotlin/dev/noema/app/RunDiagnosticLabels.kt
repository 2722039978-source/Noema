package dev.noema.app

import android.content.Context

internal fun Context.localizedRunDiagnostic(message: String): String {
    if (!message.startsWith("[") || ']' !in message) return message
    val code = message.substringAfter('[').substringBefore(']')
    val label = when (code) {
        "REQUEST-ENCODE" -> R.string.run_diag_request_encode
        "SOURCE-CHECK" -> R.string.run_diag_source_check
        "CREDENTIAL-READ" -> R.string.run_diag_credential_read
        "STREAM-DECODE" -> R.string.run_diag_stream_decode
        "STREAM-NETWORK" -> R.string.run_diag_stream_network
        "LEDGER-READ" -> R.string.run_diag_ledger_read
        "LEDGER-WRITE" -> R.string.run_diag_ledger_write
        "TOOL-PREPARE" -> R.string.run_diag_tool_prepare
        "TOOL-AUTH" -> R.string.run_diag_tool_auth
        "TOOL-RESULT" -> R.string.run_diag_tool_result
        "DELIVERY-CHECK" -> R.string.run_diag_delivery_check
        "RUN-STATE" -> R.string.run_diag_run_state
        "INPUT-EMPTY" -> R.string.run_diag_input_empty
        "REQUEST-TURN" -> R.string.run_diag_request_turn
        "RECEIPT-ONLY" -> R.string.run_diag_receipt_only
        "CONTINUATION-SCOPE" -> R.string.run_diag_continuation_scope
        "TOOL-IDENTITY" -> R.string.run_diag_tool_identity
        "STEERING-SUPERSEDED" -> R.string.run_diag_steering_superseded
        "TOOL-ARGUMENTS" -> R.string.run_diag_tool_arguments
        "DISCOVERY-ID" -> R.string.run_diag_discovery_id
        "MODEL-GRANT" -> R.string.run_diag_model_grant
        "TOOL-REQUIRED" -> R.string.run_diag_tool_required
        "TOOL-GRANT" -> R.string.run_diag_tool_grant
        "TOOL-TIMEOUT" -> R.string.run_diag_tool_timeout
        "TOOL-EXEC" -> R.string.run_diag_tool_exec
        "TOOL-PERMISSION" -> R.string.run_diag_tool_permission
        "TOOL-REQUIRED-DENIED" -> R.string.run_diag_tool_required_denied
        "TOOL-RECEIPT" -> R.string.run_diag_tool_receipt
        "APPROVAL-STALE" -> R.string.run_diag_approval_stale
        "RUN-STOPPED" -> R.string.run_diag_run_stopped
        "TARGET-INVALID" -> R.string.run_diag_target_invalid
        "ACTION-STALE" -> R.string.run_diag_action_stale
        "CAPABILITY-UNAVAILABLE" -> R.string.run_diag_capability_unavailable
        "TARGET-SCOPE" -> R.string.run_diag_target_scope
        "SESSION-PRIVACY" -> R.string.run_diag_session_privacy
        "OS-PERMISSION" -> R.string.run_diag_os_permission
        "USER-REJECTED" -> R.string.run_diag_user_rejected
        "STREAM-INCOMPLETE" -> R.string.model_error_truncated
        else -> return message
    }
    if (message != "[$code]") {
        // Only exact older local diagnostics may carry a detail after the code.
        // Preserve arbitrary service/tool messages that happen to begin with the same bracketed text.
        val chinese = android.content.res.Configuration(resources.configuration).apply {
            setLocale(java.util.Locale.SIMPLIFIED_CHINESE)
        }
        val legacy = createConfigurationContext(chinese)
        if (code == "STREAM-DECODE" && message == "[$code] " + legacy.getString(R.string.model_error_malformed)) {
            return "[$code] " + getString(R.string.model_error_malformed)
        }
        if (message != "[$code] " + legacy.getString(label)) return message
    }
    return "[$code] " + getString(label)
}
