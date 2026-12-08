package pl.roseru.kalorie.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.navigation.NavController
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.compose.material.icons.automirrored.outlined.Assignment
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.*
import pl.roseru.kalorie.DiaryEvent
import pl.roseru.kalorie.DiaryViewModel
import pl.roseru.kalorie.DiaryStartupDiagnostics
import pl.roseru.kalorie.community.CandidatePreview
import pl.roseru.kalorie.community.CommunityCandidate
import pl.roseru.kalorie.catalogupdate.InstalledCatalog
import pl.roseru.kalorie.core.catalog.MreCatalogueRules
import pl.roseru.kalorie.data.validationFixturesEnabled
import pl.roseru.kalorie.session.*

private val mealEntryRoutes = setOf("food", "rations", "custom", "community")
private val fullScreenRoutes = mealEntryRoutes + setOf("photo", "maintenance", "energy")
private val networkRoutes = setOf("photo", "account", "import", "achievements", "ranking-consent", "ranking", "nemesis", "community")

private enum class AppTab(val route: String, val label: String, val icon: ImageVector) {
    DIARY("diary", "Dziennik", Icons.AutoMirrored.Outlined.Assignment),
    ANALYTICS("analytics", "Postępy", Icons.Outlined.BarChart),
    SETTINGS("settings", "Ustawienia", Icons.Outlined.Tune),
    PROFILE("profile", "Profil", Icons.Outlined.PersonOutline);

    fun isSelected(current: String?) = current == route ||
        (this == PROFILE && current in setOf("achievements", "ranking-consent", "ranking", "nemesis"))
}

private fun NavController.open(route: String) = navigate(route) { launchSingleTop = true }

private fun NavController.selectTab(tab: AppTab) = navigate(tab.route) {
    popUpTo(graph.findStartDestination().id) { saveState = true }
    launchSingleTop = true
    restoreState = true
}

internal fun InstalledCatalog.isVisibleInApp(): Boolean = validationFixturesEnabled || when (this) {
    is InstalledCatalog.Ready -> manifest.kind != "demo" || manifest.packageId == MreCatalogueRules.PACKAGE_ID
    is InstalledCatalog.Unreadable -> packageId != pl.roseru.kalorie.core.catalog.CatalogPackageReader.DEMO_ID
}

