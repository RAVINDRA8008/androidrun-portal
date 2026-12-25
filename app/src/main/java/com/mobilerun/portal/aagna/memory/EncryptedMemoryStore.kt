package com.mobilerun.portal.aagna.memory

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class MemoryCategory(val label: String) {
    IDENTITY("Identity"),
    PEOPLE("Inner Circle"),
    GOALS("Goals"),
    PREFERENCES("Preferences"),
    EPISODIC("Moments")
}

data class MemoryEntry(
    val id: String,
    val category: MemoryCategory,
    val fact: String,
    val timestampMs: Long
)

interface KeyValueStorage {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun remove(key: String)
}

interface StringCipher {
    fun encrypt(plainText: String): String
    fun decrypt(cipherText: String): String?
}

/**
 * Pure-JVM memory store engine backed by injected [KeyValueStorage] and [StringCipher]
 * so unit tests can exercise encryption, incognito gating, deduplication, and prompt
 * budget truncation without requiring Android Keystore or Robolectric.
 */
class MemoryStoreCore(
    private val storage: KeyValueStorage,
    private val cipher: StringCipher
) {

    companion object {
        const val MAX_PROMPT_CHARS = 550
        const val MAX_ENTRIES = 150
        const val KEY_ENTRIES = "entries_v1"
        const val KEY_INCOGNITO = "incognito_v1"
        const val KEY_API_KEY = "sarvam_api_key_v1"
        const val KEY_CUSTOM_TTS = "custom_tts_model_v1"
    }

    private val lock = Any()
    private var cache: MutableList<MemoryEntry>? = null

    fun isIncognito(): Boolean {
        return storage.getString(KEY_INCOGNITO) == "true"
    }

    fun setIncognito(enabled: Boolean) {
        storage.putString(KEY_INCOGNITO, if (enabled) "true" else "false")
    }

    fun addFact(
        category: MemoryCategory,
        fact: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val cleaned = fact.trim()
        if (cleaned.isEmpty() || isIncognito()) return false

        synchronized(lock) {
            val entries = loadEntriesLocked()
            val exists = entries.any { it.fact.equals(cleaned, ignoreCase = true) }
            if (exists) return false

            val entry = MemoryEntry(
                id = UUID.randomUUID().toString(),
                category = category,
                fact = cleaned,
                timestampMs = nowMs
            )
            entries.add(entry)
            pruneToMaxEntries(entries)
            persistEntriesLocked(entries)
            return true
        }
    }

    private fun pruneToMaxEntries(entries: MutableList<MemoryEntry>) {
        while (entries.size > MAX_ENTRIES) {
            val oldestEpisodicIdx = entries.indexOfFirst { it.category == MemoryCategory.EPISODIC }
            if (oldestEpisodicIdx >= 0) {
                entries.removeAt(oldestEpisodicIdx)
            } else {
                entries.removeAt(0)
            }
        }
    }

    fun listFacts(category: MemoryCategory? = null): List<MemoryEntry> {
        synchronized(lock) {
            val entries = loadEntriesLocked()
            return if (category == null) {
                entries.toList()
            } else {
                entries.filter { it.category == category }
            }
        }
    }

    fun removeFact(id: String): Boolean {
        synchronized(lock) {
            val entries = loadEntriesLocked()
            val removed = entries.removeAll { it.id == id }
            if (removed) {
                persistEntriesLocked(entries)
            }
            return removed
        }
    }

    fun forgetAll() {
        synchronized(lock) {
            cache = mutableListOf()
            storage.remove(KEY_ENTRIES)
        }
    }

    fun buildPromptContext(maxChars: Int = MAX_PROMPT_CHARS): String {
        if (isIncognito() || maxChars <= 0) return ""
        val entries = listFacts()
        if (entries.isEmpty()) return ""

        val grouped = entries.groupBy { it.category }
        val sb = StringBuilder()

        for (cat in MemoryCategory.values()) {
            val facts = grouped[cat] ?: continue
            if (facts.isEmpty()) continue

            val header = "${cat.label}: "
            val line = header + facts.joinToString("; ") { it.fact }
            val candidate = if (sb.isEmpty()) line else "\n$line"

            if (sb.length + candidate.length <= maxChars) {
                sb.append(candidate)
            } else {
                val remaining = maxChars - sb.length - (if (sb.isEmpty()) 0 else 1)
                if (remaining > header.length + 3) {
                    if (sb.isNotEmpty()) sb.append('\n')
                    sb.append(line.take(remaining - 3)).append("...")
                }
                break
            }
        }

        return if (sb.length <= maxChars) sb.toString() else sb.substring(0, maxChars)
    }

    fun getSecret(key: String): String? {
        val raw = storage.getString(key) ?: return null
        if (raw.isEmpty()) return null
        return cipher.decrypt(raw)
    }

    fun putSecret(key: String, value: String) {
        if (value.isEmpty()) {
            storage.remove(key)
        } else {
            storage.putString(key, cipher.encrypt(value))
        }
    }

    private fun loadEntriesLocked(): MutableList<MemoryEntry> {
        cache?.let { return it }

        val encrypted = storage.getString(KEY_ENTRIES)
        val loaded = mutableListOf<MemoryEntry>()
        if (!encrypted.isNullOrEmpty()) {
            val decrypted = cipher.decrypt(encrypted)
            if (!decrypted.isNullOrEmpty()) {
                try {
                    val array = JSONArray(decrypted)
                    for (i in 0 until array.length()) {
                        val obj = array.optJSONObject(i) ?: continue
                        val id = obj.optString("id").trim()
                        val catName = obj.optString("category").trim()
                        val fact = obj.optString("fact").trim()
                        val ts = obj.optLong("timestampMs", 0L)
                        if (id.isEmpty() || fact.isEmpty()) continue
                        val cat = runCatching { MemoryCategory.valueOf(catName) }
                            .getOrDefault(MemoryCategory.EPISODIC)
                        loaded.add(MemoryEntry(id, cat, fact, ts))
                    }
                } catch (_: Exception) {
                    loaded.clear()
                }
            }
        }
        cache = loaded
        return loaded
    }

    private fun persistEntriesLocked(entries: List<MemoryEntry>) {
        val array = JSONArray()
        for (entry in entries) {
            array.put(
                JSONObject().apply {
                    put("id", entry.id)
                    put("category", entry.category.name)
                    put("fact", entry.fact)
                    put("timestampMs", entry.timestampMs)
                }
            )
        }
        val encrypted = cipher.encrypt(array.toString())
        storage.putString(KEY_ENTRIES, encrypted)
    }
}

