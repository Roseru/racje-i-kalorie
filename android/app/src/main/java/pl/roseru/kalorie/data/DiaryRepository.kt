package pl.roseru.kalorie.data

import android.content.Context
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import pl.roseru.kalorie.core.*
import pl.roseru.kalorie.core.catalog.*
import pl.roseru.kalorie.core.sync.*
import java.math.BigDecimal
import java.time.*
import java.util.UUID
import pl.roseru.kalorie.DiaryStartupDiagnostics

enum class DiaryInitializationPhase {
    LEGACY_READ_START,LEGACY_READ_END,LEGACY_SEED_START,LEGACY_SEED_END,
    DEMO_READ_START,DEMO_READ_END,DEMO_IMPORT_START,DEMO_IMPORT_END,
    MRE_READ_START,MRE_READ_END,MRE_IMPORT_START,MRE_IMPORT_END,MRE_UNAVAILABLE
}

class DiaryRepository(private val db: CalorieDatabase, private val context: Context, lease: OwnerLease? = null) {
    val dao = db.dao()
    private val mreState = MutableStateFlow<MreCatalogueState>(MreCatalogueState.Loading)
    val mreCatalogue = mreState.asStateFlow()
    fun achievements(clock: LocalDayClock) = AchievementRepository(db, clock).observe(owner)
    fun analyticsSyncFacts(): Flow<AnalyticsSyncState> = kotlinx.coroutines.flow.flow {
        val lease=boundLease?:owners.currentLease().also {check(it.storageScope==owner);boundLease=it}
        AnalyticsSyncRepository(db,lease).observe().collect {emit(it)}
    }
    /** Old immutable rows can expose their already archived exact audit without backfilling a value. */
    fun observeGoalEstimate(row: GoalEntity?): Flow<GoalEntity?> {
        if(row==null)return flowOf(null)
        require(row.ownerScope==owner)
        return db.domainSyncDao().observeLocal(owner,"goal",row.id).map { state->
            try {ownerTransaction {
                if(row.estimateJson!=null)return@ownerTransaction row
                val binding=db.bootstrapDao().binding(owner) ?: return@ownerTransaction row
                val canonical=state ?: return@ownerTransaction row
                if(canonical.wireContext!=CanonicalMealRows.context(binding))return@ownerTransaction row
                val value=canonical.wirePayload?.let {StrictJson.read(it.toByteArray(Charsets.UTF_8))}
                row.copy(estimateJson=if(value==null || value.isNull("estimate"))null else StrictJson.canonical(value.getJSONObject("estimate")))
            }}catch(error:kotlinx.coroutines.CancellationException){throw error}
            catch(_:StaleOwnerException){null}
            catch(_:Exception){row}
        }
    }
    companion object { const val GUEST = "guest" }
    val owner: String = lease?.storageScope ?: GUEST
    private var boundLease: OwnerLease? = lease
    private val owners = LocalOwnerStore(db)
    private suspend fun <T> ownerTransaction(action: suspend () -> T): T = db.withTransaction {
        val expected = boundLease ?: owners.currentLease().also {
            if (it.storageScope != owner) throw StaleOwnerException()
            boundLease = it
        }
        owners.requireCurrent(expected)
        action()
    }
    private suspend fun canonicalEditor():CanonicalMealEditor {
        val lease=boundLease?:owners.currentLease().also {check(it.storageScope==owner);boundLease=it}
        return CanonicalMealEditor(db,context,lease)
    }
    private suspend fun canonicalWeights():CanonicalWeightEditor {
        val lease=boundLease?:owners.currentLease().also {check(it.storageScope==owner);boundLease=it}
        return CanonicalWeightEditor(db,context,lease)
    }
    private suspend fun canonicalDomains(): CanonicalDomainEditor {
        val lease = boundLease ?: owners.currentLease().also { check(it.storageScope == owner); boundLease = it }
        return CanonicalDomainEditor(db, context, lease)
    }
    internal fun startupDiagnosticRequest():Long?=DiaryStartupDiagnostics.request(context)

    suspend fun initialize(onPhase:(DiaryInitializationPhase)->Unit={}) = withContext(Dispatchers.IO) {
        val schema = CatalogSchema(readCatalog("e2/common.schema.json"), readCatalog("e2/catalog.schema.json"))
        ownerTransaction { prepareBundledFixtures(db, context, owner, schema, onPhase) }
        try {
            onPhase(DiaryInitializationPhase.MRE_READ_START)
            val startupContext=currentCoroutineContext()
            val mre = MreCatalogueAssets(context).read(schema) {startupContext.ensureActive()}
            onPhase(DiaryInitializationPhase.MRE_READ_END)
            onPhase(DiaryInitializationPhase.MRE_IMPORT_START)
            ownerTransaction { CatalogStore(db).import(mre.catalog) }
            onPhase(DiaryInitializationPhase.MRE_IMPORT_END)
            mreState.value = MreCatalogueState.Ready(mre.rules)
        } catch (error: kotlinx.coroutines.CancellationException) { throw error }
        catch (error: StaleOwnerException) { throw error }
        catch (_: Exception) {
            onPhase(DiaryInitializationPhase.MRE_UNAVAILABLE)
            // Keep the last complete catalogue usable; source menus without verified rules stay read-only.
            mreState.value = MreCatalogueState.Unavailable
        }
    }

