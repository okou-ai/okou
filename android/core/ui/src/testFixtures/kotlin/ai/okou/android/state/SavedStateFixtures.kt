package ai.okou.android.state

import android.app.Activity
import android.os.Bundle
import android.os.Parcel
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.platform.app.InstrumentationRegistry

@Composable
fun TransformSavedState(transform: (Any?) -> Any?, content: @Composable () -> Unit) {
    val parent = checkNotNull(LocalSaveableStateRegistry.current)
    val registry =
        remember(parent) {
            object : SaveableStateRegistry by parent {
                override fun registerProvider(key: String, valueProvider: () -> Any?) =
                    parent.registerProvider(key) { transform(valueProvider()) }
            }
        }
    CompositionLocalProvider(LocalSaveableStateRegistry provides registry, content = content)
}

fun parcelRoundTrip(value: Any?, loader: ClassLoader?): Any? {
    val parcel = Parcel.obtain()
    return try {
        parcel.writeValue(value)
        parcel.setDataPosition(0)
        parcel.readValue(loader)
    } finally {
        parcel.recycle()
    }
}

fun <T> verifySavedState(activity: T) where T : Activity, T : LifecycleOwner {
    val saved = Bundle()
    val previousState = activity.lifecycle.currentState
    try {
        InstrumentationRegistry.getInstrumentation()
            .callActivityOnSaveInstanceState(activity, saved)
    } finally {
        (activity.lifecycle as? LifecycleRegistry)?.currentState = previousState
    }
    SavedStatePolicy.verify(saved)
}
