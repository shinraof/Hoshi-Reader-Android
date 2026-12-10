package moe.antimony.hoshi.features.gsm

import moe.antimony.hoshi.R
import moe.antimony.hoshi.network.isPrivateHttpHost
import moe.antimony.hoshi.ui.UiText
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal sealed class GsmUrlException(
    val uiText: UiText,
    message: String,
) : IllegalArgumentException(message) {
    class Empty : GsmUrlException(
        uiText = UiText.Resource(R.string.gsm_url_error_empty),
        message = "Enter a valid GSM URL.",
    )

    class Invalid : GsmUrlException(
        uiText = UiText.Resource(R.string.gsm_url_error_invalid),
        message = "Enter a valid http:// or https:// GSM URL.",
    )

    class PublicHttp : GsmUrlException(
        uiText = UiText.Resource(R.string.gsm_url_error_public_http),
        message = "Public GSM HTTP URLs are blocked. Use HTTPS for internet hosts or a LAN/Tailscale address.",
    )

    class UnsupportedCredentialsOrQuery : GsmUrlException(
        uiText = UiText.Resource(R.string.gsm_url_error_credentials_or_query),
        message = "GSM URL cannot contain credentials, query parameters, or fragments.",
    )
}

internal sealed interface GsmUrlValidationResult {
    data class Valid(val baseUrl: String) : GsmUrlValidationResult
    data class Invalid(val error: GsmUrlException) : GsmUrlValidationResult
}

internal object GsmUrlValidator {
    fun validate(rawUrl: String): GsmUrlValidationResult {
        val trimmed = rawUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) {
            return GsmUrlValidationResult.Invalid(GsmUrlException.Empty())
        }
        val parsed = trimmed.toHttpUrlOrNull()
            ?: return GsmUrlValidationResult.Invalid(GsmUrlException.Invalid())
        if (parsed.username.isNotEmpty() ||
            parsed.password.isNotEmpty() ||
            parsed.query != null ||
            parsed.fragment != null
        ) {
            return GsmUrlValidationResult.Invalid(GsmUrlException.UnsupportedCredentialsOrQuery())
        }
        if (parsed.scheme == "http" && !parsed.host.lowercase().isPrivateHttpHost()) {
            return GsmUrlValidationResult.Invalid(GsmUrlException.PublicHttp())
        }
        return GsmUrlValidationResult.Valid(trimmed)
    }

    fun requireValidBaseUrl(rawUrl: String): String = when (val result = validate(rawUrl)) {
        is GsmUrlValidationResult.Valid -> result.baseUrl
        is GsmUrlValidationResult.Invalid -> throw result.error
    }
}
