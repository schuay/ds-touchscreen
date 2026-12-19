// Copyright 2026 The azahar-touchscreen developers
// SPDX-License-Identifier: MIT

package cx.linke.azahartouchscreen

import android.content.Context

class HostPrefs(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadLastHost(): HostEndpoint? {
        val name = prefs.getString(KEY_HOST_NAME, null)?.takeIf { it.isNotBlank() } ?: return null
        val host = prefs.getString(KEY_HOST_ADDR, null)?.takeIf { it.isNotBlank() } ?: return null
        val port = prefs.getInt(KEY_HOST_PORT, -1)
        if (port !in 1..65535) return null
        return HostEndpoint(name = name, host = host, port = port)
    }

    fun saveLastHost(endpoint: HostEndpoint) {
        prefs
            .edit()
            .putString(KEY_HOST_NAME, endpoint.name)
            .putString(KEY_HOST_ADDR, endpoint.host)
            .putInt(KEY_HOST_PORT, endpoint.port)
            .apply()
    }

    fun loadLastManualIp(): String = prefs.getString(KEY_MANUAL_IP, "") ?: ""

    fun saveLastManualIp(value: String) {
        prefs.edit().putString(KEY_MANUAL_IP, value).apply()
    }

    private companion object {
        const val PREFS_NAME = "azahar_touchscreen_prefs"
        const val KEY_HOST_NAME = "last_host_name"
        const val KEY_HOST_ADDR = "last_host_addr"
        const val KEY_HOST_PORT = "last_host_port"
        const val KEY_MANUAL_IP = "last_manual_ip"
    }
}
