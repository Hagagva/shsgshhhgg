package com.strongvpn.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class VpnServer(
    val id: String,
    val name: String,
    val rawConfig: String,
    val excludedApps: String = ""
) {
    fun extractEndpoint(): String {
        val line = rawConfig.lines().firstOrNull {
            it.trim().startsWith("Endpoint", ignoreCase = true)
        }
        return line?.substringAfter("=")?.trim() ?: "غير محدد"
    }

    fun buildFinalConfig(): String {
        val cleanExcluded = excludedApps.trim()
        if (cleanExcluded.isEmpty()) return rawConfig.trim()

        // Inject ExcludedApplications under [Interface] if not already present
        if (rawConfig.contains("ExcludedApplications", ignoreCase = true)) {
            return rawConfig.trim()
        }

        val lines = rawConfig.trim().lines().toMutableList()
        val interfaceIdx = lines.indexOfFirst { it.trim().equals("[Interface]", ignoreCase = true) }
        return if (interfaceIdx != -1) {
            lines.add(interfaceIdx + 1, "ExcludedApplications = $cleanExcluded")
            lines.joinToString("
")
        } else {
            rawConfig.trim()
        }
    }
}

class ServerManager(context: Context) {
    private val prefs = context.getSharedPreferences("strong_vpn_prefs", Context.MODE_PRIVATE)

    fun getServers(): MutableList<VpnServer> {
        val jsonStr = prefs.getString("servers_json", null)
        val list = mutableListOf<VpnServer>()
        if (jsonStr != null) {
            val arr = JSONArray(jsonStr)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    VpnServer(
                        id = obj.getString("id"),
                        name = obj.getString("name"),
                        rawConfig = obj.getString("rawConfig"),
                        excludedApps = obj.optString("excludedApps", "")
                    )
                )
            }
        }
        return list
    }

    fun saveServers(servers: List<VpnServer>) {
        val arr = JSONArray()
        for (s in servers) {
            val obj = JSONObject().apply {
                put("id", s.id)
                put("name", s.name)
                put("rawConfig", s.rawConfig)
                put("excludedApps", s.excludedApps)
            }
            arr.put(obj)
        }
        prefs.edit().putString("servers_json", arr.toString()).apply()
    }

    fun addServer(server: VpnServer) {
        val current = getServers()
        current.add(server)
        saveServers(current)
    }

    fun deleteServer(id: String) {
        val current = getServers().filterNot { it.id == id }
        saveServers(current)
    }
}
