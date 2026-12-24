package io.github.mhe1239.baton

import java.net.URI

private val IPV4 = Regex("""(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})""")
private val TS_NET = Regex("""([a-z0-9-]+\.)+ts\.net""")

private fun isTailscaleHost(host: String): Boolean {
    if (TS_NET.matches(host)) return true
    val p = IPV4.matchEntire(host)?.groupValues?.drop(1)?.map { it.toInt() } ?: return false
    return p.all { it <= 255 } && p[0] == 100 && p[1] in 64..127
}

/** 이 네트워크가 Tailscale인가. 다른 VPN과는 자기 주소의 대역(100.64.0.0/10)으로 구분한다. */
fun isTailscaleNetwork(isVpn: Boolean, addresses: List<String>): Boolean =
    isVpn && addresses.any(::isTailscaleHost)

/** worker 주소를 정리한다. 토큰이 평문으로 나가지 않게 http는 Tailscale 주소만 허용하고, 허용하지 않는 주소는 null. */
fun normalizeUrl(input: String): String? {
    val raw = input.trim().trimEnd('/')
    val uri = runCatching { URI(if ("://" in raw) raw else "http://$raw") }.getOrNull() ?: return null
    val host = uri.host?.lowercase() ?: return null
    if (uri.userInfo != null || uri.path.isNotEmpty() || uri.query != null || uri.fragment != null) return null
    if (uri.port != -1 && uri.port !in 1..65535) return null
    return when (uri.scheme) {
        "https" -> "https://$host" + if (uri.port == -1) "" else ":${uri.port}"
        "http" -> if (isTailscaleHost(host)) "http://$host:${if (uri.port == -1) 8090 else uri.port}" else null
        else -> null
    }
}