    private fun readCatalog(file: String) = JSONObject(context.assets.open("catalog/$file").bufferedReader().use { it.readText() })
    suspend fun add(productId: String, grams: Double, type: MealType, date: LocalDate, id: String = UUID.randomUUID().toString(), amountText: String? = null) = ownerTransaction {
        require(grams.isFinite() && grams > 0 && grams <= Nutrients.MAX_GRAMS)
        if (dao.meal(id, owner) != null) return@ownerTransaction
        val product = requireNotNull(dao.product(productId, owner))
        val exactAmount = checkedAmount(grams, amountText)
        val zone = ZoneId.systemDefault()
        val time = date.atTime(LocalTime.now()).atZone(zone).toInstant().toString()
        val meal = MealEntity(id, owner, date.toString(), time, zone.id, type.name)
        val energy = if (product.wirePayload == null) product.kcal else product.nutrients().asExact().energy.let {
            if (it.complete) it.knownSum.toDouble() else null
        }
        val item = MealItemEntity(UUID.randomUUID().toString(), id, product.id, product.name, grams,
            energy, product.protein, product.fat, product.carbs,
            snapshotJson = snapshot(product, exactAmount, product.unit))
        if (saveCanonicalManualMeal(meal, item, product, exactAmount)) return@ownerTransaction
        if (saveCanonicalCatalogMeal(meal, listOf(item))) return@ownerTransaction
        dao.insertMeal(meal)
        dao.insertItem(item)
        enqueue(meal, listOf(item), "create")
    }

    /** Saved catalogue fragment works offline; its public reference and snapshot remain immutable. */
    suspend fun addCommunity(scope:CommunityScope,product:pl.roseru.kalorie.community.CommunityProduct,amount:String,
        unit:String,type:MealType,date:LocalDate,id:String=UUID.randomUUID().toString())=ownerTransaction {
        require(scope.lease==boundLease && scope.lease.storageScope==owner)
        require(db.bootstrapDao().binding(owner)==scope.binding)
        if(dao.meal(id,owner)!=null)return@ownerTransaction
        val zone=ZoneId.systemDefault()
        val time=date.atTime(LocalTime.now()).atZone(zone).toInstant()
        val schema=CanonicalMealRows.schema(context)
        val wire=pl.roseru.kalorie.community.CommunityMeal.create(product,amount,unit,UUID.randomUUID().toString(),
            time,zone,type.name.lowercase(java.util.Locale.ROOT),schema)
        val operationId=UUID.randomUUID().toString()
        val status=if(scope.binding.requiresRecovery)"waiting_recovery" else "pending"
        val operation=if(status=="pending")MealWire.operation(operationId,id,scope.binding.syncEpoch,null,wire.canonical,schema) else null
        dao.insertMeal(CanonicalMealRows.meal(id,owner,wire,scope.wireContext))
        val localSnapshot=StrictJson.canonical(JSONObject().put("community_product",product.json())
            .put("quantity",JSONObject().put("amount",amount).put("unit",unit)).put("formula_version",NutritionV1.FORMULA))
        CanonicalMealRows.items(id,wire).forEach {dao.insertItem(it.copy(snapshotJson=localSnapshot))}
        dao.enqueue(OutboxEntity(operationId,owner,"meal",id,"upsert",null,wire.canonical,Instant.now().toString(),
            status,"sync-v1",operation,scope.wireContext))
    }

