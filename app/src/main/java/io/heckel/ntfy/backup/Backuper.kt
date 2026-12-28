package io.heckel.ntfy.backup

import android.content.Context
import android.net.Uri
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.annotations.SerializedName
import io.heckel.ntfy.R
import io.heckel.ntfy.app.Application
import io.heckel.ntfy.db.Repository
import io.heckel.ntfy.firebase.DeviceRegistrar
import io.heckel.ntfy.msg.NotificationService
import io.heckel.ntfy.util.CertUtil
import io.heckel.ntfy.util.Log
import io.heckel.ntfy.util.parseEndpointList
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import android.util.Base64
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory

class Backuper(val context: Context) {
    private val gson = Gson()
    private val resolver = context.applicationContext.contentResolver
    private val repository = (context.applicationContext as Application).repository
    private val registrar = DeviceRegistrar.getInstance(context)
    private val notifier = NotificationService(context)

    suspend fun backup(uri: Uri, withSettings: Boolean = true, withSubscriptions: Boolean = true, withUsers: Boolean = true) {
        Log.d(TAG, "Экспорт резервной копии")
        val json = gson.toJson(createBackupFile(withSettings, withSubscriptions, withUsers))
        val outputStream = resolver.openOutputStream(uri) ?: throw Exception("Не удалось открыть файл для записи")
        outputStream.use { it.write(json.toByteArray()) }
        Log.d(TAG, "Резервная копия сохранена")
    }

    suspend fun restore(uri: Uri) {
        Log.d(TAG, "Восстановление резервной копии")
        val input = resolver.openInputStream(uri) ?: throw InvalidBackupFileException("Не удалось открыть файл для чтения")
        val backup = input.bufferedReader(Charsets.UTF_8).use { BackupFormat.parse(it) }
        applyBackupFile(backup)
        Log.d(TAG, "Резервная копия восстановлена")
    }

    fun settingsAsString(): String {
        val gson = GsonBuilder().setPrettyPrinting().create()
        return gson.toJson(createSettings())
    }

    private suspend fun applyBackupFile(backup: BackupFile) {
        checkBackup(backup.magic == FILE_MAGIC && backup.version in listOf(1, 2), "Неподдерживаемый формат резервной копии")
        val plan = normalizeBackup(backup)
        validateConflicts(plan)
        repository.withBackupTransaction {
            validateConflicts(plan)
            plan.servers.forEach { (profile, endpoints) -> repository.saveServerProfile(profile, endpoints) }
            plan.subscriptions.forEach { if (repository.getSubscription(it.id) == null) repository.addSubscription(it) }
            plan.notifications.forEach { repository.restoreNotificationSnapshot(it) }
            repository.addEventReceipts(plan.eventReceipts)
            plan.users.forEach { if (repository.getUser(it.baseUrl) == null) repository.addUser(it) }
            plan.headers.forEach { header ->
                if (repository.getCustomHeaders(header.baseUrl).none { it.name.equals(header.name, true) }) repository.addCustomHeader(header)
            }
            plan.trustedCertificates.forEach { repository.addTrustedCertificate(it.first, it.second) }
            plan.clientCertificates.forEach { repository.addClientCertificate(it.first, it.second, it.third) }
        }
        applySettings(backup.settings)
        // Системные действия выполняются только после успешного сохранения всей базы.
        plan.subscriptions.forEach { subscription ->
            try {
                val builtinUrl = context.getString(R.string.app_base_url)
                val server = plan.servers.singleOrNull { it.first.canonicalBaseUrl == subscription.baseUrl }
                if (subscription.baseUrl == builtinUrl && server != null && server.second == listOf(builtinUrl) && server.first.publicBaseUrl == builtinUrl) {
                    registrar.maybeSubscribe(subscription)
                }
                if (subscription.dedicatedChannels) notifier.createSubscriptionNotificationChannels(subscription)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Log.w(TAG, "Данные восстановлены, но не удалось настроить системные уведомления")
            }
        }
    }

    private data class RestorePlan(
        val servers: List<Pair<io.heckel.ntfy.db.ServerProfile, List<String>>>,
        val subscriptions: List<io.heckel.ntfy.db.Subscription>,
        val notifications: List<io.heckel.ntfy.db.Notification>,
        val eventReceipts: List<io.heckel.ntfy.db.EventReceipt>,
        val users: List<io.heckel.ntfy.db.User>,
        val headers: List<io.heckel.ntfy.db.CustomHeader>,
        val trustedCertificates: List<Pair<String, String>>,
        val clientCertificates: List<Triple<String, String, String>>,
    )

