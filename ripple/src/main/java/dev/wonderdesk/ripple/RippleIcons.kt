package dev.wonderdesk.ripple

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

private fun icon(name: String, path: String): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).addPath(PathParser().parsePathString(path).toNodes(), fill = SolidColor(Color.Black)).build()

/** A ball on a stick, standing on a base. */
val JoystickIcon by lazy { icon("Joystick", "M12,2.5a4,4 0,1 0,0.001 0z M11,10h2v5h-2z M6,15h12a2.5,2.5 0,0 1,2.5 2.5v1.5a2,2 0,0 1,-2 2h-13a2,2 0,0 1,-2 -2v-1.5a2.5,2.5 0,0 1,2.5 -2.5z") }
val SendIcon by lazy { icon("Send", "M3.4,20.4l17.45,-7.48a1,1 0,0 0,0 -1.84L3.4,3.6a0.99,0.99 0,0 0,-1.39 0.91L2,9.12c0,0.5 0.37,0.93 0.87,0.99L17,12 2.87,13.88c-0.5,0.07 -0.87,0.5 -0.87,1l0.01,4.61c0,0.71 0.73,1.2 1.39,0.91z") }
val PowerIcon by lazy { icon("Power", "M12,3a1,1 0,0 1,1 1v8a1,1 0,0 1,-2 0V4a1,1 0,0 1,1 -1z M17.1,5.6a1,1 0,0 1,1.4 0.1A8.5,8.5 0,1 1,5.5 5.7a1,1 0,0 1,1.5 1.3a6.5,6.5 0,1 0,10 0a1,1 0,0 1,0.1 -1.4z") }
