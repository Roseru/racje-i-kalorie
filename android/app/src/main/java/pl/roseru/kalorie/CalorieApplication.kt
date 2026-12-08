package pl.roseru.kalorie

import android.app.Application
import androidx.room.Room
import pl.roseru.kalorie.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import pl.roseru.kalorie.sync.*
import pl.roseru.kalorie.session.*
import pl.roseru.kalorie.core.sync.*
import pl.roseru.kalorie.core.network.DeviceNetworkPolicy
import pl.roseru.kalorie.core.network.PolicyConnectionFactory
import pl.roseru.kalorie.core.network.RetrofitRestExchange
import pl.roseru.kalorie.catalogupdate.CatalogUpdateFactory

class CalorieApplication : Application(), SyncWorkRuntimeOwner {
    val database by lazy { Room.databaseBuilder(this, CalorieDatabase::class.java, "calorie-diary.db").addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, pl.roseru.kalorie.photo.MIGRATION_8_9, pl.roseru.kalorie.photo.MIGRATION_9_10, pl.roseru.kalorie.data.MIGRATION_10_11, pl.roseru.kalorie.data.MIGRATION_11_12, pl.roseru.kalorie.photo.MIGRATION_12_13, pl.roseru.kalorie.data.MIGRATION_13_14, pl.roseru.kalorie.data.MIGRATION_14_15, pl.roseru.kalorie.data.MIGRATION_15_16, pl.roseru.kalorie.data.MIGRATION_16_17, pl.roseru.kalorie.data.MIGRATION_17_18, pl.roseru.kalorie.data.MIGRATION_18_19, pl.roseru.kalorie.data.MIGRATION_19_20, pl.roseru.kalorie.data.MIGRATION_20_21, pl.roseru.kalorie.data.MIGRATION_21_22, pl.roseru.kalorie.data.MIGRATION_22_23, pl.roseru.kalorie.data.MIGRATION_23_24, pl.roseru.kalorie.energy.MIGRATION_24_25, pl.roseru.kalorie.data.MIGRATION_25_26, pl.roseru.kalorie.data.MIGRATION_26_27, pl.roseru.kalorie.photo.MIGRATION_27_28).addCallback(DATABASE_GUARDS).build() }
    // Legacy guest setup API. UI repositories always use the active, captured lease.
    val repository get() = DiaryRepository(database, this)
    val preferences by lazy { Preferences(this) }
    val syncSchema by lazy { CanonicalMealRows.schema(this) }
    val energySchema by lazy {pl.roseru.kalorie.energy.EnergySchema(assets.open("energy/energy.schema.json").use {it.readBytes()})}
    val reconciliationStore by lazy { ReconciliationStore(database,syncSchema,energySchema) }
    val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    // Variant-specific: regular builds are always open; validation can fence a private E4 trial.
    val syncRuntimeAdmission by lazy { SyncRuntimeAdmissionFactory.create(this, sessionScope) }
    // Device-wide instances outlive owner-specific screens and are shared by every network consumer.
    val networkPolicy by lazy {DeviceNetworkPolicy(this,sessionScope)}
    val networkConnections by lazy {PolicyConnectionFactory(sessionScope,networkPolicy)}
    private val restExchange by lazy { RetrofitRestExchange(networkPolicy) }
    val catalogUpdates by lazy {CatalogUpdateFactory.repository(this,database,networkPolicy,restExchange)}
    internal val community by lazy {pl.roseru.kalorie.community.CommunityRepository(this,CommunityStore(database),sessions,networkPolicy,
        getString(R.string.api_base_url).takeIf {it.isNotEmpty()}?.let {base ->
            try {pl.roseru.kalorie.community.HttpsCommunityGateway(base,restExchange)}catch(_:Exception){null}
        })}
    val energyProtocol by lazy {pl.roseru.kalorie.energy.EnergyProtocol(energySchema)}
    internal val energy by lazy {pl.roseru.kalorie.energy.EnergyRepository(pl.roseru.kalorie.energy.EnergyStore(database),energyProtocol,
        pl.roseru.kalorie.energy.ControllerEnergySessionAccess(sessions),networkPolicy,
        getString(R.string.api_base_url).takeIf {it.isNotEmpty()}?.let {base->
            try {pl.roseru.kalorie.energy.HttpsEnergyGateway(base,restExchange)}catch(_:Exception){null}
        })}
    val syncCoordinator by lazy { SyncCoordinator(database,syncSchema,sessions,
        networkGate=networkPolicy,savedEvidence=sessions) }
    override val syncWorkRuntime by lazy {SyncWorkRuntime(database,syncCoordinator,
        SyncWorkScheduler(androidx.work.WorkManager.getInstance(this)),admission=syncRuntimeAdmission)}
    val sessions by lazy { SessionController(database, SessionVault(this),
        AppAuthGateway(this,PolicyAppAuthConnectionBuilder(networkConnections),networkPolicy),getString(R.string.oidc_issuer),packageName,
        bootstrapGateway = getString(R.string.api_base_url).takeIf { it.isNotEmpty() }?.let {
            // Invalid public configuration disables API access; it never blocks the offline diary.
            try { HttpsBootstrapGateway(it,transport=restExchange) } catch (_: Exception) { null }
        }, profileGateway = getString(R.string.api_base_url).takeIf { it.isNotEmpty() }?.let {
            try { HttpsProfileGateway(it,transport=restExchange) } catch (_: Exception) { null }
        }, snapshotGateway = getString(R.string.api_base_url).takeIf { it.isNotEmpty() }?.let {
            try { HttpsSnapshotGateway(it,transport=restExchange) } catch (_: Exception) { null }
        }, motivationGateway = getString(R.string.api_base_url).takeIf { it.isNotEmpty() }?.let {
            try { HttpsMotivationGateway(it,transport=restExchange) } catch (_: Exception) { null }
        }, rankingConsentGateway = getString(R.string.api_base_url).takeIf { it.isNotEmpty() }?.let {
            try { HttpsRankingConsentGateway(it,transport=restExchange) } catch (_: Exception) { null }
        }, rankingGateway = getString(R.string.api_base_url).takeIf { it.isNotEmpty() }?.let {
            try { HttpsRankingGateway(it,transport=restExchange) } catch (_: Exception) { null }
        }, nemesisGateway = getString(R.string.api_base_url).takeIf { it.isNotEmpty() }?.let {
            try { HttpsNemesisGateway(it,transport=restExchange) } catch (_: Exception) { null }
        }, nemesisWriteGateway = getString(R.string.api_base_url).takeIf { it.isNotEmpty() }?.let {
            try { HttpsNemesisWriteGateway(it,transport=restExchange) } catch (_: Exception) { null }
        }, photoCapabilitiesGateway = getString(R.string.api_base_url).takeIf { it.isNotEmpty() }?.let {
            try { HttpsPhotoCapabilitiesGateway(it,transport=restExchange) } catch (_: Exception) { null }
        }, photoAnalysisGateway = getString(R.string.api_base_url).takeIf { it.isNotEmpty() }?.let {
            try { HttpsPhotoAnalysisGateway(it,transport=restExchange) } catch (_: Exception) { null }
        }, mealPushGateway = getString(R.string.api_base_url).takeIf { it.isNotEmpty() }?.let {
            try { HttpsMealPushGateway(it,transport=restExchange) } catch (_: Exception) { null }
        }, mealPushStore = MealPushStore(database,CanonicalMealRows.schema(this)),
        mealPushProtocol = PushProtocol(CanonicalMealRows.schema(this)),
        conflictStore = SyncConflictStore(database,CanonicalMealRows.schema(this)),
        reconciliationStore = reconciliationStore,
        diaryStore = ServerDiaryStore(database,CanonicalMealRows.schema(this),energySchema),
        photoAnalysisStores = { lease -> pl.roseru.kalorie.photo.PhotoAnalysisStore(this,database,lease) }, snapshotProtocol = SnapshotProtocol(SyncWireSchema(SyncWireSchema.FILES.associateWith { file ->
            assets.open("sync/$file").use { it.readBytes() }
        }),energySchema)) }
    override fun onCreate() {
        super.onCreate()
        // Finish process attachment before lazy Room initialization; Main.immediate
        // would perform it inline inside Application.onCreate on a cold process.
        sessionScope.launch(Dispatchers.Main) {
            val runtime = syncWorkRuntime
            sessions.start()
            launch { sessions.observeMotivationContext() }
            runtime.observe(sessionScope,sessions.view.map {view->SyncSessionSignal(view.binding?.lease,view.hasSession,view.mealPushConfigured)})
        }
    }
}