    /** Called inside ownerTransaction: diary row, exact item and operation commit together. */
    private suspend fun saveCanonicalManualMeal(meal: MealEntity, item: MealItemEntity,
        product: ProductEntity, amount: String): Boolean {
        // Private manual products have no server catalogue identity. Guest/import and catalogue
        // provenance need their own adapters; do not silently recast them as manual data.
        if (product.ownerScope != owner || product.catalogJson != null || db.ownerDao().byScope(owner)?.kind != "account") return false
        val binding = db.bootstrapDao().binding(owner) ?: return false
        if (binding.requiresRecovery) return false
        val schema = CanonicalMealRows.schema(context)
        val operationId = UUID.randomUUID().toString()
        val prepared = try {
            fun number(value: Double?) = value?.let { BigDecimal.valueOf(it) }
            val wire = product.wirePayload?.let { PrivateProductWire.meal(it, item.id, amount, product.unit,
                meal.occurredAt, meal.zoneId, meal.mealType.lowercase(java.util.Locale.ROOT), schema) }
                ?: ManualMealWire.create(product.name, item.id, amount, product.unit,
                ExactNutrition(number(product.kcal), number(product.protein), number(product.fat), number(product.carbs)),
                meal.occurredAt, meal.zoneId, meal.mealType.lowercase(java.util.Locale.ROOT), schema)
            if (wire.json().getString("local_date") != meal.localDate) return false
            wire to MealWire.operation(operationId, meal.id, binding.syncEpoch, null, wire.canonical, schema)
        } catch (_: SyncWireException) {
            // Local inputs can have 12 quantity decimals; wire-v1 allows six. Preserve the
            // existing local format and precision instead of rounding or losing the entry.
            return false
        }
        val (wire, operation) = prepared
        val wireContext = CanonicalMealRows.context(binding)
        val exactItem = CanonicalMealRows.items(meal.id, wire).single()
        dao.insertMeal(CanonicalMealRows.meal(meal.id, owner, wire, wireContext))
        dao.insertItem(exactItem.copy(productId = product.id, snapshotJson = item.snapshotJson))
        dao.enqueue(OutboxEntity(operationId, owner, "meal", meal.id, "upsert", null, wire.canonical,
            Instant.now().toString(), "pending", "sync-v1", operation, wireContext))
        return true
    }

    suspend fun edit(id:String,grams:Double) {
        val current=ownerTransaction {requireNotNull(dao.meal(id,owner))}
        require(!current.meal.deleted && current.items.size==1)
        editItem(id,current.items.single().id,grams)
    }

    suspend fun addRation(rationId: String, quantities: Map<String, Double>, type: MealType, date: LocalDate,
        id: String = UUID.randomUUID().toString(), exactQuantities: Map<String, String> = emptyMap()) = ownerTransaction {
        if (dao.meal(id, owner) != null) return@ownerTransaction
        val ration = requireNotNull(dao.ration(rationId))
        require(quantities.isNotEmpty() && quantities.keys.all { key -> ration.components.any { it.id == key } })
        val selection = mreCatalogue.value.selectionFor(ration.ration.catalogJson)
        require(selection == null || selection.accepts(quantities.keys.map { key -> ration.components.single { it.id == key }.position }.toSet()))
        require(exactQuantities.keys.all { it in quantities })
        val zone = ZoneId.systemDefault()
        val meal = MealEntity(id, owner, date.toString(), date.atTime(LocalTime.now()).atZone(zone).toInstant().truncatedTo(java.time.temporal.ChronoUnit.MICROS).toString(),
            zone.id, type.name, rationId = ration.ration.id, rationName = ration.ration.name)
        val items = ration.components.sortedBy { it.position }.mapNotNull { component ->
            val grams = quantities[component.id] ?: return@mapNotNull null
            require(grams.isFinite() && grams > 0 && grams <= Nutrients.MAX_GRAMS && grams <= component.packageGrams)
            val amountText = checkedAmount(grams, exactQuantities[component.id])
            require(BigDecimal(amountText) <= BigDecimal(component.quantityText ?: ContractDecimal.canonical(BigDecimal.valueOf(component.packageGrams))))
            val product = requireNotNull(dao.product(component.productId, owner))
            MealItemEntity(UUID.randomUUID().toString(), id, product.id, product.name, grams,
                product.kcal, product.protein, product.fat, product.carbs, component.id,
                snapshot(product, amountText, component.quantityUnit),
                // The legacy demo uses zero-based ordinals; E2 uses positive contract positions.
                rationComponentPosition = (if (ration.ration.catalogJson == null) component.position + 1 else component.position)
                    .also { require(it > 0) })
        }
        if (saveCanonicalCatalogMeal(meal, items, ration.ration)) return@ownerTransaction
        dao.insertMeal(meal)
        items.forEach { dao.insertItem(it) }
        enqueue(meal, items, "create")
    }

