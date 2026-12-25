package ai.okou.android

import android.widget.Magnifier
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/** Robolectric API 35 lacks a Surface-backed Magnifier popup; avoid NPE on selection dismiss. */
@Implements(Magnifier::class)
class NoOpMagnifierShadow {
    @Implementation fun show(sourceCenterX: Float, sourceCenterY: Float) = Unit

    @Implementation
    fun show(
        sourceCenterX: Float,
        sourceCenterY: Float,
        magnifierCenterX: Float,
        magnifierCenterY: Float,
    ) = Unit

    @Implementation fun update() = Unit

    @Implementation fun dismiss() = Unit

    @Implementation fun getWidth(): Int = 100

    @Implementation fun getHeight(): Int = 48
}
