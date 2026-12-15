package ai.okou.checks

import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtTreeVisitorVoid
import org.jetbrains.kotlin.psi.psiUtil.getParentOfType
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector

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

    override fun visitProperty(property: KtProperty) {
        super.visitProperty(property)
        if (!property.isLocal) return
        val name = property.name ?: return
        val rule = property.initializer.scenarioRule()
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
        val receiver = expression.receiverExpression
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
                val statement = (expression.parent as? KtProperty) ?: expression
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
        if (call?.calleeExpression.name() == "moveToState") return receiverExpression.scenarioRule()
        val activity = receiverExpression as? KtDotQualifiedExpression ?: return null
        if (
            selectorExpression.name() != "scenario" ||
                activity.selectorExpression.name() != "activityRule"
        )
            return null
        return activity.receiverExpression.name()
    }
}

private fun KtExpression?.name() = (this as? KtNameReferenceExpression)?.getReferencedName()

private fun KtExpression?.lastName() =
    ((this as? KtDotQualifiedExpression)?.selectorExpression ?: this).name()
