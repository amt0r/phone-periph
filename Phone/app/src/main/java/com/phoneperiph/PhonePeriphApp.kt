package com.phoneperiph

import android.app.Application
import android.os.Build
import com.phoneperiph.data.LogBuffer
import com.phoneperiph.feature.FeatureRegistry
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

@HiltAndroidApp
class PhonePeriphApp : Application() {

    @Inject lateinit var logBuffer: LogBuffer
    @Inject lateinit var featureRegistry: FeatureRegistry

    override fun onCreate() {
        super.onCreate()
        logBuffer.i(
            TAG,
            "App started: SDK=${Build.VERSION.SDK_INT} (${Build.MODEL}), features=${featureRegistry.features.keys.sorted()}"
        )
    }

    companion object {
        private const val TAG = "App"
    }
}
