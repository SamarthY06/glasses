package dev.openvalet.glasses.settings

import dev.openvalet.glasses.net.PairingInfo
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/** `glasses://pair?v=1&hosts=a,b&port=7717&token=...&name=...` (PROTOCOL §10, `pairing.schema.json`). Pure. */
object PairingUri {
    private val TOKEN = Regex("^[A-Za-z0-9_-]{43}$")
    private const val MAX_HOSTS = 8

    fun parse(uri: String): PairingInfo? {
        val u = try {
            URI(uri.trim())
        } catch (e: Exception) {
            return null
        }
        if (!u.scheme.equals("glasses", ignoreCase = true) || !u.host.equals("pair", ignoreCase = true)) return null
        val params = (u.rawQuery ?: return null).split('&').filter { it.isNotEmpty() }.associate { part ->
            val i = part.indexOf('=')
            if (i < 0) decode(part) to "" else decode(part.substring(0, i)) to decode(part.substring(i + 1))
        }
        if (params["v"] != "1") return null
        val hosts = params["hosts"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: return null
        if (hosts.isEmpty() || hosts.size > MAX_HOSTS || hosts.any { it.length > 253 || !validHost(it) }) return null
        val port = params["port"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        val token = params["token"]?.takeIf { TOKEN.matches(it) } ?: return null
        val name = params["name"]?.takeIf { it.isNotEmpty() }
        if (name != null && name.length > 64) return null
        return PairingInfo(v = 1, hosts = hosts, port = port, token = token, name = name)
    }

    fun build(info: PairingInfo): String = buildString {
        append("glasses://pair?v=1")
        append("&hosts=").append(info.hosts.joinToString(",") { encode(it) })
        append("&port=").append(info.port)
        append("&token=").append(info.token)
        info.name?.let { append("&name=").append(encode(it)) }
    }

    private fun validHost(h: String) = h.none { it.isWhitespace() || it == '/' || it == '?' || it == '#' || it == '@' }

    private fun decode(s: String): String = URLDecoder.decode(s, Charsets.UTF_8.name())
    private fun encode(s: String): String = URLEncoder.encode(s, Charsets.UTF_8.name()).replace("+", "%20")
}
