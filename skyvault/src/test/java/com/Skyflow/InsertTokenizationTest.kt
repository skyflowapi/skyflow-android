package com.Skyflow

import Skyflow.*
import Skyflow.collect.client.CollectAPICallback
import Skyflow.core.APIClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Insert must get tokens from the POST itself (no batched GET) and keep the public response shape. */
@RunWith(RobolectricTestRunner::class)
class InsertTokenizationTest {
    private var success: JSONObject? = null
    private var failure: JSONObject? = null

    private fun callback(options: InsertOptions) = CollectAPICallback(
        APIClient("vid", "https://v.example.com/v1/vaults/", AccessTokenProvider(), LogLevel.ERROR),
        JSONObject("""{"records":[{"table":"cards","fields":{"card_number":"4111111111111111"}},{"table":"persons","fields":{"name":"john"}}]}"""),
        object : Callback {
            override fun onSuccess(responseBody: Any) { success = responseBody as JSONObject }
            override fun onFailure(exception: Any) { failure = exception as JSONObject }
        },
        options, LogLevel.ERROR
    )

    private fun sentRecords(options: InsertOptions): List<JSONObject> {
        val buffer = Buffer()
        callback(options).buildRequest("Bearer x").body!!.writeTo(buffer)
        val records = JSONObject(buffer.readUtf8()).getJSONArray("records")
        return (0 until records.length()).map { records.getJSONObject(it) }
    }

    private fun respond(options: InsertOptions, code: Int, body: String) {
        val callback = callback(options)
        callback.verifyResponse(
            Response.Builder().request(callback.buildRequest("Bearer x")).protocol(Protocol.HTTP_1_1)
                .code(code).message("m").header("x-request-id", "rid")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        )
    }

    private fun assertRecords(expected: String) {
        val records = success!!.getJSONArray("records")
        val want = JSONArray(expected)
        assertEquals(want.length(), records.length())
        for (i in 0 until want.length()) {
            assertEquals(toMap(want.getJSONObject(i)), toMap(records.getJSONObject(i)))
        }
    }

    private fun toMap(json: JSONObject): Map<String, Any> = json.keys().asSequence().associateWith {
        val value = json.get(it)
        if (value is JSONObject) toMap(value) else value
    }

    @Test
    fun tokensRequestedOnPostWithoutGet() {
        val sent = sentRecords(InsertOptions(true))
        assertEquals(2, sent.size)
        assertTrue(sent.all { it["method"] == "POST" && it["tokenization"] == true })
    }

    @Test
    fun upsertRequestsTokensOnPostWithoutGet() {
        val upsert = JSONArray("""[{"table":"cards","column":"card_number"}]""")
        val sent = sentRecords(InsertOptions(true, upsert))
        assertEquals(2, sent.size)
        assertTrue(sent.all { it["method"] == "POST" && it["tokenization"] == true })
        assertEquals(listOf("card_number", ""), sent.map { it["upsert"] })
    }

    @Test
    fun tokensFalseDoesNotRequestTokenization() {
        val sent = sentRecords(InsertOptions(false))
        assertEquals(2, sent.size)
        assertFalse(sent.any { it.has("tokenization") })
    }

    @Test
    fun tokensTrueKeepsPublicResponseShape() {
        respond(InsertOptions(true), 200, """{"vaultID":"vid","responses":[{"records":[{"skyflow_id":"id-1","tokens":{"card_number":"tok-1"}}]},{"records":[{"skyflow_id":"id-2","tokens":{"name":"tok-2"}}]}]}""")
        assertRecords("""[{"table":"cards","fields":{"skyflow_id":"id-1","card_number":"tok-1"}},{"table":"persons","fields":{"skyflow_id":"id-2","name":"tok-2"}}]""")
    }

    @Test
    fun missingOrNullTokensStillReturnSkyflowId() {
        respond(InsertOptions(true), 200, """{"responses":[{"records":[{"skyflow_id":"id-1","tokens":null}]},{"records":[{"skyflow_id":"id-2"}]}]}""")
        assertRecords("""[{"table":"cards","fields":{"skyflow_id":"id-1"}},{"table":"persons","fields":{"skyflow_id":"id-2"}}]""")
    }

    @Test
    fun nestedTokensStayNested() {
        respond(InsertOptions(true), 200, """{"responses":[{"records":[{"skyflow_id":"id-1","tokens":{"card":{"number":"tok-1","holder":{"first":"tok-f"}}}}]},{"records":[{"skyflow_id":"id-2","tokens":{"name":"tok-2"}}]}]}""")
        assertRecords("""[{"table":"cards","fields":{"skyflow_id":"id-1","card":{"number":"tok-1","holder":{"first":"tok-f"}}}},{"table":"persons","fields":{"skyflow_id":"id-2","name":"tok-2"}}]""")
    }

    @Test
    fun shortResponseReturnsOnlyRecordsReceived() {
        respond(InsertOptions(true), 200, """{"responses":[{"records":[{"skyflow_id":"id-1","tokens":{"card_number":"tok-1"}}]}]}""")
        assertRecords("""[{"table":"cards","fields":{"skyflow_id":"id-1","card_number":"tok-1"}}]""")
    }

    @Test
    fun malformedEntryIsReportedAsErrorNotCrash() {
        respond(InsertOptions(true), 200, """{"responses":[{"records":[]},{}]}""")
        assertEquals(null, success)
        val error = failure!!.getJSONArray("errors").getJSONObject(0).getJSONObject("error")
        assertEquals(500, error.getInt("code"))
    }

    @Test
    fun tokensFalseKeepsPublicResponseShape() {
        respond(InsertOptions(false), 200, """{"responses":[{"records":[{"skyflow_id":"id-1"}]},{"records":[{"skyflow_id":"id-2"}]}]}""")
        assertRecords("""[{"table":"cards","skyflow_id":"id-1"},{"table":"persons","skyflow_id":"id-2"}]""")
    }

    @Test
    fun errorShapeUnchanged() {
        respond(InsertOptions(true), 403, """{"error":{"message":"forbidden"}}""")
        val error = failure!!.getJSONArray("errors").getJSONObject(0).getJSONObject("error")
        assertEquals(403, error.getInt("code"))
        assertEquals("forbidden - requestId : rid", error.getString("description"))
    }
}