    private fun normalizeBackup(backup: BackupFile): RestorePlan {
        validateSettings(backup.settings)
        val servers = backup.servers.orEmpty().map { nullable ->
            val s = needed(nullable)
            val key = baseUrl(s.canonicalBaseUrl)
            val endpoints = needed(s.endpoints).map { baseUrl(it) }
            checkBackup(endpoints.isNotEmpty() && endpoints.distinct().size == endpoints.size, "Пустые или повторяющиеся адреса сервера")
            checkBackup((s.configRevision ?: 0) >= 0, "Некорректная версия конфигурации сервера")
            io.heckel.ntfy.db.ServerProfile(key, s.displayName, baseUrl(s.publicBaseUrl), s.configRevision ?: 0) to endpoints
        }.toMutableList()
        checkBackup(servers.map { it.first.canonicalBaseUrl }.distinct().size == servers.size, "Повторяющиеся профили серверов")
        val owners = mutableMapOf<String, String>()
        servers.forEach { (profile, endpoints) ->
            (endpoints + profile.canonicalBaseUrl).forEach { url ->
                val previous = owners.put(url, profile.canonicalBaseUrl)
                checkBackup(previous == null || previous == profile.canonicalBaseUrl, "Адрес принадлежит нескольким профилям")
            }
        }
        fun canonical(value: String?): String {
            val url = baseUrl(value)
            val key = owners[url]
            if (key != null) return key
            servers += io.heckel.ntfy.db.ServerProfile(url, null, url) to listOf(url)
            owners[url] = url
            return url
        }
        val subscriptions = backup.subscriptions.orEmpty().map { nullable ->
            val s = needed(nullable)
            val id = needed(s.id)
            val topic = needed(s.topic)
            checkBackup(id > 0 && topic.isNotEmpty() && topic.none { it.isWhitespace() || it in "/?#," || it.code < 32 }, "Некорректная подписка")
            checkBackup((s.minPriority ?: 0) in 0..5 && (s.autoDelete ?: -1) >= -1 && (s.insistent ?: -1) in -1..1, "Некорректные настройки подписки")
            io.heckel.ntfy.db.Subscription(id = id, baseUrl = canonical(s.baseUrl), topic = topic,
                instant = needed(s.instant), dedicatedChannels = needed(s.dedicatedChannels), mutedUntil = needed(s.mutedUntil),
                minPriority = s.minPriority ?: Repository.MIN_PRIORITY_USE_GLOBAL,
                autoDelete = s.autoDelete ?: Repository.AUTO_DELETE_USE_GLOBAL,
                insistent = s.insistent ?: Repository.INSISTENT_MAX_PRIORITY_USE_GLOBAL,
                lastNotificationId = s.lastNotificationId, icon = s.icon, upAppId = s.upAppId,
                upConnectorToken = s.upConnectorToken, displayName = s.displayName)
        }
        checkBackup(subscriptions.map { it.id }.distinct().size == subscriptions.size &&
            subscriptions.map { it.baseUrl to it.topic }.distinct().size == subscriptions.size &&
            subscriptions.mapNotNull { it.upConnectorToken }.let { it.distinct().size == it.size }, "Повторяющиеся подписки")
        val notifications = backup.notifications.orEmpty().map { nullable ->
            val n = needed(nullable)
            checkBackup(needed(n.id).isNotEmpty() && needed(n.timestamp) >= 0 && needed(n.priority) in 1..5, "Некорректное уведомление")
            val actions = n.actions?.map { nullableAction ->
                val a = needed(nullableAction)
                checkBackup(needed(a.id).isNotEmpty() && needed(a.action) in listOf("view", "http", "broadcast", "copy"), "Некорректное действие уведомления")
                when (a.action) {
                    "view", "http" -> checkBackup(!a.url.isNullOrEmpty(), "Не задан адрес действия уведомления")
                    "copy" -> needed(a.value)
                }
                a.method?.let { method -> checkBackup(method.isNotEmpty() && method.all { it in 'A'..'Z' || it in 'a'..'z' }, "Некорректный метод HTTP-действия") }
                a.headers?.forEach { (name, value) -> validateHeader(name, needed(value)) }
                a.extras?.forEach { (name, value) -> needed(name); needed(value) }
                io.heckel.ntfy.db.Action(id = needed(a.id), action = needed(a.action), label = needed(a.label),
                    clear = a.clear, url = a.url, method = a.method, headers = a.headers?.mapValues { needed(it.value) },
                    body = a.body, intent = a.intent, extras = a.extras?.mapValues { needed(it.value) }, value = a.value,
                    progress = a.progress, error = a.error)
            }
            val attachment = n.attachment?.let { a ->
                checkBackup(needed(a.url).isNotEmpty() && (a.size ?: 0) >= 0, "Некорректное вложение")
                io.heckel.ntfy.db.Attachment(needed(a.name), a.type, a.size, a.expires, needed(a.url), a.contentUri, needed(a.progress))
            }
            val icon = n.icon?.let { io.heckel.ntfy.db.Icon(needed(it.url), it.contentUri) }
            io.heckel.ntfy.db.Notification(id = needed(n.id), subscriptionId = needed(n.subscriptionId), timestamp = needed(n.timestamp),
                sequenceId = n.sequenceId ?: needed(n.id), title = needed(n.title), message = needed(n.message),
                contentType = needed(n.contentType), encoding = needed(n.encoding), notificationId = 0, priority = needed(n.priority),
                tags = needed(n.tags), click = needed(n.click), icon = icon, actions = actions, attachment = attachment, deleted = needed(n.deleted))
        }
        checkBackup(notifications.map { it.id to it.subscriptionId }.distinct().size == notifications.size, "Повторяющиеся уведомления")
        val users = backup.users.orEmpty().map { nullable ->
            val u = needed(nullable)
            BackupFormat.normalizeUser(needed(backup.version), u, canonical(u.baseUrl))
        }
        checkBackup(users.map { it.baseUrl }.distinct().size == users.size, "Для профиля заданы несколько учётных записей")
        val headers = backup.customHeaders.orEmpty().map { nullable ->
            val h = needed(nullable)
            val url = baseUrl(h.baseUrl)
            canonical(url)
            validateHeader(needed(h.name), needed(h.value))
            io.heckel.ntfy.db.CustomHeader(url, needed(h.name), needed(h.value))
        }
        checkBackup(headers.map { it.baseUrl to it.name.lowercase(java.util.Locale.ROOT) }.distinct().size == headers.size, "Повторяющиеся пользовательские заголовки")
        val trusted = backup.trustedCertificates.orEmpty().map { nullable ->
            val c = needed(nullable)
            val url = baseUrl(c.baseUrl)
            canonical(url)
            try { CertUtil.parsePemCertificate(needed(c.pem)) } catch (_: Exception) { throw InvalidBackupFileException("Некорректный доверенный сертификат") }
            url to needed(c.pem)
        }
        val clients = backup.clientCertificates.orEmpty().map { nullable ->
            val c = needed(nullable)
            val url = baseUrl(c.baseUrl)
            canonical(url)
            val data = needed(c.p12Base64)
            val password = needed(c.password)
            try {
                val store = KeyStore.getInstance("PKCS12")
                Base64.decode(data, Base64.DEFAULT).inputStream().use { store.load(it, password.toCharArray()) }
                checkBackup(store.aliases().toList().any { store.isKeyEntry(it) }, "В PKCS#12 отсутствует закрытый ключ")
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).init(store, password.toCharArray())
            } catch (_: Exception) { throw InvalidBackupFileException("Некорректный клиентский сертификат или пароль") }
            Triple(url, data, password)
        }
        checkBackup(trusted.map { it.first }.distinct().size == trusted.size && clients.map { it.first }.distinct().size == clients.size, "Повторяющиеся сертификаты")
        backup.settings?.defaultBaseUrl?.takeIf { it.isNotEmpty() }?.let { canonical(it) }
        return RestorePlan(servers, subscriptions, notifications, BackupFormat.normalizeReceipts(backup.eventReceipts), users, headers, trusted, clients)
    }

    private suspend fun validateConflicts(plan: RestorePlan) {
        val existingProfiles = repository.getServerProfiles()
        val owners = mutableMapOf<String, String>()
        existingProfiles.forEach { profile ->
            (repository.getServerEndpoints(profile.canonicalBaseUrl) + profile.canonicalBaseUrl).forEach { owners[it] = profile.canonicalBaseUrl }
        }
        val users = repository.getUsers().associateBy { it.baseUrl }.toMutableMap()
        plan.servers.forEach { (profile, endpoints) ->
            (endpoints + profile.canonicalBaseUrl).forEach { url ->
                checkBackup(owners[url] == null || owners[url] == profile.canonicalBaseUrl, "Импортируемый адрес уже принадлежит другому профилю")
                checkBackup(url == profile.canonicalBaseUrl || users[url] == null, "Для адреса сохранены отдельные учётные данные; объедините их вручную")
                owners[url] = profile.canonicalBaseUrl
            }
        }
        plan.users.forEach {
            checkBackup(users[it.baseUrl] == null || users[it.baseUrl] == it, "Существующие учётные данные отличаются от импортируемых")
            users[it.baseUrl] = it
        }
        val storedHeaders = repository.getCustomHeaders()
        checkBackup(storedHeaders.filter { it.name.equals("Authorization", true) }.groupBy { it.baseUrl }.values.all { it.size == 1 },
            "В существующей конфигурации несколько заголовков Authorization")
        val headers = storedHeaders.associateBy { it.baseUrl to it.name.lowercase(java.util.Locale.ROOT) }.toMutableMap()
        plan.headers.forEach {
            val key = it.baseUrl to it.name.lowercase(java.util.Locale.ROOT)
            checkBackup(headers[key] == null || headers[key]?.value == it.value, "Существующий HTTP-заголовок отличается от импортируемого")
            headers[key] = it
        }
        checkBackup(headers.values.filter { it.name.equals("Authorization", true) }.groupBy { it.baseUrl }.values.all { it.size == 1 },
            "Для адреса задано несколько заголовков Authorization")
        plan.servers.forEach { (profile, endpoints) ->
            if (users[profile.canonicalBaseUrl] != null) {
                checkBackup(headers.values.none { it.baseUrl in endpoints && it.name.equals("Authorization", true) }, "Пользовательский Authorization конфликтует с учётными данными профиля")
            }
        }
        headers.values.filter { it.name.equals("Authorization", true) }.forEach { h ->
            checkBackup(users[owners[h.baseUrl] ?: h.baseUrl] == null, "Пользовательский Authorization конфликтует с учётными данными профиля")
        }
        val subscriptions = repository.getSubscriptions().associateBy { it.id }.toMutableMap()
        plan.subscriptions.forEach { imported ->
            val previous = subscriptions[imported.id]
            checkBackup(previous == null || (previous.baseUrl == imported.baseUrl && previous.topic == imported.topic), "Идентификатор подписки занят другой темой")
            subscriptions[imported.id] = imported
        }
        val all = subscriptions.values
        checkBackup(all.map { it.baseUrl to it.topic }.distinct().size == all.size &&
            all.mapNotNull { it.upConnectorToken }.let { it.distinct().size == it.size }, "Импорт конфликтует с существующими подписками")
        checkBackup(plan.notifications.all { subscriptions.containsKey(it.subscriptionId) }, "Уведомление ссылается на отсутствующую подписку")
        checkBackup(plan.eventReceipts.all { subscriptions.containsKey(it.subscriptionId) }, "Обработанное событие ссылается на отсутствующую подписку")
        BackupFormat.validateNotificationConflicts(repository.getNotifications(), plan.notifications)
        val trusted = repository.getTrustedCertificates().associateBy { it.baseUrl }
        plan.trustedCertificates.forEach { (baseUrl, pem) ->
            checkBackup(trusted[baseUrl] == null || trusted[baseUrl]?.pem == pem,
                "Существующий доверенный сертификат отличается от импортируемого")
        }
        val clients = repository.getClientCertificates().associateBy { it.baseUrl }
        plan.clientCertificates.forEach { (baseUrl, p12, password) ->
            val existing = clients[baseUrl]
            checkBackup(existing == null || (existing.p12Base64 == p12 && existing.password == password),
                "Существующий клиентский сертификат или пароль отличается от импортируемого")
        }
    }

    private fun validateSettings(settings: Settings?) {
        if (settings == null) return
        checkBackup(settings.minPriority == null || settings.minPriority in 1..5, "Некорректный приоритет в настройках")
        checkBackup(settings.autoDownloadMaxSize == null || settings.autoDownloadMaxSize >= -1, "Некорректный размер загрузки")
        checkBackup(settings.autoDeleteSeconds == null || settings.autoDeleteSeconds >= 0, "Некорректное время удаления")
        checkBackup(settings.darkMode == null || settings.darkMode in listOf(-1, 0, 1, 2), "Некорректная тема оформления")
        checkBackup(settings.connectionProtocol == null || settings.connectionProtocol in listOf(Repository.CONNECTION_PROTOCOL_JSONHTTP, Repository.CONNECTION_PROTOCOL_WS), "Неизвестный протокол подключения")
        checkBackup(settings.connectionAlertSeconds == null || settings.connectionAlertSeconds >= 0, "Некорректная задержка предупреждения")
        settings.defaultBaseUrl?.takeIf { it.isNotEmpty() }?.let { baseUrl(it) }
        settings.lastSharedTopics?.forEach { needed(it) }
    }

    private fun baseUrl(value: String?): String {
        val url = needed(value)
        checkBackup(!url.contains(';'), "Вместо одного адреса указан список")
        return try { parseEndpointList(url).single() } catch (_: Exception) { throw InvalidBackupFileException("Некорректный адрес сервера") }
    }

    private fun validateHeader(name: String, value: String) {
        checkBackup(name.isNotEmpty() && name.all { it.isLetterOrDigit() && it.code < 128 || it in "!#$%&'*+-.^_`|~" }, "Некорректное имя HTTP-заголовка")
        checkBackup(value.all { it == '\t' || it.code in 32..126 }, "Недопустимые символы в HTTP-заголовке")
    }

    private fun <T : Any> needed(value: T?): T = value ?: throw InvalidBackupFileException("Не заполнено обязательное поле резервной копии")

    private fun checkBackup(condition: Boolean, message: String) {
        if (!condition) throw InvalidBackupFileException(message)
    }

    private fun applySettings(settings: Settings?) {
        if (settings == null) {
            return
        }
        if (settings.minPriority != null) {
            repository.setMinPriority(settings.minPriority)
        }
        if (settings.autoDownloadMaxSize != null) {
            repository.setAutoDownloadMaxSize(settings.autoDownloadMaxSize)
        }
        if (settings.autoDeleteSeconds != null) {
            repository.setAutoDeleteSeconds(settings.autoDeleteSeconds)
        }
        if (settings.darkMode != null) {
            repository.setDarkMode(settings.darkMode)
        }
        if (settings.dynamicColors != null) {
            repository.setDynamicColorsEnabled(settings.dynamicColors)
        }
        if (settings.connectionProtocol != null) {
            repository.setConnectionProtocol(settings.connectionProtocol)
        }
        if (settings.broadcastEnabled != null) {
            repository.setBroadcastEnabled(settings.broadcastEnabled)
        }
        if (settings.recordLogs != null) {
            repository.setRecordLogsEnabled(settings.recordLogs)
        }
        if (settings.defaultBaseUrl != null) {
            repository.setDefaultBaseUrl(if (settings.defaultBaseUrl.isEmpty()) "" else baseUrl(settings.defaultBaseUrl))
        }
        if (settings.mutedUntil != null) {
            repository.setGlobalMutedUntil(settings.mutedUntil)
        }
        if (settings.connectionAlertSeconds != null) {
            repository.setConnectionAlertSeconds(settings.connectionAlertSeconds)
        }
        if (settings.lastSharedTopics != null) {
            settings.lastSharedTopics.forEach { repository.addLastShareTopic(needed(it)) }
        }
    }

    private suspend fun createBackupFile(withSettings: Boolean, withSubscriptions: Boolean, withUsers: Boolean): BackupFile {
        val settings = if (withSettings) createSettings() else null
        // Все таблицы читаются из одного снимка, чтобы receipt не опередил своё уведомление.
        return repository.withBackupTransaction { BackupFile(
            magic = FILE_MAGIC,
            version = FILE_VERSION,
            settings = settings,
            subscriptions = if (withSubscriptions) createSubscriptionList() else null,
            notifications = if (withSubscriptions) createNotificationList() else null,
            eventReceipts = if (withSubscriptions) repository.getEventReceipts().map { EventReceiptBackup(it.subscriptionId, it.eventId) } else null,
            users = if (withUsers) createUserList() else null,
            trustedCertificates = if (withSettings) createTrustedCertificateList() else null,
            clientCertificates = if (withUsers) createClientCertificateList() else null,
            servers = createServerList(),
            customHeaders = if (withUsers) createCustomHeaderList() else null
        ) }
    }

    private fun createSettings(): Settings {
        return Settings(
            minPriority = repository.getMinPriority(),
            autoDownloadMaxSize = repository.getAutoDownloadMaxSize(),
            autoDeleteSeconds = repository.getAutoDeleteSeconds(),
            darkMode = repository.getDarkMode(),
            dynamicColors = repository.getDynamicColorsEnabled(),
            connectionProtocol = repository.getConnectionProtocol(),
            broadcastEnabled = repository.getBroadcastEnabled(),
            recordLogs = repository.getRecordLogs(),
            defaultBaseUrl = repository.getDefaultBaseUrl() ?: "",
            mutedUntil = repository.getGlobalMutedUntil(),
            connectionAlertSeconds = repository.getConnectionAlertSeconds(),
            lastSharedTopics = repository.getLastShareTopics()
        )
    }

    private suspend fun createSubscriptionList(): List<Subscription> {
        return repository.getSubscriptions().map { s ->
            Subscription(
                id = s.id,
                baseUrl = s.baseUrl,
                topic = s.topic,
                instant = s.instant,
                dedicatedChannels = s.dedicatedChannels,
                mutedUntil = s.mutedUntil,
                minPriority = s.minPriority,
                autoDelete = s.autoDelete,
                insistent = s.insistent,
                lastNotificationId = s.lastNotificationId,
                icon = s.icon,
                upAppId = s.upAppId,
                upConnectorToken = s.upConnectorToken,
                displayName = s.displayName
            )
        }
    }

    private suspend fun createNotificationList(): List<Notification> {
        return repository.getNotifications().map { n ->
            val actions = n.actions?.map { a ->
                Action(
                    id = a.id,
                    action = a.action,
                    label = a.label,
                    clear = a.clear,
                    url = a.url,
                    method = a.method,
                    headers = a.headers,
                    body = a.body,
                    intent = a.intent,
                    extras = a.extras,
                    value = a.value,
                    progress = a.progress,
                    error = a.error
                )
            }
            val attachment = if (n.attachment != null) {
                Attachment(
                    name = n.attachment.name,
                    type = n.attachment.type,
                    size = n.attachment.size,
                    expires = n.attachment.expires,
                    url = n.attachment.url,
                    contentUri = n.attachment.contentUri,
                    progress = n.attachment.progress,
                )
            } else {
                null
            }
            val icon = if (n.icon != null && n.icon.hasValidUrl()) {
                Icon(
                    url = n.icon.url,
                    contentUri = n.icon.contentUri,
                )
            } else {
                null
            }
            Notification(
                id = n.id,
                subscriptionId = n.subscriptionId,
                timestamp = n.timestamp,
                sequenceId = n.sequenceId,
                title = n.title,
                message = n.message,
                contentType = n.contentType,
                encoding = n.encoding,
                priority = n.priority,
                tags = n.tags,
                click = n.click,
                icon = icon,
                actions = actions,
                attachment = attachment,
                deleted = n.deleted
            )
        }
    }

    private suspend fun createUserList(): List<User> {
        return repository.getUsers().map { u ->
            User(
                baseUrl = u.baseUrl,
                username = u.username,
                password = u.password,
                authType = u.authType,
                token = u.token
            )
        }
    }

    private suspend fun createTrustedCertificateList(): List<TrustedCertificateBackup> {
        return repository.getTrustedCertificates().map { trustedCert ->
            TrustedCertificateBackup(
                baseUrl = trustedCert.baseUrl,
                pem = trustedCert.pem
            )
        }
    }

    private suspend fun createClientCertificateList(): List<ClientCertificateBackup> {
        return repository.getClientCertificates().map { clientCert ->
            ClientCertificateBackup(
                baseUrl = clientCert.baseUrl,
                p12Base64 = clientCert.p12Base64,
                password = clientCert.password
            )
        }
    }

    private suspend fun createServerList(): List<ServerBackup> = repository.getServerProfiles().map { profile ->
        ServerBackup(profile.canonicalBaseUrl, profile.displayName, profile.publicBaseUrl,
            repository.getServerEndpoints(profile.canonicalBaseUrl), profile.configRevision)
    }

    private suspend fun createCustomHeaderList(): List<CustomHeaderBackup> = repository.getCustomHeaders().map {
        CustomHeaderBackup(it.baseUrl, it.name, it.value)
    }

    companion object {
        private const val FILE_MAGIC = "ntfy2586"
        private const val FILE_VERSION = 2
        private const val TAG = "NtfyExporter"
    }
}

