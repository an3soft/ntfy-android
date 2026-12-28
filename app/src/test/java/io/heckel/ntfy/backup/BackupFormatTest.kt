package io.heckel.ntfy.backup

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.StringReader

class BackupFormatTest {
    private fun parse(body: String) = BackupFormat.parse(StringReader(body))

    @Test
    fun supportedVersionsAndMissingLegacyAuthType() {
        for (version in listOf(1, 2)) {
            assertEquals(version, parse("""{"magic":"ntfy2586","version":$version}""").version)
        }
        val backup = parse("""{"magic":"ntfy2586","version":1,"users":[{"baseUrl":"https://example.org","username":"имя","password":"пароль"}]}""")
        val user = BackupFormat.normalizeUser(1, backup.users!!.single()!!, "https://example.org")
        assertEquals("basic", user.authType)
        assertEquals("имя", user.username)
        assertEquals("пароль", user.password)
        assertNull(user.token)
    }

    @Test
    fun rejectsUnsupportedMissingAndCoercedVersions() {
        for (version in listOf("0", "3", "null", "\"2\"", "true", "2.5", "2147483648")) {
            assertThrows(InvalidBackupFileException::class.java) {
                parse("""{"magic":"ntfy2586","version":$version}""")
            }
        }
        assertThrows(InvalidBackupFileException::class.java) { parse("""{"magic":"ntfy2586"}""") }
        assertThrows(InvalidBackupFileException::class.java) { parse("""{"magic":"другой","version":2}""") }
    }

    @Test
    fun rejectsGsonCoercionAndOverflowInNestedData() {
        for (fields in listOf(
            "\"settings\":{\"dynamicColors\":\"true\"}",
            "\"settings\":{\"minPriority\":2147483648}",
            "\"settings\":{\"autoDeleteSeconds\":9223372036854775808}",
            "\"users\":[{\"username\":42}]",
            "\"servers\":[{\"endpoints\":[false]}]",
            "\"eventReceipts\":[{\"subscriptionId\":1.5,\"eventId\":\"событие\"}]"
        )) {
            assertThrows(InvalidBackupFileException::class.java) {
                parse("""{"magic":"ntfy2586","version":2,$fields}""")
            }
        }
    }

    @Test
    fun tokenNormalizationRequiresExplicitVersionTwoAuthType() {
        val token = User("https://example.org", null, null, "token", "tk_example")
        val normalized = BackupFormat.normalizeUser(2, token, "https://canonical.example.org")
        assertEquals("https://canonical.example.org", normalized.baseUrl)
        assertEquals("", normalized.username)
        assertEquals("", normalized.password)
        assertEquals("tk_example", normalized.token)
        assertThrows(InvalidBackupFileException::class.java) {
            BackupFormat.normalizeUser(2, token.copy(authType = null), "https://example.org")
        }
        assertThrows(InvalidBackupFileException::class.java) {
            BackupFormat.normalizeUser(1, token, "https://example.org")
        }
        assertThrows(IllegalArgumentException::class.java) {
            BackupFormat.normalizeUser(2, token.copy(token = "Bearer tk_example"), "https://example.org")
        }
        assertThrows(IllegalArgumentException::class.java) {
            BackupFormat.normalizeUser(2, token.copy(token = "tk_example\r\n"), "https://example.org")
        }
    }

    @Test
    fun receiptsRoundTripPreservesDeletedEventIdsWithoutNotification() {
        val backup = parse("""{"magic":"ntfy2586","version":2,"notifications":[],"eventReceipts":[{"subscriptionId":8,"eventId":"удалённое-событие"},{"subscriptionId":8,"eventId":"очистка-темы"}]}""")
        val restored = BackupFormat.normalizeReceipts(parse(Gson().toJson(backup)).eventReceipts)
        assertEquals(listOf("удалённое-событие", "очистка-темы"), restored.map { it.eventId })
        assertEquals(listOf(8L, 8L), restored.map { it.subscriptionId })
        assertEquals(emptyList<Any>(), BackupFormat.normalizeReceipts(null))
    }

    private fun snapshot(id: String, deleted: Boolean = false) = io.heckel.ntfy.db.Notification(
        id = id, subscriptionId = 1, timestamp = 1, sequenceId = "последовательность",
        title = "", message = "сообщение", contentType = "", encoding = "", notificationId = 0,
        priority = 3, tags = "", click = "", icon = null, actions = null, attachment = null, deleted = deleted,
    )

    @Test
    fun snapshotAcceptsAllVersionsOnEmptyDatabaseWithoutMutatingDeletedFlags() {
        val old = snapshot("старое", deleted = true)
        val current = snapshot("новое")
        BackupFormat.validateNotificationConflicts(emptyList(), listOf(old, current))
        assertEquals(true, old.deleted)
        assertEquals(false, current.deleted)
        BackupFormat.validateNotificationConflicts(listOf(current.copy(notificationId = 73)), listOf(current))
    }

    @Test
    fun snapshotRejectsLocalSequenceVersionAndSameIdContentConflicts() {
        val imported = snapshot("старое")
        for (local in listOf(
            snapshot("новое"),
            imported.copy(subscriptionId = 2),
            imported.copy(message = "другое содержимое"),
            imported.copy(deleted = true),
        )) {
            assertThrows(InvalidBackupFileException::class.java) {
                BackupFormat.validateNotificationConflicts(listOf(local), listOf(imported))
            }
        }
    }

    @Test
    fun receiptsRejectNullInvalidAndDuplicateEntries() {
        for (receipts in listOf(
            listOf(null),
            listOf(EventReceiptBackup(null, "событие")),
            listOf(EventReceiptBackup(0, "событие")),
            listOf(EventReceiptBackup(1, "")),
            listOf(EventReceiptBackup(1, "событие\n")),
            listOf(EventReceiptBackup(1, "событие"), EventReceiptBackup(1, "событие"))
        )) {
            assertThrows(InvalidBackupFileException::class.java) { BackupFormat.normalizeReceipts(receipts) }
        }
        assertEquals(2, BackupFormat.normalizeReceipts(listOf(EventReceiptBackup(1, "событие"), EventReceiptBackup(2, "событие"))).size)
    }
}
