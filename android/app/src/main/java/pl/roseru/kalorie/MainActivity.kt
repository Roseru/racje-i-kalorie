package pl.roseru.kalorie

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.*
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import pl.roseru.kalorie.community.CommunityViewModel
import pl.roseru.kalorie.data.AccountSyncOverviewStore
import pl.roseru.kalorie.data.DiaryRepository
import pl.roseru.kalorie.data.OwnerLease
import pl.roseru.kalorie.data.SnapshotMaintenanceStore
import pl.roseru.kalorie.energy.EnergyStore
import pl.roseru.kalorie.energy.EnergyViewModel
import pl.roseru.kalorie.importing.ImportViewModel
import pl.roseru.kalorie.photo.MealPhotoStore
import pl.roseru.kalorie.photo.MealPhotoViewModel
import pl.roseru.kalorie.sync.AccountSyncOverviewViewModel
import pl.roseru.kalorie.sync.SnapshotMaintenanceViewModel
import pl.roseru.kalorie.sync.userStatus
import pl.roseru.kalorie.session.SessionActions
import pl.roseru.kalorie.session.PhotoDraftActions
import pl.roseru.kalorie.data.ThemeMode
import pl.roseru.kalorie.ui.CalorieApp
import pl.roseru.kalorie.ui.CalorieTheme
import pl.roseru.kalorie.ui.rememberDeviceNetworkModels

