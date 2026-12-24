package dev.cinemaengine.provider.plex

import org.json.JSONArray
import org.json.JSONObject

/**
 * Which servers get the user's sign-in. Only a server plex.tv lists for the account
 * ([PlexServerRecord.inAccount]) is sent a token, at an address plex.tv lists or the user typed.
 * Network discovery (GDM) proves nothing: any device can answer it, with any server's id.
 * The confirmed servers are remembered ([PlexAccount.confirmedServers]) for when plex.tv is down.
 */
object PlexTrust {

    /** The token for [server], or null: connect without one. */
    fun tokenFor(server: PlexServerRecord, accountToken: String?): String? = when {
        !server.inAccount || accountToken == null -> null
        else -> server.accessToken ?: accountToken.takeIf { server.owned == true }
    }

    /**
     * One record per server id. Earlier [lists] win, so the account's come first. An account
     * server keeps no address that only GDM gave.
     */
    fun merge(vararg lists: List<PlexServerRecord>, lastServer: String?): List<PlexServerRecord> {
        val byId = LinkedHashMap<String, PlexServerRecord>()
        lists.forEach { list ->
            list.forEach { r ->
                val prev = byId[r.machineId]
                byId[r.machineId] = if (prev == null) r else prev.copy(
                    name = prev.name.ifEmpty { r.name },
                    version = prev.version.ifEmpty { r.version },
                    owned = prev.owned ?: r.owned,
                    accessToken = prev.accessToken ?: r.accessToken,
                    httpsRequired = prev.httpsRequired || r.httpsRequired,
                    connections = (prev.connections + r.connections).distinctBy { it.uri.lowercase() },
                    inAccount = prev.inAccount || r.inAccount,
                )
            }
        }
        return byId.values
            .map { r -> if (r.inAccount) r.copy(connections = r.connections.filter { it.source != PlexConnection.GDM }) else r }
            .sortedWith(
                compareByDescending<PlexServerRecord> { it.machineId == lastServer }.thenByDescending { it.owned == true }.thenBy { it.name.lowercase() },
            )
    }

    /**
     * The server to open without being asked: the one used last, or, when none was ever chosen,
     * the account's only server. A server that was merely found on the network is never opened.
     */
    fun autoConnect(servers: List<PlexServerRecord>, lastServer: String?): PlexServerRecord? =
        servers.firstOrNull { it.machineId == lastServer }
            ?: if (lastServer == null) servers.singleOrNull { it.inAccount } else null

    /** For encrypted storage only: carries the servers' tokens. */
    fun toJson(servers: List<PlexServerRecord>): String = JSONArray().also { a ->
        servers.filter { it.inAccount }.forEach { r ->
            a.put(
                JSONObject()
                    .put("id", r.machineId).put("name", r.name).put("version", r.version).put("owned", r.owned)
                    .put("token", r.accessToken).put("httpsRequired", r.httpsRequired)
                    .put("connections", JSONArray().also { cs ->
                        r.connections.forEach { c -> cs.put(JSONObject().put("uri", c.uri).put("local", c.local).put("relay", c.relay).put("source", c.source)) }
                    }),
            )
        }
    }.toString()

    fun fromJson(json: String): List<PlexServerRecord> {
        val a = JSONArray(json)
        return (0 until a.length()).map { a.getJSONObject(it) }.map { o ->
            val cs = o.getJSONArray("connections")
            PlexServerRecord(
                machineId = o.getString("id"), name = o.getString("name"), version = o.getString("version"),
                owned = if (o.has("owned")) o.getBoolean("owned") else null,
                accessToken = if (o.has("token")) o.getString("token") else null,
                httpsRequired = o.getBoolean("httpsRequired"),
                connections = (0 until cs.length()).map { cs.getJSONObject(it) }.map { c ->
                    PlexConnection(c.getString("uri"), c.getBoolean("local"), c.getBoolean("relay"), c.getString("source"))
                },
                inAccount = true,
            )
        }
    }
}
