package inc.`fun`.joyride.agent.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies the encrypted backup file that lets personal memory survive an uninstall/reinstall:
 * self-contained passphrase encryption, integrity checks, validation, non-destructive merge, and
 * automatic mirroring on memory writes.
 */
class MemoryBackupTest {
    private val passphrase = "correct-horse-battery"

    private fun sampleEntries() = listOf(
        MemoryEntry("contact.email", "aarav@example.org", 1_700_000_000_000L),
        MemoryEntry("education.university", "IIT Bombay", 1_700_000_000_500L),
        MemoryEntry("address.current.city", "Mumbai", 1_700_000_001_000L),
        MemoryEntry("preferences.diet", "vegetarian 🥗", 1_700_000_001_500L),
    )

    @Test fun encryptedBackupRoundTripsAndHidesPlaintext() {
        val entries = sampleEntries()
        val created = MemoryBackup.create(entries, passphrase, exportedAtMs = 1_800_000_000_000L)
        assertFalse(created.bytes.decodeToString().contains("IIT Bombay"))
        assertFalse(created.bytes.decodeToString().contains(passphrase))
        assertFalse(created.bytes.decodeToString().contains("aarav@example.org"))

        val read = MemoryBackup.read(created.bytes, passphrase)
        assertTrue(read is MemoryBackup.ReadResult.Ok)
        read as MemoryBackup.ReadResult.Ok
        assertEquals(entries.associateBy { it.key }, read.payload.entries)
        assertEquals(1_800_000_000_000L, read.payload.exportedAtMs)
        assertEquals(0, read.skipped)
        assertEquals(created.salt.toList(), read.salt.toList())
        assertEquals(created.iterations, read.iterations)
        assertEquals(MemoryBackup.DEFAULT_ITERATIONS, read.iterations)
    }

    @Test fun wrongPassphraseFailsCleanly() {
        val created = MemoryBackup.create(sampleEntries(), passphrase)
        val read = MemoryBackup.read(created.bytes, "wrong-passphrase-123")
        assertTrue(read is MemoryBackup.ReadResult.Failure)
        assertEquals("bad_passphrase", (read as MemoryBackup.ReadResult.Failure).code)
    }

    @Test fun tamperedFileIsRejected() {
        val created = MemoryBackup.create(sampleEntries(), passphrase)

        val flippedCiphertext = created.bytes.copyOf()
        flippedCiphertext[flippedCiphertext.lastIndex - 20] = (flippedCiphertext[flippedCiphertext.lastIndex - 20].toInt() xor 0x01).toByte()
        val ctRead = MemoryBackup.read(flippedCiphertext, passphrase)
        assertTrue(ctRead is MemoryBackup.ReadResult.Failure)

        val flippedSalt = created.bytes.copyOf()
        flippedSalt[14] = (flippedSalt[14].toInt() xor 0x01).toByte()
        val saltRead = MemoryBackup.read(flippedSalt, passphrase)
        assertTrue(saltRead is MemoryBackup.ReadResult.Failure)

        val flippedMagic = created.bytes.copyOf()
        flippedMagic[0] = 'X'.code.toByte()
        val magicRead = MemoryBackup.read(flippedMagic, passphrase)
        assertTrue(magicRead is MemoryBackup.ReadResult.Failure)
        assertEquals("invalid_file", (magicRead as MemoryBackup.ReadResult.Failure).code)
    }

    @Test fun truncatedGarbageAndOversizedFilesAreRejected() {
        for (bytes in listOf(ByteArray(0), ByteArray(10), "not a backup file at all".toByteArray(), ByteArray(80) { 7 })) {
            val read = MemoryBackup.read(bytes, passphrase)
            assertTrue(read is MemoryBackup.ReadResult.Failure)
        }
        val huge = ByteArray(MemoryBackup.MAX_BACKUP_BYTES + 1)
        assertTrue(MemoryBackup.read(huge, passphrase) is MemoryBackup.ReadResult.Failure)
    }

