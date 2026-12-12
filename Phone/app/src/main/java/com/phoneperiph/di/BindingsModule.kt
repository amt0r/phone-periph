package com.phoneperiph.di

import com.phoneperiph.audio.AudioCaptureBackend
import com.phoneperiph.audio.MediaProjectionCaptureBackend
import com.phoneperiph.audio.StandardAudioCaptureBackend
import com.phoneperiph.data.RoomSettingsStore
import com.phoneperiph.data.SettingsStore
import com.phoneperiph.feature.DefaultFeatureRegistry
import com.phoneperiph.feature.EchoFeature
import com.phoneperiph.feature.Feature
import com.phoneperiph.feature.FeatureRegistry
import com.phoneperiph.feature.KeyboardFeature
import com.phoneperiph.feature.MicFeature
import com.phoneperiph.feature.MouseFeature
import com.phoneperiph.feature.PcAudioFeature
import com.phoneperiph.feature.PhoneAudioFeature
import com.phoneperiph.transport.EndpointResolver
import com.phoneperiph.transport.Transport
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.Multibinds
import dagger.multibindings.StringKey
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class BindingsModule {

    @Binds
    @Singleton
    abstract fun bindSettingsStore(impl: RoomSettingsStore): SettingsStore

    @Binds
    @Singleton
    abstract fun bindFeatureRegistry(impl: DefaultFeatureRegistry): FeatureRegistry

    @Binds
    @IntoMap
    @StringKey(EchoFeature.ID)
    abstract fun bindEchoFeature(impl: EchoFeature): Feature

    @Binds
    @IntoMap
    @StringKey(MicFeature.ID)
    abstract fun bindMicFeature(impl: MicFeature): Feature

    @Binds
    @IntoMap
    @StringKey(PcAudioFeature.ID)
    abstract fun bindPcAudioFeature(impl: PcAudioFeature): Feature

    @Binds
    @IntoMap
    @StringKey(PhoneAudioFeature.ID)
    abstract fun bindPhoneAudioFeature(impl: PhoneAudioFeature): Feature

    @Binds
    @IntoMap
    @StringKey(MouseFeature.ID)
    abstract fun bindMouseFeature(impl: MouseFeature): Feature

    @Binds
    @IntoMap
    @StringKey(KeyboardFeature.ID)
    abstract fun bindKeyboardFeature(impl: KeyboardFeature): Feature

    @Binds
    @IntoMap
    @StringKey(StandardAudioCaptureBackend.ID)
    abstract fun bindStandardAudioCapture(impl: StandardAudioCaptureBackend): AudioCaptureBackend

    @Binds
    @IntoMap
    @StringKey(MediaProjectionCaptureBackend.ID)
    abstract fun bindMediaProjectionAudioCapture(impl: MediaProjectionCaptureBackend): AudioCaptureBackend

    @Multibinds
    abstract fun multibindTransports(): Map<String, Transport>

    @Multibinds
    abstract fun multibindEndpointResolvers(): Map<String, EndpointResolver>

    @Multibinds
    abstract fun multibindAudioCaptureBackends(): Map<String, AudioCaptureBackend>

    @Multibinds
    abstract fun multibindFeatures(): Map<String, Feature>
}