data class BackupFile(
    val magic: String?,
    val version: Int?,
    val settings: Settings?,
    val subscriptions: List<Subscription?>?,
    val notifications: List<Notification?>?,
    val users: List<User?>?,
    val trustedCertificates: List<TrustedCertificateBackup?>? = null,
    val clientCertificates: List<ClientCertificateBackup?>? = null,
    val servers: List<ServerBackup?>? = null,
    val customHeaders: List<CustomHeaderBackup?>? = null,
    val eventReceipts: List<EventReceiptBackup?>? = null
)

data class Settings(
    val minPriority: Int?,
    val autoDownloadMaxSize: Long?,
    val autoDeleteSeconds: Long?,
    val darkMode: Int?,
    val dynamicColors: Boolean?,
    val connectionProtocol: String?,
    val broadcastEnabled: Boolean?,
    val recordLogs: Boolean?,
    val defaultBaseUrl: String?,
    val mutedUntil: Long?,
    val connectionAlertSeconds: Long?,
    val lastSharedTopics: List<String?>?,
)

data class Subscription(
    val id: Long?,
    val baseUrl: String?,
    val topic: String?,
    val instant: Boolean?,
    val dedicatedChannels: Boolean?,
    val mutedUntil: Long?,
    val minPriority: Int?,
    val autoDelete: Long?,
    val insistent: Int?,
    val lastNotificationId: String?,
    val icon: String?,
    val upAppId: String?,
    val upConnectorToken: String?,
    val displayName: String?
)

