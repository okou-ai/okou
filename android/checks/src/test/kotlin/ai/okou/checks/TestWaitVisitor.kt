package ai.okou.checks

import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtTreeVisitorVoid
import org.jetbrains.kotlin.psi.psiUtil.getParentOfType
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.topParenthesizedParentOrMe

/** Check direct calls only. A nested callback may execute at a different lifecycle state. */
internal class TestWaitVisitor(private val report: (KtCallExpression, String) -> Unit) :
    KtTreeVisitorVoid() {
    private var aliases = mutableMapOf<String, String>()
    private val pausedIn = mutableMapOf<String, KtBlockExpression>()

    override fun visitBlockExpression(expression: KtBlockExpression) {
        val outer = aliases
        aliases = outer.toMutableMap()
        super.visitBlockExpression(expression)
        aliases = outer
    }

    // A declaration captures scenario aliases, but its body runs at a different time.
    private fun visitDeferred(declaration: KtDeclaration) {
        val nested = TestWaitVisitor(report)
        nested.aliases.putAll(aliases)
        declaration.acceptChildren(nested)
    }

    override fun visitNamedFunction(function: KtNamedFunction) = visitDeferred(function)

    override fun visitProperty(property: KtProperty) {
        val initializer = property.initializer.unwrapped()
        if (initializer is KtLambdaExpression) visitDeferred(property)
        else super.visitProperty(property)
        if (!property.isLocal) return
        val name = property.name ?: return
        val rule = initializer.scenarioRule()
        aliases.remove(name)
        if (!property.isVar && rule != null) aliases[name] = rule
    }

    override fun visitCallExpression(expression: KtCallExpression) {
        // The receiver has run, but runOnIdle must wait before its lambda runs.
        val access = expression.getQualifiedExpressionForSelector() as? KtDotQualifiedExpression
        if (access != null) checkCall(access, expression)
        super.visitCallExpression(expression)
    }

    private fun checkCall(expression: KtDotQualifiedExpression, call: KtCallExpression) {
        val receiver = expression.receiverExpression.unwrapped()
        when (call.calleeExpression.name()) {
            "sleep" -> {
                if (
                    receiver.lastName() in setOf("Thread", "SystemClock") ||
                        (receiver as? KtDotQualifiedExpression)?.receiverExpression.lastName() ==
                            "TimeUnit"
                ) {
                    report(
                        call,
                        "replace blocking sleep with a signal, bounded condition or test clock",
                    )
                }
            }
            "moveToState" -> {
                val rule = receiver.scenarioRule() ?: return
                // A dynamic or conditional move invalidates any earlier known pause.
                pausedIn.remove(rule)
                val move = expression.topParenthesizedParentOrMe()
                val statement = (move.parent as? KtProperty) ?: move
                val block = statement.parent as? KtBlockExpression ?: return
                val state = call.valueArguments.singleOrNull()?.getArgumentExpression().lastName()
                if (state in setOf("STARTED", "CREATED", "DESTROYED")) pausedIn[rule] = block
            }
            "runOnIdle",
            "waitForIdle",
            "awaitIdle" -> {
                val block = pausedIn[receiver.name()] ?: return
                if (block == expression.getParentOfType<KtBlockExpression>(true)) {
                    report(call, "use runOnUiThread for paused state or wait until RESUMED")
                }
            }
        }
    }

    private fun KtExpression?.scenarioRule(): String? {
        if (this !is KtDotQualifiedExpression) return aliases[name()]
        val call = selectorExpression as? KtCallExpression
        val receiver = receiverExpression.unwrapped()
        if (call?.calleeExpression.name() == "moveToState") return receiver.scenarioRule()
        val activity = receiver as? KtDotQualifiedExpression ?: return null
        if (
            selectorExpression.name() != "scenario" ||
                activity.selectorExpression.name() != "activityRule"
        )
            return null
        return activity.receiverExpression.unwrapped().name()
    }
}

private fun KtExpression?.unwrapped() = KtPsiUtil.deparenthesize(this)

private fun KtExpression?.name() = (this as? KtNameReferenceExpression)?.getReferencedName()

private fun KtExpression?.lastName(): String? {
    val value = unwrapped()
    return ((value as? KtDotQualifiedExpression)?.selectorExpression ?: value).name()
}
