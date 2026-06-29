package de.moritzsoft.remote

import android.content.Context

/** Kleiner Wrapper um SharedPreferences für Verbindungsdaten + Einstellungen. */
class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("moritzremote", Context.MODE_PRIVATE)

    var host: String
        get() = sp.getString("host", "") ?: ""
        set(v) = sp.edit().putString("host", v).apply()

    var port: String
        get() = sp.getString("port", "8765") ?: "8765"
        set(v) = sp.edit().putString("port", v).apply()

    var key: String
        get() = sp.getString("key", "") ?: ""
        set(v) = sp.edit().putString("key", v).apply()

    var sensitivity: Float
        get() = sp.getFloat("sens", 1.3f)
        set(v) = sp.edit().putFloat("sens", v).apply()

    /** true, sobald einmal gültig gespeichert wurde (First-Run-Erkennung). */
    val isConfigured: Boolean
        get() = host.isNotBlank()

    fun save(host: String, port: String, key: String, sens: Float) {
        sp.edit()
            .putString("host", host)
            .putString("port", port)
            .putString("key", key)
            .putFloat("sens", sens)
            .apply()
    }
}