    /** An unmatched source ingredient is an explicit manual entry, never its comparison profile. */
    suspend fun addUncertainMre(rationId: String, locator: String, input: MreManualInput,
        type: MealType, date: LocalDate, id: String = UUID.randomUUID().toString()) = ownerTransaction {
        if (dao.meal(id, owner) != null) return@ownerTransaction
        input.validate()
        val ration = requireNotNull(dao.ration(rationId))
        val policy = requireNotNull(mreCatalogue.value.selectionFor(ration.ration.catalogJson))
        val ingredient = policy.missing.single { it.locator == locator && !it.equipment }
        val name = "${ration.ration.name} · ${ingredient.name} · dane własne"
        val zone = ZoneId.systemDefault()
        val time = date.atTime(LocalTime.now()).atZone(zone).toInstant().truncatedTo(java.time.temporal.ChronoUnit.MICROS).toString()
        val wire = ManualMealWire.create(name, UUID.randomUUID().toString(), input.amount, "g", input.nutrition,
            time, zone.id, type.name.lowercase(java.util.Locale.ROOT), CanonicalMealRows.schema(context))
        val binding = db.bootstrapDao().binding(owner)?.takeIf {
            !it.requiresRecovery && db.ownerDao().byScope(owner)?.kind == "account"
        }
        if (binding != null) {
            val contextId = CanonicalMealRows.context(binding)
            val operationId = UUID.randomUUID().toString()
            val operation = MealWire.operation(operationId, id, binding.syncEpoch, null, wire.canonical, CanonicalMealRows.schema(context))
            dao.insertMeal(CanonicalMealRows.meal(id, owner, wire, contextId))
            CanonicalMealRows.items(id, wire).forEach { dao.insertItem(it) }
            dao.enqueue(OutboxEntity(operationId, owner, "meal", id, "upsert", null, wire.canonical,
                Instant.now().toString(), "pending", "sync-v1", operation, contextId))
        } else {
            val meal = MealEntity(id, owner, date.toString(), time, zone.id, type.name)
            // Legacy/import preserves nullable cells; exact wire is the local calculator authority.
            val item = CanonicalMealRows.items(id, wire).single()
            dao.insertMeal(meal)
            dao.insertItem(item)
            enqueue(meal, listOf(item), "create")
        }
    }

    /** Catalogue consumption keeps the local package/source snapshot and queues only the Meal. */
    private suspend fun saveCanonicalCatalogMeal(meal: MealEntity, items: List<MealItemEntity>,
        ration: RationEntity? = null): Boolean {
        if (items.any { it.snapshotJson == null } || (ration != null && ration.catalogJson == null) ||
            db.ownerDao().byScope(owner)?.kind != "account") return false
        val binding = db.bootstrapDao().binding(owner) ?: return false
        if (binding.requiresRecovery) return false
        val schema = CanonicalMealRows.schema(context)
        val operationId = UUID.randomUUID().toString()
        val prepared = try {
            val parts = items.map { item ->
                val snapshot = StrictJson.read(checkNotNull(item.snapshotJson).toByteArray(Charsets.UTF_8))
                if (snapshot.has("private_product")) return false // Preserve private local precision; never invent catalogue provenance.
                val product = snapshot.getJSONObject("product")
                require(item.productId == CatalogStore.recordId("product", product.getString("product_id"), product.getInt("revision")))
                CatalogMealWire.Part(item.id, checkNotNull(item.snapshotJson), item.rationComponentPosition)
            }
            val wire = CatalogMealWire.create(ration?.name ?: items.single().productName, parts, ration?.catalogJson,
                meal.occurredAt, meal.zoneId, meal.mealType.lowercase(java.util.Locale.ROOT), schema)
            if (wire.json().getString("local_date") != meal.localDate) return false
            wire to MealWire.operation(operationId, meal.id, binding.syncEpoch, null, wire.canonical, schema)
        } catch (_: SyncWireException) {
            // Preserve quantities beyond wire-v1 precision in the existing local format.
            return false
        }
        val (wire, operation) = prepared
        val wireContext = CanonicalMealRows.context(binding)
        dao.insertMeal(CanonicalMealRows.meal(meal.id, owner, wire, wireContext)
            .copy(rationId = meal.rationId, rationName = meal.rationName))
        val wireItems = CanonicalMealRows.items(meal.id, wire).associateBy { it.id }
        items.forEach { item -> dao.insertItem(item.copy(wirePayload = wireItems.getValue(item.id).wirePayload)) }
        dao.enqueue(OutboxEntity(operationId, owner, "meal", meal.id, "upsert", null, wire.canonical,
            Instant.now().toString(), "pending", "sync-v1", operation, wireContext))
        return true
    }

    suspend fun editItem(id:String,itemId:String,grams:Double,amountText:String?=null) {
        require(grams.isFinite() && grams>0 && grams<=Nutrients.MAX_GRAMS)
        val text=checkedAmount(grams,amountText)
        if(canonicalEditor().change(id,itemId,text))return
        ownerTransaction {
        require(grams.isFinite() && grams > 0 && grams <= Nutrients.MAX_GRAMS)
        val current = requireNotNull(dao.meal(id, owner))
        check(current.meal.wirePayload==null) {"Meal representation changed; retry edit"}
        require(!current.meal.deleted)
        val meal = current.meal.copy(localRevision = current.meal.localRevision + 1)
        val oldItem = current.items.single { it.id == itemId }
        val item = oldItem.withAmount(checkedAmount(grams, amountText))
        dao.updateMeal(meal)
        dao.updateItem(item)
        enqueue(meal, current.items.map { if (it.id == itemId) item else it }, "update")
        }
    }

