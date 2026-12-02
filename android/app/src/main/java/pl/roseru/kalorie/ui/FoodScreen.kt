package pl.roseru.kalorie.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import pl.roseru.kalorie.DiaryViewModel
import pl.roseru.kalorie.core.*
import pl.roseru.kalorie.data.ProductEntity
import java.math.BigDecimal

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun FoodScreen(model: DiaryViewModel, onBack: () -> Unit, onRations: () -> Unit, onCustom: () -> Unit, onPhoto: () -> Unit,onCommunity:(()->Unit)?=null) {
    val products by model.products.collectAsStateWithLifecycle()
    val recent by model.recent.collectAsStateWithLifecycle()
    val day by model.day.collectAsStateWithLifecycle()
    val busy by model.busy.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    var recentOnly by rememberSaveable { mutableStateOf(false) }
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var mealTypeName by rememberSaveable { mutableStateOf(MealType.LUNCH.name) }
    val type = MealType.valueOf(mealTypeName)
    val selected = products.firstOrNull { it.id == selectedId }
    val keyboard = LocalSoftwareKeyboardController.current
    val normalized = normalizeSearch(query)
    val results = products.filter { (!recentOnly || it.id in recent) && it.searchName.contains(normalized) }
        .sortedWith(compareBy<ProductEntity> { if (it.id in recent) recent.indexOf(it.id) else Int.MAX_VALUE }.thenBy { it.name })
    Scaffold(
        topBar = { TopAppBar(title = { Column { Text("Dodaj posiłek", fontWeight = FontWeight.SemiBold); Text(day.date.toString(), style = MaterialTheme.typography.bodySmall) } },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Wróć do dziennika") } },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)) },
        bottomBar = {
            selected?.let { product ->
                key(product.id) {
                    PortionEditor(product, type, busy, onAdd = { grams, text -> keyboard?.hide(); model.add(product.id, grams, type, text) })
                }
            }
        }
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).testTag("food-content"),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item(key = "search") {
                OutlinedTextField(query, onValueChange = { query = it }, placeholder = { Text("Szukaj produktu lub potrawy") },
                leadingIcon = { Icon(Icons.Outlined.Search, null) }, trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Outlined.Close, "Wyczyść wyszukiwanie") } },
                singleLine = true, modifier = Modifier.fillMaxWidth().testTag("product-search"), shape = RoundedCornerShape(14.dp))
            }
            item(key = "catalog-tabs") {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = !recentOnly, onClick = { recentOnly = false }, label = { Text("Produkty") })
                    FilterChip(selected = recentOnly, onClick = { recentOnly = true }, label = { Text("Ostatnie") })
                    FilterChip(selected = false, onClick = { keyboard?.hide(); onRations() }, label = { Text("Racje") }, modifier = Modifier.testTag("open-rations"))
                }
            }
            item(key = "photo-food") {
                OutlinedButton(onClick = { keyboard?.hide(); onPhoto() }, modifier = Modifier.fillMaxWidth().testTag("open-meal-photo")) {
                    Icon(Icons.Outlined.CameraAlt, null); Spacer(Modifier.width(8.dp)); Text("Zdjęcie posiłku")
                }
            }
            item(key = "custom-food") {
                TextButton(onClick = { keyboard?.hide(); onCustom() }, modifier = Modifier.testTag("open-custom-food")) {
                    Icon(Icons.Outlined.EditNote, null); Spacer(Modifier.width(8.dp)); Text("Dodaj własny produkt")
                }
            }
            if(onCommunity!=null)item(key="community-food") {
                OutlinedButton(onClick={keyboard?.hide();onCommunity()},modifier=Modifier.fillMaxWidth().testTag("open-community")) {
                    Icon(Icons.Outlined.Groups,null);Spacer(Modifier.width(8.dp));Text("Katalog społeczności")
                }
            }
            item(key = "offline") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Storage, null, tint = MaterialTheme.colorScheme.primary)
                    Text("Baza lokalna dostępna offline", style = MaterialTheme.typography.bodySmall)
                }
            }
            item(key = "meal-types") {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MealType.entries.forEach { option ->
                        FilterChip(selected = type == option, onClick = { mealTypeName = option.name }, label = { Text(option.label) })
                    }
                }
            }
            item(key = "results-title") { SectionTitle(if (recentOnly) "Ostatnio używane" else "Wybierz produkt") }
            if (results.isEmpty()) {
                item(key = "empty") {
                    Text(if (recentOnly && query.isBlank()) "Dodane produkty pojawią się tutaj." else "Brak wyników. Spróbuj innej nazwy.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            items(results, key = { "product:${it.id}" }) { product ->
                ProductRow(product, selectedId == product.id, enabled = !busy, onSelect = { selectedId = product.id; keyboard?.hide() })
            }
        }
    }
}

