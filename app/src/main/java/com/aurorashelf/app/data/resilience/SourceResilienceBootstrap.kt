package com.aurorashelf.app.data.resilience

import android.content.Context
import android.util.Log

/**
 * 启动期统一初始化与全源预热入口。
 */
internal object SourceResilienceBootstrap {
    private const val TAG = "AuroraResilience"

    fun initialize(context: Context) {
        val appContext = context.applicationContext
        SourceHealthRegistry.initialize(appContext)
        SourceSnapshotStore.initialize(appContext)
        RemoteSourceManifest.initialize(appContext)
        AllSourcePrewarmEngine.start(appContext)
        runCatching { Log.i(TAG, "resilience bootstrap ready + all-source prewarm dispatched") }
    }
}
