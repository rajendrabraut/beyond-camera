package com.beyond.camera.engine

import android.content.Context
import android.location.Location
import android.net.Uri
import androidx.compose.runtime.mutableStateMapOf
import com.beyond.camera.camera.PhotoProcessor
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Finishes published photos one at a time, even after the user leaves the camera screen. */
object ProcessingQueue {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val jobs = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val revisions = mutableStateMapOf<String, Int>()
    private val pending = mutableStateMapOf<String, Boolean>()
    private val activeCaptures = MutableStateFlow(0)

    init {
        scope.launch {
            for (job in jobs) {
                do {
                    activeCaptures.first { it == 0 }
                    delay(250)
                } while (activeCaptures.value != 0)
                job()
            }
        }
    }

    fun captureStarted() = activeCaptures.update { it + 1 }

    fun captureFinished() = activeCaptures.update { it - 1 }

    // MediaStore can return a volume-specific URI for the same image ID.
    fun revision(uri: Uri): Int = uri.lastPathSegment?.let { revisions[it] } ?: 0

    /** True while the photo's finished version is still being made. Its instant version shows meanwhile. */
    fun isPending(uri: Uri): Boolean = uri.lastPathSegment?.let { pending[it] } == true

    fun submit(
        context: Context,
        uri: Uri,
        rotation: Int,
        edit: PhotoProcessor.Edit?,
        location: Location?,
        extraFrames: List<File>,
        fullRes: File? = null,
        instantRotation: Int = rotation
    ) {
        val id = uri.lastPathSegment
        if (id != null) scope.launch(Dispatchers.Main) { pending[id] = true }
        jobs.trySend {
            val replaced = try {
                PhotoProcessor.finish(context, uri, rotation, edit, location, extraFrames, fullRes, instantRotation)
            } catch (_: Exception) {
                false
            } catch (_: OutOfMemoryError) {
                false
            } catch (_: LinkageError) {
                false // the Rust engine doesn't load on this phone: the photo stays as the camera made it
            } finally {
                extraFrames.forEach { it.delete() }
                fullRes?.delete()
            }
            if (id != null) {
                withContext(Dispatchers.Main) {
                    if (replaced) revisions[id] = revision(uri) + 1
                    pending.remove(id)
                }
            }
        }
    }
}
