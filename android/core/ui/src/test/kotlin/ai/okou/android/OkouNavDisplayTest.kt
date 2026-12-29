package ai.okou.android

import ai.okou.android.WorkspacePageDirection as Direction
import android.graphics.Insets
import android.view.WindowInsets
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.height
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.*
import androidx.compose.ui.unit.width
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.navigationevent.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class OkouNavDisplayTest : OkouNavDisplayFixture() {
    private val lifecycles = mutableMapOf<Int, Lifecycle.State>()
    private val interactiveByPage = mutableMapOf<Int, Boolean>()
    private val firstCompositionResumed = mutableMapOf<Int, Boolean>()
    private val firstCompositionLifecycle = mutableMapOf<Int, Lifecycle.State>()
    private val drawsByPage = mutableMapOf<Int, Int>()
    override val pageModifier: (Int) -> Modifier = { page ->
        Modifier.drawBehind { drawsByPage[page] = (drawsByPage[page] ?: 0) + 1 }
    }
    override val observePage: @Composable (Int) -> Unit = { page ->
        val owner = LocalLifecycleOwner.current
        val lifecycleState by owner.lifecycle.currentStateAsState()
        val interactive = LocalDestinationInteractive.current
        firstCompositionResumed.putIfAbsent(page, rememberDestinationResumed())
        firstCompositionLifecycle.putIfAbsent(page, lifecycleState)
        interactiveByPage[page] = interactive
        ObservePageLifecycle(page, lifecycles)
    }

    @Test
    fun pauseOnDragPausesForegroundToStartedDuringDragAndResumesOnCancel() {
        pauseOnDrag = true
        renderOnPage1()
        assertEquals(Lifecycle.State.RESUMED, lifecycles[1])
        drag(progress = 0.8f)
        assertEquals(Lifecycle.State.STARTED, lifecycles[1])
        assertEquals(Lifecycle.State.STARTED, lifecycles[0])
        cancelBack()
        assertEquals(Lifecycle.State.RESUMED, lifecycles[1])
        assertEquals(listOf(0, 1), backStack)
    }

    @Test
    fun imeVisibilitySuppressesPredictiveDragWhileDeliveringBackOnCommit() =
        assertPredictiveDragSuppressedAndCommits {
            compose.runOnIdle {
                val ime = WindowInsets.Type.ime()
                compose.activity.window.decorView.dispatchApplyWindowInsets(
                    WindowInsets.Builder()
                        .setVisible(ime, true)
                        .setInsets(ime, Insets.of(0, 0, 0, 240))
                        .build(),
                )
            }
        }

    @Test
    fun reducedMotionSuppressesPredictiveDragWhileDeliveringBackOnCommit() {
        scale.floatValue = 0f
        assertPredictiveDragSuppressedAndCommits()
    }

    @Test
    fun guardedBackWithNullOnBackLeavesEntryStillAndDefersToOuterHandler() {
        allowBack = false
        renderOnPage1()
        val original = pageBounds("nav-page-1")
        drag(progress = 0.8f)
        assertEquals(original, pageBounds("nav-page-1"))
        pageNode(0, unmerged = true).assertDoesNotExist()
        completeBack()
        assertEquals(1, outerBacks)
        assertEquals(listOf(0, 1), backStack)
        pageNode(1).assertIsDisplayed()
    }

    @Test
    fun outerStateUpdatesRecomposeCachedActiveNavEntryWithoutChangingBackStack() {
        render()
        backStack = listOf(0, 1)
        compose.onNodeWithText("Page 1: Initial").assertIsDisplayed()
        label = "Updated"
        compose.onNodeWithText("Page 1: Updated").assertIsDisplayed()
        assertFalse(backStack.size != 2)
    }

    private fun pageBounds(tag: String) =
        compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

    private fun assertPredictiveDragSuppressedAndCommits(beforeDrag: () -> Unit = {}) {
        renderOnPage1()
        beforeDrag()
        val original = pageBounds("nav-page-1")
        drag(progress = 0.8f)
        assertEquals(original, pageBounds("nav-page-1"))
        pageNode(0, unmerged = true).assertDoesNotExist()
        completeBack()
        pageNode(0).assertIsDisplayed()
        assertEquals(listOf(0), backStack)
    }

    @Composable
    private fun ObservePageLifecycle(page: Int, target: MutableMap<Int, Lifecycle.State>) {
        val owner = LocalLifecycleOwner.current
        DisposableEffect(owner, page) {
            target[page] = owner.lifecycle.currentState
            val observer = LifecycleEventObserver { _, _ ->
                target[page] = owner.lifecycle.currentState
            }
            owner.lifecycle.addObserver(observer)
            onDispose { owner.lifecycle.removeObserver(observer) }
        }
    }
}