/**
 * Hardware-backed Android Keystore AES-256-GCM cipher.
 * Prepends the 12-byte GCM IV to the ciphertext and Base64-encodes with NO_WRAP.
 */
class AndroidKeystoreCipher(
    private val keyAlias: String = "aagna_memory_aes_key"
) : StringCipher {

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LENGTH_BYTES = 12
        private const val GCM_TAG_BITS = 128
    }

    override fun encrypt(plainText: String): String {
        val secretKey = getOrCreateKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val iv = cipher.iv
        val cipherBytes = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + cipherBytes.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(cipherBytes, 0, combined, iv.size, cipherBytes.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    override fun decrypt(cipherText: String): String? {
        return try {
            val combined = Base64.decode(cipherText, Base64.NO_WRAP)
            if (combined.size <= IV_LENGTH_BYTES) return null
            val iv = combined.copyOfRange(0, IV_LENGTH_BYTES)
            val data = combined.copyOfRange(IV_LENGTH_BYTES, combined.size)
            val secretKey = getOrCreateKey()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(data), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(keyAlias, null) as? SecretKey
        if (existing != null) return existing

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }
}

class SharedPrefsStorage(
    context: Context,
    prefsName: String = "aagna_memory_enc"
) : KeyValueStorage {

    private val prefs = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }
}

class EncryptedMemoryStore(context: Context) {

    private val core = MemoryStoreCore(
        storage = SharedPrefsStorage(context),
        cipher = AndroidKeystoreCipher()
    )

    fun addFact(
        category: MemoryCategory,
        fact: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean = core.addFact(category, fact, nowMs)

    fun listFacts(category: MemoryCategory? = null): List<MemoryEntry> = core.listFacts(category)

    fun removeFact(id: String): Boolean = core.removeFact(id)

    fun forgetAll() = core.forgetAll()

    fun buildPromptContext(maxChars: Int = MemoryStoreCore.MAX_PROMPT_CHARS): String =
        core.buildPromptContext(maxChars)

    fun isIncognito(): Boolean = core.isIncognito()

    fun setIncognito(enabled: Boolean) = core.setIncognito(enabled)

    fun getSarvamApiKey(): String = core.getSecret(MemoryStoreCore.KEY_API_KEY).orEmpty()

    fun setSarvamApiKey(key: String) = core.putSecret(MemoryStoreCore.KEY_API_KEY, key.trim())

    fun getCustomTtsModel(): String? = core.getSecret(MemoryStoreCore.KEY_CUSTOM_TTS)

    fun setCustomTtsModel(model: String?) {
        val cleaned = model?.trim().orEmpty()
        core.putSecret(MemoryStoreCore.KEY_CUSTOM_TTS, cleaned)
    }
}
