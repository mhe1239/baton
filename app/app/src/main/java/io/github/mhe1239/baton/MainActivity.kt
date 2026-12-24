package io.github.mhe1239.baton

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope

class BatonHolder(app: Application) : AndroidViewModel(app) {
    private val store = Store(app)
    val vm = BatonViewModel(store::load, store::save, { pc -> WorkerApi(pc) { openViaTailscale(app, it) } }, viewModelScope)
}

class MainActivity : ComponentActivity() {
    private lateinit var holder: BatonHolder

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        holder = ViewModelProvider(this).get(BatonHolder::class.java)
        enableEdgeToEdge()
        setContent { BatonApp(holder.vm) }
    }

    override fun onStart() {
        super.onStart()
        if (gate.onStart()) connectTailscale(this)
        holder.vm.onForeground()
    }

    override fun onStop() {
        holder.vm.onBackground()
        if (gate.onStop(isChangingConfigurations)) {
            holder.vm.state.value.saved.let { returnVpn(this, it.returnPackage, it.returnAction) }
        }
        super.onStop()
    }

    private companion object {
        val gate = ForegroundGate() // 회전으로 Activity가 바뀌어도 유지
    }
}