    suspend fun correctIngredient(id:String,itemId:String,input:MealIngredientInput) {
        input.validate()
        if(canonicalEditor().change(id,itemId,ingredient=input))return
        ownerTransaction {
            val current=requireNotNull(dao.meal(id,owner));require(!current.meal.deleted)
            check(current.meal.wirePayload==null) {"Meal representation changed; retry correction"}
            val prior=current.items.single {it.id==itemId}
            val position=prior.rationComponentPosition?.takeIf {input.name==prior.productName}
            val item=prior.copy(productName=input.name,grams=input.amount.toDouble(),
                wirePayload=StrictJson.canonical(MealWire.manualIngredient(itemId,input,position?:JSONObject.NULL)),
                rationComponentPosition=position,snapshotJson=prior.sourceSnapshot())
            val meal=current.meal.copy(localRevision=Math.addExact(current.meal.localRevision,1))
            dao.updateMeal(meal);dao.updateItem(item)
            enqueue(meal,current.items.map {if(it.id==itemId)item else it},"update")
        }
    }

    /** Manual ingredient in an existing meal; it does not create/publish a product. */
    suspend fun addIngredient(id:String,input:MealIngredientInput,itemId:String=UUID.randomUUID().toString()) {
        input.validate()
        if(canonicalEditor().change(id,itemId,ingredient=input,add=true))return
        ownerTransaction {
            val current=requireNotNull(dao.meal(id,owner));require(!current.meal.deleted)
            check(current.meal.wirePayload==null) {"Meal representation changed; retry addition"}
            val item=MealItemEntity(itemId,id,null,input.name,input.amount.toDouble(),input.nutrition.energy?.toDouble(),
                input.nutrition.protein?.toDouble(),input.nutrition.fat?.toDouble(),input.nutrition.carbs?.toDouble(),
                wirePayload=StrictJson.canonical(MealWire.manualIngredient(itemId,input)))
            val meal=current.meal.copy(localRevision=Math.addExact(current.meal.localRevision,1))
            dao.updateMeal(meal);dao.insertItem(item)
            enqueue(meal,current.items+item,"update")
        }
    }

    suspend fun removeItem(id:String,itemId:String) {
        if(canonicalEditor().change(id,itemId,remove=true))return
        ownerTransaction {
        val current = requireNotNull(dao.meal(id, owner))
        check(current.meal.wirePayload==null) {"Meal representation changed; retry removal"}
        require(!current.meal.deleted)
        val item = current.items.single { it.id == itemId }
        if (current.items.size == 1) { delete(id); return@ownerTransaction }
        val meal = current.meal.copy(localRevision = current.meal.localRevision + 1)
        dao.updateMeal(meal)
        dao.removeItem(item)
        enqueue(meal, current.items.filterNot { it.id == itemId }, "update")
        }
    }

    suspend fun delete(id:String) {
        if(canonicalEditor().change(id))return
        ownerTransaction {
        val current = requireNotNull(dao.meal(id, owner))
        check(current.meal.wirePayload==null) {"Meal representation changed; retry deletion"}
        if (current.meal.deleted) return@ownerTransaction
        val meal = current.meal.copy(deleted = true, localRevision = current.meal.localRevision + 1)
        dao.updateMeal(meal)
        enqueue(meal, current.items, "delete")
        }
    }

    suspend fun setGoal(kcal: Double, protein: Double?, fat: Double?, carbs: Double?, id: String = UUID.randomUUID().toString()) =
        saveGoal(kcal, protein, fat, carbs, id, null, null)

    suspend fun setCalculatedGoal(estimate: MaintenanceEstimate, kcal: Double, protein: Double?, fat: Double?, carbs: Double?,
        aim: DietAim, qualifiedForV1: Boolean, id: String = UUID.randomUUID().toString()) {
        require(qualifiedForV1) { "Confirm calculator scope before saving" }
        val validated=MaintenanceEstimate.read(estimate.stored())
        saveGoal(kcal, protein, fat, carbs, id, validated, aim)
    }

