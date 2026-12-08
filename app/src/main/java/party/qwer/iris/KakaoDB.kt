package party.qwer.iris

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONException
import org.json.JSONObject
import java.security.MessageDigest
import party.qwer.iris.features.reply.infrastructure.imageCommitChecksums

/** Stable identifiers plus mutable display labels for one Kakao chat actor. */
data class KakaoChatIdentity(
    val roomName: String,
    val actorName: String,
    val isGroup: Boolean,
    val isOpenChat: Boolean,
)

class KakaoDB {
    lateinit var connection: SQLiteDatabase

    init {
        try {
            connection =
                SQLiteDatabase.openDatabase(":memory:", null, SQLiteDatabase.OPEN_READWRITE)
            connection.execSQL("ATTACH DATABASE '$DB_PATH/KakaoTalk.db' AS db1")
            connection.execSQL("ATTACH DATABASE '$DB_PATH/KakaoTalk2.db' AS db2")
            connection.execSQL("ATTACH DATABASE '$DB_PATH/multi_profile_database.db' AS db3")
            Configurable.botId = botUserId
        } catch (e: SQLiteException) {
            System.err.println("SQLiteException: " + e.message)
            System.err.println("You don't have a permission to access KakaoTalk Database.")
            System.exit(1)
        }
    }

