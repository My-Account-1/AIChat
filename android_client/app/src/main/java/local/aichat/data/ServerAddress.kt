package local.aichat.data

import java.net.URI
import java.net.URISyntaxException

/** 局域网用字面地址建立明文连接，域名和公网地址使用 HTTPS。 */
internal fun serverAddress(input: String): String {
    val address = input.trim().trimEnd('/')
    val uri = try {
        URI(address)
    } catch (error: URISyntaxException) {
        throw IllegalArgumentException("请输入完整的服务器地址", error)
    }
    val scheme = uri.scheme?.lowercase()
    val host = uri.host
    require(
        (scheme == "http" || scheme == "https") && host != null &&
            uri.userInfo == null && uri.query == null && uri.fragment == null &&
            (uri.port == -1 || uri.port in 1..65535),
    ) { "请输入完整的服务器地址" }
    require(scheme == "https" || localAddress(host)) { "公网连接请使用 HTTPS" }
    return scheme + address.substring(address.indexOf(':'))
}

private fun localAddress(host: String): Boolean {
    val value = host.lowercase().removeSurrounding("[", "]")
    if (value == "::1" || value == "localhost") return true
    if (Regex("(?:f[cd][0-9a-f]{2}|fe[89ab][0-9a-f]):.*").matches(value)) return true
    val fields = value.split('.')
    if (fields.size != 4) return false
    val parts = fields.map { it.toIntOrNull() ?: return false }
    if (parts.any { it !in 0..255 }) return false
    return when (parts[0]) {
        10, 127 -> true
        172 -> parts[1] in 16..31
        192 -> parts[1] == 168
        169 -> parts[1] == 254
        else -> false
    }
}
