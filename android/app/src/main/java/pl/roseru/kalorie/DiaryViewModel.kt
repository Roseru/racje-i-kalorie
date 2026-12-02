package pl.roseru.kalorie

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import pl.roseru.kalorie.core.*
import pl.roseru.kalorie.core.catalog.MreManualInput
import pl.roseru.kalorie.data.*
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

data class DayState(val date: LocalDate = LocalDate.now(), val meals: List<MealWithItems> = emptyList(), val goal: GoalEntity? = null, val status: DiaryDayEntity? = null) {
    val totals: Nutrients get() = meals.flatMap { it.items }.map { it.consumed() }.total()
    val complete: Boolean get() = completeDiary(status?.declaredComplete == true, meals.sumOf { it.items.size }, totals)
}
sealed interface DiaryEvent {
    data object MealSaved : DiaryEvent
    data class Message(val text: String) : DiaryEvent
}

@OptIn(ExperimentalCoroutinesApi::class)
class DiaryViewModel(private val repository: DiaryRepository, private val preferences: Preferences, saved: SavedStateHandle,
    private val clock: LocalDayClock = LocalDayClock()) : ViewModel() {
    internal val startupDiagnosticId=repository.startupDiagnosticRequest()
    private val startupAttempts=AtomicLong()
    val isGuest: Boolean = repository.owner == DiaryRepository.GUEST
    private val dateText = saved.getStateFlow("date", clock.today().toString())
    private val savedState = saved
    val ready = MutableStateFlow(false)
    val startupError = MutableStateFlow<String?>(null)
    val busy = MutableStateFlow(false)
    val weightSaveVersion = MutableStateFlow(0)
    val calculatedGoalSaveVersion = MutableStateFlow(0)
    val uncertainMreSaveVersion = MutableStateFlow(0)
    private val channel = Channel<DiaryEvent>(Channel.BUFFERED)
    val events = channel.receiveAsFlow()
    private val policy = SharingStarted.WhileSubscribed(5000)
    val currentDay = clock.dates().stateIn(viewModelScope, policy, clock.today())
    private val analyticsDays = saved.getStateFlow("analytics-days", 7)
    private val followsToday = saved.getStateFlow("analytics-follows-today", saved.get<String>("analytics-end") == null)
    private val analyticsEnd = saved.getStateFlow("analytics-end", clock.today().toString())
    val analyticsWindow = combine(analyticsDays, analyticsEnd, followsToday, currentDay) { days, end, follow, today ->
        AnalyticsWindow(if (follow) today else LocalDate.parse(end).coerceAtMost(today), AnalyticsPeriod.entries.first { it.days == days })
    }.stateIn(viewModelScope, policy, AnalyticsWindow(clock.today(), AnalyticsPeriod.WEEK))
    val analytics = analyticsWindow.flatMapLatest { window ->
        AnalyticsRepository(repository.dao, clock).observe(repository.owner, window).map<AnalyticsResult, AnalyticsResult?> { it }.onStart { emit(null) }
    }.stateIn(viewModelScope, policy, null)
    val theme = preferences.theme.stateIn(viewModelScope, policy, ThemeMode.SYSTEM)
    private val achievementRetry = MutableStateFlow(0)
    val achievements = achievementRetry.flatMapLatest { repository.achievements(clock) }
        .stateIn(viewModelScope, policy, AchievementState.Loading)
    fun retryAchievements() { achievementRetry.value += 1 }
    val products = repository.dao.products(repository.owner, showSamples = validationFixturesEnabled).stateIn(viewModelScope, policy, emptyList())
    val mreCatalogue = repository.mreCatalogue
    val rations = repository.dao.rations(showSamples = validationFixturesEnabled).stateIn(viewModelScope, policy, emptyList())
    val profile = repository.dao.profile(repository.owner).stateIn(viewModelScope, policy, null)
    val weights = repository.dao.weights(repository.owner).stateIn(viewModelScope, policy, emptyList())
    val recent = repository.dao.recent(repository.owner).stateIn(viewModelScope, policy, emptyList())
    val pending = repository.dao.pending(repository.owner).stateIn(viewModelScope, policy, 0)
    val analyticsSync = repository.analyticsSyncFacts().stateIn(viewModelScope,
        SharingStarted.WhileSubscribed(5000,replayExpirationMillis=0),AnalyticsSyncState.Loading)
    val todayGoal = currentDay.flatMapLatest { repository.dao.goal(repository.owner, it.toString()) }
        .flatMapLatest {repository.observeGoalEstimate(it)}.stateIn(viewModelScope, policy, null)
    val day = dateText.flatMapLatest { text ->
        combine(repository.dao.day(repository.owner, text), repository.dao.goal(repository.owner, text),
            repository.dao.diaryDay(repository.owner, text)) { meals, goal, status -> DayState(LocalDate.parse(text), meals, goal, status) }
    }.stateIn(viewModelScope, policy, DayState())

    init { initialize() }
    fun initialize() {
        val attempt=startupAttempts.incrementAndGet()
        startupError.value = null
        viewModelScope.launch {
            DiaryStartupDiagnostics.model(startupDiagnosticId,attempt,"START")
            try {
                repository.initialize {phase->DiaryStartupDiagnostics.model(startupDiagnosticId,attempt,phase.name)}
                ready.value = true
                DiaryStartupDiagnostics.model(startupDiagnosticId,attempt,"READY")
            }
            catch (error: CancellationException) {
                DiaryStartupDiagnostics.model(startupDiagnosticId,attempt,"CANCEL")
                throw error
            }
            catch (error: Exception) {
                DiaryStartupDiagnostics.model(startupDiagnosticId,attempt,"FAILED",error.javaClass)
                startupError.value = "Nie udało się otworzyć lokalnego dziennika. Spróbuj ponownie."
            }
            finally {DiaryStartupDiagnostics.model(startupDiagnosticId,attempt,"FINALLY")}
        }
    }
    override fun onCleared() {
        DiaryStartupDiagnostics.model(startupDiagnosticId,startupAttempts.get(),"CLEARED")
        super.onCleared()
    }
    fun changeDay(days: Long) { savedState["date"] = LocalDate.parse(dateText.value).plusDays(days).toString() }
    fun today() { savedState["date"] = clock.today().toString() }
    fun selectDate(date: LocalDate) { savedState["date"] = date.toString() }
    fun setAnalyticsPeriod(period: AnalyticsPeriod) { savedState["analytics-days"] = period.days }
    fun moveAnalyticsWindow(direction: Int) {
        require(direction in -1..1)
        val period = AnalyticsPeriod.entries.first { it.days == analyticsDays.value }
        val today = clock.today()
        val end = if (followsToday.value) today else LocalDate.parse(analyticsEnd.value).coerceAtMost(today)
        val next = end.plusDays(direction.toLong() * period.days).coerceAtMost(today)
        savedState["analytics-end"] = next.toString()
        savedState["analytics-follows-today"] = next == today
    }
    fun analyticsToday() {
        savedState["analytics-end"] = clock.today().toString()
        savedState["analytics-follows-today"] = true
    }
    fun setTheme(theme: ThemeMode) { viewModelScope.launch { preferences.setTheme(theme) } }
    fun add(productId: String, grams: Double, type: MealType, amountText: String? = null) {
        val date = LocalDate.parse(dateText.value)
        val id = UUID.randomUUID().toString()
        mutate { repository.add(productId, grams, type, date, id, amountText); channel.send(DiaryEvent.MealSaved) }
    }
    fun edit(id: String, grams: Double) = mutate { repository.edit(id, grams) }
    fun addCommunity(scope:pl.roseru.kalorie.data.CommunityScope,product:pl.roseru.kalorie.community.CommunityProduct,
        amount:String,unit:String,type:MealType) {
        val date=LocalDate.parse(dateText.value);val id=UUID.randomUUID().toString()
        mutate {repository.addCommunity(scope,product,amount,unit,type,date,id);channel.send(DiaryEvent.MealSaved)}
    }
    fun addRation(rationId: String, quantities: Map<String, Double>, type: MealType, exactQuantities: Map<String, String> = emptyMap()) {
        val date = LocalDate.parse(dateText.value)
        val id = UUID.randomUUID().toString()
        mutate { repository.addRation(rationId, quantities, type, date, id, exactQuantities); channel.send(DiaryEvent.MealSaved) }
    }
    fun addUncertainMre(rationId: String, locator: String, input: MreManualInput, type: MealType) {
        val date = LocalDate.parse(dateText.value)
        val id = UUID.randomUUID().toString()
        mutate {
            repository.addUncertainMre(rationId, locator, input, type, date, id)
            uncertainMreSaveVersion.value += 1
            channel.send(DiaryEvent.Message("Zapisano osobny składnik. Możesz dokończyć wybór racji."))
        }
    }
    fun editItem(mealId: String, itemId: String, grams: Double, amountText: String? = null) = mutate { repository.editItem(mealId, itemId, grams, amountText) }
    fun correctIngredient(mealId:String,itemId:String,input:MealIngredientInput) = mutate {
        repository.correctIngredient(mealId,itemId,input)
        channel.send(DiaryEvent.Message("Korekta zapisana lokalnie. Oczekujące zmiany i uzgadnianie są na ekranie konta."))
    }
    fun addIngredient(mealId:String,input:MealIngredientInput) = mutate {repository.addIngredient(mealId,input)}
    fun removeItem(mealId: String, itemId: String) = mutate { repository.removeItem(mealId, itemId) }
    fun addCustom(draft: CustomProductDraft, grams: Double, type: MealType) {
        val date = LocalDate.parse(dateText.value)
        val mealId = UUID.randomUUID().toString()
        val productId = UUID.randomUUID().toString()
        mutate { repository.addCustomProduct(draft, grams, type, date, mealId, productId); channel.send(DiaryEvent.MealSaved) }
    }
    fun setProfile(nickname: String, height: Double, activity: ActivityClass, aim: DietAim) = mutate {
        repository.setProfileAndActivityGoal(nickname, height, activity, aim); channel.send(DiaryEvent.Message("Profil zapisany na urządzeniu."))
    }
    fun addWeight(kg: Double, date: LocalDate) = mutate {
        repository.addWeight(kg, date)
        weightSaveVersion.value += 1
        channel.send(DiaryEvent.Message("Pomiar wagi zapisany."))
    }
    fun editWeight(id: String, kg: Double) = mutate { repository.editWeight(id, kg) }
    fun deleteWeight(id: String) = mutate { repository.deleteWeight(id) }
    fun setDayComplete(declared: Boolean) {
        val date = LocalDate.parse(dateText.value)
        mutate { repository.setDayComplete(date, declared) }
    }
    fun delete(id: String) = mutate { repository.delete(id) }
    fun setGoal(kcal: Double, protein: Double?, fat: Double?, carbs: Double?) = mutate {
        repository.setGoal(kcal, protein, fat, carbs)
        channel.send(DiaryEvent.Message("Cel zapisany. Obowiązuje od dzisiaj."))
    }
    fun setCalculatedGoal(estimate: MaintenanceEstimate, kcal: Double, protein: Double?, fat: Double?, carbs: Double?,
        aim: DietAim, qualifiedForV1: Boolean) = mutate {
        repository.setCalculatedGoal(estimate,kcal,protein,fat,carbs,aim,qualifiedForV1)
        calculatedGoalSaveVersion.value += 1
        channel.send(DiaryEvent.Message("Cel i oszacowanie zapisane od dzisiaj. Wcześniejsze wersje są zachowane."))
    }
    private fun mutate(action: suspend () -> Unit) {
        if (busy.value) return
        busy.value = true
        viewModelScope.launch {
            try { action() }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { channel.send(DiaryEvent.Message("Nie udało się zapisać zmiany. Dane pozostają na urządzeniu. Spróbuj ponownie.")) }
            finally { busy.value = false }
        }
    }
}
