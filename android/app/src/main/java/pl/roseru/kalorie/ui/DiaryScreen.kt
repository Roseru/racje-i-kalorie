package pl.roseru.kalorie.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import pl.roseru.kalorie.DiaryViewModel
import pl.roseru.kalorie.core.*
import pl.roseru.kalorie.core.network.NetworkAccessState
import pl.roseru.kalorie.data.MealWithItems
import pl.roseru.kalorie.data.MealItemEntity
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun DiaryScreen(model: DiaryViewModel, onAdd: () -> Unit, onSettings: () -> Unit,
    networkState:NetworkAccessState?=null,catalogSummary:String?=null,lastServerCopy:String?=null,refusedChanges:Int?=null) {
    val day by model.day.collectAsStateWithLifecycle()
    val pending by model.pending.collectAsStateWithLifecycle()
    val busy by model.busy.collectAsStateWithLifecycle()
    var editing by remember { mutableStateOf<EditingItem?>(null) }
    var correcting by remember { mutableStateOf<EditingItem?>(null) }
    var addingIngredient by remember { mutableStateOf<MealWithItems?>(null) }
    var deleting by remember { mutableStateOf<EditingItem?>(null) }
    var deletingRation by remember { mutableStateOf<MealWithItems?>(null) }
    var datePicker by rememberSaveable { mutableStateOf(false) }
    val formatter = remember { DateTimeFormatter.ofPattern("d MMMM", Locale.forLanguageTag("pl-PL")) }
    Column(Modifier.fillMaxSize()) {
    LazyColumn(Modifier.weight(1f).testTag("diary-content"), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text("Dziennik", modifier = Modifier.weight(1f), style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
                IconButton(onClick = onSettings) { Icon(Icons.Outlined.Tune, contentDescription = "Ustawienia celu i wyglądu") }
            }
        }
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                IconButton(onClick = { model.changeDay(-1) }) { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, "Poprzedni dzień") }
                TextButton(onClick = { datePicker = true }) {
                    Text((if (day.date == LocalDate.now()) "Dzisiaj, " else "") + day.date.format(formatter), style = MaterialTheme.typography.titleMedium)
                }
                IconButton(onClick = { model.changeDay(1) }) { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, "Następny dzień") }
            }
        }
        item {
            Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(14.dp)) {
                Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(if(networkState==NetworkAccessState.Blocked)Icons.Outlined.CloudOff else Icons.Outlined.Storage,
                        contentDescription = null,tint = MaterialTheme.colorScheme.primary)
                    Column {
                        Text(when(networkState) {
                            NetworkAccessState.Blocked->"Tryb poligonowy · bez połączeń"
                            NetworkAccessState.Unavailable->"Zapis lokalny · sieć wstrzymana"
                            is NetworkAccessState.Allowed->"Zapis lokalny · sieć dozwolona"
                            null->"Zapis lokalny · dostępny offline"
                        },style = MaterialTheme.typography.labelLarge,modifier=Modifier.testTag("diary-network-mode"))
                        Text("${pending} zmian w kolejce · dane na tym urządzeniu", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if(refusedChanges!=null && refusedChanges>0)Text("Odmowy serwera: $refusedChanges · szczegóły na ekranie konta",
                            style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.error)
                        catalogSummary?.let{Text(it,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier=Modifier.testTag("diary-catalog-version"))}
                        lastServerCopy?.let { value->
                            val label=runCatching {Instant.parse(value).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm"))}.getOrNull()
                            if(label!=null)Text("Ostatnia pełna kopia: $label",style=MaterialTheme.typography.bodySmall,
                                color=MaterialTheme.colorScheme.onSurfaceVariant,modifier=Modifier.testTag("diary-server-copy-time"))
                        }
                    }
                }
            }
        }
        item { NutritionCard(day.totals, day.goal) }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), shape = RoundedCornerShape(16.dp)) {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(if (day.complete) "Dzień kompletny" else "Dziennik niekompletny", style = MaterialTheme.typography.titleSmall)
                        Text(if (!day.totals.asExact().energy.complete) "Uzupełnij brakujące kcal przed potwierdzeniem dnia." else if (day.meals.isEmpty() || day.totals.kcal <= 0) "Dodaj posiłki, aby potwierdzić kompletność." else "Potwierdź, gdy zapisałeś wszystkie posiłki.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = day.status?.declaredComplete == true, onCheckedChange = model::setDayComplete,
                        enabled = !busy && day.date <= LocalDate.now() && (day.status?.declaredComplete == true || completeDiary(true, day.meals.sumOf { it.items.size }, day.totals)),
                        modifier = Modifier.semantics { contentDescription = "Deklaracja kompletności dnia" }.testTag("day-complete"))
                }
            }
        }
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                SectionTitle("Twoje posiłki", Modifier.weight(1f))
                TextButton(onClick = onAdd) { Icon(Icons.Outlined.Add, null); Text("Dodaj") }
            }
        }
        if (day.meals.isEmpty()) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), shape = RoundedCornerShape(18.dp)) {
                    Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Icon(Icons.Outlined.Restaurant, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(32.dp))
                        Text("Pierwszy posiłek tego dnia", style = MaterialTheme.typography.titleMedium)
                        Text("Wybierz produkt i podaj zjedzoną ilość. Zapis działa bez internetu.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        val mealGroups=MealType.entries.map {it.name to it.label}+("UNSPECIFIED" to "Pozostałe")
        mealGroups.forEach { (type,label) ->
            val meals = day.meals.filter { it.meal.mealType == type }
            if (meals.isNotEmpty()) item(key = type) {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), shape = RoundedCornerShape(18.dp)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(label, Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                            Text("${meals.flatMap { it.items }.map { it.consumed() }.total().energyText()} kcal", fontWeight = FontWeight.SemiBold)
                        }
                        meals.forEach { meal ->
                            meal.meal.wirePayload?.let {Text(org.json.JSONObject(it).getString("title"),style=MaterialTheme.typography.titleSmall)}
                            meal.meal.rationName?.let { name ->
                                HorizontalDivider(Modifier.padding(top = 8.dp))
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(name, style = MaterialTheme.typography.titleSmall)
                                        Text("${meal.items.size} zjedzone składniki · ${meal.items.map { it.consumed() }.total().energyText()} kcal", style = MaterialTheme.typography.bodySmall)
                                    }
                                    IconButton(onClick = { deletingRation = meal }, enabled = !busy) { Icon(Icons.Outlined.DeleteOutline, "Usuń rację") }
                                }
                            }
                            meal.items.forEach { product ->
                            TextButton(onClick = { editing = EditingItem(meal, product) }, enabled = !busy, modifier = Modifier.testTag("diary-item-${product.id}"), contentPadding = PaddingValues(vertical = 8.dp, horizontal = 0.dp)) {
                                Column(Modifier.weight(1f), horizontalAlignment = Alignment.Start) {
                                    Text(product.productName, color = MaterialTheme.colorScheme.onSurface)
                                    Text("${quantityText(product.amountText)} ${product.unit} · ${product.consumed().energyText()} kcal", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Icon(Icons.Outlined.Edit, "Popraw ${product.productName}", modifier = Modifier.size(18.dp))
                            }
                            }
                            TextButton(onClick={addingIngredient=meal},enabled=!busy,
                                modifier=Modifier.testTag("add-ingredient-${meal.meal.id}")) {
                                Icon(Icons.Outlined.Add,null);Text("Dodaj składnik do posiłku")
                            }
                        }
                    }
                }
            }
        }
    }
    Button(onClick = onAdd, modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp).fillMaxWidth().heightIn(min = 56.dp), shape = RoundedCornerShape(16.dp)) {
        Icon(Icons.Outlined.Add, null); Spacer(Modifier.width(8.dp)); Text("Dodaj posiłek", style = MaterialTheme.typography.titleMedium)
    }
    }
    editing?.let { target ->
        EditMealDialog(target.item, busy, onDismiss = { editing = null }, onSave = { grams, text -> model.editItem(target.meal.meal.id, target.item.id, grams, text); editing = null },
            onDelete = { editing = null; deleting = target },onCorrect={editing=null;correcting=target})
    }
    correcting?.let {target->
        MealIngredientDialog(target.item,busy,onDismiss={correcting=null},onSave={input->
            model.correctIngredient(target.meal.meal.id,target.item.id,input);correcting=null
        })
    }
    addingIngredient?.let {meal->
        MealIngredientDialog(null,busy,onDismiss={addingIngredient=null},onSave={input->
            model.addIngredient(meal.meal.id,input);addingIngredient=null
        })
    }
    deleting?.let { target ->
        AlertDialog(onDismissRequest = { deleting = null }, title = { Text("Usunąć składnik?") }, text = { Text(target.item.productName) },
            confirmButton = { TextButton(onClick = { model.removeItem(target.meal.meal.id, target.item.id); deleting = null }, enabled = !busy) { Text("Usuń") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Anuluj") } })
    }
    deletingRation?.let { meal ->
        AlertDialog(onDismissRequest = { deletingRation = null }, title = { Text("Usunąć całą rację?") },
            text = { Text("${meal.meal.rationName}\nWszystkie jej składniki zostaną usunięte z dziennika.") },
            confirmButton = { TextButton(onClick = { model.delete(meal.meal.id); deletingRation = null }, enabled = !busy) { Text("Usuń rację") } },
            dismissButton = { TextButton(onClick = { deletingRation = null }) { Text("Anuluj") } })
    }
    if (datePicker) {
        val picker = rememberDatePickerState(initialSelectedDateMillis = day.date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
        DatePickerDialog(onDismissRequest = { datePicker = false },
            confirmButton = { TextButton(onClick = {
                picker.selectedDateMillis?.let { model.selectDate(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate()) }; datePicker = false
            }) { Text("Wybierz") } }, dismissButton = { TextButton(onClick = { datePicker = false }) { Text("Anuluj") } }) {
            DatePicker(picker)
        }
    }
}

private data class EditingItem(val meal: MealWithItems, val item: MealItemEntity)

@Composable private fun EditMealDialog(item: MealItemEntity, busy: Boolean, onDismiss: () -> Unit, onSave: (Double, String) -> Unit, onDelete: () -> Unit,onCorrect:()->Unit) {
    var grams by rememberSaveable(item.id) { mutableStateOf(quantityText(item.amountText)) }
    val amount = ContractDecimal.userQuantity(grams, if(item.wirePayload!=null)6 else 12)
    val saveFocus = remember { FocusRequester() }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(item.productName) }, text = {
        val focus = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            OutlinedTextField(grams, onValueChange = { grams = it }, label = { Text("Zjedzona ilość") }, suffix = { Text(item.unit) }, singleLine = true,
                modifier = Modifier.testTag("edit-amount"), isError = amount == null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = {
                    // Keep focus in this dialog on a non-editable control. Done never saves the entry.
                    if (amount == null || busy || !saveFocus.requestFocus()) focus.clearFocus(force = true)
                    keyboard?.hide()
                }))
            Text(amount?.let { "${item.withAmount(ContractDecimal.canonical(it)).consumed().energyText()} kcal" } ?: "Podaj dodatnią ilość, najwyżej 10 000 ${item.unit}.")
            TextButton(onClick=onCorrect,enabled=!busy,modifier=Modifier.testTag("correct-ingredient")) {
                Text("Popraw składnik, kcal i B/T/W")
            }
        }
    }, confirmButton = { TextButton(onClick = { amount?.let { onSave(it.toDouble(), ContractDecimal.canonical(it)) } },
        enabled = amount != null && !busy, modifier = Modifier.focusRequester(saveFocus).testTag("confirm-edit-item")) { Text("Zapisz") } },
        dismissButton = { Row { TextButton(onClick = onDelete, enabled = !busy) { Text("Usuń") }; TextButton(onClick = onDismiss) { Text("Anuluj") } } })
}