class MainActivity : ComponentActivity() {
    private val ownerModels: OwnerViewModels by viewModels()
    private val login = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val app = application as CalorieApplication
        // Queue behind Application's startup so a restored PKCE callback sees
        // the saved session record; the controller serializes them with its mutex.
        app.sessionScope.launch(Dispatchers.Main) { app.sessions.completeLogin(result.data) }
    }
    private fun consentChange(app:CalorieApplication,lease: OwnerLease,block:suspend ()->Unit) {
        app.sessionScope.launch {
            val change=try {app.energy.beginConsentChange(lease)}
            catch(error:kotlinx.coroutines.CancellationException){throw error}
            catch(_:Exception) {
                android.widget.Toast.makeText(this@MainActivity,"Nie udało się przygotować zmiany zgód. Spróbuj ponownie.",android.widget.Toast.LENGTH_LONG).show()
                return@launch
            }
            try {block()}
            catch(error:kotlinx.coroutines.CancellationException){throw error}
            catch(_:Exception){android.widget.Toast.makeText(this@MainActivity,"Nie udało się potwierdzić zmiany zgód. Sprawdź jej wynik.",android.widget.Toast.LENGTH_LONG).show()}
            finally {app.energy.finishConsentChange(change)}
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as CalorieApplication
        setContent {
            // Kept in the activity store, outside the diary owner/generation key.
            val deviceModels=rememberDeviceNetworkModels(this@MainActivity,app.catalogUpdates,app.networkPolicy)
            val session by app.sessions.view.collectAsStateWithLifecycle()
            val binding = session.binding
            if (binding == null) {
                ownerModels.clearOwner(this@MainActivity)
                CalorieTheme(isSystemInDarkTheme()) {
                    androidx.compose.material3.Surface {
                        androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.padding(24.dp)) {
                            androidx.compose.material3.Text(session.message ?: "Otwieram lokalny dziennik")
                            if (session.message != null) androidx.compose.material3.Button(onClick = { app.sessionScope.launch { app.sessions.start() } }) {
                                androidx.compose.material3.Text("Spróbuj ponownie")
                            }
                        }
                    }
                }
                return@setContent
            }
            val ownerKey = "${binding.lease.storageScope}:${binding.lease.generation}"
            key(ownerKey) {
                val store = ownerModels.forOwner(ownerKey, this@MainActivity)
                val lease = binding.lease
                val signedIn = binding.owner.kind == "account"
                val model = ownerViewModel(store, ownerKey) {
                    DiaryViewModel(DiaryRepository(app.database, app, lease), app.preferences, createSavedStateHandle())
                }
                SideEffect { ownerModels.traceModel(model) }
                val photoModel = ownerViewModel(store, "$ownerKey:photo") {
                    MealPhotoViewModel(app, MealPhotoStore(app, app.database, lease), createSavedStateHandle())
                }
                val communityModel = ownerViewModel(store, "$ownerKey:community") {
                    CommunityViewModel(app.community, lease)
                }
                val energyModel = ownerViewModel(store, "$ownerKey:energy") {
                    EnergyViewModel(app.energy, lease, EnergyStore(app.database).localChanges())
                }
                val importModel = if (signedIn) ownerViewModel(store, "$ownerKey:import") {
                    ImportViewModel(app.database, app.syncSchema, lease, app.sessions, createSavedStateHandle(),
                        energySchema = app.energySchema)
                } else null
                val snapshotMaintenanceModel = if (signedIn) ownerViewModel(store, "$ownerKey:snapshot-maintenance") {
                    SnapshotMaintenanceViewModel(SnapshotMaintenanceStore(app.database), lease)
                } else null
                val syncOverviewModel = if (signedIn) ownerViewModel(store, "$ownerKey:sync-overview") {
                    AccountSyncOverviewViewModel(lease, AccountSyncOverviewStore(app.database))
                } else null
                val syncFlow=remember(ownerKey) {kotlinx.coroutines.flow.combine(
                    app.database.syncWorkDao().observe(binding.lease.storageScope),app.database.syncWorkDao().contexts()) {work,current->
                        work?.takeIf {current!=null && current.lease()==binding.lease && it.ownerScope==binding.lease.storageScope &&
                            it.leaseGeneration==binding.lease.generation && it.wireContext==pl.roseru.kalorie.data.CanonicalMealRows.context(current.binding)}
                    }}
                val syncState by syncFlow.collectAsStateWithLifecycle(initialValue=null)
                val mode by model.theme.collectAsStateWithLifecycle()
                val dark = when (mode) { ThemeMode.SYSTEM -> isSystemInDarkTheme(); ThemeMode.LIGHT -> false; ThemeMode.DARK -> true }
                SideEffect {
                    val style = if (dark) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                        else SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                    enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
                }
                val actions = remember(app, lease) { sessionActions(app, lease) }
                CalorieTheme(dark) {
                    CalorieApp(
                        model = model,
                        session = session,
                        actions = actions,
                        photoModel = photoModel,
                        importModel = importModel,
                        syncStatus = syncState?.userStatus(),
                        deviceNetworkModels = deviceModels,
                        communityModel = communityModel,
                        energyModel = energyModel,
                        snapshotMaintenanceModel = snapshotMaintenanceModel,
                        syncOverviewModel = syncOverviewModel
                    )
                }
            }
        }
    }
    @Composable
    private inline fun <reified T : ViewModel> ownerViewModel(
        owner: ViewModelStoreOwner,
        key: String,
        noinline create: CreationExtras.() -> T
    ): T = viewModel(
        viewModelStoreOwner = owner,
        key = key,
        extras = defaultViewModelCreationExtras,
        factory = viewModelFactory { initializer(initializer = create) }
    )

    private fun sessionActions(app: CalorieApplication, lease: OwnerLease): SessionActions {
        return SessionActions(
            login = { app.sessionScope.launch {
                try {
                    val permit=app.networkPolicy.captureAllowed()
                    app.sessions.beginLogin()?.let { intent ->
                        app.networkPolicy.requireCurrent(permit)
                        login.launch(intent)
                    }
                } catch(error:CancellationException){throw error}
                catch (_: Exception) { app.sessions.cancelLogin() }
            } },
            beginNativeAuth = { registration -> app.sessionScope.launch { app.sessions.beginNativeAuth(lease, registration) } },
            submitNativeAuth = { step, values -> app.sessionScope.launch { app.sessions.submitNativeAuth(lease, step, values) } },
            cancelNativeAuth = { app.sessionScope.launch { app.sessions.cancelNativeAuth(lease) } },
            logout = { app.sessionScope.launch { app.sessions.logout() } },
            refresh = { app.sessionScope.launch { app.sessions.refresh() } },
            cancel = { app.sessionScope.launch { app.sessions.cancelLogin() } },
            bootstrap = { app.sessionScope.launch { app.sessions.bootstrap(lease) } },
            readProfile = { app.sessionScope.launch { app.sessions.readProfile() } },
            downloadSnapshot = { app.sessionScope.launch { app.sessions.downloadSnapshot(lease) } },
            applyDiaryCopy = { lease -> app.sessionScope.launch { app.sessions.applyDiaryCopy(lease) } },
            synchronizeMeals = { lease -> app.sessionScope.launch { app.syncWorkRuntime.manual(lease) } },
            loadConflicts = { lease -> app.sessionScope.launch { app.sessions.loadConflicts(lease) } },
            nextConflicts = { lease -> app.sessionScope.launch { app.sessions.moveConflicts(lease,1) } },
            previousConflicts = { lease -> app.sessionScope.launch { app.sessions.moveConflicts(lease,-1) } },
            openConflict = { lease,key -> app.sessionScope.launch { app.sessions.openConflict(lease,key) } },
            closeConflict = { lease -> app.sessionScope.launch { app.sessions.closeConflict(lease) } },
            resolveConflict = { lease,key,choice -> app.sessionScope.launch { app.sessions.resolveConflict(lease,key,choice) } },
            enterNemesisPreview = { lease -> app.sessionScope.launch { app.sessions.enterNemesisPreview(lease) } },
            restorePrivatePreview = { lease,kind,resource -> app.sessionScope.launch { app.sessions.restorePrivatePreview(lease,kind,resource) } },
            clearSavedPrivatePreview = { lease,kind -> app.sessionScope.launch { app.sessions.clearSavedPrivatePreview(lease,kind) } },
            readMotivation = { app.sessionScope.launch { app.sessions.readMotivation() } },
            readRankingConsents = { app.sessionScope.launch { app.sessions.readRankingConsents() } },
            confirmRankingConsent = { id, enabled -> consentChange(app,lease) {app.sessions.confirmRankingConsent(id, enabled)} },
            retryRankingConsent = { consentChange(app,lease) {app.sessions.retryRankingConsent()} },
            readRanking = { app.sessionScope.launch { app.sessions.readRanking() } },
            nextRankingPage = { app.sessionScope.launch { app.sessions.nextRankingPage() } },
            retryRankingPage = { app.sessionScope.launch { app.sessions.retryRankingPage() } },
            clearRanking = { app.sessionScope.launch { app.sessions.clearRankingPreview() } },
            readNemesis = { app.sessionScope.launch { app.sessions.readNemesis() } },
            readNemesisChallenge = { id -> app.sessionScope.launch { app.sessions.readNemesisChallenge(id) } },
            nextNemesisPage = { app.sessionScope.launch { app.sessions.nextNemesisPage() } },
            retryNemesis = { app.sessionScope.launch { app.sessions.retryNemesis() } },
            clearNemesis = { app.sessionScope.launch { app.sessions.clearNemesisPreview() } },
            issueNemesisCode = { app.sessionScope.launch { app.sessions.issueNemesisCode() } },
            revokeNemesisCode = { app.sessionScope.launch { app.sessions.revokeNemesisCode() } },
            createNemesis = { code,days,zone,weight,deficit,ack -> app.sessionScope.launch { app.sessions.createNemesis(code,days,zone,weight,deficit,ack) } },
            acceptNemesis = { id,ack,weight,deficit -> app.sessionScope.launch { app.sessions.acceptNemesis(id,ack,weight,deficit) } },
            cancelNemesis = { id -> app.sessionScope.launch { app.sessions.cancelNemesis(id) } },
            retryNemesisMutation = { app.sessionScope.launch { app.sessions.retryNemesisMutation() } },
            readPhotoCapabilities = { app.sessionScope.launch { app.sessions.readPhotoCapabilities() } },
            uploadPhoto = { id,consent,accepted -> app.sessionScope.launch { app.sessions.uploadPhoto(lease,id,consent,accepted) } },
            retryPhotoUpload = { app.sessionScope.launch { app.sessions.retryPhotoUpload(lease) } },
            discardUnsentPhotoUpload = { app.sessionScope.launch { app.sessions.discardUnsentPhotoUpload(lease) } },
            readPhotoAnalysis = { app.sessionScope.launch { app.sessions.readPhotoAnalysis(lease) } },
            restorePhotoAnalysis = { app.sessionScope.launch { app.sessions.loadPhotoAnalysis(lease) } },
            stopPhotoAnalysis = { app.sessionScope.launch { app.sessions.stopPhotoAnalysis(lease) } },
            clearPhotoAnalysis = { app.sessionScope.launch { app.sessions.stopPhotoAnalysis(lease,clearPreview=true) } },
            cancelPhotoAnalysis = { id,revision -> app.sessionScope.launch { app.sessions.cancelPhotoAnalysis(lease,id,revision) } },
            retryPhotoCancellation = { id -> app.sessionScope.launch { app.sessions.retryPhotoCancellation(lease,id) } },
            releaseCancelledPhoto = { id -> app.sessionScope.launch { app.sessions.releaseCancelledPhoto(lease,id) } },
            archivePhotoAnalysis = { id -> app.sessionScope.launch { app.sessions.archivePhotoAnalysis(lease,id) } },
            photoDraft = PhotoDraftActions(
                start={id,revision,date->app.sessionScope.launch {app.sessions.startPhotoMealDraft(lease,id,revision,date)}},
                replace={id,revision,item,input->app.sessionScope.launch {app.sessions.replacePhotoMealDraftItem(lease,id,revision,item,input)}},
                add={id,revision,input->app.sessionScope.launch {app.sessions.addPhotoMealDraftItem(lease,id,revision,input)}},
                remove={id,revision,item->app.sessionScope.launch {app.sessions.removePhotoMealDraftItem(lease,id,revision,item)}},
                rename={id,revision,title->app.sessionScope.launch {app.sessions.renamePhotoMealDraft(lease,id,revision,title)}},
                discard={id,revision->app.sessionScope.launch {app.sessions.discardPhotoMealDraft(lease,id,revision)}},
                confirm={id,revision,edit->app.sessionScope.launch {app.sessions.confirmPhotoMeal(lease,id,revision,edit)}},
                retryConfirmation={id->app.sessionScope.launch {app.sessions.retryPhotoConfirmation(lease,id)}},
                reopen={id,revision,edit->app.sessionScope.launch {app.sessions.reopenPhotoConfirmation(lease,id,revision,edit)}}))
    }

}