data class Notification(
    val id: String?,
    val subscriptionId: Long?,
    val timestamp: Long?,
    @SerializedName("sequence_id") val sequenceId: String?,
    val title: String?,
    val message: String?,
    val contentType: String?,
    val encoding: String?,
    val priority: Int?,
    val tags: String?,
    val click: String?,
    val icon: Icon?,
    val actions: List<Action?>?,
    val attachment: Attachment?,
    val deleted: Boolean?
)

data class Action(
    val id: String?,
    val action: String?,
    val label: String?,
    val clear: Boolean?,
    val url: String?,
    val method: String?,
    val headers: Map<String,String?>?,
    val body: String?,
    val intent: String?,
    val extras: Map<String,String?>?,
    val value: String? = null,
    val progress: Int?,
    val error: String?
)

data class Attachment(
    val name: String?,
    val type: String?,
    val size: Long?,
    val expires: Long?,
    val url: String?,
    val contentUri: String?,
    val progress: Int?,
)

data class Icon(
    val url: String?,
    val contentUri: String?,
)

data class User(
    val baseUrl: String?,
    val username: String?,
    val password: String?,
    val authType: String? = null,
    val token: String? = null
)

data class TrustedCertificateBackup(
    val baseUrl: String?,
    val pem: String?
)

data class ClientCertificateBackup(
    val baseUrl: String?,
    val p12Base64: String?,
    val password: String?
)

