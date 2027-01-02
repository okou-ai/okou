package ai.okou.android.chat

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Debug
import android.os.SystemClock
import android.os.Trace
import android.util.Log
import java.util.concurrent.CopyOnWriteArrayList

/** Temporary managed-device measurement. Only controlled MediaStore images are fed to this run. */
object IntakeProbe {
    lateinit var app: Context
    @Volatile var label = ""
    @Volatile var previous = false
    @Volatile var separateStages = false
    @Volatile var mode = ""
    @Volatile var afterInput: (() -> Unit)? = null
    @Volatile var onMime: (() -> Unit)? = null
    val cancelledReadDone = java.util.concurrent.CountDownLatch(1)
    val queries = java.util.concurrent.atomic.AtomicInteger()
    val rows = CopyOnWriteArrayList<String>()
    var snapshot = ""

    fun mark(what: String) {
        if (label.isEmpty()) return
        Trace.beginSection("ai-$label-$what")
        Trace.endSection()
    }

    inline fun <T> span(what: String, call: () -> T): T {
        val name = label
        if (name.isEmpty()) return call()
        val ui = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
        val callback = what == "editor" || what == "share"
        val alloc = if (callback) Debug.getRuntimeStat("art.gc.bytes-allocated").toLong() else 0L
        Trace.beginSection("ai-$name-$what")
        val cpu = Debug.threadCpuTimeNanos()
        val start = System.nanoTime()
        try {
            return call()
        } finally {
            val end = System.nanoTime()
            val elapsed = end - start
            val cpuTime = Debug.threadCpuTimeNanos() - cpu
            Trace.endSection()
            val bytes =
                if (callback) Debug.getRuntimeStat("art.gc.bytes-allocated").toLong() - alloc
                else 0L
            rows.add("$name,$what,$ui,$start,$elapsed,$cpuTime,$bytes")
            if (callback) {
                Log.i("IntakeMeasure", "$name $what ui=$ui us=${elapsed/1000} cpu=${cpuTime/1000}")
                afterInput?.invoke()
            }
        }
    }

    fun type(resolver: ContentResolver, uri: Uri): String? =
        span("mime") {
            if (mode == "slow") SystemClock.sleep(80)
            resolver.getType(uri).also { onMime?.invoke() }
        }
}
