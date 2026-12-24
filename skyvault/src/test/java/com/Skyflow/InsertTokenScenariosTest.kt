package com.Skyflow

import Skyflow.*
import Skyflow.Callback
import Skyflow.composable.*
import Skyflow.get.GetOptions
import android.app.Activity
import android.util.Base64
import android.widget.LinearLayout
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkAll
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

/**
 * Runs insert, upsert and update with tokens on and off through client.insert(), Collect and
 * Composable. Network calls go to [FakeVault], so these tests check the SDK, not the backend.
 */
@RunWith(RobolectricTestRunner::class)
class InsertTokenScenariosTest {

    /** In-memory vault: `cards` has a unique `card_number`, `people` has no unique column. */
    private class FakeVault(val insertTokens: Boolean, val readTokens: Boolean) {
        class Row(val id: String, val table: String, val fields: MutableMap<String, String>)
        class Failure(val code: Int, message: String) : Exception(message)

        val rows = mutableListOf<Row>()
        val operations = mutableListOf<JSONObject>()
        val methods = mutableListOf<String>()

        fun token(column: String, value: String) = "tok:$column:${clean(value)}"
        fun cards() = rows.filter { it.table == "cards" }
        private fun clean(value: String) = value.replace(" ", "")
        private fun map(json: JSONObject) = json.keys().asSequence().associateWith { json.getString(it) }
        private fun tokens(fields: Map<String, String>) = JSONObject(fields.mapValues { token(it.key, it.value) })
        private fun forbidden(): Nothing = throw Failure(403, "Insufficient permissions")

        fun add(vararg fields: Pair<String, String>) =
            Row("id-${rows.size + 1}", "cards", mutableMapOf(*fields)).also { rows.add(it) }

        fun handle(request: Request): Response {
            methods.add(request.method)
            val body = request.body?.let { b -> Buffer().also { b.writeTo(it) }.readUtf8() }
            val (code, json) = try {
                200 to when (request.method) {
                    "POST" -> batch(JSONObject(body!!).getJSONArray("records"))
                    "PUT" -> update(request.url.pathSegments.last(), JSONObject(body!!))
                    else -> read(request)
                }
            } catch (e: Failure) {
                e.code to JSONObject().put("error", JSONObject().put("message", e.message))
            }
            return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("m")
                .header("x-request-id", "rid").body(json.toString().toResponseBody("application/json".toMediaType())).build()
        }

        private fun batch(items: JSONArray): JSONObject {
            val responses = JSONArray()
            for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                operations.add(item)
                // Any GET in the batch needs the read permission. The rows before it stay saved.
                if (item.getString("method") != "POST") { if (!readTokens) forbidden() else continue }
                val wantsTokens = item.optBoolean("tokenization")
                if (wantsTokens && !insertTokens) forbidden()
                val fields = map(item.getJSONObject("fields"))
                val saved = rows.find { it.table == item.getString("tableName") && it.fields["card_number"] != null &&
                    clean(it.fields["card_number"]!!) == fields["card_number"]?.let(::clean) }
                val row = when {
                    saved == null -> Row("id-${rows.size + 1}", item.getString("tableName"), fields.toMutableMap()).also { rows.add(it) }
                    item.optString("upsert") == "card_number" -> saved.also { it.fields.putAll(fields) }
                    else -> throw Failure(400, "a record with this value already exists")
                }
                val record = JSONObject().put("skyflow_id", row.id)
                if (wantsTokens) record.put("tokens", tokens(fields))
                responses.put(JSONObject().put("records", JSONArray().put(record)))
            }
            return JSONObject().put("vaultID", "vid").put("responses", responses)
        }

        private fun update(id: String, body: JSONObject): JSONObject {
            if (body.getBoolean("tokenization") && !insertTokens) forbidden()
            val row = rows.find { it.id == id } ?: throw Failure(404, "skyflow_id not found")
            val fields = map(body.getJSONObject("record").getJSONObject("fields"))
            row.fields.putAll(fields)
            return JSONObject().put("skyflow_id", id)
                .put("tokens", if (body.getBoolean("tokenization")) tokens(fields) else JSONObject.NULL)
        }