/** Retained across rotation, cleared before handing a new lease to any diary screen. */
class OwnerViewModels : ViewModel() {
    private var ownerKey: String? = null
    private var diagnosticStoreId:Long?=null
    private val store = ViewModelStore()
    private val owner = object : ViewModelStoreOwner { override val viewModelStore = store }
    private fun traceStore(context:android.content.Context?) {
        if(diagnosticStoreId==null && context!=null) {
            diagnosticStoreId=DiaryStartupDiagnostics.request(context)
            DiaryStartupDiagnostics.store(diagnosticStoreId,"CREATE","OWNER_MODELS")
        }
    }
    fun forOwner(key: String,diagnosticContext:android.content.Context?=null): ViewModelStoreOwner {
        traceStore(diagnosticContext)
        if (ownerKey != key) {
            val reason=if(ownerKey==null)"FIRST_BIND" else "OWNER_CHANGED"
            DiaryStartupDiagnostics.store(diagnosticStoreId,"CLEAR",reason)
            store.clear(); ownerKey = key
            DiaryStartupDiagnostics.store(diagnosticStoreId,"BOUND",reason)
        }
        return owner
    }
    internal fun traceModel(model:DiaryViewModel) {
        DiaryStartupDiagnostics.attached(diagnosticStoreId,model.startupDiagnosticId)
    }
    fun clearOwner(diagnosticContext:android.content.Context?=null) {
        traceStore(diagnosticContext)
        clearOwner("BINDING_ABSENT")
    }
    private fun clearOwner(reason:String) {
        DiaryStartupDiagnostics.store(diagnosticStoreId,"CLEAR",reason)
        store.clear(); ownerKey = null
    }
    override fun onCleared() = clearOwner("OWNER_MODELS_CLEARED")
}