data class ServerBackup(
    val canonicalBaseUrl: String?,
    val displayName: String?,
    val publicBaseUrl: String?,
    val endpoints: List<String?>?,
    val configRevision: Long? = null,
)

data class CustomHeaderBackup(val baseUrl: String?, val name: String?, val value: String?)

class InvalidBackupFileException(message: String = "Неверный формат резервной копии") : Exception(message)

/** Чистые проверки формата выполняются до доступа к Repository и системным службам. */
internal object BackupFormat {
    fun parse(reader: java.io.Reader): BackupFile {
        try {
            val root = JsonParser.parseReader(reader)
            checkBackup(root.isJsonObject, "Корень резервной копии должен быть объектом")
            val value = root.asJsonObject
            checkBackup(value.get("magic")?.let { it.isJsonPrimitive && it.asJsonPrimitive.isString && it.asString == "ntfy2586" } == true,
                "Неверный формат резервной копии")
            val version = value.get("version")
            checkBackup(version != null && version.isJsonPrimitive && version.asJsonPrimitive.isNumber &&
                version.toString() in setOf("1", "2"), "Поддерживаются только версии резервной копии 1 и 2")
            validateJson(root, BackupFile::class.java)
            return Gson().fromJson(root, BackupFile::class.java)
        } catch (e: InvalidBackupFileException) {
            throw e
        } catch (_: Exception) {
            throw InvalidBackupFileException("Не удалось разобрать резервную копию")
        }
    }

