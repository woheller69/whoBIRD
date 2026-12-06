package org.tensorflow.lite.examples.soundclassifier

import android.content.Context
import android.util.Log
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.util.Locale

/**
 * Singleton responsible for loading and caching all bird-related label/taxonomy assets.
 * Initialize once in [MainActivity.onCreate], then access anywhere via [LabelFactory].
 */
object LabelFactory {

    private const val TAG = "BirdDataLoader"

    private var eBirdList: List<String> = emptyList()
    private var labelList: List<String> = emptyList()
    private var labelSciList: List<String> = emptyList()

    fun initialize(context: Context) {
        if (labelList.isNotEmpty()) return  // Already loaded

        loadEbirdList(context)
        loadLabels(context)
        loadScientificLabels(context)

        Log.i(TAG, "BirdDataLoader initialized. " +
                "eBird=${eBirdList.size}, common=${labelList.size}, sci=${labelSciList.size}")
    }

    // Public read-only accessors
    val eBirdCodes get() = eBirdList
    val commonLabels get() = labelList
    val scientificLabels get() = labelSciList

    private fun loadEbirdList(context: Context) {
        try {
            context.assets.open("taxo_code.txt").use { input ->
                eBirdList = BufferedReader(InputStreamReader(input)).useLines { lines ->
                    lines.map { it.trim() }.filter { it.isNotEmpty() }.toList() // ✅ .toList() added
                }
            }
        } catch (e: IOException) {
            Log.e(TAG, "Failed to read taxo_code.txt", e)
        }
    }

    private fun loadScientificLabels(context: Context) {
        try {
            context.assets.open("labels_sci.txt").use { input ->
                labelSciList = BufferedReader(InputStreamReader(input)).useLines { lines ->
                    lines.map { it.toTitleCase() }.toList() // ✅ .toList() added
                }
            }
        } catch (e: IOException) {
            Log.e(TAG, "Failed to read labels_sci.txt", e)
        }
    }

    private fun loadLabels(context: Context) {
        val locale = context.resources.configuration.locales[0]
        val language = locale.language.lowercase()
        val country = locale.country.uppercase()

        val languageVariant = when {
            language == "en" && country == "GB" -> "en_uk"
            language == "pt" && country == "BR" -> "pt_BR"
            language == "pt" -> "pt_PT"
            else -> language
        }

        val filename = "labels_${languageVariant}.txt"
        val fallbackFilename = "labels_en.txt"

        // Safe check for file existence
        val finalFilename = if (filenameExists(context.assets, filename)) {
            filename
        } else {
            Log.w(TAG, "$filename not found — falling back to $fallbackFilename")
            fallbackFilename
        }

        Log.i(TAG, "Loading labels from: $finalFilename")

        try {
            context.assets.open(finalFilename).use { input ->
                labelList = BufferedReader(InputStreamReader(input)).useLines { lines ->
                    lines.map { it.toTitleCase() }.toList() // ✅ .toList() added
                }
            }
            Log.i(TAG, "Common labels loaded: ${labelList.size}")
        } catch (e: IOException) {
            Log.e(TAG, "Failed to read labels ($finalFilename)", e)
        }
    }

    private fun filenameExists(assetManager: android.content.res.AssetManager, filename: String): Boolean {
        return try {
            assetManager.open(filename).use { it.close() }
            true
        } catch (e: IOException) {
            false
        }
    }

    // Better toTitleCase: uppercase first char, lowercase rest (robust for all locales)
    private fun String.toTitleCase(): String = when {
        isEmpty() -> this
        else -> first().uppercaseChar().toString() + substring(1).lowercase(Locale.ROOT)
    }
}

