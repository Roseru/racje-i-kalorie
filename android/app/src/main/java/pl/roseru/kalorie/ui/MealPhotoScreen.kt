package pl.roseru.kalorie.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import pl.roseru.kalorie.photo.MealPhotoViewModel
import pl.roseru.kalorie.photo.PhotoAnalysisHistoryEntry
import pl.roseru.kalorie.photo.PhotoPreviewDiagnostics
import pl.roseru.kalorie.photo.PhotoPreviewDiagnostics.Phase
import java.time.LocalDate
import pl.roseru.kalorie.core.PhotoCapabilitiesState
import pl.roseru.kalorie.community.CandidatePreview
import pl.roseru.kalorie.community.CommunityCandidate
import pl.roseru.kalorie.session.PhotoUploadConsent
import pl.roseru.kalorie.session.PhotoAnalysisPreview
import kotlinx.coroutines.CancellationException
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

@Composable fun MealPhotoScreen(model: MealPhotoViewModel, date: LocalDate, onBack: () -> Unit, onManual: () -> Unit,
    session: pl.roseru.kalorie.session.SessionView = pl.roseru.kalorie.session.SessionView(), onReadCapabilities: () -> Unit = {},
    onUpload:(String,PhotoUploadConsent,Boolean)->Unit={_,_,_->},onRetryUpload:()->Unit={},onDiscardUpload:()->Unit={},
    onReadAnalysis:()->Unit={},onRestoreAnalysis:()->Unit={},onStopAnalysis:()->Unit={},onClearAnalysis:()->Unit={},
    onCancelAnalysis:(String,Long)->Unit={_,_->},onRetryCancellation:(String)->Unit={},onReleaseCancelled:(String)->Unit={},
    draftActions:pl.roseru.kalorie.session.PhotoDraftActions=pl.roseru.kalorie.session.PhotoDraftActions(),
    lookupCandidate:(suspend (CommunityCandidate)->CandidatePreview)?=null,
    onArchiveAnalysis:(String)->Unit={}) {
    val drafts by model.drafts.collectAsStateWithLifecycle()
    val history by model.analysisHistory.collectAsStateWithLifecycle()
    val historyByPhoto=remember(history) {history.groupBy {it.sourcePhotoId}}
    val busy by model.busy.collectAsStateWithLifecycle()
    val message by model.message.collectAsStateWithLifecycle()
    val selectionPending by model.selectionPending.collectAsStateWithLifecycle()
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var removal by remember { mutableStateOf<String?>(null) }
    var archiveApproval by remember(session.binding?.lease) { mutableStateOf<String?>(null) }
    var selectedHistory by remember(session.binding?.lease) { mutableStateOf<PhotoAnalysisHistoryEntry?>(null) }
    val caps=(session.photoCapabilities as? PhotoCapabilitiesState.Ready)?.read?.takeIf { isPhotoProviderEnabled(it.provider) }
    var approval by remember(model,session.binding?.lease,caps?.provider,caps?.model,caps?.noticeVersion) { mutableStateOf<String?>(null) }
    var acknowledged by remember(approval) { mutableStateOf(false) }
    val lifecycle=LocalLifecycleOwner.current
    val restoreEligible=rememberUpdatedState(session.photoUpload?.let {it.acknowledged && !it.blocked}==true)
    LaunchedEffect(model,session.binding?.lease,session.photoUpload?.operationId,session.photoUpload?.acknowledged,session.photoUpload?.blocked) {
        if(session.photoUpload?.let {it.acknowledged && !it.blocked}==true) onRestoreAnalysis()
    }
    DisposableEffect(lifecycle,model,session.binding?.lease) {
        val clearThisOwner=onClearAnalysis;val restoreThisOwner=onRestoreAnalysis
        val observer=LifecycleEventObserver { _,event ->
            if(event==Lifecycle.Event.ON_STOP){approval=null;acknowledged=false;archiveApproval=null;selectedHistory=null;clearThisOwner()}
            if(event==Lifecycle.Event.ON_START && restoreEligible.value) restoreThisOwner()
        }
        lifecycle.lifecycle.addObserver(observer)
        onDispose { lifecycle.lifecycle.removeObserver(observer);clearThisOwner() }
    }
    val canCreate=session.photoUploadConfigured && session.binding?.owner?.kind=="account" && session.hasSession &&
        session.serverLinked && !session.requiresRecovery && !session.pendingLogin && !session.busy &&
        !session.photoUploadBusy && !session.photoCapabilitiesBusy && !session.otherServerOperationBusy && !busy && session.photoUpload==null && caps?.available==true

    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia(), model::galleryResult)
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture(), model::cameraResult)
    var previewAttempt by remember(model,selected) { mutableIntStateOf(0) }
    val diagnosticContext=LocalContext.current.applicationContext
    val diagnosticRequest=remember(model,selected,previewAttempt) {PhotoPreviewDiagnostics.request(diagnosticContext)}
    fun trace(phase:Phase)=PhotoPreviewDiagnostics.record(diagnosticContext,diagnosticRequest,phase)
    DisposableEffect(diagnosticRequest) {
        trace(Phase.COMPOSITION_ENTER)
        onDispose {trace(Phase.COMPOSITION_DISPOSE)}
    }
    val preview=rememberLocalPhotoPreview(model,selected,previewAttempt,
        load={id->if(diagnosticRequest==null) model.preview(id) else model.preview(id,diagnosticRequest)},trace=::trace)
    LazyColumn(Modifier.fillMaxSize().testTag("photo-content"), contentPadding=PaddingValues(16.dp), verticalArrangement=Arrangement.spacedBy(12.dp)) {
        item {
            TextButton(onClick=onBack, modifier=Modifier.testTag("photo-back")) { Text("Wróć do wyboru posiłku") }
            Text("Zdjęcie posiłku", style=MaterialTheme.typography.headlineLarge)
            Text("Zachowaj zdjęcie, nawet bez internetu.", color=MaterialTheme.colorScheme.onSurfaceVariant)
        }
        item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    Text("Na Twoim telefonie", style=MaterialTheme.typography.titleMedium)
                    Text("Wybór lub wykonanie zdjęcia nie wysyła go do serwera. Analiza jedzenia wymaga osobnej zgody.", style=MaterialTheme.typography.bodyMedium)
                    Text("Zdjęcie przypiszemy do dnia $date. Sam obraz nie jest jeszcze wpisem posiłku.", style=MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick={model.beginGallery(date) { gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }},
                        enabled=!busy, modifier=Modifier.fillMaxWidth().testTag("photo-gallery")) {
                        Icon(Icons.Outlined.PhotoLibrary,null); Spacer(Modifier.width(8.dp)); Text("Wybierz z galerii")
                    }
                    OutlinedButton(onClick={model.beginCamera(date,camera::launch)}, enabled=!busy, modifier=Modifier.fillMaxWidth().testTag("photo-camera")) {
                        Icon(Icons.Outlined.CameraAlt,null); Spacer(Modifier.width(8.dp)); Text("Zrób zdjęcie")
                    }
                }
            }
        }
        item {
            if (busy) { LinearProgressIndicator(Modifier.fillMaxWidth()); Text("Wybór lub przygotowanie zdjęcia…") }
            if (selectionPending) TextButton(onClick=model::cancelSelection, modifier=Modifier.testTag("photo-cancel-selection")) { Text("Anuluj wybór zdjęcia") }
            message?.let { Text(it,Modifier.testTag("photo-message")) }
            TextButton(onClick=onManual, modifier=Modifier.testTag("photo-manual")) { Text("Dodaj posiłek ręcznie") }
        }
        item { PhotoCapabilitiesPanel(session, onReadCapabilities) }
        item { PhotoUploadPanel(session,onRetryUpload,onDiscardUpload,onReadAnalysis,onStopAnalysis) {archiveApproval=it} }
        item { PhotoCancellationPanel(session,onCancelAnalysis,onRetryCancellation,onReleaseCancelled) }
        if (session.photoMealDraft == null && session.photoAnalysis?.let { isPhotoProviderEnabled(it.provider) } == true) {
            item {
                PhotoAnalysisPanel(session.photoAnalysis, onManual = onManual,
                    editAction = { PhotoMealDraftPanel(session,date,draftActions,lookupCandidate) })
            }
        } else {
            item { PhotoMealDraftPanel(session,date,draftActions,lookupCandidate) }
        }
        item { Text("Zapisane zdjęcia · ${drafts.size}", style=MaterialTheme.typography.titleMedium, modifier=Modifier.testTag("photo-count")) }
        if (drafts.isEmpty()) item { Text("Nie ma jeszcze zapisanych zdjęć.", Modifier.testTag("photo-empty")) }
        items(drafts,key={it.id}) { row ->
            OutlinedCard(Modifier.fillMaxWidth().testTag("photo-draft-${row.id}")) {
                Column(Modifier.padding(12.dp), verticalArrangement=Arrangement.spacedBy(4.dp)) {
                    Text(row.localDate,style=MaterialTheme.typography.titleMedium)
                    Text("${if(row.source=="camera") "Aparat" else "Galeria"} · ${(row.byteCount/1024).coerceAtLeast(1)} KB · kopia na telefonie",style=MaterialTheme.typography.bodySmall)
                    Row {
                        TextButton(onClick={selected=if(selected==row.id) null else row.id}, modifier=Modifier.testTag("photo-preview-${row.id}")) { Text(if(selected==row.id) "Zwiń" else "Pokaż zdjęcie") }
                        TextButton(onClick={removal=row.id}, enabled=!busy) { Text("Usuń") }
                    }
                    OutlinedButton(onClick={approval=row.id},enabled=canCreate,
                        modifier=Modifier.fillMaxWidth().testTag("photo-analyze-${row.id}")) {
                        Text(if(historyByPhoto[row.id].isNullOrEmpty()) "Analizuj to zdjęcie" else "Analizuj to zdjęcie ponownie")
                    }
                    historyByPhoto[row.id].orEmpty().forEach { old ->
                        TextButton(onClick={selectedHistory=old}) {Text("Wynik z ${archiveTime(old.archivedAt)}")}
                    }
                    if(selected==row.id) {
                        val current=preview
                        SideEffect {
                            trace(when(current) {
                                LocalPhotoPreview.Loading->Phase.OBSERVED_LOADING
                                LocalPhotoPreview.Failed->Phase.OBSERVED_FAILED
                                is LocalPhotoPreview.Ready->Phase.OBSERVED_READY
                            })
                        }
                        when(current) {
                            LocalPhotoPreview.Loading->Text("Otwieranie zdjęcia…")
                            LocalPhotoPreview.Failed->{
                                Text("Nie udało się otworzyć lokalnego zdjęcia. Możesz spróbować ponownie lub wybrać je z galerii.",
                                    Modifier.testTag("photo-preview-error"))
                                TextButton(onClick={previewAttempt++},modifier=Modifier.testTag("photo-preview-retry")) {Text("Spróbuj ponownie")}
                            }
                            is LocalPhotoPreview.Ready->Image(current.bitmap.asImageBitmap(),"Zapisane zdjęcie posiłku",Modifier.fillMaxWidth().heightIn(max=280.dp).testTag("photo-preview"), contentScale=ContentScale.Fit)
                        }
                    }
                }
            }
        }
        val sourceIds=drafts.map {it.id}.toSet()
        val historyWithoutPhoto=history.filter {it.sourcePhotoId !in sourceIds}
        if(historyWithoutPhoto.isNotEmpty()) item {
            Text("Historia analiz usuniętych zdjęć",style=MaterialTheme.typography.titleMedium)
        }
        items(historyWithoutPhoto,key={it.operationId}) { old ->
            TextButton(onClick={selectedHistory=old}) {Text("Wynik z ${archiveTime(old.archivedAt)}")}
        }
    }
    archiveApproval?.takeIf { id -> session.photoCancellation?.let {it.operationId==id && it.canArchive}==true }?.let { id ->
        AlertDialog(onDismissRequest={archiveApproval=null},title={Text("Zamknąć zakończone zlecenie?")},
            text={Text("Wynik pozostanie w historii zdjęcia. Potem możesz rozpocząć nową analizę i osobno wyrazić zgodę.")},
            confirmButton={TextButton(onClick={archiveApproval=null;onArchiveAnalysis(id)},
                modifier=Modifier.testTag("photo-analysis-archive-confirm")) {Text("Zapisz w historii")}},
            dismissButton={TextButton(onClick={archiveApproval=null}) {Text("Wróć")}})
    }
    selectedHistory?.let { old ->
        val loaded by produceState<Result<PhotoAnalysisPreview>?>(null,model,old.operationId) {
            value=null
            value=try {Result.success(model.archivedAnalysis(old.operationId))}
                catch(error:CancellationException){throw error}
                catch(error:Exception){Result.failure(error)}
        }
        AlertDialog(onDismissRequest={selectedHistory=null},title={Text("Wynik z ${archiveTime(old.archivedAt)}")},
            text={Column(Modifier.heightIn(max=450.dp).verticalScroll(rememberScrollState())) {
                val result=loaded
                when {
                    result==null -> CircularProgressIndicator()
                    result.isFailure -> Text("Nie udało się odczytać zapisanego wyniku.")
                    else -> PhotoAnalysisPanel(result.getOrThrow(),archived=true)
                }
            }},
            confirmButton={TextButton(onClick={selectedHistory=null}) {Text("Zamknij")}})
    }
    approval?.let { id ->
        if(caps!=null && drafts.any { it.id==id }) AlertDialog(onDismissRequest={approval=null},
            title={Text("Zgoda na analizę zdjęcia")},
            text={Column(Modifier.heightIn(max=360.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Text("${photoProviderName(caps.provider)} · ${caps.model}",Modifier.testTag("photo-consent-provider"))
                Text("Wyślemy wyłącznie wybrane zdjęcie do serwera aplikacji, aby oszacować składniki, porcję i wartości odżywcze.")
                Text(if (caps.provider == "mock") "Serwer zwróci przykładowy wynik testowy."
                    else "Serwer przekaże przygotowany obraz do ${photoProviderName(caps.provider)}. Dostawca stosuje własne zasady przetwarzania.")
                Text("Na naszym serwerze obraz jest przechowywany do zakończenia zlecenia, maksymalnie 24 godziny. Wynik jest szacunkiem do sprawdzenia i poprawienia. Samo przyjęcie zdjęcia nie zapisuje posiłku.")
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Checkbox(checked=acknowledged,onCheckedChange={acknowledged=it},modifier=Modifier.testTag("photo-consent-accept"))
                    Text("Zgadzam się na analizę tego jednego zdjęcia.")
                }
            }},
            confirmButton={TextButton(enabled=acknowledged && canCreate,onClick={
                val consent=PhotoUploadConsent(caps.provider,caps.model,caps.noticeVersion)
                approval=null;acknowledged=false;onUpload(id,consent,true)
            },modifier=Modifier.testTag("photo-consent-send")) {Text("Wyślij zdjęcie")}},
            dismissButton={TextButton(onClick={approval=null},modifier=Modifier.testTag("photo-consent-cancel")){Text("Anuluj")}})
    }
    removal?.let { id -> AlertDialog(onDismissRequest={removal=null}, title={Text("Usunąć lokalne zdjęcie?")},
        text={Text("Usuniemy obraz z aplikacji. Oryginał w galerii oraz zapisane posiłki pozostaną zachowane.")},
        confirmButton={TextButton(onClick={removal=null;if(selected==id) selected=null;model.delete(id)},enabled=!busy,modifier=Modifier.testTag("photo-confirm-delete")) { Text("Usuń") }},
        dismissButton={TextButton(onClick={removal=null}) { Text("Wróć") }}) }
}

private fun archiveTime(value:String)=value.take(16).replace('T',' ')+" UTC"
