package com.beyond.camera

import android.app.Application
import android.content.Context
import coil.ImageLoader
import coil.ImageLoaderFactory
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import coil.decode.VideoFrameDecoder
import com.beyond.camera.settings.AppSettings

class BeyondApp : Application(), ImageLoaderFactory {
    val settings: AppSettings by lazy { AppSettings(this) }

    override fun onCreate() {
        super.onCreate()
        // Camera start-up (finding the cameras, loading the phone maker's extensions) takes a few hundred
        // milliseconds. It starts here, while the first screen is still being drawn, instead of when the camera screen
        // asks for it. Both calls only start the work and hand back the same instance later.
        runCatching {
            val camera = ProcessCameraProvider.getInstance(this)
            camera.addListener({
                runCatching { ExtensionsManager.getInstanceAsync(this, camera.get()) }
            }, ContextCompat.getMainExecutor(this))
        }
    }

    // Coil loader that can also draw video thumbnails.
    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .components { add(VideoFrameDecoder.Factory()) }
        .crossfade(true)
        .build()
}

val Context.appSettings: AppSettings
    get() = (applicationContext as BeyondApp).settings

/** Volume-key presses forwarded from the Activity to the camera screen. */
internal object VolumeKeyEvents {
    // Activity key dispatch and Compose both run on the main thread.
    var onPress: ((Int) -> Unit)? = null
}