    fun normalizeUser(version: Int, user: User, canonicalBaseUrl: String): io.heckel.ntfy.db.User {
        // У Gson отсутствующие поля остаются null даже при наличии значений конструктора по умолчанию.
        val authType = if (version == 1) user.authType ?: "basic" else needed(user.authType)
        checkBackup(version != 1 || (authType == "basic" && user.token == null), "Версия 1 поддерживает только Basic")
        return io.heckel.ntfy.db.User(canonicalBaseUrl,
            if (authType == "token") user.username ?: "" else needed(user.username),
            if (authType == "token") user.password ?: "" else needed(user.password), authType, user.token).also {
            it.validate()
            checkBackup(it.token?.startsWith("Bearer ", true) != true, "Токен должен быть без префикса Bearer")
        }
    }

    fun validateNotificationConflicts(
        existing: List<io.heckel.ntfy.db.Notification>,
        imported: List<io.heckel.ntfy.db.Notification>,
    ) {
        val byId = existing.groupBy { it.id }
        val bySequence = existing.filter { it.sequenceId.isNotEmpty() }.groupBy { it.subscriptionId to it.sequenceId }
        imported.forEach { notification ->
            val sameId = byId[notification.id].orEmpty()
            checkBackup(sameId.all { it.subscriptionId == notification.subscriptionId },
                "Идентификатор уведомления уже связан с другой подпиской")
            checkBackup(sameId.all { it.copy(notificationId = 0) == notification.copy(notificationId = 0) },
                "Существующее уведомление отличается от импортируемого")
            if (notification.sequenceId.isNotEmpty()) {
                checkBackup(bySequence[notification.subscriptionId to notification.sequenceId].orEmpty().all { it.id == notification.id },
                    "Локальная история содержит другую версию импортируемого уведомления")
            }
        }
    }

