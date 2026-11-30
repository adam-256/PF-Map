package com.pfmap.app.data

import android.content.Context
import com.pfmap.app.BuildConfig
import kotlinx.serialization.builtins.ListSerializer

class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var placesApiKey: String
        get() = prefs.getString("places_api_key", null)?.takeIf { it.isNotBlank() } ?: BuildConfig.PLACES_API_KEY
        set(value) = prefs.edit().putString("places_api_key", value.trim()).apply()

    val hasUserKey: Boolean get() = !prefs.getString("places_api_key", null).isNullOrBlank()

    /** Clubs the user added by long-pressing the map (for gaps in the public data). */
    var customClubs: List<Club>
        get() = runCatching {
            AppJson.decodeFromString(ListSerializer(Club.serializer()), prefs.getString("custom_clubs", null) ?: "[]")
        }.getOrDefault(emptyList())
        set(value) = prefs.edit().putString("custom_clubs", AppJson.encodeToString(ListSerializer(Club.serializer()), value)).apply()

    companion object {
        const val CUSTOM_PREFIX = "user-"

        /** The published list plus the user's own additions (which never duplicate a published id). */
        fun withCustom(published: List<Club>, custom: List<Club>): List<Club> {
            if (custom.isEmpty()) return published
            val ids = published.mapTo(HashSet()) { it.id }
            return published + custom.filter { it.id !in ids }
        }
    }
}
