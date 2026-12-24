package io.github.mhe1239.baton

import android.content.ComponentName
import android.content.Context
import android.content.Intent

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

fun returnVpn(context: Context, pkg: String, action: String) {
    if (pkg.isBlank() || action.isBlank()) return
    context.sendBroadcast(Intent(action).setPackage(pkg).addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES))
}
