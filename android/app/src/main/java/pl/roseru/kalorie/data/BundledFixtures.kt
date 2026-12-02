package pl.roseru.kalorie.data

import android.content.Context
import pl.roseru.kalorie.core.catalog.CatalogSchema

internal const val validationFixturesEnabled = false

internal suspend fun prepareBundledFixtures(
    db: CalorieDatabase,
    context: Context,
    owner: String,
    schema: CatalogSchema,
    onPhase: (DiaryInitializationPhase) -> Unit
) {
    if (owner == DiaryRepository.GUEST) db.dao().removeInitialGuestGoal(owner)
}
