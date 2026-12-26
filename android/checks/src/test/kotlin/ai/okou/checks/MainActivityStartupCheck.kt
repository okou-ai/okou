package ai.okou.checks

import org.jetbrains.kotlin.psi.*

/** Only the app's MainActivity fixtures launch the full UI before the test body runs. */
internal fun startupViolations(
    sources: List<Pair<String, KtFile>>,
    keyboardBaseline: Set<String>,
): List<String> {
    val errors = mutableListOf<String>()
    val remaining = keyboardBaseline.toMutableSet()
    val classes = sources.flatMap { (path, file) ->
        file.declarations.filterIsInstance<KtClass>().map { path to it }
    }
    // Some suites inherit the rule through multiple fixtures in separate files.
    val fixtures = mutableSetOf("MainActivityComposeFixture")
    fun KtClass.usesMainActivity() = superTypeListEntries.any {
        (it.typeReference?.typeElement as? KtUserType)?.referencedName in fixtures
    }
    do {
        val previous = fixtures.size
        for ((_, klass) in classes) {
            if (klass.usesMainActivity()) klass.name?.let(fixtures::add)
        }
    } while (fixtures.size != previous)

    for ((path, klass) in classes) {
        if (!klass.usesMainActivity()) continue
        for (test in klass.declarations.filterIsInstance<KtNamedFunction>()) {
            if (test.annotationEntries.none { it.shortName?.asString() == "Test" }) continue
            val call = test.setupCall() ?: continue
            val method = checkNotNull(test.fqName).asString()
            val advice =
                when (call.setup()) {
                    Setup.KEYBOARD -> {
                        if (remaining.remove(method)) continue
                        "Use ComposeUiTestConfig(inputMode = InputMode.Keyboard) on a keyboard fixture"
                    }
                    Setup.FONT -> "Set @Config(fontScale = ...) on the test"
                    null -> continue
                }
            val line =
                call.containingKtFile.viewProvider.document.getLineNumber(call.textOffset) + 1
            errors += "$path:$line: $method recreates MainActivity at startup. $advice."
        }
    }
    for (method in remaining) {
        errors += "Remove the resolved entry $method from main-activity-keyboard-startup.txt"
    }
    return errors
}

// A wrapper around part of a scenario may be testing an actual change of mode.
private fun KtNamedFunction.setupCall(): KtCallExpression? {
    val body = bodyExpression
    val only = if (body is KtBlockExpression) body.statements.singleOrNull() else body
    val expression = KtPsiUtil.deparenthesize(only)
    if (expression !is KtDotQualifiedExpression) return expression as? KtCallExpression
    if (!expression.receiverExpression.isFixtureOrMember("compose")) return null
    return expression.selectorExpression as? KtCallExpression
}

private fun KtExpression?.isFixtureOrMember(path: String): Boolean =
    when (val receiver = KtPsiUtil.deparenthesize(this)?.text) {
        null,
        "this" -> true
        else -> receiver.removePrefix("this.") == path
    }

private enum class Setup {
    KEYBOARD,
    FONT,
}

private fun KtCallExpression.setup(): Setup? {
    fun argument(name: String, position: Int): KtExpression? {
        val args = valueArgumentList?.arguments ?: return null
        val arg =
            args.firstOrNull { it.getArgumentName()?.asName?.asString() == name }
                ?: args.getOrNull(position)?.takeUnless { it.isNamed() }
        return KtPsiUtil.deparenthesize(arg?.getArgumentExpression())
    }

    return when ((calleeExpression as? KtNameReferenceExpression)?.getReferencedName()) {
        "withKeyboardInput",
        "withKeyboardMode" ->
            when (argument("recreate", 0)?.text) {
                null,
                "true" -> Setup.KEYBOARD
                else -> null
            }
        "withHardwareKeyboard" -> Setup.KEYBOARD
        "withLargeText" ->
            if (argument("scale", 0).let { it == null || it is KtConstantExpression }) Setup.FONT
            else null
        "withFontScale" ->
            if (
                containingKtFile.packageFqName.asString() == "ai.okou.android.updates" &&
                    argument("scale", 0) is KtConstantExpression
            )
                Setup.FONT
            else null
        "withTestFontScale" ->
            if (
                argument("scale", 0) is KtConstantExpression &&
                    argument("recreate", 1).recreatesMainActivity()
            )
                Setup.FONT
            else null
        else -> null
    }
}

private fun KtExpression?.recreatesMainActivity(): Boolean {
    val receiver =
        when (this) {
            is KtCallableReferenceExpression -> {
                if (callableReference.getReferencedName() != "recreate") return false
                receiverExpression
            }
            is KtLambdaExpression -> {
                val action = KtPsiUtil.deparenthesize(bodyExpression?.statements?.singleOrNull())
                val qualified = action as? KtDotQualifiedExpression
                if ((qualified?.selectorExpression ?: action)?.text != "recreate()") return false
                qualified?.receiverExpression
            }
            else -> return false
        }
    return receiver.isFixtureOrMember("compose.activityRule.scenario")
}