@Composable private fun ProductRow(product: ProductEntity, selected: Boolean, enabled: Boolean, onSelect: () -> Unit) {
    Surface(color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth().testTag("product-${product.id}").clickable(enabled = enabled, onClick = onSelect)) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Icon(if (product.category == "Owoc" || product.category == "Warzywo") Icons.Outlined.Eco else Icons.Outlined.Restaurant,
                contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(28.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(product.name, fontWeight = FontWeight.Medium)
                Text("${product.nutrients().energyText()} kcal / 100 ${product.unit}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (product.ownerScope != null) Text("Wpis własny · prywatny", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            }
            Icon(if (selected) Icons.Outlined.CheckCircle else Icons.Outlined.AddCircleOutline,
                contentDescription = if (selected) "Wybrano ${product.name}" else "Wybierz ${product.name}", tint = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable private fun PortionEditor(product: ProductEntity, type: MealType, busy: Boolean, onAdd: (Double, String) -> Unit) {
    var grams by rememberSaveable(product.id) { mutableStateOf(decimal(product.defaultGrams)) }
    val exactAmount = ContractDecimal.userQuantity(grams, 12)
    val amount = exactAmount?.toDouble()
    Surface(color = MaterialTheme.colorScheme.surface, shadowElevation = 8.dp, shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(product.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Text(exactAmount?.let { "${product.portion(ContractDecimal.canonical(it)).energyText()} kcal" } ?: "— kcal", fontWeight = FontWeight.SemiBold)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedIconButton(onClick = { grams = ContractDecimal.canonical(((exactAmount ?: BigDecimal.valueOf(product.defaultGrams)) - BigDecimal.TEN).max(BigDecimal.ONE)) }, enabled = !busy) { Icon(Icons.Outlined.Remove, "Zmniejsz o 10 ${product.unit}") }
                OutlinedTextField(grams, onValueChange = { grams = it }, modifier = Modifier.weight(1f).testTag("portion-grams"), label = { Text("Zjedzona ilość") }, suffix = { Text(product.unit) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
                    keyboardActions = doneKeyboardActions(), singleLine = true, isError = amount == null, enabled = !busy)
                OutlinedIconButton(onClick = { grams = ContractDecimal.canonical(((exactAmount ?: BigDecimal.valueOf(product.defaultGrams)) + BigDecimal.TEN).min(BigDecimal("10000"))) }, enabled = !busy) { Icon(Icons.Outlined.Add, "Zwiększ o 10 ${product.unit}") }
            }
            if (amount == null) Text("Podaj dodatnią ilość, najwyżej 10 000 ${product.unit}.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            Button(onClick = { exactAmount?.let { onAdd(it.toDouble(), ContractDecimal.canonical(it)) } }, enabled = amount != null && !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp).testTag("confirm-food"), shape = RoundedCornerShape(14.dp)) {
                Text(if (busy) "Zapisuję…" else "Dodaj · ${type.label}", style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}
