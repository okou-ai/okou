package ai.okou.checks

import org.jetbrains.kotlin.psi.*

internal fun startupViolations(sources: List<Pair<String, KtFile>>): List<String> {
    val errors = mutableListOf<String>()
    // Some suites inherit the rule through multiple fixtures in separate files.
    val classes = sources.flatMap { (_, file) -> file.declarations.filterIsInstance<KtClass>() }
    val fixtures = mutableSetOf("ActivityLaunchFixture")
    fun KtClass.usesLaunchRule() = superTypeListEntries.any {
        (it.typeReference?.typeElement as? KtUserType)?.referencedName in fixtures
    }
    do {
        val previous = fixtures.size
        for (klass in classes) {
            if (klass.usesLaunchRule()) klass.name?.let(fixtures::add)
        }
    } while (fixtures.size != previous)

    for ((path, file) in sources) {
        fun report(method: KtNamedFunction, offset: Int, message: String) {
            val line = file.viewProvider.document.getLineNumber(offset) + 1
            errors += "$path:$line: ${method.fqName} $message."
        }

        fun check(method: KtNamedFunction, usesRule: Boolean) {
            fun annotated(name: String) =
                method.annotationEntries.any { it.shortName?.asString() == name }
            if (annotated("KeyboardInput") && (!usesRule || !annotated("Test"))) {
                report(
                    method,
                    method.textOffset,
                    "needs an ActivityLaunchFixture and @KeyboardInput on the @Test method",
                )
            }
            val call = method.bodyExpression.setupCall() ?: return
            val advice =
                when (call.setup()) {
                    Setup.KEYBOARD ->
                        "Use @KeyboardInput on the @Test method or InputMode.Keyboard on the rule, and the default for touch"
                    Setup.FONT -> "Set @Config(fontScale = ...) on the test"
                    null -> return
                }
            report(method, call.textOffset, "recreates the Activity at startup. $advice")
        }

        for (declaration in file.declarations) {
            when (declaration) {
                is KtNamedFunction -> check(declaration, false)
                is KtClass -> {
                    val usesRule = declaration.usesLaunchRule()
                    for (method in declaration.declarations.filterIsInstance<KtNamedFunction>()) {
                        check(method, usesRule)
                    }
                }
            }
        }
    }
    return errors
}

// Inspect setup wrappers at their definition. Later calls can be genuine transitions.
private fun KtExpression?.setupCall(): KtCallExpression? {
    val only = if (this is KtBlockExpression) statements.singleOrNull() else this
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

private fun KtCallExpression.trailingBlock() =
    lambdaArguments.singleOrNull()?.getLambdaExpression()?.bodyExpression

// Cleanup wrappers leave the first action unchanged. Stop at any scenario action.
private fun KtBlockExpression?.startsWithRestart(): Boolean {
    val first = this?.statements?.firstOrNull() ?: return false
    if (first is KtTryExpression) return first.tryBlock.startsWithRestart()
    if (
        first is KtProperty &&
            !first.isVar &&
            first.initializer?.text == "compose.activityRule.scenario"
    ) {
        return statements.getOrNull(1)?.text == "${first.name}.recreate()"
    }
    if (first is KtCallExpression) {
        when (first.calleeExpression?.text) {
            "releaseLatches",
            "releaseLatchesResult" -> return first.trailingBlock().startsWithRestart()
        }
    }
    // Some keyboard helpers set the font scale before restarting.
    val setter = if (first is KtIfExpression) first.then else first
    val call = (setter as? KtDotQualifiedExpression)?.selectorExpression as? KtCallExpression
    return if (call?.calleeExpression?.text == "setFontScale")
        statements.getOrNull(1).isActivityRestart()
    else first.isActivityRestart()
}

private fun KtCallExpression.setup(): Setup? {
    fun argument(name: String, position: Int): KtExpression? {
        val args = valueArgumentList?.arguments ?: return null
        val arg =
            args.firstOrNull { it.getArgumentName()?.asName?.asString() == name }
                ?: args.getOrNull(position)?.takeUnless { it.isNamed() }
        return KtPsiUtil.deparenthesize(arg?.getArgumentExpression())
    }

    val body = trailingBlock()
    return when ((calleeExpression as? KtNameReferenceExpression)?.getReferencedName()) {
        "withTouchMode" ->
            if (body.startsWithRestart()) Setup.KEYBOARD else body.setupCall()?.setup()
        "releaseLatches",
        "releaseLatchesResult",
        "withQualifiers" ->
            body?.statements?.dropWhile { it is KtProperty }?.singleOrNull().setupCall()?.setup()
        "withKeyboardInput",
        "withKeyboardMode" ->
            when (argument("recreate", 0)?.text) {
                null,
                "true" -> Setup.KEYBOARD
                "false" -> body.setupCall()?.setup()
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
                    (argument("recreate", 1).recreatesActivity() || body.startsWithRestart())
            )
                Setup.FONT
            else body.setupCall()?.setup()
        else -> null
    }
}

private fun KtExpression?.isActivityRestart(): Boolean {
    val action = KtPsiUtil.deparenthesize(this)
    val qualified = action as? KtDotQualifiedExpression
    return (qualified?.selectorExpression ?: action)?.text == "recreate()" &&
        qualified?.receiverExpression.isFixtureOrMember("compose.activityRule.scenario")
}

private fun KtExpression?.recreatesActivity(): Boolean {
    val receiver =
        when (this) {
            is KtCallableReferenceExpression -> {
                if (callableReference.getReferencedName() != "recreate") return false
                receiverExpression
            }
            is KtLambdaExpression ->
                return bodyExpression?.statements?.singleOrNull().isActivityRestart()
            else -> return false
        }
    return receiver.isFixtureOrMember("compose.activityRule.scenario")
}
