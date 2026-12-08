package pl.roseru.kalorie.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import pl.roseru.kalorie.session.*

@Composable fun PhotoAnalysisPanel(preview:PhotoAnalysisPreview?,onManual:(()->Unit)?=null,
    editAction:(@Composable ()->Unit)?=null,archived:Boolean=false) {
    val result=preview?:return
    val status=photoAnalysisStatus(result)
    Card(Modifier.fillMaxWidth().testTag("photo-analysis-result")) {
        Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Text(status.title,style=MaterialTheme.typography.titleMedium,modifier=Modifier.testTag("photo-analysis-title"))
            Text(if(result.provider=="mock") "Wynik testowy serwera — bez rozpoznawania zdjęcia."
                else if(result.state=="succeeded") "Szacunek AI · ${photoProviderName(result.provider)} · ${result.model}. Sprawdź skład i porcje."
                else "Analiza AI · ${photoProviderName(result.provider)} · ${result.model}")
            Text(status.message,Modifier.testTag("photo-analysis-state"))
            if(status.manual && onManual!=null) OutlinedButton(onClick=onManual,
                modifier=Modifier.fillMaxWidth().testTag("photo-analysis-manual")) {Text("Dodaj posiłek ręcznie")}
            if(!archived) Text("To ostatnio zapisany stan. Przycisk „Sprawdź wynik” pobiera aktualizację.",style=MaterialTheme.typography.bodySmall)
            result.nutrition?.let { totals->
                val count=result.items.size
                Text("Energia · ${photoNutrient(totals.energy,"kcal",count)}",style=MaterialTheme.typography.titleMedium,
                    modifier=Modifier.testTag("photo-analysis-total"))
                Text("B: ${photoNutrient(totals.protein,"g",count)} · T: ${photoNutrient(totals.fat,"g",count)} · W: ${photoNutrient(totals.carbs,"g",count)}")
            }
            editAction?.invoke()
            result.items.forEachIndexed { index,item->
                HorizontalDivider()
                Column(verticalArrangement=Arrangement.spacedBy(4.dp),modifier=Modifier.testTag("photo-analysis-item-$index")) {
                    Text(item.name,style=MaterialTheme.typography.titleSmall,maxLines=3,overflow=TextOverflow.Ellipsis)
                    Text("${item.amount} ${item.unit} · ${photoNutrient(item.nutrition.energy,"kcal",1)}")
                    Text("B: ${photoNutrient(item.nutrition.protein,"g",1)} · T: ${photoNutrient(item.nutrition.fat,"g",1)} · W: ${photoNutrient(item.nutrition.carbs,"g",1)}",
                        style=MaterialTheme.typography.bodySmall)
                    Text(when(item.uncertainty){"low"->"Niska niepewność";"high"->"Wysoka niepewność — sprawdź porcję i skład";else->"Umiarkowana niepewność"},
                        style=MaterialTheme.typography.bodySmall)
                    item.notes.forEach {Text(it,style=MaterialTheme.typography.bodySmall,maxLines=3,overflow=TextOverflow.Ellipsis)}
                }
            }
            result.notes.forEach {Text(it,style=MaterialTheme.typography.bodySmall,maxLines=4,overflow=TextOverflow.Ellipsis)}
        }
    }
}

internal fun photoNutrient(value:PhotoNutrientPreview,unit:String,itemCount:Int):String = when {
    value.missingCount>=itemCount -> "brak danych"
    value.missingCount>0 -> "${value.display} $unit (niepełne)"
    else -> "${value.display} $unit"
}
