package pl.roseru.kalorie.ui

import pl.roseru.kalorie.data.validationFixturesEnabled
import pl.roseru.kalorie.session.SessionView

internal fun photoProviderName(provider: String): String = when (provider) {
    "gemini" -> "Google Gemini"
    "openai" -> "OpenAI"
    "mock" -> "Scenariusz testowy serwera"
    else -> provider
}

internal fun isPhotoProviderEnabled(provider: String): Boolean =
    provider == "openai" || (validationFixturesEnabled && provider == "mock")

internal val SessionView.otherServerOperationBusy: Boolean
    get() = bootstrapBusy || profileBusy || mealPushBusy || snapshotBusy || motivationBusy ||
        rankingConsentBusy || rankingBusy || nemesisBusy || nemesisMutationBusy