    private suspend fun saveGoal(kcal: Double, protein: Double?, fat: Double?, carbs: Double?, id: String,
        estimate: MaintenanceEstimate?, selectedAim: DietAim?) = ownerTransaction {
        require(kcal.isFinite() && kcal > 0 && kcal <= 20_000)
        listOfNotNull(protein, fat, carbs).forEach { require(it.isFinite() && it >= 0 && it <= 5000) }
        val today = LocalDate.now().toString()
        dao.goalById(owner, id)?.let { saved ->
            require(saved.validFrom == today && saved.kcal == kcal && saved.protein == protein && saved.fat == fat && saved.carbs == carbs &&
                saved.estimateJson == estimate?.stored())
            return@ownerTransaction
        }
        val existing = canonicalDomains().goalPredecessor(dao.goalOn(owner, today))
        val sequence = Math.addExact(dao.goalSequence(owner), 1)
        val goal = GoalEntity(id, owner, today, kcal, protein, fat, carbs, sequence, Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS).toString(), ZoneId.systemDefault().id,
            if (existing == null) "user_decision" else "history_correction", existing?.id, estimate?.stored())
        dao.saveGoal(goal)
        if (canonicalDomains().goal(goal, existing, selectedAim)) return@ownerTransaction
        // Capture the intent of this decision now; future import must not infer historical aim
        // from a later profile. Older legacy payloads remain untouched and may need a decision.
        val profile = dao.currentProfile(owner)
        val goalType: Any = when (selectedAim?.name ?: profile?.dietAim) {
            DietAim.REDUCE.name -> "reduce"; DietAim.MAINTAIN.name -> "maintain"; DietAim.SURPLUS.name -> "gain"
            else -> JSONObject.NULL
        }
        val payload = JSONObject().put("id", goal.id).put("valid_from", today).put("kcal", kcal)
            .put("goal_type", goalType).put("activity_class", estimate?.input?.activity?.name ?: profile?.activityClass ?: JSONObject.NULL)
            .put("estimate",estimate?.json() ?: JSONObject.NULL)
            .put("protein", protein ?: JSONObject.NULL).put("fat", fat ?: JSONObject.NULL).put("carbs", carbs ?: JSONObject.NULL)
            .put("decided_at", goal.decidedAt).put("zone_id", goal.zoneId).put("reason", goal.reason)
            .put("correction_of", goal.correctionOf ?: JSONObject.NULL).put("local_timeline_base", sequence - 1)
        dao.enqueue(OutboxEntity(UUID.randomUUID().toString(), owner, "goal", goal.id,
            "create", null, payload.toString(), Instant.now().toString()))
    }

    suspend fun addCustomProduct(draft: CustomProductDraft, grams: Double, type: MealType, date: LocalDate,
        mealId: String = UUID.randomUUID().toString(), productId: String = UUID.randomUUID().toString()) = ownerTransaction {
        if (dao.meal(mealId, owner) != null) return@ownerTransaction
        draft.validate()
        require(grams.isFinite() && grams > 0 && grams <= Nutrients.MAX_GRAMS)
        val product = ProductEntity(productId, draft.name.trim(), normalizeSearch(draft.name), draft.kcal, draft.protein,
            draft.fat, draft.carbs, grams, "Własny produkt", draft.source.trim(), 0, owner)
        dao.insertProduct(product)
        if (!canonicalDomains().product(product)) enqueueLocal("product_draft", productId, "create", JSONObject().put("id", productId).put("name", product.name)
            .put("basis", "100 g").put("kcal", product.kcal).put("protein", product.protein ?: JSONObject.NULL)
            .put("fat", product.fat ?: JSONObject.NULL).put("carbs", product.carbs ?: JSONObject.NULL).put("source", product.source))
        db.domainSyncDao().local(owner, "product_draft", productId)?.wirePayload?.let {
            db.serverDiaryDao().update(product.copy(wirePayload = it))
        }
        add(productId, grams, type, date, mealId)
    }

    suspend fun setProfile(nickname: String, heightCm: Double, activity: ActivityClass, aim: DietAim) = ownerTransaction {
        require(nickname.trim().length in 2..40 && heightCm.isFinite() && heightCm in 80.0..250.0)
        val old = dao.currentProfile(owner)
        val profile = ProfileEntity(old?.id ?: UUID.randomUUID().toString(), owner, nickname.trim(), heightCm,
            activity.name, aim.name, old?.zoneId ?: ZoneId.systemDefault().id, (old?.localRevision ?: 0) + 1)
        dao.saveProfile(profile)
        if (!canonicalDomains().profile(profile, old == null)) enqueueLocal("profile", profile.id, if (old == null) "create" else "update", JSONObject().put("id", profile.id)
            .put("nickname", profile.nickname).put("height_cm", heightCm).put("activity_class", activity.name)
            .put("diet_aim", aim.name).put("zone_id", profile.zoneId).put("local_revision", profile.localRevision))
    }

    /** Retiring a profile preserves its canonical identity/outbox as evidence for delete/recreate. */
    suspend fun deleteProfile() = ownerTransaction {
        val old = dao.currentProfile(owner) ?: return@ownerTransaction
        if (!canonicalDomains().save("profile", old.id, null, false))
            enqueueLocal("profile", old.id, "delete", JSONObject().put("id", old.id))
        db.serverDiaryDao().delete(old)
    }

    suspend fun editCustomProduct(id: String, draft: CustomProductDraft) = ownerTransaction {
        draft.validate()
        val old = requireNotNull(dao.product(id, owner))
        require(old.ownerScope == owner && old.catalogJson == null)
        val fresh = old.copy(name = draft.name.trim(), searchName = normalizeSearch(draft.name),
            kcal = draft.kcal, protein = draft.protein, fat = draft.fat, carbs = draft.carbs, source = draft.source.trim())
        val canonical = canonicalDomains().product(fresh, false)
        if (!canonical) enqueueLocal("product_draft", id, "update", JSONObject().put("id", id).put("name", fresh.name)
                .put("kcal", fresh.kcal).put("protein", fresh.protein ?: JSONObject.NULL)
                .put("fat", fresh.fat ?: JSONObject.NULL).put("carbs", fresh.carbs ?: JSONObject.NULL).put("source", fresh.source))
        val wire = if (canonical) db.domainSyncDao().local(owner, "product_draft", id)?.wirePayload else null
        db.serverDiaryDao().update(fresh.copy(wirePayload = wire))
    }

    suspend fun deleteCustomProduct(id: String) = ownerTransaction {
        val old = requireNotNull(dao.product(id, owner))
        require(old.ownerScope == owner && old.catalogJson == null)
        if (!canonicalDomains().save("product_draft", id, null, false))
            enqueueLocal("product_draft", id, "delete", JSONObject().put("id", id))
        db.serverDiaryDao().delete(old) // Consumption already owns a separate immutable nutrient snapshot.
    }

    suspend fun setProfileAndActivityGoal(nickname: String, heightCm: Double, activity: ActivityClass, aim: DietAim) = ownerTransaction {
        val previousProfile = dao.currentProfile(owner)
        val goal = dao.goal(owner, LocalDate.now().toString()).first()
        val kcal = goal?.let { profileGoalCalories(it.kcal, previousProfile?.activityClass?.let(ActivityClass::valueOf),
            previousProfile?.dietAim?.let(DietAim::valueOf), activity, aim) }
        setProfile(nickname, heightCm, activity, aim)
        // A new account's absent goal is not the guest's demonstration target.
        // The user sets the first goal explicitly; profile editing remains independent.
        if (goal != null && kcal != null)
            setGoal(kcal, goal.protein, goal.fat, goal.carbs)
    }

    suspend fun addWeight(kg: Double, date: LocalDate, id: String = UUID.randomUUID().toString()) = ownerTransaction {
        require(kg.isFinite() && kg in 20.0..400.0 && date <= LocalDate.now())
        require(dao.weightOwner(id).let { it == null || it == owner }) { "Weight ID collision" }
        if (dao.weight(id, owner) != null) return@ownerTransaction
        val zone = ZoneId.systemDefault()
        val point = WeightEntity(id, owner, date.toString(), date.atTime(LocalTime.now()).atZone(zone).toInstant().toString(), zone.id, kg)
        if(canonicalWeights().create(point)) return@ownerTransaction
        dao.saveWeight(point)
        enqueueWeight(point, "create")
    }

    suspend fun editWeight(id: String, kg: Double) {
        require(kg.isFinite() && kg in 20.0..400.0)
        if(canonicalWeights().change(id, kg)) return
        ownerTransaction {
            val old = requireNotNull(dao.weight(id, owner))
            require(!old.deleted)
            val point = old.copy(kg = kg, localRevision = old.localRevision + 1)
            dao.saveWeight(point)
            enqueueWeight(point, "update")
        }
    }

    suspend fun deleteWeight(id: String) {
        if(canonicalWeights().change(id)) return
        ownerTransaction {
            val old = requireNotNull(dao.weight(id, owner))
            if (old.deleted) return@ownerTransaction
            val point = old.copy(deleted = true, localRevision = old.localRevision + 1)
            dao.saveWeight(point)
            enqueueWeight(point, "delete")
        }
    }

    private suspend fun enqueueWeight(point: WeightEntity, action: String) = enqueueLocal("weight", point.id, action,
        JSONObject().put("id", point.id).put("kg", point.kg).put("local_date", point.localDate).put("occurred_at", point.occurredAt)
            .put("zone_id", point.zoneId).put("deleted", point.deleted).put("local_revision", point.localRevision))

    suspend fun setDayComplete(date: LocalDate, declared: Boolean) = ownerTransaction {
        require(date <= LocalDate.now())
        if (declared) {
            val meals = dao.day(owner, date.toString()).first()
            val items = meals.flatMap { it.items }
            require(completeDiary(true, items.size, items.map { it.consumed() }.total()))
        }
        val old = dao.currentDiaryDay(owner, date.toString())
        if (old?.declaredComplete == declared || (old == null && !declared)) return@ownerTransaction
        val status = DiaryDayEntity(old?.id ?: UUID.randomUUID().toString(), owner, date.toString(), declared, (old?.localRevision ?: 0) + 1)
        dao.saveDiaryDay(status)
        if (!canonicalDomains().day(status, dao.currentProfile(owner)?.zoneId ?: ZoneId.systemDefault().id, old == null)) enqueueLocal("diary_day", status.id, if (old == null) "create" else "update", JSONObject().put("id", status.id)
            .put("local_date", status.localDate).put("declared_complete", declared).put("local_revision", status.localRevision))
    }

    private suspend fun enqueueLocal(type: String, id: String, action: String, payload: JSONObject) {
        dao.enqueue(OutboxEntity(UUID.randomUUID().toString(), owner, type, id, action, null, payload.toString(), Instant.now().toString()))
    }

    private fun checkedAmount(projection: Double, text: String?): String {
        val amount = ContractDecimal.userQuantity(text ?: ContractDecimal.canonical(BigDecimal.valueOf(projection)), 12)
            ?: throw NutritionError("quantity_range")
        require(amount.toDouble() == projection) { "Quantity projection mismatch" }
        return ContractDecimal.canonical(amount)
    }

    private suspend fun snapshot(product: ProductEntity, amountText: String, unit: String): String? {
        val amount = ContractDecimal.userQuantity(amountText, 12) ?: throw NutritionError("quantity_range")
        product.wirePayload?.let { text ->
            PrivateProductWire.portion(text, ContractDecimal.canonical(amount), unit)
            return StrictJson.canonical(JSONObject().put("formula_version", NutritionV1.FORMULA)
                .put("private_product", StrictJson.read(text.toByteArray(Charsets.UTF_8)))
                .put("quantity", JSONObject().put("amount", ContractDecimal.canonical(amount)).put("unit", unit)))
        }
        val json = product.catalogJson ?: return null
        product.portion(ContractDecimal.canonical(amount), unit)
        val original = JSONObject(json)
        val sources = JSONArray()
        val sourceIds = mutableSetOf(original.getString("source_id"))
        original.optJSONObject("density_g_per_ml")?.let { sourceIds += it.getString("source_id") }
        sourceIds.sorted().forEach { id ->
            val source = requireNotNull(db.catalogDao().record(CatalogStore.recordId("source", id, 0)))
            sources.put(JSONObject(source.payloadJson))
        }
        return StrictJson.canonical(JSONObject().put("formula_version", NutritionV1.FORMULA).put("product", original)
            .put("quantity", JSONObject().put("amount", ContractDecimal.canonical(amount)).put("unit", unit)).put("sources", sources))
    }

    private suspend fun enqueue(meal: MealEntity, items: List<MealItemEntity>, action: String) {
        val payload = JSONObject().put("id", meal.id).put("local_date", meal.localDate).put("occurred_at", meal.occurredAt)
            .put("zone_id", meal.zoneId).put("meal_type", meal.mealType).put("local_revision", meal.localRevision).put("deleted", meal.deleted)
            .put("ration_id", meal.rationId ?: JSONObject.NULL).put("ration_name", meal.rationName ?: JSONObject.NULL)
        val rows = JSONArray()
        items.forEach { item ->
            rows.put(JSONObject().put("id", item.id).put("product_id", item.productId).put("product_name", item.productName)
                .put("grams", item.grams).put("kcal_per_100", item.kcalPer100 ?: JSONObject.NULL)
                .put("ration_component_id", item.rationComponentId ?: JSONObject.NULL)
                .put("ration_component_position", item.rationComponentPosition ?: JSONObject.NULL)
                .put("exact_snapshot", item.snapshotJson?.let(::JSONObject) ?: JSONObject.NULL)
                .put("wirePayload",item.wirePayload?:JSONObject.NULL)
                .put("protein_per_100", item.proteinPer100 ?: JSONObject.NULL)
                .put("fat_per_100", item.fatPer100 ?: JSONObject.NULL).put("carbs_per_100", item.carbsPer100 ?: JSONObject.NULL))
        }
        payload.put("items", rows)
        dao.enqueue(OutboxEntity(UUID.randomUUID().toString(), meal.ownerScope, "meal", meal.id, action,
            meal.serverRevision.takeIf { it > 0 }, payload.toString(), Instant.now().toString()))
    }
}
