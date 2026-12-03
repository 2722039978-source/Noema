package dev.noema.app

import android.content.Context
import dev.noema.agent.ModelSetupLabels
import dev.noema.agent.SetupMessage

internal fun Context.modelSetupLabels() = ModelSetupLabels { key, arguments ->
    val resource = when (key) {
        SetupMessage.InvalidAddress -> R.string.setup_invalid_address
        SetupMessage.InvalidKey -> R.string.setup_invalid_key
        SetupMessage.Stale -> R.string.setup_stale
        SetupMessage.MissingModel -> R.string.setup_missing_model
        SetupMessage.MissingNamedModel -> R.string.setup_missing_named_model
        SetupMessage.ProbeTimeout -> R.string.setup_probe_timeout
        SetupMessage.ListTimeout -> R.string.setup_list_timeout
        SetupMessage.NoModels -> R.string.setup_no_models
        SetupMessage.Pagination -> R.string.setup_pagination
        SetupMessage.CatalogLimit -> R.string.setup_catalog_limit
        SetupMessage.CatalogError -> R.string.setup_catalog_error
        SetupMessage.CatalogUnsupported -> R.string.setup_catalog_unsupported
        SetupMessage.Dns -> R.string.setup_dns
        SetupMessage.Timeout -> R.string.setup_timeout
        SetupMessage.Route -> R.string.setup_route
        SetupMessage.Connect -> R.string.setup_connect
        SetupMessage.Eof -> R.string.setup_eof
        SetupMessage.Protocol -> R.string.setup_protocol
        SetupMessage.Interrupted -> R.string.setup_interrupted
        SetupMessage.Io -> R.string.setup_io
        SetupMessage.Request -> R.string.setup_request
        SetupMessage.Other -> R.string.setup_other
        SetupMessage.Proxy -> R.string.setup_proxy
        SetupMessage.Tls -> R.string.setup_tls
        SetupMessage.NoStream -> R.string.setup_no_stream
        SetupMessage.Network -> R.string.setup_network
        SetupMessage.Authentication -> R.string.setup_authentication
        SetupMessage.RateLimited -> R.string.setup_rate_limited
        SetupMessage.Malformed -> R.string.setup_malformed
        SetupMessage.Truncated -> R.string.setup_truncated
        SetupMessage.Filtered -> R.string.setup_filtered
        SetupMessage.Provider -> R.string.setup_provider
        SetupMessage.ContextLimit -> R.string.setup_context_limit
        SetupMessage.Overload -> R.string.setup_overload
        SetupMessage.Quota -> R.string.setup_quota
        SetupMessage.Payment -> R.string.setup_payment
        SetupMessage.TooLarge -> R.string.setup_too_large
        SetupMessage.UnsupportedParams -> R.string.setup_unsupported_params
        SetupMessage.NotFound -> R.string.setup_not_found
        SetupMessage.ModelUnavailable -> R.string.setup_model_unavailable
        SetupMessage.NamedUnavailable -> R.string.setup_named_unavailable
        SetupMessage.DeepSeekExample -> R.string.setup_deep_seek_example
        SetupMessage.ServiceUnavailable -> R.string.setup_service_unavailable
        SetupMessage.Internal -> R.string.setup_internal
    }
    getString(resource, *arguments)
}