    @Test fun shortPassphraseIsRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            MemoryBackup.create(sampleEntries(), "short")
        }
    }

    @Test fun rewriteReusesKeyAndSaltForAutoBackup() {
        val created = MemoryBackup.create(sampleEntries(), passphrase)
        val updated = sampleEntries().map {
            if (it.key == "address.current.city") it.copy(value = "Pune", updatedAtMs = 1_700_000_009_000L) else it
        }
        val rewritten = MemoryBackup.rewrite(updated, created.key, created.salt, created.iterations, exportedAtMs = 1_800_000_000_123L)
        assertNotNull(rewritten)

        val read = MemoryBackup.read(rewritten!!, passphrase)
        assertTrue(read is MemoryBackup.ReadResult.Ok)
        read as MemoryBackup.ReadResult.Ok
        assertEquals("Pune", read.payload.entries.getValue("address.current.city").value)
        assertEquals(created.salt.toList(), read.salt.toList())
        assertEquals(1_800_000_000_123L, read.payload.exportedAtMs)

        assertNull(MemoryBackup.rewrite(updated, ByteArray(5), created.salt, created.iterations))
        assertNull(MemoryBackup.rewrite(updated, created.key, ByteArray(5), created.iterations))
        assertNull(MemoryBackup.rewrite(updated, created.key, created.salt, 1))
    }

    @Test fun readSkipsInvalidForbiddenAndOverlongEntries() {
        val entries = listOf(
            MemoryEntry("identity.full_name", "Aarav", 10L),
            MemoryEntry("work.company", "Acme", 10L),
            MemoryEntry("password", "hunter2", 10L),
            MemoryEntry("payment.card_number", "4111111111111111", 10L),
            MemoryEntry("identity.note", "otp=123456", 10L),
            MemoryEntry("preferences.long", "x".repeat(PersonalMemoryStore.MAX_VALUE_CHARS + 1), 10L),
            MemoryEntry("*", "wildcard", 10L),
        )
        val created = MemoryBackup.create(entries, passphrase)
        val read = MemoryBackup.read(created.bytes, passphrase)
        assertTrue(read is MemoryBackup.ReadResult.Ok)
        read as MemoryBackup.ReadResult.Ok
        assertEquals(setOf("identity.full_name", "work.company"), read.payload.entries.keys)
        assertEquals(5, read.skipped)
    }

    @Test fun mergeAddsUpdatesAndNeverDeletesLocalEntries() {
        val existing = mapOf(
            "education.university" to MemoryEntry("education.university", "Old University", 100L),
            "work.company" to MemoryEntry("work.company", "Newer Local Co", 500L),
            "contact.email" to MemoryEntry("contact.email", "same@example.org", 100L),
        )
        val incoming = mapOf(
            "education.university" to MemoryEntry("education.university", "New University", 200L),
            "work.company" to MemoryEntry("work.company", "Older Backup Co", 300L),
            "contact.email" to MemoryEntry("contact.email", "same@example.org", 400L),
            "address.current.city" to MemoryEntry("address.current.city", "Pune", 150L),
            "identity.bad" to MemoryEntry("identity.bad", "otp=123456", 150L),
            "password" to MemoryEntry("password", "secret", 150L),
        )
        val merged = MemoryBackup.merge(existing, incoming)
        assertEquals("New University", merged.entries.getValue("education.university").value)
        assertEquals("Newer Local Co", merged.entries.getValue("work.company").value)
        assertEquals("same@example.org", merged.entries.getValue("contact.email").value)
        assertEquals("Pune", merged.entries.getValue("address.current.city").value)
        assertFalse(merged.entries.containsKey("password"))
        assertFalse(merged.entries.containsKey("identity.bad"))
        assertEquals(1, merged.added)
        assertEquals(1, merged.updated)
        assertEquals(2, merged.unchanged)
        assertEquals(2, merged.skipped)
    }

    @Test fun memoriesSurviveSimulatedUninstallAndReinstall() {
        val oldBackend = InMemoryBackend()
        oldBackend.seed(
            mapOf(
                "education.university" to "IIT Bombay",
                "identity.full_name" to "Aarav Sharma",
                "address.current.city" to "Mumbai",
                "contact.email" to "aarav@example.org",
            ),
            updatedAtMs = 1_700_000_000_000L,
        )
        val oldStore = PersonalMemoryStore(oldBackend)
        val backup = MemoryBackup.create(oldStore.listAllForManagement(), passphrase)

        // Simulated reinstall: brand-new empty backend and Keystore, only the file + passphrase remain.
        val read = MemoryBackup.read(backup.bytes, passphrase)
        assertTrue(read is MemoryBackup.ReadResult.Ok)
        read as MemoryBackup.ReadResult.Ok
        val freshBackend = InMemoryBackend()
        freshBackend.resetCounters()
        val freshStore = PersonalMemoryStore(freshBackend)

        val outcome = freshStore.restoreForManagement(read.payload.entries)
        assertEquals(4, outcome.added)
        assertEquals(0, outcome.updated)
        assertEquals(4, outcome.total)
        assertEquals(
            mapOf("education.university" to "IIT Bombay", "identity.full_name" to "Aarav Sharma"),
            freshStore.getFields(listOf("education.university", "identity.full_name")),
        )
        assertEquals("Mumbai", freshStore.getFields(listOf("address.current.city"))["address.current.city"])
    }

    @Test fun restoreKeepsNewerLocalCopiesAndCountsSkipped() {
        val backend = InMemoryBackend()
        backend.seed(
            mapOf(
                "education.university" to "Local Newer University",
                "contact.email" to "aarav@example.org",
            ),
            updatedAtMs = 500L,
        )
        val store = PersonalMemoryStore(backend, clock = { 1_000L })
        val incoming = mapOf(
            "education.university" to MemoryEntry("education.university", "Backup Older University", 100L),
            "contact.email" to MemoryEntry("contact.email", "aarav@example.org", 100L),
            "address.current.city" to MemoryEntry("address.current.city", "Pune", 100L),
            "password" to MemoryEntry("password", "hunter2", 100L),
            "preferences.long" to MemoryEntry("preferences.long", "x".repeat(PersonalMemoryStore.MAX_VALUE_CHARS + 1), 100L),
        )
        val outcome = store.restoreForManagement(incoming)
        assertEquals(1, outcome.added)
        assertEquals(0, outcome.updated)
        assertEquals(2, outcome.unchanged)
        assertEquals(2, outcome.skipped)
        assertEquals(3, outcome.total)
        assertEquals("Local Newer University", store.getFields(listOf("education.university"))["education.university"])
        assertEquals("Pune", store.getFields(listOf("address.current.city"))["address.current.city"])
    }

    @Test fun restoreWithNewerBackupUpdatesLocalCopy() {
        val backend = InMemoryBackend()
        backend.seed(mapOf("work.company" to "Old Co"), updatedAtMs = 100L)
        val store = PersonalMemoryStore(backend, clock = { 1_000L })
        val incoming = mapOf("work.company" to MemoryEntry("work.company", "New Co", 200L))
        val outcome = store.restoreForManagement(incoming)
        assertEquals(0, outcome.added)
        assertEquals(1, outcome.updated)
        assertEquals(1, outcome.total)
        assertEquals("New Co", store.getFields(listOf("work.company"))["work.company"])
    }

    @Test fun backingUpBackendMirrorsWritesAndClearsButNotReads() {
        val inner = InMemoryBackend()
        val mirrors = ArrayList<List<MemoryEntry>>()
        val backend = BackingUpMemoryBackend(inner) { mirrors += it.toList() }
        val store = PersonalMemoryStore(backend, clock = { 777L })

        backend.hasData()
        backend.readAll()
        assertTrue(mirrors.isEmpty())

        val saved = store.save("work.company", "Acme")
        assertTrue(saved is MemoryWriteResult.Ok)
        assertEquals(1, mirrors.size)
        assertEquals(listOf(MemoryEntry("work.company", "Acme", 777L)), mirrors[0])

        store.getFields(listOf("work.company"))
        store.search("company", emptyList())
        store.listAllForManagement()
        assertEquals(1, mirrors.size)

        store.update("work.company", "Acme Labs")
        assertEquals(2, mirrors.size)
        assertEquals("Acme Labs", mirrors[1].single().value)

        store.forget("work.company")
        assertEquals(3, mirrors.size)
        assertTrue(mirrors[2].isEmpty())
    }

    @Test fun failingMirrorNeverBreaksMemoryWrites() {
        val backend = BackingUpMemoryBackend(InMemoryBackend()) { throw IllegalStateException("disk full") }
        val store = PersonalMemoryStore(backend, clock = { 100L })
        assertTrue(store.save("preferences.language", "Hindi") is MemoryWriteResult.Ok)
        assertEquals("Hindi", store.getFields(listOf("preferences.language"))["preferences.language"])
        assertTrue(store.clearAllForManagement() == Unit)
        assertTrue(store.listAllForManagement().isEmpty())
    }
}