    val botUserId: Long
        get() {
            return connection.rawQuery(
                "SELECT user_id FROM chat_logs WHERE v LIKE '%\"isMine\":true%' ORDER BY _id DESC LIMIT 1;",
                null
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    val botUserId = cursor.getLong(0)
                    println("Bot user_id is detected: $botUserId")

                    botUserId
                } else {
                    System.err.println("Warning: Bot user_id not found in chat_logs with isMine:true. Decryption might not work correctly.")

                    0
                }
            }
        }

    /** Latest Kakao chat-log sequence observed locally. */
    fun latestChatLogId(): Long = connection.rawQuery(
        "SELECT COALESCE(MAX(_id), 0) FROM chat_logs", null
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else 0L }

    /** First exact own-text row committed in a room after a sequence boundary. */
    fun findOwnTextChatLogAfter(chatId: Long, afterLogId: Long, text: String): Long? {
        val rows = chatLogPages(afterLogId, latestChatLogId()) { cursor, throughId ->
            executeQuery(
                "SELECT _id, user_id, message, v FROM chat_logs WHERE _id > ? AND _id <= ? AND chat_id = ? " +
                    "ORDER BY _id ASC LIMIT 64",
                arrayOf(cursor.toString(), throughId.toString(), chatId.toString()),
            )
        }
        return rows
            .filter {
                runCatching { JSONObject(it["v"] ?: "{}").optBoolean("isMine") }
                    .getOrDefault(false)
            }
            .map(::decryptRow)
            .firstOrNull { it["message"] == text }
            ?.get("_id")
            ?.toLongOrNull()
    }

    /** Own single or grouped image checksum evidence after the send boundary. */
    fun findOwnImageChatLogsAfter(chatId: Long, afterLogId: Long): List<Pair<Long, List<String>>> =
        chatLogPages(afterLogId, latestChatLogId()) { cursor, throughId ->
            executeQuery(
                "SELECT _id, type, user_id, attachment, v FROM chat_logs WHERE _id > ? AND _id <= ? AND chat_id = ? AND type IN (2, 27) " +
                    "ORDER BY _id ASC LIMIT 64",
                arrayOf(cursor.toString(), throughId.toString(), chatId.toString()),
            )
        }.filter {
            runCatching { JSONObject(it["v"] ?: "{}").optBoolean("isMine") }.getOrDefault(false)
        }.map(::decryptRow).mapNotNull { row ->
            val id = row["_id"]?.toLongOrNull()
            val checksums = imageCommitChecksums(row["type"], row["attachment"] ?: "{}")
            if (id != null && checksums.isNotEmpty()) id to checksums else null
        }.toList()

    /** Own file attachment evidence (type=18: id, filename, size) after the send boundary. */
    fun findOwnFileChatLogsAfter(chatId: Long, afterLogId: Long): List<Triple<Long, String, Long>> =
        chatLogPages(afterLogId, latestChatLogId()) { cursor, throughId ->
            executeQuery(
                "SELECT _id, type, user_id, attachment, v FROM chat_logs WHERE _id > ? AND _id <= ? AND chat_id = ? AND type = 18 " +
                    "ORDER BY _id ASC LIMIT 64",
                arrayOf(cursor.toString(), throughId.toString(), chatId.toString()),
            )
        }.filter {
            runCatching { JSONObject(it["v"] ?: "{}").optBoolean("isMine") }.getOrDefault(false)
        }.map(::decryptRow).mapNotNull { row ->
            val id = row["_id"]?.toLongOrNull() ?: return@mapNotNull null
            val att = runCatching { JSONObject(row["attachment"] ?: "{}") }.getOrNull() ?: return@mapNotNull null
            val name = att.optString("name", "")
            val size = att.optLong("size", att.optLong("s", -1L))
            if (size > 0L || name.isNotBlank()) Triple(id, name, size) else null
        }.toList()

    /** Read and decrypt one chat-log row by local sequence id. */
    fun findChatLog(logId: Long): Map<String, String?>? {
        val rows = executeQuery(
            "SELECT _id, type, user_id, attachment, v FROM chat_logs WHERE _id = ? LIMIT 1",
            arrayOf(logId.toString()),
        )
        return rows.firstOrNull()?.let(::decryptRow)
    }


    fun queryUserName(chatId: Long, userId: Long): String? {
        val stringUserId = arrayOf(userId.toString())
        val isOpenLink = (chatId and (2L shl 53)) != 0L

        val sql = when {
            isOpenLink && hasTable(
                "db2", "open_chat_member"
            ) -> "SELECT nickname AS name, enc FROM db2.open_chat_member WHERE user_id = ?"

            hasTable("db2", "friends") -> "SELECT name, enc FROM db2.friends WHERE id = ?"

            else -> null
        }

        if (sql == null) {
            return null
        }

        val result = runCatching {
            connection.rawQuery(sql, stringUserId).use { cursor ->
                cursor.firstOrNull {
                    getString(getColumnIndexOrThrow("name")) to getInt(getColumnIndexOrThrow("enc"))
                }
            }
        }.onFailure {
            System.err.println("queryUserName: query error $it")
        }.getOrNull() ?: return null

        val (encryptedName, enc) = result
        return runCatching {
            KakaoDecrypt.decrypt(
                enc, encryptedName, Configurable.botId
            )
        }.onFailure {
            System.err.println("queryUserName: decrypt error $it")
        }.getOrElse {
            encryptedName
        }
    }


    fun getChatInfo(chatId: Long, userId: Long): Array<String?> {
        val sender = if (userId == Configurable.botId) {
            Configurable.botName
        } else {
            queryUserName(chatId, userId)
        }

        connection.rawQuery(
            "SELECT private_meta FROM chat_rooms WHERE id = ?", arrayOf(chatId.toString())
        ).use { cursor ->
            if (cursor.moveToNext()) {
                val value = cursor.getString(0)
                if (!value.isNullOrEmpty()) {
                    try {
                        val meta = Json.decodeFromString<Map<String, JsonElement>>(value)
                        val name = meta["name"]

                        if (name != null) {
                            return arrayOf(name.jsonPrimitive.content, sender)
                        }
                    } catch (_: Exception) {
                    }
                }
            }
        }

        connection.rawQuery(
            "SELECT name FROM db2.open_link WHERE id = (SELECT link_id FROM chat_rooms WHERE id = ?)",
            arrayOf(chatId.toString())
        ).use { cursor ->
            if (cursor.moveToNext()) {
                return arrayOf(cursor.getString(0), sender)
            }
        }

        return arrayOf(sender, sender)
    }

    /** Resolve mutable labels while keeping chat and user ids authoritative elsewhere. */
    fun resolveChatIdentity(chatId: Long, userId: Long): KakaoChatIdentity {
        val chatInfo = getChatInfo(chatId, userId)
        var roomName = chatInfo[0]
        var actorName = chatInfo[1]
        if (actorName.isNullOrEmpty()) {
            val rawKey = "person_${chatId}:${userId}"
            val hashedId = MessageDigest.getInstance("SHA-256")
                .digest(rawKey.toByteArray())
                .joinToString("") { "%02x".format(it) }
            NamesDB.getName(hashedId)?.let { fallback ->
                actorName = fallback.first
                if (roomName.isNullOrEmpty()) roomName = fallback.second
            }
        }
        val members = connection.rawQuery(
            "SELECT active_members_count FROM chat_rooms WHERE id = ? LIMIT 1",
            arrayOf(chatId.toString()),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }
        return KakaoChatIdentity(
            roomName = roomName?.takeIf(String::isNotBlank) ?: "room-$chatId",
            actorName = actorName?.takeIf(String::isNotBlank) ?: "user-$userId",
            isGroup = members > 2,
            isOpenChat = (chatId and (2L shl 53)) != 0L,
        )
    }

    fun logToDict(logId: Long): Map<String, String?> {
        val dict: MutableMap<String, String?> = HashMap()

        connection.rawQuery("SELECT * FROM chat_logs ORDER BY _id DESC LIMIT 1", null)
            .use { cursor ->
                if (cursor.moveToNext()) {
                    val columnNames = cursor.columnNames
                    for (columnName in columnNames) {
                        val columnIndex = cursor.getColumnIndexOrThrow(columnName)
                        dict[columnName] = cursor.getString(columnIndex)
                    }
                }
            }

        return dict
    }

    fun hasTable(database: String, tableName: String): Boolean {
        return connection.rawQuery(
            "SELECT name FROM ${database}.sqlite_master WHERE type = 'table' AND name = ?",
            arrayOf(tableName)
        ).use { cursor ->
            cursor.count > 0
        }
    }

    fun closeConnection() {
        if (connection.isOpen) {
            connection.close()
            println("Database connection closed.")
        }
    }

    fun executeQuery(
        sqlQuery: String, bindArgs: Array<String?>?
    ): List<Map<String, String?>> {
        val resultList: MutableList<Map<String, String?>> = ArrayList()
        connection.rawQuery(sqlQuery, bindArgs).use { cursor ->
            val columnNames = cursor.columnNames
            while (cursor.moveToNext()) {
                val row: MutableMap<String, String?> = HashMap()
                for (columnName in columnNames) {
                    val columnIndex = cursor.getColumnIndexOrThrow(columnName)
                    row[columnName] = cursor.getString(columnIndex)
                }
                resultList.add(row)
            }
        }
        return resultList
    }

    companion object {
        private val DB_PATH = "${PathUtils.getAppPath()}databases"
        fun decryptRow(row: Map<String, String?>): Map<String, String?> {
            @Suppress("NAME_SHADOWING") var row = row.toMutableMap()

            try {
                if (row.contains("message") || row.contains("attachment")) {
                    val vStr = row.getOrDefault("v", "")
                    if (vStr?.isNotEmpty() == true) {
                        try {
                            val vJson = JSONObject(vStr)
                            val enc = vJson.optInt("enc", 0)
                            val userId = row.get("user_id")?.toLongOrNull() ?: Configurable.botId
                            val keysToDecrypt = arrayOf("message", "attachment")
                            row = decryptRowValues(row, enc, userId, keysToDecrypt)
                        } catch (e: JSONException) {
                            System.err.println("Error parsing 'v' for decryption: $e")
                        }
                    }
                }

                val keywords = listOf("name", "nick_name", "nickname", "profile_image_url", "full_profile_image_url", "original_profile_image_url", "status_message", "contact_name", "board_v")

                if (row.contains("enc") && keywords.any { row.contains(it) }) {
                    val botId = Configurable.botId
                    val enc = row["enc"]?.toIntOrNull() ?: 0
                    val keysToDecrypt = arrayOf("nick_name", "name", "nickname", "profile_image_url", "full_profile_image_url", "original_profile_image_url", "status_message","contact_name","v","board_v")
                    row = decryptRowValues(row, enc, botId, keysToDecrypt)
                }
            } catch (e: Exception) {
                System.err.println("JSON processing error during decryption: $e")
            }

            return row
        }
        private fun decryptRowValues(row: MutableMap<String, String?>, enc: Int, botId: Long, keysToDecrypt: Array<String>): MutableMap<String, String?> {
            for (key in keysToDecrypt) {
                if (row.containsKey(key)) {
                    try {
                        val encryptedValue = row.getOrDefault(key, "") as? String
                        if (encryptedValue != "{}" && encryptedValue != "[]"){
                            encryptedValue?.let {
                                row[key] = KakaoDecrypt.decrypt(enc, it, botId)
                            }
                        }
                    } catch (e: Exception) {
                        System.err.println("Decryption error for $key: $e")
                    }
                }
            }
            return row
        }
    }
}

inline fun <T> Cursor.firstOrNull(
    block: Cursor.() -> T
): T? {
    if (!moveToFirst()) return null
    return block()
}
