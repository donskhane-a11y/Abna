package com.example.data

import android.content.Context
import android.content.SharedPreferences
import com.example.model.ProxyConfig

class SettingsRepository(context: Context) {

    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadConfig(): ProxyConfig {
        return ProxyConfig(
            port = prefs.getInt(KEY_PORT, 8282),
            requireAuth = prefs.getBoolean(KEY_REQUIRE_AUTH, false),
            authPin = prefs.getString(KEY_AUTH_PIN, "8899") ?: "8899",
            allowOnlyLocalSubnet = prefs.getBoolean(KEY_ALLOW_SUBNET, true),
            maxConcurrentClients = prefs.getInt(KEY_MAX_CLIENTS, 10),
            servePacFile = prefs.getBoolean(KEY_SERVE_PAC, true),
            hotspotSsid = prefs.getString(KEY_HOTSPOT_SSID, "VPN-Share-Hotspot") ?: "VPN-Share-Hotspot",
            hotspotPassword = prefs.getString(KEY_HOTSPOT_PASS, "12345678") ?: "12345678"
        )
    }

    fun saveConfig(config: ProxyConfig) {
        prefs.edit()
            .putInt(KEY_PORT, config.port)
            .putBoolean(KEY_REQUIRE_AUTH, config.requireAuth)
            .putString(KEY_AUTH_PIN, config.authPin)
            .putBoolean(KEY_ALLOW_SUBNET, config.allowOnlyLocalSubnet)
            .putInt(KEY_MAX_CLIENTS, config.maxConcurrentClients)
            .putBoolean(KEY_SERVE_PAC, config.servePacFile)
            .putString(KEY_HOTSPOT_SSID, config.hotspotSsid)
            .putString(KEY_HOTSPOT_PASS, config.hotspotPassword)
            .apply()
    }

    fun loadIsArabic(): Boolean {
        return prefs.getBoolean(KEY_IS_ARABIC, true)
    }

    fun saveIsArabic(isArabic: Boolean) {
        prefs.edit().putBoolean(KEY_IS_ARABIC, isArabic).apply()
    }

    fun loadBlockedIps(): Set<String> {
        return prefs.getStringSet(KEY_BLOCKED_IPS, emptySet()) ?: emptySet()
    }

    fun saveBlockedIps(ips: Set<String>) {
        prefs.edit().putStringSet(KEY_BLOCKED_IPS, ips).apply()
    }

    fun loadAutoDisconnectHours(): Int? {
        val hours = prefs.getInt(KEY_AUTO_DISCONNECT_HOURS, 0)
        return if (hours in 1..8) hours else null
    }

    fun saveAutoDisconnectHours(hours: Int?) {
        val valid = if (hours != null && hours in 1..8) hours else 0
        prefs.edit().putInt(KEY_AUTO_DISCONNECT_HOURS, valid).apply()
    }

    companion object {
        private const val PREFS_NAME = "vpn_share_persistent_prefs"
        private const val KEY_PORT = "pref_port"
        private const val KEY_REQUIRE_AUTH = "pref_require_auth"
        private const val KEY_AUTH_PIN = "pref_auth_pin"
        private const val KEY_ALLOW_SUBNET = "pref_allow_subnet"
        private const val KEY_MAX_CLIENTS = "pref_max_clients"
        private const val KEY_SERVE_PAC = "pref_serve_pac"
        private const val KEY_HOTSPOT_SSID = "pref_hotspot_ssid"
        private const val KEY_HOTSPOT_PASS = "pref_hotspot_pass"
        private const val KEY_IS_ARABIC = "pref_is_arabic"
        private const val KEY_BLOCKED_IPS = "pref_blocked_ips"
        private const val KEY_AUTO_DISCONNECT_HOURS = "pref_auto_disconnect_hours"
    }
}
