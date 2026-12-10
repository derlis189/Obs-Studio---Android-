// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.kmp

import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import java.util.concurrent.atomic.AtomicBoolean

@Composable
actual fun ObsVideoPreview(
    modifier: Modifier,
    onSurfaceReady: (Any, Int, Int) -> Unit,
    onSurfaceDestroyed: (() -> Unit) -> Unit,
) {
    val latestOnReady by rememberUpdatedState(onSurfaceReady)
    val latestOnDestroyed by rememberUpdatedState(onSurfaceDestroyed)

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            var activeTexture: SurfaceTexture? = null
            var activeSurface: Surface? = null

            fun retireSurface(st: SurfaceTexture) {
                val retiredSurface = if (activeTexture === st) activeSurface else null
                if (activeTexture === st) {
                    activeTexture = null
                    activeSurface = null
                }
                val released = AtomicBoolean(false)
                val releaseRetired = {
                    if (released.compareAndSet(false, true)) {
                        try { retiredSurface?.release() } catch (_: Throwable) {}
                        try { st.release() } catch (_: Throwable) {}
                    }
                }
                latestOnDestroyed(releaseRetired)
            }

            TextureView(ctx).apply {
                isOpaque = true
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                        val w = if (width > 0) width else 1280
                        val h = if (height > 0) height else 720
                        val surface = Surface(st)
                        activeTexture = st
                        activeSurface = surface
                        latestOnReady(surface, w, h)
                    }

                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                        if (width > 0 && height > 0 && activeTexture === st) {
                            val surface = activeSurface ?: Surface(st).also { activeSurface = it }
                            if (surface.isValid) {
                                latestOnReady(surface, width, height)
                            }
                        }
                    }

                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                        retireSurface(st)
                        // Return false so TextureView does NOT synchronously release SurfaceTexture on the UI
                        // thread; ComposeStudioActivity releases it only after libobs destroys the EGLSwapChain.
                        return false
                    }

                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                }
            }
        },
        onRelease = { view ->
            val st = view.surfaceTexture
            if (st != null) {
                // Usually onSurfaceTextureDestroyed already ran on detach; if not, force listener callback
                // without clearing listener prematurely.
                view.surfaceTextureListener?.onSurfaceTextureDestroyed(st)
                view.surfaceTextureListener = null
            }
        },
    )
}
