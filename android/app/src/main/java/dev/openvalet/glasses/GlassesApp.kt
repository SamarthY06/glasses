package dev.openvalet.glasses

import android.app.Application
import kotlinx.coroutines.launch

class GlassesApp : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
        // Warm the token cache off the main thread so the HTTP interceptor can read it synchronously.
        graph.applicationScope.launch { graph.tokens.load() }
    }
}