        private fun read(request: Request): JSONObject {
            if (request.url.queryParameter("tokenization") == "true" && !readTokens) forbidden()
            val row = rows.first { it.id == request.url.queryParameter("skyflow_ids") }
            return JSONObject().put("records", JSONArray().put(JSONObject().put("fields", tokens(row.fields).put("skyflow_id", row.id))))
        }
    }

    private enum class Via { INSERT, COLLECT, COMPOSABLE }
    private class Field(val column: String, val value: String, val id: String? = null)
    private class Result(val ok: Boolean, val body: JSONObject) {
        val records get() = body.optJSONArray("records").objects()
        val errorCodes get() = body.optJSONArray("errors").objects().map { it.getJSONObject("error").getInt("code") }
        private fun JSONArray?.objects() = if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }
    }

    private lateinit var activity: Activity
    private lateinit var vault: FakeVault
    private lateinit var client: Client

    private val number = "4111111111111111"
    private val number2 = "5555555555554444"
    private val upsertCards get() = JSONArray("""[{"table":"cards","column":"card_number"}]""")
    private val card = arrayOf(Field("card_number", number), Field("name", "john"), Field("expiry", "2030"))
    private val cardAndNewName = arrayOf(Field("card_number", number), Field("name", "jane"))

    @Before
    fun setup() {
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        mockkConstructor(OkHttpClient::class)
        every { anyConstructed<OkHttpClient>().newCall(any()) } answers {
            val request = firstArg<Request>()
            mockk<Call>(relaxed = true).also { call ->
                every { call.enqueue(any()) } answers { firstArg<okhttp3.Callback>().onResponse(call, vault.handle(request)) }
            }
        }
    }

    @After
    fun tearDown() = unmockkAll()

    private fun useVault(insertTokens: Boolean = true, readTokens: Boolean = false) {
        vault = FakeVault(insertTokens, readTokens)
        val payload = Base64.encodeToString("""{"exp":"9999999999"}""".toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP)
        client = init(Configuration("vid", "https://v.example.com", object : TokenProvider {
            override fun getBearerToken(callback: Callback) = callback.onSuccess("h.$payload.s")
        }, Options(LogLevel.ERROR, Env.DEV)))
    }

    private fun call(block: (Callback) -> Unit): Result {
        var result: Result? = null
        block(object : Callback {
            override fun onSuccess(responseBody: Any) { result = Result(true, responseBody as JSONObject) }
            override fun onFailure(exception: Any) { result = Result(false, exception as JSONObject) }
        })
        return result ?: throw AssertionError("no callback")
    }

    private fun records(vararg rows: Pair<String, Array<Field>>) = JSONObject().put("records", JSONArray(rows.map { (table, fields) ->
        JSONObject().put("table", table).put("fields", JSONObject(fields.associate { it.column to it.value }))
    }))

    private fun insert(records: JSONObject, options: InsertOptions = InsertOptions()) = call { client.insert(records, options, it) }

    private fun collect(via: Via, options: CollectOptions?, vararg fields: Field): Result {
        fun input(f: Field) = CollectElementInput("cards", f.column,
            if (f.column == "card_number") SkyflowElementType.CARD_NUMBER else SkyflowElementType.INPUT_FIELD, label = f.column, skyflowID = f.id)
        val parent = LinearLayout(activity).also { activity.setContentView(it) }
        return if (via == Via.COMPOSABLE) {
            val container = client.container(ContainerType.COMPOSABLE, activity, ContainerOptions(Array(fields.size) { 1 }))
            val elements = fields.map { container.create(activity, input(it)) }
            parent.addView(container.getComposableLayout())
            elements.forEachIndexed { i, e -> e.setValue(fields[i].value) }
            call { if (options == null) container.collect(it) else container.collect(it, options) }
        } else {
            val container = client.container(ContainerType.COLLECT)
            val elements = fields.map { container.create(activity, input(it)) }
            elements.forEach { parent.addView(it) }
            elements.forEachIndexed { i, e -> e.setValue(fields[i].value) }
            call { if (options == null) container.collect(it) else container.collect(it, options) }
        }
    }

    private fun send(via: Via, tokens: Boolean, upsert: Boolean, vararg fields: Field): Result {
        val upsertOption = if (upsert) upsertCards else null
        return if (via == Via.INSERT) insert(records("cards" to arrayOf(*fields)), InsertOptions(tokens, upsertOption))
        else collect(via, CollectOptions(tokens, null, upsertOption), *fields)
    }

    /** One record: exactly `table` + `fields` with skyflow_id and a token per column sent. */
    private fun assertTokens(record: JSONObject, id: String, fields: Array<Field>, table: String = "cards") {
        assertEquals(setOf("table", "fields"), record.keys().asSequence().toSet())
        assertEquals(table, record.getString("table"))
        val actual = record.getJSONObject("fields").let { f -> f.keys().asSequence().associateWith { f.getString(it) } }
        assertEquals(fields.associate { it.column to vault.token(it.column, it.value) } + ("skyflow_id" to id), actual)
    }

    private fun assertIdOnly(record: JSONObject, id: String) {
        assertEquals(setOf("table", "skyflow_id"), record.keys().asSequence().toSet())
        assertEquals("cards", record.getString("table"))
        assertEquals(id, record.getString("skyflow_id"))
    }

    private fun assertNoGet() {
        assertFalse("GET sent", "GET" in vault.methods)
        assertTrue("GET in batch", vault.operations.all { it.getString("method") == "POST" })
    }

    /** Checks one result: tokens, only skyflow_id, or 403 when tokens are asked for but not allowed. */
    private fun check(result: Result, tokens: Boolean, fields: Array<Field>, id: String = "id-1") {
        assertNoGet()
        if (tokens && !vault.insertTokens) {
            assertFalse(result.ok)
            assertEquals(listOf(403), result.errorCodes)
            assertTrue(result.records.isEmpty())
            return
        }
        assertTrue("failed: ${result.body}", result.ok)
        assertEquals(1, result.records.size)
        if (tokens) assertTokens(result.records[0], id, fields) else assertIdOnly(result.records[0], id)
        assertEquals(1, vault.cards().size)
    }

    // ---------- Insert, upsert and update for each combination of permissions ----------

    private fun forEachVia(insertTokens: Boolean, readTokens: Boolean, vararg via: Via = Via.values(), test: (Via) -> Unit) =
        via.forEach { useVault(insertTokens, readTokens); test(it) }

    private fun insertNew(insertTokens: Boolean, readTokens: Boolean, tokens: Boolean) = forEachVia(insertTokens, readTokens) {
        check(send(it, tokens, false, *card), tokens, card)
    }

    private fun upsertNew(insertTokens: Boolean, readTokens: Boolean, tokens: Boolean) = forEachVia(insertTokens, readTokens) {
        check(send(it, tokens, true, *card), tokens, card)
    }

    private fun upsertSaved(insertTokens: Boolean, readTokens: Boolean, tokens: Boolean) = forEachVia(insertTokens, readTokens) {
        val saved = vault.add("card_number" to number, "name" to "john", "expiry" to "2030")
        check(send(it, tokens, true, *cardAndNewName), tokens, cardAndNewName)
        if (insertTokens || !tokens) assertEquals("jane", saved.fields["name"])
        assertEquals("2030", saved.fields["expiry"])
    }

    private fun update(insertTokens: Boolean, readTokens: Boolean, tokens: Boolean) =
        forEachVia(insertTokens, readTokens, Via.COLLECT, Via.COMPOSABLE) {
            val saved = vault.add("card_number" to number, "name" to "john", "expiry" to "2030")
            val name = arrayOf(Field("name", "jane", saved.id))
            check(send(it, tokens, false, *name), tokens, name)
            assertEquals(listOf("PUT"), vault.methods)
        }

    // Tokens allowed on insert and on read.
    @Test fun allAllowed_insert_tokens() = insertNew(true, true, true)
    @Test fun allAllowed_insert_noTokens() = insertNew(true, true, false)
    @Test fun allAllowed_upsertNew_tokens() = upsertNew(true, true, true)
    @Test fun allAllowed_upsertNew_noTokens() = upsertNew(true, true, false)
    @Test fun allAllowed_upsertSaved_tokensOnlyForColumnsSent() = upsertSaved(true, true, true)
    @Test fun allAllowed_upsertSaved_noTokens() = upsertSaved(true, true, false)
    @Test fun allAllowed_update_tokens() = update(true, true, true)
    @Test fun allAllowed_update_noTokens() = update(true, true, false)

    // Tokens allowed on insert only: a follow-up GET would fail with 403.
    @Test fun insertOnly_insert_tokens() = insertNew(true, false, true)
    @Test fun insertOnly_insert_noTokens() = insertNew(true, false, false)
    @Test fun insertOnly_upsertNew_tokens() = upsertNew(true, false, true)
    @Test fun insertOnly_upsertNew_noTokens() = upsertNew(true, false, false)
    @Test fun insertOnly_upsertSaved_tokensOnlyForColumnsSent() = upsertSaved(true, false, true)
    @Test fun insertOnly_upsertSaved_noTokens() = upsertSaved(true, false, false)
    @Test fun insertOnly_update_tokens() = update(true, false, true)
    @Test fun insertOnly_update_noTokens() = update(true, false, false)

    // Tokens not allowed: 403 when tokens are asked for, otherwise success.
    @Test fun noneAllowed_insert_tokens() = insertNew(false, false, true)
    @Test fun noneAllowed_insert_noTokens() = insertNew(false, false, false)
    @Test fun noneAllowed_upsertNew_tokens() = upsertNew(false, false, true)
    @Test fun noneAllowed_upsertNew_noTokens() = upsertNew(false, false, false)
    @Test fun noneAllowed_upsertSaved_tokens() = upsertSaved(false, false, true)
    @Test fun noneAllowed_upsertSaved_noTokens() = upsertSaved(false, false, false)
    @Test fun noneAllowed_update_tokens() = update(false, false, true)
    @Test fun noneAllowed_update_noTokens() = update(false, false, false)

    // ---------- Extra checks ----------

    @Test
    fun tokensNotSet_returnsTokens() {
        useVault()
        check(insert(records("cards" to card)), true, card)
        useVault()
        check(insert(records("cards" to card), InsertOptions(upsert = upsertCards)), true, card)
        listOf(Via.COLLECT, Via.COMPOSABLE).forEach { via ->
            useVault()
            check(collect(via, null, *card), true, card)
            check(collect(via, CollectOptions(upsert = upsertCards), *cardAndNewName), true, cardAndNewName)
            val name = arrayOf(Field("name", "jack", "id-1"))
            check(collect(via, null, *name), true, name)
        }
    }

    @Test
    fun threeNewCards_eachGetsItsOwnTokensInOrder() {
        useVault()
        val cards = listOf(number to "ann", number2 to "bob", "4242424242424242" to "cat")
            .map { (n, name) -> arrayOf(Field("card_number", n), Field("name", name), Field("expiry", "2030")) }
        val result = insert(records(*cards.map { "cards" to it }.toTypedArray()))
        assertTrue(result.ok)
        assertEquals(3, result.records.size)
        cards.forEachIndexed { i, fields -> assertTokens(result.records[i], "id-${i + 1}", fields) }
        assertNoGet()
    }

    private fun twoTables(upsert: JSONArray?) {
        val email = arrayOf(Field("email", "a@example.com"))
        Via.values().forEach { via ->
            useVault()
            val result = if (via == Via.INSERT) insert(records("cards" to card, "people" to email), InsertOptions(true, upsert))
            else collect(via, CollectOptions(true, records("people" to email), upsert), *card)
            assertTrue("failed: ${result.body}", result.ok)
            assertEquals(2, result.records.size)
            val byTable = result.records.associateBy { it.getString("table") }
            val ids = vault.rows.associate { it.table to it.id }
            assertTokens(byTable["cards"]!!, ids["cards"]!!, card)
            assertTokens(byTable["people"]!!, ids["people"]!!, email, "people")
            val upsertColumns = vault.operations.associate { it.getString("tableName") to it.optString("upsert") }
            assertEquals(if (upsert == null) "" else "card_number", upsertColumns["cards"])
            assertEquals("", upsertColumns["people"])
            assertNoGet()
        }
    }

    @Test fun twoTables_eachGetsItsOwnTokens() = twoTables(null)
    @Test fun twoTables_upsertOnlyOnCards() = twoTables(upsertCards)

    @Test
    fun upsertSameValues_returnsAllTokensAndKeepsRow() = Via.values().forEach { via ->
        useVault()
        check(send(via, true, true, *card), true, card)
        check(send(via, true, true, *card), true, card)
    }

    @Test
    fun upsertNewAndSavedCardInOneCall() {
        useVault()
        val saved = vault.add("card_number" to number, "name" to "john", "expiry" to "2030")
        val fresh = arrayOf(Field("card_number", number2), Field("name", "ann"), Field("expiry", "2031"))
        val result = insert(records("cards" to fresh, "cards" to cardAndNewName), InsertOptions(true, upsertCards))
        assertTrue(result.ok)
        assertEquals(2, result.records.size)
        assertTokens(result.records[0], "id-2", fresh)
        assertTokens(result.records[1], saved.id, cardAndNewName)
        assertNoGet()
    }

    @Test
    fun duplicateCardWithoutUpsert_returns400() = Via.values().forEach { via ->
        useVault()
        vault.add("card_number" to number)
        val result = send(via, true, false, *card)
        assertFalse(result.ok)
        assertEquals(listOf(400), result.errorCodes)
        assertEquals(1, vault.rows.size)
    }

    @Test
    fun newAndDuplicateCardInOneCall_returns400ForWholeCall() {
        useVault()
        vault.add("card_number" to number)
        val result = insert(records("cards" to arrayOf(Field("card_number", number2)), "cards" to card))
        assertFalse(result.ok)
        assertEquals(listOf(400), result.errorCodes)
        assertTrue(result.records.isEmpty())
    }

    private fun getTokens(id: String) = call {
        client.get(JSONObject().put("records", JSONArray().put(JSONObject().put("table", "cards").put("ids", JSONArray().put(id)))), GetOptions(true), it)
    }

    @Test
    fun getWithTokens_stillNeedsReadPermission() {
        useVault()
        val result = getTokens(vault.add("name" to "john").id)
        assertFalse(result.ok)
        assertTrue(result.body.toString().contains("Insufficient permissions"))
        assertEquals(listOf("GET"), vault.methods)
    }

    @Test
    fun insertTokensMatchTokensFromGet() = Via.values().forEach { via ->
        useVault(readTokens = true)
        val inserted = send(via, true, false, *card).records[0].getJSONObject("fields")
        val read = getTokens(inserted.getString("skyflow_id")).records[0].getJSONObject("fields")
        card.forEach { assertEquals(read.getString(it.column), inserted.getString(it.column)) }
    }

    @Test
    fun insertAndUpdateTogether() = listOf(Via.COLLECT, Via.COMPOSABLE).forEach { via ->
        useVault()
        val saved = vault.add("card_number" to number2, "name" to "john")
        val name = Field("name", "jane", saved.id)
        val result = collect(via, CollectOptions(true), *card, name)
        assertTrue("failed: ${result.body}", result.ok)
        assertEquals(2, result.records.size)
        assertTokens(result.records[0], "id-2", card)
        assertTokens(result.records[1], saved.id, arrayOf(name))
        assertEquals(setOf("POST", "PUT"), vault.methods.toSet())
        assertNoGet()
    }

    @Test
    fun insertAndUpdateWithWrongId_returnsSavedRecordAndError() = listOf(Via.COLLECT, Via.COMPOSABLE).forEach { via ->
        useVault()
        val result = collect(via, CollectOptions(true), *card, Field("name", "jane", "wrong-id"))
        assertFalse(result.ok)
        assertEquals(1, result.records.size)
        assertTokens(result.records[0], "id-1", card)
        assertEquals(listOf(404), result.errorCodes)
    }

    @Test
    fun additionalFieldsForSameTable_areInsertedAsOneRecord() = listOf(Via.COLLECT, Via.COMPOSABLE).forEach { via ->
        useVault()
        val expiry = records("cards" to arrayOf(card[2]))
        check(collect(via, CollectOptions(true, expiry), card[0], card[1]), true, card)
    }
}
