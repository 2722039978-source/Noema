package dev.noema.agent

import java.util.Locale
import java.util.Properties

enum class SetupMessage {
    InvalidAddress,
    InvalidKey,
    Stale,
    MissingModel,
    MissingNamedModel,
    ProbeTimeout,
    ListTimeout,
    NoModels,
    Pagination,
    CatalogLimit,
    CatalogError,
    CatalogUnsupported,
    Dns,
    Timeout,
    Route,
    Connect,
    Eof,
    Protocol,
    Interrupted,
    Io,
    Request,
    Other,
    Proxy,
    Tls,
    NoStream,
    Network,
    Authentication,
    RateLimited,
    Malformed,
    Truncated,
    Filtered,
    Provider,
    ContextLimit,
    Overload,
    Quota,
    Payment,
    TooLarge,
    UnsupportedParams,
    NotFound,
    ModelUnavailable,
    NamedUnavailable,
    DeepSeekExample,
    ServiceUnavailable,
    Internal,
}

fun interface ModelSetupLabels {
    fun text(key: SetupMessage, vararg arguments: Any): String
}

// Standalone JVM callers retain the original diagnostic language.
internal object DefaultSetupLabels : ModelSetupLabels {
    private val labels by lazy {
        Properties().apply {
            checkNotNull(DefaultSetupLabels::class.java.getResourceAsStream("/dev/noema/agent/setup.properties"))
                .bufferedReader(Charsets.UTF_8).use { load(it) }
        }
    }
    override fun text(key: SetupMessage, vararg arguments: Any): String =
        String.format(Locale.ROOT, labels.getProperty(key.name), *arguments)
}

internal val StreamFailure.setupKey: SetupMessage get() = when (this) {
    StreamFailure.ProxyAuthentication -> SetupMessage.Proxy
    StreamFailure.Tls -> SetupMessage.Tls
    StreamFailure.RequestEncoding, StreamFailure.SourceValidation -> SetupMessage.Request
    StreamFailure.Network -> SetupMessage.Network
    StreamFailure.RateLimited -> SetupMessage.RateLimited
    StreamFailure.Authentication -> SetupMessage.Authentication
    StreamFailure.Malformed -> SetupMessage.Malformed
    StreamFailure.Truncated -> SetupMessage.Truncated
    StreamFailure.Filtered -> SetupMessage.Filtered
    StreamFailure.Provider -> SetupMessage.Provider
}
