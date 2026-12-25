package ai.okou.checks

import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtStringTemplateExpression
import org.jetbrains.kotlin.psi.KtTreeVisitorVoid
import org.jetbrains.kotlin.psi.psiUtil.getParentOfType
import org.jetbrains.kotlin.psi.psiUtil.getQualifiedExpressionForSelector

private val DISPLAY_OVERRIDE_SHELL =
    Regex("""\b(?:wm\s+(?:size|density)|settings\s+(?:get|put|delete)\s+system\s+font_scale)\b""")

/** Guard `androidTest` sources against slow waits, success screenshots, and resize loops. */
internal class NativeTestEfficiencyVisitor(
    private val isScreenCaptureFile: Boolean,
    private val report: (KtExpression, String) -> Unit,
) : KtTreeVisitorVoid() {
    private var insideTest = false
    private var displayOverridesInTest = 0
    private val writeToTestStorageNames = mutableSetOf("writeToTestStorage")

    override fun visitImportDirective(importDirective: KtImportDirective) {
        super.visitImportDirective(importDirective)
        val fqName = importDirective.importedFqName?.asString() ?: return
        if (fqName == "androidx.test.core.graphics.writeToTestStorage") {
            importDirective.aliasName?.let(writeToTestStorageNames::add)
        }
        if (isScreenCaptureFile) return
        val importedReference = importDirective.importedReference ?: return
        if (
            fqName == "ai.okou.android.ScreenCapture" ||
                fqName.startsWith("ai.okou.android.ScreenCapture.")
        ) {
            report(
                importedReference,
                "use ScreenCapture only in manual android/capture recipes, not CI androidTest",
            )
        }
    }

    override fun visitNamedFunction(function: KtNamedFunction) {
        val isTest = function.annotationEntries.any { it.shortName?.asString() == "Test" }
        val outerInsideTest = insideTest
        val outerOverrides = displayOverridesInTest
        if (isTest) {
            insideTest = true
            displayOverridesInTest = 0
        }
        try {
            super.visitNamedFunction(function)
        } finally {
            insideTest = outerInsideTest
            displayOverridesInTest = outerOverrides
        }
    }

    override fun visitStringTemplateExpression(expression: KtStringTemplateExpression) {
        super.visitStringTemplateExpression(expression)
        if (
            DISPLAY_OVERRIDE_SHELL.containsMatchIn(expression.text) &&
                !expression.isInsideMethod("NativeCaseScope", "withDisplayOverrides")
        ) {
            report(
                expression,
                "use NativeCaseScope.withDisplayOverrides instead of raw wm size/density or " +
                    "font_scale shell commands",
            )
        }
    }

    override fun visitCallExpression(expression: KtCallExpression) {
        val callee =
            (expression.calleeExpression as? KtNameReferenceExpression)?.getReferencedName()
        when (callee) {
            "waitForIdle",
            "waitForWindowUpdate" ->
                report(
                    expression,
                    "replace $callee() with a bounded observable condition " +
                        "(waitObject, waitGone, waitCondition, or assertEventually)",
                )
            "waitForStableInActiveWindow" ->
                if (!isScreenCaptureFile) {
                    report(
                        expression,
                        "replace waitForStableInActiveWindow() with a bounded observable " +
                            "condition outside ScreenCapture.kt",
                    )
                }
            in writeToTestStorageNames ->
                if (!expression.isInsideMethod("NativeCaseScope", "captureFailure")) {
                    report(
                        expression,
                        "write screenshots to Test Storage only in NativeCaseScope.captureFailure",
                    )
                }
            "withDisplayOverrides" ->
                if (insideTest && ++displayOverridesInTest > 1) {
                    report(
                        expression,
                        "limit each device @Test to at most one withDisplayOverrides block; " +
                            "test multi-size and large-text matrices in Robolectric",
                    )
                }
        }
        if (!isScreenCaptureFile) {
            val access =
                expression.getQualifiedExpressionForSelector() as? KtDotQualifiedExpression
            val receiver = access?.receiverExpression?.let(KtPsiUtil::deparenthesize)
            if (receiver.lastSimpleName() == "ScreenCapture") {
                report(
                    expression,
                    "use ScreenCapture only in manual android/capture recipes, not CI androidTest",
                )
            }
        }
        super.visitCallExpression(expression)
    }
}

private fun KtExpression.isInsideMethod(className: String, methodName: String): Boolean =
    generateSequence(getParentOfType<KtNamedFunction>(true)) { it.getParentOfType(true) }
        .any { fn ->
            fn.name == methodName && fn.getParentOfType<KtClass>(true)?.name == className
        }

private fun KtExpression?.lastSimpleName(): String? {
    val value = KtPsiUtil.deparenthesize(this)
    val selector = (value as? KtDotQualifiedExpression)?.selectorExpression ?: value
    return (selector as? KtNameReferenceExpression)?.getReferencedName()
}