internal abstract class OkouNavDisplayFixture {
    private val motion = TestMotionDurationScale()
    protected val scale = motion.state
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(motion))
    protected val backInput = DirectNavigationEventInput()
    protected var backStack by mutableStateOf(listOf(0))
    protected var containerWidth by mutableStateOf(300.dp)
    protected var primary by mutableStateOf(Color.Red)
    protected var layoutDirection by mutableStateOf(LayoutDirection.Ltr)
    protected var label by mutableStateOf("Initial")
    protected var pauseOnDrag by mutableStateOf(false)
    protected var allowBack by mutableStateOf(true)
    protected var hostTick by mutableIntStateOf(0)
    protected var outerBacks = 0
    protected open val pageModifier: ((Int) -> Modifier)? = null
    protected open val observePage: (@Composable (Int) -> Unit)? = null

    protected fun pageTag(page: Int) = "nav-page-$page"

    protected fun pageNode(page: Int, unmerged: Boolean = false) =
        compose.onNodeWithTag(pageTag(page), useUnmergedTree = unmerged)

    protected fun pageUnclipped(page: Int, unmerged: Boolean = false) =
        pageNode(page, unmerged).bounds()

    protected fun pageLeft(page: Int, unmerged: Boolean = false) =
        pageUnclipped(page, unmerged).left.value

    protected fun capturePixels(tag: String = CONTAINER_TAG) =
        compose.onNodeWithTag(tag).captureToImage().toPixelMap()

    protected fun PixelMap.sample(xFraction: Float = 0.5f, yFraction: Float = 0.5f): Color =
        this[(width * xFraction).toInt(), (height * yFraction).toInt()]

    protected fun assertDimmedRed(
        color: Color,
        redRange: ClosedFloatingPointRange<Float> = 0.75f..0.99f,
        maxBlue: Float = 0.05f,
        maxGreen: Float? = null,
    ) =
        assertTrue(
            "Expected dimmed red underlay, saw $color",
            color.red in redRange &&
                color.blue < maxBlue &&
                (maxGreen == null || color.green < maxGreen),
        )

    protected fun assertLeftMatchesBounds(
        page: Int,
        unmerged: Boolean = false,
        expectedLeft: Dp? = null,
    ): Dp {
        val node = pageNode(page, unmerged)
        val unclippedLeft = node.bounds().left
        val boundsLeft =
            with(compose.density) { node.fetchSemanticsNode().boundsInRoot.left.toDp() }
        if (expectedLeft != null) assertEquals(expectedLeft.value, unclippedLeft.value, 0.5f)
        assertEquals(boundsLeft.value, unclippedLeft.value, 0.5f)
        return unclippedLeft
    }

    protected fun <T> withManualClock(block: () -> T): T = compose.withManualClock(block)

    protected fun applyOnIdle(block: () -> Unit) = compose.runOnIdle {
        block()
        Snapshot.sendApplyNotifications()
    }

    protected fun pushPopTransition(from: Int, to: Int, stackDirection: Direction?) =
        stackDirection ?: if (to > from) Direction.Push else Direction.Pop

    protected fun setThemedContent(
        registerBackInput: Boolean = true,
        content: @Composable () -> Unit,
    ) {
        compose.setContent {
            MaterialTheme(
                colorScheme = lightColorScheme(background = Color.White, primary = primary),
            ) {
                content()
            }
        }
        if (registerBackInput)
            compose.runOnIdle { compose.activity.navigationEventDispatcher.addInput(backInput) }
    }

    protected fun renderOnPage1() {
        render()
        backStack = listOf(0, 1)
        pageNode(1).assertIsDisplayed()
    }

    protected fun render(ignoreBack: Boolean = false) = setThemedContent {
        val tick = hostTick
        CompositionLocalProvider(LocalLayoutDirection provides layoutDirection) {
            BackHandler { outerBacks++ }
            Box(Modifier.size(containerWidth, 240.dp).testTag(CONTAINER_TAG)) {
                OkouNavDisplay(
                    backStack = backStack,
                    modifier = Modifier.fillMaxSize(),
                    onBack =
                        if (allowBack && backStack.size > 1) {
                            { if (!ignoreBack) backStack = backStack.dropLast(1) }
                        } else {
                            null
                        },
                    pauseOnDrag = pauseOnDrag,
                    transition = ::pushPopTransition,
                ) { page ->
                    observePage?.invoke(page)
                    val color =
                        when (page) {
                            0 -> MaterialTheme.colorScheme.primary
                            1 -> Color.Blue
                            else -> Color.Green
                        }
                    Box(
                        Modifier.fillMaxSize()
                            .then(pageModifier?.invoke(page) ?: Modifier)
                            .background(color)
                            .testTag(pageTag(page)),
                    ) {
                        Text(if (tick == 0) "Page $page: $label" else "Page $page #$tick")
                    }
                }
            }
        }
    }

    protected fun startBackDrag(progress: Float, edge: Int = NavigationEvent.EDGE_LEFT) {
        backInput.backStarted(NavigationEvent(swipeEdge = edge))
        backInput.backProgressed(NavigationEvent(swipeEdge = edge, progress = progress))
    }

    protected fun drag(progress: Float, edge: Int = NavigationEvent.EDGE_LEFT) {
        compose.updateAndSettle { startBackDrag(progress, edge) }
    }

    protected fun cancelBack() {
        compose.updateAndSettle { backInput.backCancelled() }
    }

    protected fun completeBack() {
        compose.updateAndSettle { backInput.backCompleted() }
    }

    protected companion object {
        const val CONTAINER_TAG = "nav-container"
    }
}
