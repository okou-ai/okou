package ai.okou.android.chat

import android.content.Context
import android.graphics.Canvas
import android.graphics.Typeface
import android.util.LruCache
import androidx.annotation.ColorInt
import androidx.compose.runtime.staticCompositionLocalOf
import io.ratex.DisplayItem
import io.ratex.DisplayList
import io.ratex.RaTeXEngine
import io.ratex.RaTeXException
import io.ratex.RaTeXRenderer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class MathRenderRequest(
    val source: String,
    val displayMode: Boolean,
    @field:ColorInt val ink: Int,
)

internal data class MathDisplayMetrics(
    val widthEm: Float,
    val ascentEm: Float,
    val descentEm: Float,
)

internal sealed interface MathRenderOutput {
    class Ready(
        val metrics: MathDisplayMetrics,
        val painter: (fontSizePx: Float) -> (Canvas) -> Unit,
    ) : MathRenderOutput

    data object Unavailable : MathRenderOutput
}

internal interface ConversationMathRenderer {
    fun cached(request: MathRenderRequest): MathRenderOutput?

    suspend fun render(request: MathRenderRequest): MathRenderOutput
}

internal val LocalConversationMathRenderer =
    staticCompositionLocalOf<ConversationMathRenderer?> { null }

internal class RaTeXMathRenderer(context: Context) : ConversationMathRenderer {
    private val assets = context.applicationContext.assets
    private val renderLock = Mutex()
    private val fonts = mutableMapOf<String, Typeface>()
    private val cache =
        object : LruCache<MathRenderRequest, CacheEntry>(4 * 1024 * 1024) {
            override fun sizeOf(key: MathRenderRequest, value: CacheEntry): Int =
                128 + 2 * key.source.length + value.drawingBytes
        }

    override fun cached(request: MathRenderRequest): MathRenderOutput? = cache.get(request)?.output

    override suspend fun render(request: MathRenderRequest): MathRenderOutput {
        cached(request)?.let {
            return it
        }
        if (
            request.source.length !in 1..MaxMathSourceLength ||
                request.source.isBlank() ||
                '\u0000' in request.source
        )
            return MathRenderOutput.Unavailable
        return withContext(Dispatchers.Default) {
            renderLock.withLock {
                cached(request)?.let {
                    return@withLock it
                }
                val entry = drawFormula(request) ?: CacheEntry(MathRenderOutput.Unavailable, 0)
                ensureActive()
                cache.put(request, entry)
                entry.output
            }
        }
    }

    private fun drawFormula(request: MathRenderRequest): CacheEntry? {
        return try {
            val list = RaTeXEngine.parseBlocking(request.source, request.displayMode, request.ink)
            val bytes = mathDrawingWeight(list) ?: return null
            val typefaces =
                list.items
                    .asSequence()
                    .filterIsInstance<DisplayItem.GlyphPath>()
                    .map { it.font }
                    .distinct()
                    .associateWith { id ->
                        fonts.getOrPut(id) {
                            when (id) {
                                "CJK-Regular",
                                "CJK-Fallback",
                                "Emoji-Fallback" -> Typeface.DEFAULT
                                else -> Typeface.createFromAsset(assets, "fonts/KaTeX_$id.ttf")
                            }
                        }
                    }
            val output =
                MathRenderOutput.Ready(
                    MathDisplayMetrics(
                        list.width.toFloat(),
                        list.height.toFloat(),
                        list.depth.toFloat(),
                    ),
                ) { fontSizePx ->
                    RaTeXRenderer(list, fontSizePx, typefaces::get)::draw
                }
            CacheEntry(output, bytes)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RaTeXException) {
            null
        } catch (_: RuntimeException) {
            null
        } catch (_: LinkageError) {
            null
        }
    }

    private data class CacheEntry(val output: MathRenderOutput, val drawingBytes: Int)
}

internal fun mathDrawingWeight(list: DisplayList): Int? {
    val height = list.height + list.depth
    if (
        !list.width.isFinite() ||
            list.width <= 0 ||
            list.width > 200 ||
            list.height < 0 ||
            list.depth < 0 ||
            !height.isFinite() ||
            height <= 0 ||
            height > 60 ||
            list.items.size !in 1..4_000
    )
        return null
    var commands = 0
    for (item in list.items) {
        commands +=
            when (item) {
                is DisplayItem.GlyphPath -> item.commands.size
                is DisplayItem.Path -> item.commands.size
                else -> 0
            }
        if (commands > 20_000) return null
    }
    // Approximate the retained Kotlin objects, including glyph placeholder paths.
    return 160 * list.items.size + 96 * commands
}
