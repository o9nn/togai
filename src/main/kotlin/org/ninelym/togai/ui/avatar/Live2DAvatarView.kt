package org.ninelym.togai.ui.avatar

import android.annotation.SuppressLint
import android.opengl.GLSurfaceView
import android.view.MotionEvent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import org.ninelym.animation.CubismRenderer
import org.ninelym.animation.Live2DAvatar

/**
 * Shows [avatar] animated in an OpenGL ES 2.0 surface ([CubismRenderer]) on a [background] color.
 * Rendering pauses with the screen's lifecycle. A tap reports the name of the model's hit area
 * under the finger (if any) to [onHitArea]; rendering failures go to [onError].
 */
@SuppressLint("ClickableViewAccessibility")
@Composable
fun Live2DAvatarView(
    avatar: Live2DAvatar,
    background: Color,
    modifier: Modifier = Modifier,
    onHitArea: (String) -> Unit = {},
    onError: (String) -> Unit = {}
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val renderer = remember(avatar) {
        CubismRenderer(avatar, floatArrayOf(background.red, background.green, background.blue, 1f), onError)
    }
    renderer.background = floatArrayOf(background.red, background.green, background.blue, 1f)
    val view = remember(avatar) {
        GLSurfaceView(context).apply {
            setEGLContextClientVersion(2)
            setEGLConfigChooser(8, 8, 8, 8, 0, 0)
            preserveEGLContextOnPause = true
            setRenderer(renderer)
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
            setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_UP) {
                    val (x, y) = renderer.viewToModel(event.x, event.y)
                    avatar.hitAreaAt(x, y)?.let(onHitArea)
                }
                true
            }
        }
    }
    DisposableEffect(view, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> view.onResume()
                Lifecycle.Event.ON_PAUSE -> view.onPause()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) view.onResume()
        onDispose {
            lifecycle.removeObserver(observer)
            view.onPause()
        }
    }
    AndroidView(factory = { view }, modifier = modifier)
}