    fun normalizeReceipts(receipts: List<EventReceiptBackup?>?): List<io.heckel.ntfy.db.EventReceipt> {
        val result = receipts.orEmpty().map { nullable ->
            val receipt = needed(nullable)
            val subscriptionId = needed(receipt.subscriptionId)
            val eventId = needed(receipt.eventId)
            checkBackup(subscriptionId > 0 && eventId.isNotEmpty() && eventId.none { it.code < 32 }, "Некорректное обработанное событие")
            io.heckel.ntfy.db.EventReceipt(subscriptionId, eventId)
        }
        checkBackup(result.distinct().size == result.size, "Повторяющиеся обработанные события")
        return result
    }

    private fun validateJson(element: com.google.gson.JsonElement, type: java.lang.reflect.Type) {
        if (element.isJsonNull) return
        if (type is java.lang.reflect.ParameterizedType) {
            val raw = type.rawType
            if (raw == List::class.java) {
                checkBackup(element.isJsonArray, "Ожидался список в резервной копии")
                element.asJsonArray.forEach { validateJson(it, type.actualTypeArguments[0]) }
            } else if (raw == Map::class.java) {
                checkBackup(element.isJsonObject, "Ожидался объект в резервной копии")
                element.asJsonObject.entrySet().forEach { validateJson(it.value, type.actualTypeArguments[1]) }
            }
            return
        }
        if (type is java.lang.reflect.WildcardType) {
            validateJson(element, type.upperBounds.first())
            return
        }
        val klass = type as? Class<*> ?: throw InvalidBackupFileException()
        when (klass) {
            String::class.java -> checkBackup(element.isJsonPrimitive && element.asJsonPrimitive.isString, "Ожидалась строка в резервной копии")
            java.lang.Boolean::class.java, Boolean::class.javaPrimitiveType ->
                checkBackup(element.isJsonPrimitive && element.asJsonPrimitive.isBoolean, "Ожидалось логическое значение в резервной копии")
            java.lang.Long::class.java, Long::class.javaPrimitiveType, java.lang.Integer::class.java, Int::class.javaPrimitiveType -> {
                checkBackup(element.isJsonPrimitive && element.asJsonPrimitive.isNumber, "Ожидалось целое число в резервной копии")
                val number = try { element.asBigDecimal.longValueExact() } catch (_: Exception) { throw InvalidBackupFileException("Некорректное целое число") }
                if (klass == java.lang.Integer::class.java || klass == Int::class.javaPrimitiveType) {
                    checkBackup(number in Int.MIN_VALUE..Int.MAX_VALUE, "Число вне допустимого диапазона")
                }
            }
            else -> {
                checkBackup(element.isJsonObject, "Ожидался объект в резервной копии")
                klass.declaredFields.filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) && !it.isSynthetic }.forEach { field ->
                    val name = field.getAnnotation(SerializedName::class.java)?.value ?: field.name
                    element.asJsonObject.get(name)?.let { validateJson(it, field.genericType) }
                }
            }
        }
    }

    private fun <T : Any> needed(value: T?): T = value ?: throw InvalidBackupFileException("Не заполнено обязательное поле резервной копии")

    private fun checkBackup(condition: Boolean, message: String) {
        if (!condition) throw InvalidBackupFileException(message)
    }
}

data class EventReceiptBackup(val subscriptionId: Long?, val eventId: String?)
