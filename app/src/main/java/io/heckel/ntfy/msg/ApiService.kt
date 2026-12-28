package io.heckel.ntfy.msg

import android.content.Context
import com.google.gson.Gson
import io.heckel.ntfy.db.Notification
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.db.Subscription
import io.heckel.ntfy.db.User
import io.heckel.ntfy.service.NotAuthorizedException
import io.heckel.ntfy.util.ALL_PRIORITIES
import io.heckel.ntfy.util.HttpUtil
import io.heckel.ntfy.util.Log
import io.heckel.ntfy.util.PRIORITY_DEFAULT
import io.heckel.ntfy.util.topicUrl
import io.heckel.ntfy.util.topicUrlAuth
import io.heckel.ntfy.util.topicUrlJson
import io.heckel.ntfy.util.topicUrlJsonPoll
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder

class ApiService(private val context: Context) {
    private val repository = Repository.getInstance(context)
    private val gson = Gson()
    private val parser = NotificationParser()
    private val resolver = ServerResolver(repository)

    suspend fun publish(
        baseUrl: String,
        topic: String,
        user: User? = null,
        message: String,
        title: String = "",
        priority: Int = PRIORITY_DEFAULT,
        tags: List<String> = emptyList(),
        delay: String = "",
        body: RequestBody? = null,
        filename: String = "",
        click: String = "",
        attach: String = "",
        email: String = "",
        call: String = "",
        markdown: Boolean = false,
        onCancelAvailable: ((cancel: () -> Unit) -> Unit)? = null // Called when the HTTP request was started and cancellable (caller can cancel)
    ) {
        val canonical = repository.getCanonicalBaseUrl(baseUrl)
        val configuredEndpoints = repository.getServerEndpoints(canonical)
        val endpoint = repository.getActiveEndpoint(canonical)?.takeIf { it in configuredEndpoints } ?: resolver.read(canonical) { candidate ->
            // Выбор маршрута до отправки тела: публикацию после неоднозначного ответа не повторяем.
            val probe = HttpUtil.requestBuilder(candidate).head().build()
            HttpUtil.defaultClient(context, candidate).newCall(probe).execute().use { response ->
                if (response.code == 429 || response.code >= 500 || response.code in 300..399) {
                    throw io.heckel.ntfy.service.EndpointHttpException(response.code)
                }
            }
            candidate
        }
        val credentials = user ?: repository.getUser(canonical)
        val url = topicUrl(endpoint, topic)
        val query = mutableListOf<String>()
        if (priority in ALL_PRIORITIES) {
            query.add("priority=$priority")
        }
        if (tags.isNotEmpty()) {
            query.add("tags=${URLEncoder.encode(tags.joinToString(","), "UTF-8")}")
        }
        if (title.isNotEmpty()) {
            query.add("title=${URLEncoder.encode(title, "UTF-8")}")
        }
        if (delay.isNotEmpty()) {
            query.add("delay=${URLEncoder.encode(delay, "UTF-8")}")
        }
        if (filename.isNotEmpty()) {
            query.add("filename=${URLEncoder.encode(filename, "UTF-8")}")
        }
        if (click.isNotEmpty()) {
            query.add("click=${URLEncoder.encode(click, "UTF-8")}")
        }
        if (attach.isNotEmpty()) {
            query.add("attach=${URLEncoder.encode(attach, "UTF-8")}")
        }
        if (email.isNotEmpty()) {
            query.add("email=${URLEncoder.encode(email, "UTF-8")}")
        }
        if (call.isNotEmpty()) {
            query.add("call=${URLEncoder.encode(call, "UTF-8")}")
        }
        if (markdown) {
            query.add("markdown=true")
        }
        if (body != null) {
            query.add("message=${URLEncoder.encode(message.replace("\n", "\\n"), "UTF-8")}")
        }
        val urlWithQuery = if (query.isNotEmpty()) {
            url + "?" + query.joinToString("&")
        } else {
            url
        }
        val customHeaders = repository.getCustomHeaders(endpoint)
        val request = HttpUtil.requestBuilder(urlWithQuery, credentials, customHeaders)
            .put(body ?: message.toRequestBody())
            .build()
        Log.d(TAG, "Отправка публикации на настроенный адрес сервера")
        val httpCall = HttpUtil.longCallClient(context, endpoint).newCall(request)
        onCancelAvailable?.invoke { httpCall.cancel() } // Notify caller that HTTP request can now be canceled
        try { httpCall.execute().use { response ->
            if (response.code == 401 || response.code == 403) {
                throw UnauthorizedException(credentials)
            } else if (response.code == 413) {
                throw EntityTooLargeException()
            } else if (!response.isSuccessful) {
                // Try to parse error response from server
                val errorBody = response.body.string()
                val apiError = try {
                    gson.fromJson(errorBody, ErrorResponse::class.java)
                } catch (e: Exception) {
                    null
                }
                if (apiError?.error != null && apiError.code != null) {
                    throw ApiException(apiError.error, apiError.code)
                }
                throw Exception("Сервер отклонил публикацию, HTTP ${response.code}")
            }
            Log.d(TAG, "Публикация принята сервером")
        } } catch (_: IOException) {
            throw IOException("Сервер мог принять сообщение; проверьте историю перед повторной отправкой")
        }
    }

