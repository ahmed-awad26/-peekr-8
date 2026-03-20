package com.peekr.data.remote.telegram

import android.content.Context
import com.peekr.core.logger.AppLogger
import com.peekr.data.local.dao.AccountDao
import com.peekr.data.local.dao.ApiKeyDao
import com.peekr.data.local.dao.PostDao
import com.peekr.data.local.entities.AccountEntity
import com.peekr.data.local.entities.PostEntity
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

sealed class TelegramAuthState {
    object Idle : TelegramAuthState()
    object WaitingPhone : TelegramAuthState()
    object WaitingCode : TelegramAuthState()
    object WaitingPassword : TelegramAuthState()
    object Authorized : TelegramAuthState()
    data class Error(val message: String) : TelegramAuthState()
}

@Singleton
class TelegramClient @Inject constructor(
    @ApplicationContext private val context: Context,
    private val apiKeyDao: ApiKeyDao,
    private val accountDao: AccountDao,
    private val postDao: PostDao,
    private val logger: AppLogger
) {
    private val _authState = MutableStateFlow<TelegramAuthState>(TelegramAuthState.Idle)
    val authState: StateFlow<TelegramAuthState> = _authState

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    // ==============================
    // initialize — checks keys and sets state without saving account
    // ==============================
    suspend fun initialize(): Boolean = withContext(Dispatchers.IO) {
        try {
            val botToken = apiKeyDao.getApiKeyByPlatform("telegram_bot")?.keyValue
            val apiId    = apiKeyDao.getApiKeyByPlatform("telegram_id")?.keyValue?.toIntOrNull()
            val apiHash  = apiKeyDao.getApiKeyByPlatform("telegram_hash")?.keyValue

            when {
                !botToken.isNullOrBlank() -> {
                    // verify bot token via API — don't save account here
                    val valid = verifyBotToken(botToken)
                    if (valid) {
                        _authState.value = TelegramAuthState.Authorized
                        logger.info("Telegram Bot: verified OK", "telegram")
                        true
                    } else {
                        _authState.value = TelegramAuthState.Error(
                            "Bot Token غير صحيح\n\nتحقق من الـ Token عند @BotFather وأعد حفظه في مفاتيح API"
                        )
                        false
                    }
                }
                apiId != null && !apiHash.isNullOrBlank() -> {
                    _authState.value = TelegramAuthState.WaitingPhone
                    true
                }
                else -> {
                    _authState.value = TelegramAuthState.Error(
                        "لم يتم إضافة مفاتيح تليجرام بعد\n\n" +
                        "الخيار الأسهل: أضف Bot Token من @BotFather في مفاتيح API\n" +
                        "ثم أضف القنوات التي تريد متابعتها من ربط الحسابات"
                    )
                    false
                }
            }
        } catch (e: Exception) {
            _authState.value = TelegramAuthState.Error("خطأ: ${e.message}")
            false
        }
    }

    // ==============================
    // Bot Token verification (no side effects)
    // ==============================
    suspend fun verifyBotToken(token: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val resp = get("https://api.telegram.org/bot$token/getMe")
            resp?.optBoolean("ok", false) == true
        } catch (_: Exception) { false }
    }

    // ==============================
    // Phone login — TDLib not available, show clear message
    // ==============================
    suspend fun sendPhoneNumber(phone: String) = withContext(Dispatchers.IO) {
        if (phone.isBlank()) {
            _authState.value = TelegramAuthState.Error("أدخل رقم الهاتف")
            return@withContext
        }
        _authState.value = TelegramAuthState.Error(
            "تسجيل الدخول بالهاتف غير متاح في هذه النسخة\n\n" +
            "استخدم Bot Token بدلاً من ذلك:\n" +
            "① روح @BotFather في تليجرام\n" +
            "② اكتب /newbot واتبع التعليمات\n" +
            "③ احفظ الـ Token في مفاتيح API\n" +
            "④ أضف البوت لقنواتك كـ Admin"
        )
    }

    suspend fun sendCode(code: String) = withContext(Dispatchers.IO) { }
    suspend fun sendPassword(password: String) = withContext(Dispatchers.IO) { }

    // ==============================
    // Sync channels via Bot API
    // Uses getChatHistory workaround via forwardMessages
    // ==============================
    suspend fun syncChats(): Result<Int> = withContext(Dispatchers.IO) {
        val botToken = apiKeyDao.getApiKeyByPlatform("telegram_bot")?.keyValue
        if (botToken.isNullOrBlank()) {
            return@withContext Result.failure(Exception("أضف Telegram Bot Token في مفاتيح API"))
        }

        val channels = accountDao.getAllAccountsByPlatformSync("telegram")
        if (channels.isEmpty()) {
            return@withContext Result.failure(Exception(
                "أضف قنوات تليجرام من ربط الحسابات\nمثال: @mychannel"
            ))
        }

        var totalNew = 0
        val errors = mutableListOf<String>()
        channels.forEach { ch ->
            try {
                val n = fetchChannel(botToken, ch.accountName.trim())
                totalNew += n
            } catch (e: Exception) {
                errors.add("${ch.accountName}: ${e.message?.take(50)}")
                logger.error("Telegram sync error: ${ch.accountName}", "telegram", e)
            }
        }
        if (errors.isNotEmpty()) logger.warning(errors.joinToString(), "telegram")
        Result.success(totalNew)
    }

    // ==============================
    // Fetch channel posts via Bot getUpdates
    // Bot must be admin in channel for this to work
    // ==============================
    private suspend fun fetchChannel(botToken: String, channelInput: String): Int {
        val chatId = channelInput
            .removePrefix("https://t.me/")
            .removePrefix("t.me/")
            .let { if (!it.startsWith("@") && !it.startsWith("-")) "@$it" else it }

        // First verify the bot can access this chat
        val chatInfo = get("https://api.telegram.org/bot$botToken/getChat?chat_id=$chatId")
            ?: return 0
        if (!chatInfo.optBoolean("ok", false)) return 0

        val chatObj  = chatInfo.optJSONObject("result") ?: return 0
        val title    = chatObj.optString("title", chatId)
        val username = chatObj.optString("username", chatId.trimStart('@'))

        // getUpdates — only gets NEW updates since last call
        // For channels the bot must be added as admin
        val updates = get(
            "https://api.telegram.org/bot$botToken/getUpdates" +
            "?limit=50&allowed_updates=[\"channel_post\",\"message\"]"
        ) ?: return 0

        if (!updates.optBoolean("ok", false)) return 0
        val arr = updates.optJSONArray("result") ?: return 0

        var newCount = 0
        for (i in 0 until arr.length()) {
            val upd  = arr.getJSONObject(i)
            val post = upd.optJSONObject("channel_post")
                ?: upd.optJSONObject("message")
                ?: continue

            val postChat     = post.optJSONObject("chat") ?: continue
            val postUsername = postChat.optString("username", "")
            // filter to this channel only
            if (postUsername.lowercase() != username.lowercase()) continue

            val msgId   = post.optLong("message_id")
            val text    = post.optString("text", post.optString("caption", "")).trim()
            val date    = post.optLong("date") * 1000L
            val postUrl = "https://t.me/$username/$msgId"

            if (text.isBlank()) continue
            if (postDao.existsByUrl(postUrl)) continue

            // Try to get photo
            val photo    = post.optJSONArray("photo")
            val photoUrl = if (photo != null && photo.length() > 0) {
                val fileId = photo.getJSONObject(photo.length() - 1).optString("file_id")
                resolveFileUrl(botToken, fileId)
            } else null

            postDao.insertPost(PostEntity(
                platformId = "telegram",
                sourceId   = username,
                sourceName = title,
                content    = text,
                mediaUrl   = photoUrl,
                postUrl    = postUrl,
                timestamp  = date
            ))
            newCount++
        }

        // Acknowledge updates so they don't repeat
        if (arr.length() > 0) {
            val lastId = arr.getJSONObject(arr.length() - 1).optLong("update_id")
            get("https://api.telegram.org/bot$botToken/getUpdates?offset=${lastId + 1}&limit=1")
        }

        return newCount
    }

    private suspend fun resolveFileUrl(token: String, fileId: String): String? {
        return try {
            val resp = get("https://api.telegram.org/bot$token/getFile?file_id=$fileId") ?: return null
            val path = resp.optJSONObject("result")?.optString("file_path") ?: return null
            "https://api.telegram.org/file/bot$token/$path"
        } catch (_: Exception) { null }
    }

    // ==============================
    // Helper — HTTP GET → JSONObject
    // ==============================
    private fun get(url: String): JSONObject? {
        return try {
            val req  = Request.Builder().url(url).build()
            val resp = httpClient.newCall(req).execute()
            val body = resp.body?.string() ?: return null
            JSONObject(body)
        } catch (_: Exception) { null }
    }

    suspend fun logout() = withContext(Dispatchers.IO) {
        accountDao.deleteAccountByPlatform("telegram")
        _authState.value = TelegramAuthState.Idle
    }

    fun isAuthorized() = _authState.value == TelegramAuthState.Authorized
}
