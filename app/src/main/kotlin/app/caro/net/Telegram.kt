package app.caro.net

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** The few Telegram Bot API calls the emergency button needs (the bot token never leaves the phone except to Telegram). */
class Telegram(private val token: String) {
    private fun url(m: String) = "https://api.telegram.org/bot$token/$m"

    suspend fun sendText(chat: String, text: String) {
        Http.post(url("sendMessage"), buildJsonObject { put("chat_id", chat); put("text", text) }.toString())
    }

    /** Starts a live location that Telegram shows moving on a map for [seconds]; returns the message id to update. */
    suspend fun sendLiveLocation(chat: String, lat: Double, lon: Double, seconds: Int, accuracyM: Double?): Long? {
        val r = Http.post(url("sendLocation"), buildJsonObject {
            put("chat_id", chat); put("latitude", lat); put("longitude", lon); put("live_period", seconds.coerceIn(60, 86_400))
            accuracyM?.let { put("horizontal_accuracy", it.coerceIn(0.0, 1500.0)) }
        }.toString())
        return Http.json.parseToJsonElement(r).jsonObject["result"]?.jsonObject?.get("message_id")?.jsonPrimitive?.longOrNull
    }

    suspend fun updateLiveLocation(chat: String, messageId: Long, lat: Double, lon: Double, accuracyM: Double?) {
        runCatching {
            Http.post(url("editMessageLiveLocation"), buildJsonObject {
                put("chat_id", chat); put("message_id", messageId); put("latitude", lat); put("longitude", lon)
                accuracyM?.let { put("horizontal_accuracy", it.coerceIn(0.0, 1500.0)) }
            }.toString())
        }.onFailure { if (!(it.message ?: "").contains("not modified")) throw it }
    }

    suspend fun stopLiveLocation(chat: String, messageId: Long) {
        runCatching { Http.post(url("stopMessageLiveLocation"), buildJsonObject { put("chat_id", chat); put("message_id", messageId) }.toString()) }
    }

    /** After you send any message to your bot (or add it to a group), this finds that chat's id and name. */
    suspend fun findChats(): List<Pair<String, String>> {
        val r = Http.get(url("getUpdates"))
        return Http.json.parseToJsonElement(r).jsonObject["result"]?.jsonArray.orEmpty().mapNotNull { u ->
            val msg = (u.jsonObject["message"] ?: u.jsonObject["my_chat_member"] ?: u.jsonObject["channel_post"])?.jsonObject ?: return@mapNotNull null
            val chat = msg["chat"]?.jsonObject ?: return@mapNotNull null
            val id = chat["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val name = chat["title"]?.jsonPrimitive?.contentOrNull ?: listOfNotNull(chat["first_name"]?.jsonPrimitive?.contentOrNull, chat["last_name"]?.jsonPrimitive?.contentOrNull).joinToString(" ")
            id to name.ifBlank { id }
        }.distinctBy { it.first }
    }
}
