package ai.okou.checks

import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtDestructuringDeclaration
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtForExpression
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtTreeVisitorVoid
import org.jetbrains.kotlin.psi.psiUtil.getParentOfType
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector
import org.jetbrains.kotlin.psi.psiUtil.topParenthesizedParentOrMe

/** Check direct calls only. A nested callback may execute at a different lifecycle state. */
internal class TestWaitVisitor(private val report: (KtCallExpression, String) -> Unit) :
    KtTreeVisitorVoid() {
    // A captured alias keeps its rule even when a parameter reuses either name.
    private class Binding(val scenarioOf: Binding? = null)

    private var bindings = mutableMapOf<String, Binding>()
    private val pausedIn = mutableMapOf<Binding, KtBlockExpression>()

    private fun KtExpression?.binding() = name()?.let { bindings.getOrPut(it) { Binding() } }

    private inline fun inScope(visit: () -> Unit) {
        val outer = bindings
        bindings = outer.toMutableMap()
        visit()
        bindings = outer
    }

    override fun visitBlockExpression(expression: KtBlockExpression) = inScope {
        super.visitBlockExpression(expression)
    }

    override fun visitLambdaExpression(lambdaExpression: KtLambdaExpression) = inScope {
        super.visitLambdaExpression(lambdaExpression)
    }

    override fun visitForExpression(expression: KtForExpression) {
        // The range is evaluated before the loop variable comes into scope.
        expression.loopRange?.accept(this)
        inScope {
            expression.loopParameter?.accept(this)
            expression.body?.accept(this)
        }
    }

    override fun visitParameter(parameter: KtParameter) {
        super.visitParameter(parameter)
        if (parameter.isLoopParameter || parameter.ownerFunction is KtFunction) {
            parameter.name?.let { bindings[it] = Binding() }
        }
    }

    override fun visitDestructuringDeclaration(declaration: KtDestructuringDeclaration) {
        super.visitDestructuringDeclaration(declaration)
        for (entry in declaration.entries) entry.name?.let { bindings[it] = Binding() }
    }

    // A declaration captures scenario aliases, but its body runs at a different time.
    private fun visitDeferred(declaration: KtDeclaration) {
        val nested = TestWaitVisitor(report)
        nested.bindings.putAll(bindings)
        declaration.acceptChildren(nested)
    }

    override fun visitClass(klass: KtClass) = visitDeferred(klass)

    override fun visitNamedFunction(function: KtNamedFunction) = visitDeferred(function)

    override fun visitProperty(property: KtProperty) {
        val initializer = property.initializer.unwrapped()
        if (initializer is KtLambdaExpression) visitDeferred(property)
        else super.visitProperty(property)
        if (!property.isLocal) return
        val name = property.name ?: return
        bindings[name] = Binding(if (property.isVar) null else initializer.scenarioRule())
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
                val block = pausedIn[receiver.binding()] ?: return
                if (block == expression.getParentOfType<KtBlockExpression>(true)) {
                    report(call, "use runOnUiThread for paused state or wait until RESUMED")
                }
            }
        }
    }

    private fun KtExpression?.scenarioRule(): Binding? {
        if (this !is KtDotQualifiedExpression) return bindings[name()]?.scenarioOf
        val call = selectorExpression as? KtCallExpression
        val receiver = receiverExpression.unwrapped()
        if (call?.calleeExpression.name() == "moveToState") return receiver.scenarioRule()
        val activity = receiver as? KtDotQualifiedExpression ?: return null
        if (
            selectorExpression.name() != "scenario" ||
                activity.selectorExpression.name() != "activityRule"
        )
            return null
        return activity.receiverExpression.unwrapped().binding()
    }
}

private fun KtExpression?.unwrapped() = KtPsiUtil.deparenthesize(this)

private fun KtExpression?.name() = (this as? KtNameReferenceExpression)?.getReferencedName()

private fun KtExpression?.lastName(): String? {
    val value = unwrapped()
    return ((value as? KtDotQualifiedExpression)?.selectorExpression ?: value).name()
}
