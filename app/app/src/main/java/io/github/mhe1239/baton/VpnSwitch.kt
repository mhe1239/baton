package io.github.mhe1239.baton

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.URL
import java.net.URLConnection

/** 화면 회전으로 Activity가 다시 만들어지는 것과 실제로 앱을 드나드는 것을 구분한다. */
class ForegroundGate {
    private var foreground = false

    /** 앱에 새로 들어왔으면 true */
    fun onStart(): Boolean = !foreground.also { foreground = true }

    /** 앱에서 실제로 나갔으면 true */
    fun onStop(changingConfigurations: Boolean): Boolean {
        if (!changingConfigurations) foreground = false
        return !changingConfigurations
    }
}

/** 공식 문서에 없는 intent (docs/02-specs.md 접속 절). Tailscale이 없으면 아무 일도 일어나지 않는다. */
fun connectTailscale(context: Context) {
    context.sendBroadcast(
        Intent("com.tailscale.ipn.CONNECT_VPN")
            .setComponent(ComponentName("com.tailscale.ipn", "com.tailscale.ipn.IPNReceiver"))
            .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES),
    )
}

/** http는 토큰이 평문이므로 지금 네트워크가 Tailscale일 때만, 그 네트워크에 묶어서 연다. 그래야 확인 뒤에 VPN이 끊겨도 Wi-Fi로 새지 않는다. */
fun openViaTailscale(context: Context, url: URL): URLConnection {
    if (url.protocol == "https") return url.openConnection()
    val cm = context.getSystemService(ConnectivityManager::class.java)
    val network = cm.activeNetwork ?: throw NoTailscaleException()
    val isVpn = cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    val addresses = cm.getLinkProperties(network)?.linkAddresses.orEmpty().mapNotNull { it.address.hostAddress }
    if (!isTailscaleNetwork(isVpn, addresses)) throw NoTailscaleException()
    return network.openConnection(url)
}

fun returnVpn(context: Context, pkg: String, action: String) {
    if (pkg.isBlank() || action.isBlank()) return
    context.sendBroadcast(Intent(action).setPackage(pkg).addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES))
}
