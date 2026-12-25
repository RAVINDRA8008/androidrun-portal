package com.mobilerun.portal.aagna.mobilerun

import android.content.Context
import java.util.Locale

class AppCardRepository private constructor(
    private val packageToGuide: Map<String, String>
) {

    fun getGuideForPackage(packageName: String): String? {
        val key = packageName.trim().lowercase(Locale.ROOT)
        if (key.isEmpty()) return null
        return packageToGuide[key]
    }

    companion object {
        const val INDEX_PATH = "app_cards/android/app_cards.json"
        private const val CARDS_DIR = "app_cards/android/"
        private val JSON_ENTRY_REGEX = Regex("\"([^\"]+)\"\\s*:\\s*\"([^\"]+)\"")

        fun loadFromAssets(context: Context): AppCardRepository {
            val assets = context.assets
            val indexJson = try {
                assets.open(INDEX_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() }
            } catch (_: Exception) {
                return AppCardRepository(emptyMap())
            }
            return loadFromJsonAndReader(indexJson) { fileName ->
                try {
                    val path = if (fileName.contains('/')) fileName else "$CARDS_DIR$fileName"
                    assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
                } catch (_: Exception) {
                    null
                }
            }
        }

        fun loadFromJsonAndReader(
            indexJson: String,
            guideReader: (String) -> String?
        ): AppCardRepository {
            if (indexJson.isBlank()) return AppCardRepository(emptyMap())
            val guides = LinkedHashMap<String, String>()
            for (match in JSON_ENTRY_REGEX.findAll(indexJson)) {
                val pkg = match.groupValues[1].trim().lowercase(Locale.ROOT)
                val fileName = match.groupValues[2].trim()
                if (pkg.isEmpty() || fileName.isEmpty()) continue
                val content = guideReader(fileName)?.trim()
                if (!content.isNullOrEmpty()) {
                    guides[pkg] = content
                }
            }
            return AppCardRepository(guides)
        }
    }
}
