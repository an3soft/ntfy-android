package io.heckel.ntfy.db

import android.content.Context
import android.content.SharedPreferences
import android.media.MediaPlayer
import android.os.Build
import androidx.annotation.VisibleForTesting
import androidx.annotation.WorkerThread
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit
import androidx.room.withTransaction
import androidx.lifecycle.LiveData
import androidx.lifecycle.MediatorLiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.asLiveData
import androidx.lifecycle.map
import io.heckel.ntfy.msg.ApiService
import io.heckel.ntfy.util.Log
import io.heckel.ntfy.util.validUrl
import kotlinx.coroutines.flow.Flow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class Repository(private val sharedPrefs: SharedPreferences, private val database: Database) {
    private val serverDao = database.serverDao()
    private val eventReceiptDao = database.eventReceiptDao()
    val deliveryMutex = kotlinx.coroutines.sync.Mutex()
    private val activeEndpoints = ConcurrentHashMap<String, String>()

    suspend fun getCanonicalBaseUrl(url: String): String {
        val normalized = try { io.heckel.ntfy.util.parseEndpointList(url).single() } catch (_: IllegalArgumentException) { url }
        // Существующий ключ остаётся постоянным даже после удаления его URL из маршрутов.
        return serverDao.get(url)?.canonicalBaseUrl ?: serverDao.canonical(normalized) ?: normalized
    }

    suspend fun ensureServerProfile(url: String): ServerProfile {
        require(io.heckel.ntfy.util.parseEndpointList(url).size == 1) { "Укажите один адрес сервера" }
        val key = getCanonicalBaseUrl(url)
        database.withTransaction {
            if (serverDao.ensure(ServerProfile(key, null, key)) != -1L) {
                serverDao.insertEndpoints(listOf(ServerEndpoint(key, 0, key)))
            }
        }
        return requireNotNull(serverDao.get(key))
    }

    suspend fun getEventReceipts(): List<EventReceipt> = eventReceiptDao.list()

    suspend fun addEventReceipts(receipts: List<EventReceipt>) {
        database.withTransaction { receipts.forEach { eventReceiptDao.add(it) } }
    }

    suspend fun <T> withBackupTransaction(block: suspend () -> T): T = database.withTransaction { block() }

    internal suspend fun <T> withNotificationTransaction(block: suspend () -> T): T = database.withTransaction { block() }

    suspend fun getServerProfiles(): List<ServerProfile> = serverDao.list()

    suspend fun getServerProfile(url: String): ServerProfile = ensureServerProfile(url)

    suspend fun getServerEndpoints(url: String): List<String> {
        val profile = ensureServerProfile(url)
        return serverDao.endpoints(profile.canonicalBaseUrl).map { it.url }
    }

    suspend fun saveServerProfile(profile: ServerProfile, endpoints: List<String>) {
        val normalized = io.heckel.ntfy.util.parseEndpointList(endpoints.joinToString(";"))
        io.heckel.ntfy.util.parseEndpointList(profile.canonicalBaseUrl)
        io.heckel.ntfy.util.parseEndpointList(profile.publicBaseUrl)
        database.withTransaction {
            val keyOwner = serverDao.canonical(profile.canonicalBaseUrl)
            require(keyOwner == null || keyOwner == profile.canonicalBaseUrl) { "Ключ сервера уже принадлежит другому профилю" }
            normalized.forEach { endpoint ->
                require(endpoint == profile.canonicalBaseUrl || serverDao.get(endpoint) == null) { "Адрес совпадает с ключом другого сервера" }
                val owner = serverDao.canonical(endpoint)
                require(owner == null || owner == profile.canonicalBaseUrl) { "Адрес уже принадлежит другому серверу" }
                val aliasUser = userDao.get(endpoint)
                require(endpoint == profile.canonicalBaseUrl || aliasUser == null) { "Для адреса уже сохранены отдельные учётные данные" }
                if (userDao.get(profile.canonicalBaseUrl) != null) {
                    require(customHeaderDao.get(endpoint).none { it.name.equals("Authorization", true) }) {
                        "Пользовательский Authorization несовместим с авторизацией профиля"
                    }
                }
            }
            val old = serverDao.get(profile.canonicalBaseUrl)
            serverDao.save(profile.copy(configRevision = (old?.configRevision ?: 0) + 1))
            serverDao.clearEndpoints(profile.canonicalBaseUrl)
            serverDao.insertEndpoints(normalized.mapIndexed { position, url -> ServerEndpoint(profile.canonicalBaseUrl, position, url) })
            if (normalized != listOf(profile.canonicalBaseUrl)) {
                subscriptionDao.enableInstant(profile.canonicalBaseUrl)
            }
        }
        activeEndpoints.remove(profile.canonicalBaseUrl)
    }

    suspend fun touchServer(url: String) {
        val profile = ensureServerProfile(url)
        serverDao.touch(profile.canonicalBaseUrl)
    }

    fun setActiveEndpoint(canonical: String, endpoint: String?) {
        if (endpoint == null) activeEndpoints.remove(canonical) else activeEndpoints[canonical] = endpoint
    }

    fun getActiveEndpoint(canonical: String): String? = activeEndpoints[canonical]

    private val subscriptionDao = database.subscriptionDao()
    private val notificationDao = database.notificationDao()
    private val userDao = database.userDao()
    private val trustedCertificateDao = database.trustedCertificateDao()
    private val clientCertificateDao = database.clientCertificateDao()
    private val customHeaderDao = database.customHeaderDao()

    private val connectionDetails = ConcurrentHashMap<String, ConnectionDetails>()
    private val connectionDetailsLiveData = MutableLiveData<Map<String, ConnectionDetails>>(connectionDetails)
    private val connectionForceReconnectVersions = ConcurrentHashMap<String, Long>() // Base URL -> Number of times "Retry" was pressed

    // TODO Move these into an ApplicationState singleton
    val detailViewSubscriptionId = AtomicLong(0L) // Omg, what a hack ...
    val mediaPlayer = MediaPlayer()

    // Called after a change to what the device registration contains (subscriptions, users), see DeviceRegistrar
    @Volatile var deviceStateListener: (() -> Unit)? = null

    init {
        Log.d(TAG, "Created $this")
    }

    fun getSubscriptionsLiveData(): LiveData<List<Subscription>> {
        return subscriptionDao
            .listFlow()
            .asLiveData()
            .combineWith(connectionDetailsLiveData) { subscriptionsWithMetadata, _ ->
                toSubscriptionList(subscriptionsWithMetadata.orEmpty())
            }
    }

    fun getSubscriptionIdsWithInstantStatusLiveData(): LiveData<Set<Pair<Long, Boolean>>> {
        return subscriptionDao
            .listFlow()
            .asLiveData()
            .map { list -> list.map { Pair(it.id, it.instant) }.toSet() }
    }

    suspend fun getSubscriptions(): List<Subscription> {
        return toSubscriptionList(subscriptionDao.list())
    }

    suspend fun getSubscriptionIdsWithInstantStatus(): Set<Pair<Long, Boolean>> {
        return subscriptionDao
            .list()
            .map { Pair(it.id, it.instant) }.toSet()
    }

    fun getSubscription(subscriptionId: Long): Subscription? {
        return toSubscription(subscriptionDao.get(subscriptionId))
    }

    @Suppress("RedundantSuspendModifier")
    @WorkerThread
    suspend fun getSubscription(baseUrl: String, topic: String): Subscription? {
        return toSubscription(subscriptionDao.get(getCanonicalBaseUrl(baseUrl), topic))
    }

    @Suppress("RedundantSuspendModifier")
    @WorkerThread
    suspend fun getSubscriptionByConnectorToken(connectorToken: String): Subscription? {
        return toSubscription(subscriptionDao.getByConnectorToken(connectorToken))
    }

    @Suppress("RedundantSuspendModifier")
    @WorkerThread
    suspend fun addSubscription(subscription: Subscription) {
        val profile = ensureServerProfile(subscription.baseUrl)
        val endpoints = getServerEndpoints(profile.canonicalBaseUrl)
        subscriptionDao.add(subscription.copy(baseUrl = profile.canonicalBaseUrl,
            instant = subscription.instant || endpoints != listOf(profile.canonicalBaseUrl)))
        deviceStateListener?.invoke()
    }

    @Suppress("RedundantSuspendModifier")
    @WorkerThread
    suspend fun updateSubscription(subscription: Subscription) {
        val key = getCanonicalBaseUrl(subscription.baseUrl)
        val endpoints = getServerEndpoints(key)
        subscriptionDao.update(subscription.copy(baseUrl = key,
            instant = subscription.instant || endpoints != listOf(key)))
    }

    fun updateSubscriptionIcon(subscriptionId: Long, icon: String?) {
        subscriptionDao.updateSubscriptionIcon(subscriptionId, icon)
    }

    @Suppress("RedundantSuspendModifier")
    @WorkerThread
    suspend fun removeSubscription(subscription: Subscription) {
        eventReceiptDao.removeAll(subscription.id)
        notificationDao.removeAll(subscription.id)
        subscriptionDao.remove(subscription.id)
        updateConnectionDetails(subscription.baseUrl, ConnectionState.NOT_APPLICABLE)
        deviceStateListener?.invoke()
    }

    suspend fun restoreNotificationSnapshot(notification: Notification) {
        database.withTransaction {
            notificationDao.add(notification)
            eventReceiptDao.add(EventReceipt(notification.subscriptionId, notification.id))
        }
    }

    suspend fun getNotifications(): List<Notification> {
        return notificationDao.list()
    }

    fun getDeletedNotificationsWithAttachments(): List<Notification> {
        return notificationDao.listDeletedWithAttachments()
    }

    fun getActiveIconUris(): Set<String> {
        return notificationDao.listActiveIconUris().toSet()
    }

    fun clearIconUri(uri: String) {
        notificationDao.clearIconUri(uri)
    }

    fun getNotificationsLiveData(subscriptionId: Long): LiveData<List<Notification>> {
        return notificationDao.listFlow(subscriptionId).asLiveData()
    }

    fun getNotificationsFilteredLiveData(subscriptionId: Long, query: String): LiveData<List<Notification>> {
        return getNotificationsFilteredFlow(subscriptionId, query).asLiveData()
    }

    @VisibleForTesting
    fun getNotificationsFilteredFlow(subscriptionId: Long, query: String): Flow<List<Notification>> {
        return notificationDao.listFlowFiltered(subscriptionId, escapeLike(query))
    }

    fun getNotification(notificationId: String): Notification? {
        return notificationDao.get(notificationId)
    }

    @Suppress("RedundantSuspendModifier")
    @WorkerThread
    suspend fun addNotification(notification: Notification): Boolean {
        if (notification.event != ApiService.EVENT_MESSAGE) return false
        return commitNotificationEvent(notification)
    }

    suspend fun commitNotificationEvent(notification: Notification, advanceCursor: Boolean = false): Boolean = database.withTransaction {
        if (subscriptionDao.get(notification.subscriptionId) == null) return@withTransaction false
        val subscriptionId = notification.subscriptionId
        if (advanceCursor && notification.event in listOf(ApiService.EVENT_MESSAGE, ApiService.EVENT_MESSAGE_CLEAR, ApiService.EVENT_MESSAGE_DELETE)) {
            // Опрос и поток обновляют курсор даже для известных событий, push — нет.
            subscriptionDao.updateLastNotificationId(subscriptionId, notification.id)
        }
        if (eventReceiptDao.add(EventReceipt(notification.subscriptionId, notification.id)) == -1L) {
            return@withTransaction false
        }
        when (notification.event) {
            ApiService.EVENT_MESSAGE -> {
                if (notificationDao.get(notification.id, subscriptionId) != null) return@withTransaction false
                if (notification.sequenceId.isNotEmpty()) {
                    notificationDao.markAsDeletedBySequenceId(subscriptionId, notification.sequenceId)
                }
                notificationDao.add(notification)
            }
            ApiService.EVENT_MESSAGE_CLEAR -> if (notification.sequenceId.isNotEmpty()) {
                notificationDao.markAsReadBySequenceId(subscriptionId, notification.sequenceId)
            }
            ApiService.EVENT_MESSAGE_DELETE -> if (notification.sequenceId.isNotEmpty()) {
                notificationDao.markAsDeletedBySequenceId(subscriptionId, notification.sequenceId)
            }
            else -> return@withTransaction false
        }
        true
    }

    fun updateNotification(notification: Notification) {
        notificationDao.update(notification)
    }

    fun undeleteNotification(notificationId: String) {
        notificationDao.undelete(notificationId)
    }

    fun markAsDeleted(notificationId: String) {
        notificationDao.markAsDeleted(notificationId)
    }

    fun markAsDeletedBySequenceId(subscriptionId: Long, sequenceId: String) {
        notificationDao.markAsDeletedBySequenceId(subscriptionId, sequenceId)
    }

    fun updateLastNotificationId(subscriptionId: Long, notificationId: String) {
        subscriptionDao.updateLastNotificationId(subscriptionId, notificationId)
    }

    /**
     * Returns the lastNotificationId to use as "since" parameter for subscribing.
     * Selects the lastNotificationId from the subscription with the most recent notification.
     * Returns null if no subscriptions have a lastNotificationId.
     */
    fun getLastNotificationId(subscriptionIds: Collection<Long>): String? {
        return subscriptionDao.getLastNotificationId(subscriptionIds)
    }

    fun markAllAsDeleted(subscriptionId: Long) {
        notificationDao.markAllAsDeleted(subscriptionId)
    }

    fun markAllAsRead(subscriptionId: Long) {
        notificationDao.markAllAsRead(subscriptionId)
    }

    fun markAsReadBySequenceId(subscriptionId: Long, sequenceId: String) {
        notificationDao.markAsReadBySequenceId(subscriptionId, sequenceId)
    }

    fun markAsDeletedIfOlderThan(subscriptionId: Long, olderThanTimestamp: Long) {
        notificationDao.markAsDeletedIfOlderThan(subscriptionId, olderThanTimestamp)
    }

    fun removeNotificationsIfOlderThan(subscriptionId: Long, olderThanTimestamp: Long) {
        notificationDao.removeIfOlderThan(subscriptionId, olderThanTimestamp)
    }

    suspend fun getUsers(): List<User> {
        return userDao.list()
    }

    fun getUsersLiveData(): LiveData<List<User>> {
        return userDao.listFlow().asLiveData()
    }

    private suspend fun validateUser(user: User): User {
        user.validate()
        val profile = ensureServerProfile(user.baseUrl)
        getServerEndpoints(profile.canonicalBaseUrl).forEach { endpoint ->
            require(customHeaderDao.get(endpoint).none { it.name.equals("Authorization", true) }) {
                "Пользовательский Authorization несовместим с авторизацией профиля"
            }
        }
        return user.copy(baseUrl = profile.canonicalBaseUrl)
    }

    suspend fun addUser(user: User) {
        database.withTransaction {
            val normalized = validateUser(user)
            userDao.insert(normalized)
            serverDao.touch(normalized.baseUrl)
        }
        deviceStateListener?.invoke()
    }

    suspend fun updateUser(user: User) {
        database.withTransaction {
            val normalized = validateUser(user)
            userDao.update(normalized)
            serverDao.touch(normalized.baseUrl)
        }
        deviceStateListener?.invoke()
    }

    suspend fun getUser(baseUrl: String): User? = userDao.get(getCanonicalBaseUrl(baseUrl))

    suspend fun deleteUser(baseUrl: String) {
        val key = getCanonicalBaseUrl(baseUrl)
        database.withTransaction {
            userDao.delete(key)
            touchServer(key)
        }
        deviceStateListener?.invoke()
    }

    // Trusted certificates

    suspend fun getTrustedCertificates(): List<TrustedCertificate> {
        return trustedCertificateDao.list()
    }

    suspend fun getTrustedCertificate(baseUrl: String): TrustedCertificate? {
        return trustedCertificateDao.get(baseUrl)
    }

    suspend fun addTrustedCertificate(baseUrl: String, pem: String) {
        trustedCertificateDao.insert(TrustedCertificate(baseUrl, pem))
        touchServer(baseUrl)
    }

    /** Доверие назначается только адресам, явно подтверждённым пользователем. */
    suspend fun addTrustedCertificateForEndpoints(endpoints: List<String>, pem: String) {
        val normalized = io.heckel.ntfy.util.parseCertificateEndpoints(endpoints.joinToString(";"))
        database.withTransaction {
            normalized.forEach { endpoint ->
                trustedCertificateDao.insert(TrustedCertificate(endpoint, pem))
                touchServer(endpoint)
            }
        }
    }

    suspend fun removeTrustedCertificate(baseUrl: String) {
        trustedCertificateDao.delete(baseUrl)
        touchServer(baseUrl)
    }

    // Client certificates

    suspend fun getClientCertificates(): List<ClientCertificate> {
        return clientCertificateDao.list()
    }

    suspend fun getClientCertificate(baseUrl: String): ClientCertificate? {
        return clientCertificateDao.get(baseUrl)
    }

    suspend fun addClientCertificate(baseUrl: String, p12Base64: String, password: String) {
        clientCertificateDao.insert(ClientCertificate(baseUrl, p12Base64, password))
        touchServer(baseUrl)
    }

    suspend fun removeClientCertificate(baseUrl: String) {
        clientCertificateDao.delete(baseUrl)
        touchServer(baseUrl)
    }

    fun getPollWorkerVersion(): Int {
        return sharedPrefs.getInt(SHARED_PREFS_POLL_WORKER_VERSION, 0)
    }

    fun setPollWorkerVersion(version: Int) {
        sharedPrefs.edit {
            putInt(SHARED_PREFS_POLL_WORKER_VERSION, version)
        }
    }

    fun getDeleteWorkerVersion(): Int {
        return sharedPrefs.getInt(SHARED_PREFS_DELETE_WORKER_VERSION, 0)
    }

    fun setDeleteWorkerVersion(version: Int) {
        sharedPrefs.edit {
            putInt(SHARED_PREFS_DELETE_WORKER_VERSION, version)
        }
    }

    fun getAutoRestartWorkerVersion(): Int {
        return sharedPrefs.getInt(SHARED_PREFS_AUTO_RESTART_WORKER_VERSION, 0)
    }

    fun setAutoRestartWorkerVersion(version: Int) {
        sharedPrefs.edit {
            putInt(SHARED_PREFS_AUTO_RESTART_WORKER_VERSION, version)
        }
    }

    fun setMinPriority(minPriority: Int) {
        if (minPriority <= MIN_PRIORITY_ANY) {
            sharedPrefs.edit {
                remove(SHARED_PREFS_MIN_PRIORITY)
            }
        } else {
            sharedPrefs.edit {
                putInt(SHARED_PREFS_MIN_PRIORITY, minPriority)
            }
        }
    }

    fun getMinPriority(): Int {
        return sharedPrefs.getInt(SHARED_PREFS_MIN_PRIORITY, MIN_PRIORITY_ANY)
    }

    fun getAutoDownloadMaxSize(): Long {
        val defaultValue = if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            AUTO_DOWNLOAD_NEVER // Need to request permission on older versions
        } else {
            AUTO_DOWNLOAD_DEFAULT
        }
        return sharedPrefs.getLong(SHARED_PREFS_AUTO_DOWNLOAD_MAX_SIZE, defaultValue)
    }

    fun setAutoDownloadMaxSize(maxSize: Long) {
        sharedPrefs.edit {
            putLong(SHARED_PREFS_AUTO_DOWNLOAD_MAX_SIZE, maxSize)
        }
    }

    fun getAutoDeleteSeconds(): Long {
        return sharedPrefs.getLong(SHARED_PREFS_AUTO_DELETE_SECONDS, AUTO_DELETE_DEFAULT_SECONDS)
    }

    fun setAutoDeleteSeconds(seconds: Long) {
        sharedPrefs.edit {
            putLong(SHARED_PREFS_AUTO_DELETE_SECONDS, seconds)
        }
    }

    fun setDarkMode(mode: Int) {
        if (mode == AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM) {
            sharedPrefs.edit {
                remove(SHARED_PREFS_DARK_MODE)
            }
        } else {
            sharedPrefs.edit {
                putInt(SHARED_PREFS_DARK_MODE, mode)
            }
        }
    }

    fun getDarkMode(): Int {
        return sharedPrefs.getInt(SHARED_PREFS_DARK_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
    }

    fun setDynamicColorsEnabled(enabled: Boolean) {
        sharedPrefs.edit(commit = true) {
            putBoolean(SHARED_PREFS_DYNAMIC_COLORS, enabled)
        }
    }

    fun getDynamicColorsEnabled(): Boolean {
        return sharedPrefs.getBoolean(SHARED_PREFS_DYNAMIC_COLORS, false)
    }

    fun setConnectionProtocol(connectionProtocol: String) {
        sharedPrefs.edit {
            putString(SHARED_PREFS_CONNECTION_PROTOCOL, connectionProtocol)
        }
    }

    fun getConnectionProtocol(): String {
        return sharedPrefs.getString(SHARED_PREFS_CONNECTION_PROTOCOL, null) ?: CONNECTION_PROTOCOL_JSONHTTP
    }

    fun getFirebaseDelivery(): String {
        return sharedPrefs.getString(SHARED_PREFS_FIREBASE_DELIVERY, null) ?: FIREBASE_DELIVERY_AUTO
    }

    fun setFirebaseDelivery(delivery: String) {
        sharedPrefs.edit {
            putString(SHARED_PREFS_FIREBASE_DELIVERY, delivery)
        }
    }

    fun getBroadcastEnabled(): Boolean {
        return sharedPrefs.getBoolean(SHARED_PREFS_BROADCAST_ENABLED, true) // Enabled by default
    }

    fun setBroadcastEnabled(enabled: Boolean) {
        sharedPrefs.edit {
            putBoolean(SHARED_PREFS_BROADCAST_ENABLED, enabled)
        }
    }

    fun getUnifiedPushEnabled(): Boolean {
        return sharedPrefs.getBoolean(SHARED_PREFS_UNIFIEDPUSH_ENABLED, true) // Enabled by default
    }

    fun setUnifiedPushEnabled(enabled: Boolean) {
        sharedPrefs.edit {
            putBoolean(SHARED_PREFS_UNIFIEDPUSH_ENABLED, enabled)
        }
    }

    fun getInsistentMaxPriorityEnabled(): Boolean {
        return sharedPrefs.getBoolean(SHARED_PREFS_INSISTENT_MAX_PRIORITY_ENABLED, false) // Disabled by default
    }

    fun setInsistentMaxPriorityEnabled(enabled: Boolean) {
        sharedPrefs.edit {
            putBoolean(SHARED_PREFS_INSISTENT_MAX_PRIORITY_ENABLED, enabled)
        }
    }

    fun getRecordLogs(): Boolean {
        return sharedPrefs.getBoolean(SHARED_PREFS_RECORD_LOGS_ENABLED, false) // Disabled by default
    }

    fun setRecordLogsEnabled(enabled: Boolean) {
        sharedPrefs.edit {
            putBoolean(SHARED_PREFS_RECORD_LOGS_ENABLED, enabled)
        }
    }

    fun getMessageBarEnabled(): Boolean {
        return sharedPrefs.getBoolean(SHARED_PREFS_MESSAGE_BAR_ENABLED, true) // Enabled by default
    }

    fun setMessageBarEnabled(enabled: Boolean) {
        sharedPrefs.edit {
            putBoolean(SHARED_PREFS_MESSAGE_BAR_ENABLED, enabled)
        }
    }

    fun getBatteryOptimizationsRemindTime(): Long {
        return sharedPrefs.getLong(SHARED_PREFS_BATTERY_OPTIMIZATIONS_REMIND_TIME, BATTERY_OPTIMIZATIONS_REMIND_TIME_ALWAYS)
    }

    fun setBatteryOptimizationsRemindTime(timeMillis: Long) {
        sharedPrefs.edit {
            putLong(SHARED_PREFS_BATTERY_OPTIMIZATIONS_REMIND_TIME, timeMillis)
        }
    }

    fun getWebSocketRemindTime(): Long {
        return sharedPrefs.getLong(SHARED_PREFS_WEBSOCKET_REMIND_TIME, WEBSOCKET_REMIND_TIME_ALWAYS)
    }

    fun setWebSocketRemindTime(timeMillis: Long) {
        sharedPrefs.edit {
            putLong(SHARED_PREFS_WEBSOCKET_REMIND_TIME, timeMillis)
        }
    }

    fun getWebSocketReconnectRemindTime(): Long {
        return sharedPrefs.getLong(SHARED_PREFS_WEBSOCKET_RECONNECT_REMIND_TIME, WEBSOCKET_RECONNECT_REMIND_TIME_ALWAYS)
    }

    fun setWebSocketReconnectRemindTime(timeMillis: Long) {
        sharedPrefs.edit {
            putLong(SHARED_PREFS_WEBSOCKET_RECONNECT_REMIND_TIME, timeMillis)
        }
    }

    fun getConnectionAlertSeconds(): Long {
        return sharedPrefs.getLong(SHARED_PREFS_CONNECTION_ALERT_SECONDS, CONNECTION_ALERT_DEFAULT)
    }

    fun setConnectionAlertSeconds(seconds: Long) {
        sharedPrefs.edit {
            putLong(SHARED_PREFS_CONNECTION_ALERT_SECONDS, seconds)
            putLong(SHARED_PREFS_CONNECTION_ALERT_SNOOZE_UNTIL_TIME, 0L)
        }
    }

    fun getConnectionAlertSnoozeUntilTime(): Long {
        return sharedPrefs.getLong(SHARED_PREFS_CONNECTION_ALERT_SNOOZE_UNTIL_TIME, 0L)
    }

    fun setConnectionAlertSnoozeUntilTime(timeMillis: Long) {
        sharedPrefs.edit {
            putLong(SHARED_PREFS_CONNECTION_ALERT_SNOOZE_UNTIL_TIME, timeMillis)
        }
    }

    fun getDefaultBaseUrl(): String? {
        return sharedPrefs.getString(SHARED_PREFS_DEFAULT_BASE_URL, null) ?:
            sharedPrefs.getString(SHARED_PREFS_UNIFIED_PUSH_BASE_URL, null) // Fall back to UP URL, removed when default is set!
    }

    fun setDefaultBaseUrl(baseUrl: String) {
        if (baseUrl == "") {
            sharedPrefs.edit {
                remove(SHARED_PREFS_UNIFIED_PUSH_BASE_URL) // Remove legacy key
                    .remove(SHARED_PREFS_DEFAULT_BASE_URL)
            }
        } else {
            sharedPrefs.edit {
                remove(SHARED_PREFS_UNIFIED_PUSH_BASE_URL) // Remove legacy key
                    .putString(SHARED_PREFS_DEFAULT_BASE_URL, baseUrl)
            }
        }
    }

    suspend fun getCustomHeaders(): List<CustomHeader> {
        return customHeaderDao.list()
    }

    suspend fun getCustomHeaders(baseUrl: String): List<CustomHeader> {
        return customHeaderDao.get(baseUrl)
    }

    private suspend fun validateHeader(header: CustomHeader, replacing: CustomHeader? = null) {
        okhttp3.Headers.Builder().add(header.name, header.value).build()
        if (header.name.equals("Authorization", true)) {
            require(getUser(header.baseUrl) == null) { "Authorization несовместим с авторизацией профиля" }
            require(customHeaderDao.get(header.baseUrl).none {
                it.name.equals("Authorization", true) && it != replacing
            }) { "Для адреса уже задан Authorization" }
        }
    }

    suspend fun addCustomHeader(header: CustomHeader) {
        database.withTransaction {
            validateHeader(header)
            customHeaderDao.insert(header)
            touchServer(header.baseUrl)
        }
    }

    suspend fun updateCustomHeader(oldHeader: CustomHeader, newHeader: CustomHeader) {
        database.withTransaction {
            validateHeader(newHeader, oldHeader)
            customHeaderDao.delete(oldHeader.baseUrl, oldHeader.name)
            customHeaderDao.insert(newHeader)
            touchServer(oldHeader.baseUrl)
            touchServer(newHeader.baseUrl)
        }
    }

    suspend fun deleteCustomHeader(header: CustomHeader) {
        customHeaderDao.delete(header.baseUrl, header.name)
        touchServer(header.baseUrl)
    }

    fun isGlobalMuted(): Boolean {
        val mutedUntil = getGlobalMutedUntil()
        return mutedUntil == 1L || (mutedUntil > 1L && mutedUntil > System.currentTimeMillis()/1000)
    }

    fun getGlobalMutedUntil(): Long {
        return sharedPrefs.getLong(SHARED_PREFS_MUTED_UNTIL_TIMESTAMP, 0L)
    }

    fun setGlobalMutedUntil(mutedUntilTimestamp: Long) {
        sharedPrefs.edit {
            putLong(SHARED_PREFS_MUTED_UNTIL_TIMESTAMP, mutedUntilTimestamp)
        }
    }

    fun checkGlobalMutedUntil(): Boolean {
        val mutedUntil = sharedPrefs.getLong(SHARED_PREFS_MUTED_UNTIL_TIMESTAMP, 0L)
        val expired = mutedUntil > 1L && System.currentTimeMillis()/1000 > mutedUntil
        if (expired) {
            sharedPrefs.edit {
                putLong(SHARED_PREFS_MUTED_UNTIL_TIMESTAMP, 0L)
            }
            return true
        }
        return false
    }

    fun getLastShareTopics(): List<String> {
        val topics = sharedPrefs.getString(SHARED_PREFS_LAST_TOPICS, "") ?: ""
        return topics.split("\n").filter { validUrl(it) }
    }

    fun addLastShareTopic(topic: String) {
        val topics = (getLastShareTopics().filterNot { it == topic } + topic).takeLast(LAST_TOPICS_COUNT)
        sharedPrefs.edit {
            putString(SHARED_PREFS_LAST_TOPICS, topics.joinToString(separator = "\n"))
        }
    }

    private fun toSubscriptionList(list: List<SubscriptionWithMetadata>): List<Subscription> {
        return list.map { s ->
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
                displayName = s.displayName,
                totalCount = s.totalCount,
                newCount = s.newCount,
                lastActive = s.lastActive,
                connectionDetails = connectionDetails[s.baseUrl] ?: ConnectionDetails()
            )
        }
    }

    private fun toSubscription(s: SubscriptionWithMetadata?): Subscription? {
        if (s == null) {
            return null
        }
        return Subscription(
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
            displayName = s.displayName,
            totalCount = s.totalCount,
            newCount = s.newCount,
            lastActive = s.lastActive,
            connectionDetails = connectionDetails[s.baseUrl] ?: ConnectionDetails()
        )
    }

    fun updateConnectionDetails(baseUrl: String, state: ConnectionState, error: Throwable? = null, nextRetryTime: Long = 0L) {
        val current = connectionDetails[baseUrl]
        // How long we've been away from a healthy CONNECTED state, for the connection-lost alert.
        // Must NOT key off `error`: routine drops (EOF / stream reset) are reported with error=null to
        // suppress the UI warning icon, but they are still disconnections and must keep the clock running.
        // Cleared only once we're actually CONNECTED (or the subscription goes away).
        val disconnectedSince = when {
            state == ConnectionState.CONNECTED -> 0L
            state == ConnectionState.NOT_APPLICABLE -> 0L
            current != null && current.disconnectedSince > 0L -> current.disconnectedSince // preserve episode start
            else -> System.currentTimeMillis() // first tick of a new disconnection episode
        }
        val details = ConnectionDetails(state, error, nextRetryTime, disconnectedSince,
            current?.activeEndpoint, current?.attemptedEndpoint, current?.endpointFailures.orEmpty())
        if (current != details) {
            if (state == ConnectionState.NOT_APPLICABLE && error == null) {
                connectionDetails.remove(baseUrl)
            } else {
                connectionDetails[baseUrl] = details
            }
            connectionDetailsLiveData.postValue(connectionDetails.toMap())
            Log.d(TAG, "Connection details updated for $baseUrl: state=$state, error=${error?.message}, nextRetry=$nextRetryTime")
        }
    }

    fun updateEndpointDetails(baseUrl: String, active: String?, attempted: String?, failures: List<io.heckel.ntfy.service.EndpointFailure>) {
        connectionDetails.compute(baseUrl) { _, old ->
            (old ?: ConnectionDetails()).copy(activeEndpoint = active, attemptedEndpoint = attempted, endpointFailures = failures.toList())
        }
        connectionDetailsLiveData.postValue(connectionDetails.toMap())
    }

    fun getConnectionDetailsLiveData(): LiveData<Map<String, ConnectionDetails>> {
        return connectionDetailsLiveData
    }

    fun getConnectionDetails(): Map<String, ConnectionDetails> {
        return connectionDetails.toMap()
    }

    fun clearConnectionDetails() {
        connectionDetails.clear()
        connectionDetailsLiveData.postValue(emptyMap())
    }

    fun getConnectionForceReconnectVersion(baseUrl: String): Long {
        return connectionForceReconnectVersions[baseUrl] ?: 0L
    }

    fun incrementConnectionForceReconnectVersion(baseUrl: String) {
        connectionForceReconnectVersions.compute(baseUrl) { _, current -> (current ?: 0L) + 1 }
        Log.d(TAG, "Connection force reconnect version incremented for $baseUrl: ${connectionForceReconnectVersions[baseUrl]}")
    }

    companion object {
        /**
         * Escapes the LIKE wildcards % and _, and the escape character itself, so that a search
         * query matches them literally. The search query in [NotificationDao] uses ESCAPE '\'.
         */
        fun escapeLike(query: String): String {
            return query
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_")
        }

        const val SHARED_PREFS_ID = "MainPreferences"
        const val SHARED_PREFS_POLL_WORKER_VERSION = "PollWorkerVersion"
        const val SHARED_PREFS_DELETE_WORKER_VERSION = "DeleteWorkerVersion"
        const val SHARED_PREFS_AUTO_RESTART_WORKER_VERSION = "AutoRestartWorkerVersion"
        const val SHARED_PREFS_MUTED_UNTIL_TIMESTAMP = "MutedUntil"
        const val SHARED_PREFS_MIN_PRIORITY = "MinPriority"
        const val SHARED_PREFS_AUTO_DOWNLOAD_MAX_SIZE = "AutoDownload"
        const val SHARED_PREFS_AUTO_DELETE_SECONDS = "AutoDelete"
        const val SHARED_PREFS_CONNECTION_PROTOCOL = "ConnectionProtocol"
        const val SHARED_PREFS_DARK_MODE = "DarkMode"
        const val SHARED_PREFS_DYNAMIC_COLORS = "DynamicColors"
        const val SHARED_PREFS_BROADCAST_ENABLED = "BroadcastEnabled"
        const val SHARED_PREFS_FIREBASE_DELIVERY = "FirebaseDelivery" // Play flavor only
        const val SHARED_PREFS_UNIFIEDPUSH_ENABLED = "UnifiedPushEnabled"
        const val SHARED_PREFS_INSISTENT_MAX_PRIORITY_ENABLED = "InsistentMaxPriority"
        const val SHARED_PREFS_RECORD_LOGS_ENABLED = "RecordLogs"
        const val SHARED_PREFS_MESSAGE_BAR_ENABLED = "MessageBarEnabled"
        const val SHARED_PREFS_BATTERY_OPTIMIZATIONS_REMIND_TIME = "BatteryOptimizationsRemindTime" // Timestamp as millis
        const val SHARED_PREFS_WEBSOCKET_REMIND_TIME = "JsonStreamRemindTime" // "Use WebSocket" banner (used to be JSON stream deprecation banner), timestamp as millis
        const val SHARED_PREFS_WEBSOCKET_RECONNECT_REMIND_TIME = "WebSocketReconnectRemindTime" // Timestamp as millis
        const val SHARED_PREFS_UNIFIED_PUSH_BASE_URL = "UnifiedPushBaseURL" // Legacy key required for migration to DefaultBaseURL
        const val SHARED_PREFS_DEFAULT_BASE_URL = "DefaultBaseURL"
        const val SHARED_PREFS_CONNECTION_ALERT_SECONDS = "ConnectionAlertSeconds"
        const val SHARED_PREFS_CONNECTION_ALERT_SNOOZE_UNTIL_TIME = "ConnectionAlertSnoozeUntilTime" // Timestamp in millis
        const val SHARED_PREFS_LAST_TOPICS = "LastTopics"

        private const val LAST_TOPICS_COUNT = 3

        const val MIN_PRIORITY_USE_GLOBAL = 0
        const val MIN_PRIORITY_ANY = 1

        const val MUTED_UNTIL_SHOW_ALL = 0L
        const val MUTED_UNTIL_FOREVER = 1L
        const val MUTED_UNTIL_TOMORROW = 2L

        private const val ONE_MB_BYTES = 1024 * 1024L
        const val AUTO_DOWNLOAD_NEVER = 0L // Values must match values.xml
        const val AUTO_DOWNLOAD_ALWAYS = 1L
        const val AUTO_DOWNLOAD_DEFAULT = ONE_MB_BYTES

        private const val ONE_HOUR_SECONDS = 60 * 60L
        private const val ONE_DAY_SECONDS = 24 * ONE_HOUR_SECONDS

        const val AUTO_DELETE_USE_GLOBAL = -1L // Values must match values.xml
        const val AUTO_DELETE_NEVER = 0L
        const val AUTO_DELETE_ONE_DAY_SECONDS = ONE_DAY_SECONDS
        const val AUTO_DELETE_THREE_DAYS_SECONDS = 3 * ONE_DAY_SECONDS
        const val AUTO_DELETE_ONE_WEEK_SECONDS = 7 * ONE_DAY_SECONDS
        const val AUTO_DELETE_ONE_MONTH_SECONDS = 30 * ONE_DAY_SECONDS
        const val AUTO_DELETE_THREE_MONTHS_SECONDS = 90 * ONE_DAY_SECONDS
        const val AUTO_DELETE_DEFAULT_SECONDS = AUTO_DELETE_ONE_MONTH_SECONDS

        const val INSISTENT_MAX_PRIORITY_USE_GLOBAL = -1 // Values must match values.xml
        const val INSISTENT_MAX_PRIORITY_ENABLED = 1 // 0 = Disabled (but not needed in code)

        const val CONNECTION_ALERT_NEVER = 0L
        const val CONNECTION_ALERT_FIVE_MINUTES_SECONDS = 5 * 60L
        const val CONNECTION_ALERT_FIFTEEN_MINUTES_SECONDS = 15 * 60L
        const val CONNECTION_ALERT_ONE_HOUR_SECONDS = ONE_HOUR_SECONDS
        const val CONNECTION_ALERT_THREE_HOURS_SECONDS = 3 * ONE_HOUR_SECONDS
        const val CONNECTION_ALERT_TWELVE_HOURS_SECONDS = 12 * ONE_HOUR_SECONDS
        const val CONNECTION_ALERT_DEFAULT = CONNECTION_ALERT_NEVER

        const val CONNECTION_PROTOCOL_JSONHTTP = "jsonhttp"
        const val CONNECTION_PROTOCOL_WS = "ws"
        const val FIREBASE_DELIVERY_AUTO = "auto" // Follow the server; "topic" and "device" match the registration API
        const val FIREBASE_DELIVERY_TOPIC = "topic"
        const val FIREBASE_DELIVERY_DEVICE = "device"

        const val BATTERY_OPTIMIZATIONS_REMIND_TIME_ALWAYS = 1L
        const val BATTERY_OPTIMIZATIONS_REMIND_TIME_NEVER = Long.MAX_VALUE

        const val WEBSOCKET_REMIND_TIME_ALWAYS = 1L
        const val WEBSOCKET_REMIND_TIME_NEVER = Long.MAX_VALUE

        const val WEBSOCKET_RECONNECT_REMIND_TIME_ALWAYS = 1L
        const val WEBSOCKET_RECONNECT_REMIND_TIME_NEVER = Long.MAX_VALUE

        private const val TAG = "NtfyRepository"
        private var instance: Repository? = null

        fun getInstance(context: Context): Repository {
            val database = Database.getInstance(context.applicationContext)
            val sharedPrefs = context.getSharedPreferences(SHARED_PREFS_ID, Context.MODE_PRIVATE)
            return getInstance(sharedPrefs, database)
        }

        private fun getInstance(sharedPrefs: SharedPreferences, database: Database): Repository {
            return synchronized(Repository::class) {
                val newInstance = instance ?: Repository(sharedPrefs, database)
                instance = newInstance
                newInstance
            }
        }
    }
}

/* https://stackoverflow.com/a/57079290/1440785 */
fun <T, K, R> LiveData<T>.combineWith(
    liveData: LiveData<K>,
    block: (T?, K?) -> R
): LiveData<R> {
    val result = MediatorLiveData<R>()
    result.addSource(this) {
        result.value = block(this.value, liveData.value)
    }
    result.addSource(liveData) {
        result.value = block(this.value, liveData.value)
    }
    return result
}