    suspend fun poll(subscription: Subscription): List<Notification> {
        val subscriptionId = subscription.id
        val baseUrl = subscription.baseUrl
        val topic = subscription.topic
        val sinceVal = subscription.lastNotificationId ?: SINCE_ALL
        return resolver.read(baseUrl) { endpoint ->
            val url = topicUrlJsonPoll(endpoint, topic, sinceVal)
            val user = repository.getUser(baseUrl)
            val customHeaders = repository.getCustomHeaders(endpoint)
            val request = HttpUtil.requestBuilder(url, user, customHeaders).build()
            HttpUtil.defaultClient(context, endpoint).newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw io.heckel.ntfy.service.EndpointHttpException(response.code)
                val text = response.body.string().trim()
                if (text.isEmpty()) emptyList() else text.lines().mapNotNull { line ->
                    parser.parse(line, subscriptionId = subscriptionId, baseUrl = baseUrl)
                }
            }
        }
    }

    suspend fun checkAuth(baseUrl: String, topic: String, user: User?): Boolean {
        return try { resolver.read(baseUrl) { endpoint ->
            val customHeaders = repository.getCustomHeaders(endpoint)
            val request = HttpUtil.requestBuilder(topicUrlAuth(endpoint, topic), user, customHeaders).build()
            HttpUtil.defaultClient(context, endpoint).newCall(request).execute().use { response ->
                when {
                    response.isSuccessful -> true
                    user == null && customHeaders.none { it.name.equals("Authorization", true) } && response.code == 404 -> true
                    response.code == 401 || response.code == 403 -> {
                        throw io.heckel.ntfy.service.NotAuthorizedException(response.code, null)
                    }
                    else -> throw io.heckel.ntfy.service.EndpointHttpException(response.code)
                }
            }
        }
        } catch (_: io.heckel.ntfy.service.NotAuthorizedException) { false }
    }

    class UnauthorizedException(val user: User?) : Exception()
    class EntityTooLargeException : Exception()
    class ApiException(val error: String, val code: Int) : Exception(error)

    private data class ErrorResponse(
        val code: Int?,
        val http: Int?,
        val error: String?
    )

    companion object {
        private const val TAG = "NtfyApiService"

        // These constants have corresponding values in the server codebase!
        const val CONTROL_TOPIC = "~control"
        const val EVENT_MESSAGE = "message"
        const val EVENT_MESSAGE_DELETE = "message_delete"
        const val EVENT_MESSAGE_CLEAR = "message_clear"
        const val EVENT_KEEPALIVE = "keepalive"
        const val EVENT_POLL_REQUEST = "poll_request"

        // Valid values for the "since" parameter
        const val SINCE_ALL = "all"   // Retrieve all cached messages
        const val SINCE_NONE = "none" // Don't retrieve any old messages
    }
}
