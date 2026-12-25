package com.mobilerun.portal.aagna.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64

class MemoryStoreTest {

    private class FakeStorage : KeyValueStorage {
        val map = mutableMapOf<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String) {
            map[key] = value
        }
        override fun remove(key: String) {
            map.remove(key)
        }
    }

    private class ReversingBase64Cipher : StringCipher {
        override fun encrypt(plaintext: String): String {
            val encoded = Base64.getEncoder().encodeToString(plaintext.toByteArray(Charsets.UTF_8))
            return "ENC:${encoded.reversed()}"
        }

        override fun decrypt(ciphertext: String): String {
            val payload = ciphertext.removePrefix("ENC:").reversed()
            return String(Base64.getDecoder().decode(payload), Charsets.UTF_8)
        }
    }

    private lateinit var storage: FakeStorage
    private lateinit var cipher: ReversingBase64Cipher
    private lateinit var store: MemoryStoreCore

    @Before
    fun setUp() {
        storage = FakeStorage()
        cipher = ReversingBase64Cipher()
        store = MemoryStoreCore(storage = storage, cipher = cipher)
    }

    @Test
    fun storageValuesAreEncryptedNotPlaintext() {
        val secretFact = "My name is Ravindra"
        assertTrue(store.addFact(MemoryCategory.IDENTITY, secretFact, nowMs = 1000L))

        assertTrue(storage.map.isNotEmpty())
        for (rawStored in storage.map.values) {
            assertFalse("Stored value must not contain plaintext fact", rawStored.contains(secretFact))
        }
    }

    @Test
    fun addFact_storesAcrossCategoriesAndDeduplicatesCaseInsensitively() {
        assertTrue(store.addFact(MemoryCategory.IDENTITY, "Lives in Hyderabad", nowMs = 1L))
        assertTrue(store.addFact(MemoryCategory.PEOPLE, "Sister is Ananya", nowMs = 2L))
        assertTrue(store.addFact(MemoryCategory.GOALS, "Finish thesis", nowMs = 3L))
        assertTrue(store.addFact(MemoryCategory.PREFERENCES, "Prefers Telugu replies", nowMs = 4L))
        assertTrue(store.addFact(MemoryCategory.EPISODIC, "Booked train ticket", nowMs = 5L))

        // Duplicate with different casing should be rejected.
        assertFalse(store.addFact(MemoryCategory.PREFERENCES, "prefers telugu replies", nowMs = 6L))

        assertEquals(5, store.listFacts().size)
        assertEquals(1, store.listFacts(MemoryCategory.PREFERENCES).size)
    }

    @Test
    fun buildPromptContext_isStrictlyWithin550Chars() {
        assertEquals(550, MemoryStoreCore.MAX_PROMPT_CHARS)
        repeat(20) { i ->
            store.addFact(
                MemoryCategory.EPISODIC,
                "Long episodic fact number $i with plenty of extra descriptive detail to exceed the prompt budget",
                nowMs = i.toLong(),
            )
        }

        val ctx = store.buildPromptContext()
        assertTrue("Expected non-empty context", ctx.isNotEmpty())
        assertTrue("Expected context <= 550 chars, got ${ctx.length}", ctx.length <= MemoryStoreCore.MAX_PROMPT_CHARS)
    }

    @Test
    fun incognitoMode_blocksAddFactAndReturnsEmptyPromptContext() {
        assertTrue(store.addFact(MemoryCategory.IDENTITY, "Visible when normal", nowMs = 1L))

        store.setIncognito(true)
        assertTrue(store.isIncognito())
        assertFalse(store.addFact(MemoryCategory.EPISODIC, "Should not be saved", nowMs = 2L))
        assertEquals("", store.buildPromptContext())
        assertEquals(1, store.listFacts().size)

        store.setIncognito(false)
        assertFalse(store.isIncognito())
        assertTrue(store.buildPromptContext().contains("Visible when normal"))
    }

    @Test
    fun removeFact_deletesOnlyTargetEntry() {
        assertTrue(store.addFact(MemoryCategory.PEOPLE, "Friend A", nowMs = 1L))
        assertTrue(store.addFact(MemoryCategory.PEOPLE, "Friend B", nowMs = 2L))

        val facts = store.listFacts(MemoryCategory.PEOPLE)
        assertEquals(2, facts.size)
        val targetId = facts.first().id

        assertTrue(store.removeFact(targetId))
        assertEquals(1, store.listFacts(MemoryCategory.PEOPLE).size)
        assertFalse(store.listFacts(MemoryCategory.PEOPLE).any { it.id == targetId })
    }

    @Test
    fun forgetAll_wipesMemoryAndPreservesApiKeySecret() {
        assertTrue(store.addFact(MemoryCategory.IDENTITY, "User X", nowMs = 1L))
        store.putSecret("api_key", "super-secret-value")

        store.forgetAll()

        assertTrue(store.listFacts().isEmpty())
        assertEquals("", store.buildPromptContext())
        assertNull(storage.getString(MemoryStoreCore.KEY_ENTRIES))
        assertEquals("super-secret-value", store.getSecret("api_key"))
    }

    @Test
    fun putSecretAndGetSecret_roundTripsEncryptedValue() {
        val secret = "sk-test-example-12345"
        store.putSecret("service_key", secret)

        val storedRaw = storage.map.values.firstOrNull()
        assertNotEquals(secret, storedRaw)
        assertFalse(storedRaw.orEmpty().contains(secret))
        assertEquals(secret, store.getSecret("service_key"))
        assertNull(store.getSecret("missing_key"))
    }
}