@Composable fun CalorieApp(model: DiaryViewModel, session: SessionView, actions: SessionActions, photoModel: pl.roseru.kalorie.photo.MealPhotoViewModel, importModel:pl.roseru.kalorie.importing.ImportViewModel?=null,syncStatus:String?=null,
    deviceNetworkModels:DeviceNetworkModels?=null,communityModel:pl.roseru.kalorie.community.CommunityViewModel?=null,
    energyModel:pl.roseru.kalorie.energy.EnergyViewModel?=null,snapshotMaintenanceModel:pl.roseru.kalorie.sync.SnapshotMaintenanceViewModel?=null,
    syncOverviewModel:pl.roseru.kalorie.sync.AccountSyncOverviewViewModel?=null) {
    val ready by model.ready.collectAsStateWithLifecycle()
    val error by model.startupError.collectAsStateWithLifecycle()
    val renderedReady=ready
    val renderedError=if(renderedReady)false else error!=null
    SideEffect {DiaryStartupDiagnostics.rendered(model.startupDiagnosticId,renderedReady,renderedError)}
    val nav = rememberNavController()
    val snackbar = remember { SnackbarHostState() }
    val backStack by nav.currentBackStackEntryAsState()
    val route = backStack?.destination?.route
    val networkState=deviceNetworkModels?.policy?.state?.collectAsStateWithLifecycle()?.value?.access
    val catalogState=deviceNetworkModels?.catalog?.state?.collectAsStateWithLifecycle()?.value
    val catalogSummary=catalogState?.let { state->
        val visible = state.installed.filter(InstalledCatalog::isVisibleInApp)
        val saved = visible.filterIsInstance<InstalledCatalog.Ready>()
        when {
            state.localReadFailed || visible.any { it is InstalledCatalog.Unreadable }->"Opis zapisanej bazy jest niedostępny"
            !state.localReadComplete->"Odczytuję wersję zapisanej bazy…"
            saved.isEmpty()->"Nie pobrano jeszcze katalogu"
            else->"Baza: "+saved.joinToString(" · "){
                (if(it.manifest.packageId==MreCatalogueRules.PACKAGE_ID)"MRE 2026" else if(it.manifest.kind=="official")"oficjalna" else "DEMO")+" v${it.manifest.release}"}
        }
    }
    LaunchedEffect(model) {
        model.events.collect { event -> when (event) {
            DiaryEvent.MealSaved -> if (nav.currentDestination?.route in mealEntryRoutes) nav.popBackStack("diary", false)
            is DiaryEvent.Message -> snackbar.showSnackbar(event.text)
        } }
    }
    if (!ready) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                if (error == null) { CircularProgressIndicator(); Text("Otwieram lokalny dziennik", Modifier.padding(top = 20.dp)) }
                else { Text(error!!); Button(onClick = model::initialize, modifier = Modifier.padding(top = 20.dp)) { Text("Spróbuj ponownie") } }
            }
        }
        return
    }
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            if(networkState!=null && route in networkRoutes)
                NetworkModeNotice(networkState,onSettings={nav.open("settings")})
        },
        bottomBar = {
            if (route !in fullScreenRoutes) {
                NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                    AppTab.entries.forEach { tab ->
                        NavigationBarItem(
                            selected = tab.isSelected(route),
                            onClick = { nav.selectTab(tab) },
                            icon = { Icon(tab.icon, contentDescription = null) },
                            label = { Text(tab.label) },
                            modifier = Modifier.testTag("open-${tab.route}")
                        )
                    }
                }
            }
        }
    ) { padding ->
        NavHost(nav, startDestination = "diary", modifier = Modifier.padding(padding).consumeWindowInsets(padding)) {
            composable("diary") { DiaryScreen(model, onAdd = { nav.navigate("food") }, onSettings = { nav.open("settings") },
                networkState=networkState,catalogSummary=catalogSummary,lastServerCopy=session.snapshot?.completedTime,refusedChanges=session.mealPush?.refused) }
            composable("food") { FoodScreen(model, onBack = { nav.popBackStack() }, onRations = { nav.navigate("rations") }, onCustom = { nav.navigate("custom") }, onPhoto = { nav.navigate("photo") },
                onCommunity=communityModel?.let {{nav.navigate("community")}}) }
            composable("community") {
                communityModel?.let {CommunityScreen(it,model,session,networkState,onBack={nav.popBackStack()},
                    onAccount={nav.navigate("account")},onCustom={nav.navigate("custom")})}
            }
            composable("rations") { RationScreen(model, onBack = { nav.popBackStack() }) }
            composable("photo") {
                val day by model.day.collectAsStateWithLifecycle()
                val lease = session.binding?.lease
                val lookup: (suspend (CommunityCandidate) -> CandidatePreview)? =
                    if (communityModel == null || lease == null) null
                    else { candidate -> communityModel.previewPhotoCandidate(lease, candidate) }
                MealPhotoScreen(photoModel, day.date, onBack = { nav.popBackStack() }, onManual = { nav.navigate("custom") },
                    session = session, onReadCapabilities = actions.readPhotoCapabilities,
                    onUpload = actions.uploadPhoto,onRetryUpload = actions.retryPhotoUpload,
                    onDiscardUpload = actions.discardUnsentPhotoUpload,onReadAnalysis=actions.readPhotoAnalysis,
                    onRestoreAnalysis=actions.restorePhotoAnalysis,onStopAnalysis=actions.stopPhotoAnalysis,onClearAnalysis=actions.clearPhotoAnalysis,
                    onCancelAnalysis=actions.cancelPhotoAnalysis,onRetryCancellation=actions.retryPhotoCancellation,
                    onReleaseCancelled=actions.releaseCancelledPhoto,draftActions=actions.photoDraft,lookupCandidate=lookup,
                    onArchiveAnalysis=actions.archivePhotoAnalysis)
            }
            composable("custom") { CustomFoodScreen(model, onBack = { nav.popBackStack() }) }
            composable("settings") { SettingsScreen(model,deviceNetworkModels?.catalog,deviceNetworkModels?.policy,
                onCalculator={nav.open("maintenance")},onEnergy=energyModel?.let {{nav.open("energy")}},
                snapshotMaintenanceModel=snapshotMaintenanceModel,onAccount={nav.open("account")}) }
            composable("maintenance") {MaintenanceScreen(model,onBack={nav.popBackStack()})}
            composable("energy") {energyModel?.let {EnergyScreen(it,model,session,networkState,onBack={nav.popBackStack()},onAccount={nav.open("account")},
                onConsents={nav.open("ranking-consent")})}}
            composable("profile") { ProfileScreen(model, onAccount = { nav.open("account") },
                onAchievements = { nav.open("achievements") },
                onNemesis = { nav.open("nemesis") }) }
            composable("achievements") { AchievementsScreen(model, session, actions,
                onAccount = { nav.open("account") }, onBack = { nav.popBackStack() },
                onRanking = { nav.open("ranking-consent") }) }
            composable("ranking-consent") { RankingConsentScreen(session, actions, onBack = { nav.popBackStack() },
                onAccount = { nav.open("account") }, onRanking = { nav.open("ranking") }) }
            composable("ranking") { RankingScreen(session, actions, onBack = { nav.popBackStack() },
                onAccount = { nav.open("account") }, onConsent = { nav.open("ranking-consent") }) }
            composable("account") { SessionScreen(session, actions, back = { nav.popBackStack() },
                onImport=importModel?.let { {nav.open("import")} },syncStatus=syncStatus,
                onSyncOverview=syncOverviewModel?.let {{nav.open("sync-overview")}},
                backLabel = when (nav.previousBackStackEntry?.destination?.route) {
                    "achievements" -> "Wróć do osiągnięć"; "ranking-consent" -> "Wróć do zgód rankingu"; "ranking" -> "Wróć do rankingu"; "nemesis" -> "Wróć do Nemesis"; "settings" -> "Wróć do ustawień"; else -> "Wróć do profilu"
                }) }
            composable("sync-overview") {
                syncOverviewModel?.let {AccountSyncOverviewScreen(it,session,actions,networkState,snapshotMaintenanceModel,
                    onBack={nav.popBackStack()},onAccount={nav.open("account")},
                    onSettings={nav.open("settings")},
                    onImport=importModel?.let {{nav.open("import")}})}
            }
            composable("import") {
                if(importModel!=null) {
                    LaunchedEffect(importModel,syncStatus) {importModel.refresh()}
                    ImportScreen(importModel,back={nav.popBackStack()},sendOrdinary={session.binding?.lease?.let(actions.synchronizeMeals)},ordinaryConfigured=session.mealPushConfigured,syncStatus=syncStatus)
                } else TextButton(onClick={nav.popBackStack()}) {Text("Wróć do konta")}
            }
            composable("nemesis") { NemesisScreen(session, actions, onBack = { nav.popBackStack() },
                onAccount = { nav.open("account") }) }
            composable("analytics") { AnalyticsScreen(model, onDay = { date ->
                model.selectDate(date)
                nav.navigate("diary") { popUpTo("diary"); launchSingleTop = true }
            }, networkState = networkState) }
        }
    }
}
