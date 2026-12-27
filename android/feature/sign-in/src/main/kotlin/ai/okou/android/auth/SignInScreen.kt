package ai.okou.android.auth

import ai.okou.android.EntryPageInset
import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouOutlinedSecureTextField
import ai.okou.android.OkouOutlinedTextField
import ai.okou.android.OkouSwitch
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.currentWindowSizeDp
import ai.okou.android.designsystem.components.actions.OkouProviderButton
import ai.okou.android.designsystem.components.identity.OkouWordmark
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.entryPagePadding
import ai.okou.android.feature.signin.R
import ai.okou.android.isShortWindowHeight
import ai.okou.android.openWebLink
import ai.okou.android.pageBottomInset
import ai.okou.android.pageGround
import ai.okou.android.state.rememberSavedBoolean
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.clerk.api.ui.ClerkColors
import com.clerk.api.ui.ClerkDesign
import com.clerk.api.ui.ClerkTheme
import com.clerk.api.ui.ClerkTypography
import com.clerk.ui.auth.AuthView
import kotlin.math.ceil
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay

/** Native sign-in and registration entry point backed by Clerk's Android SDK. */
@Composable
fun SignInScreen() {
    NativeAuthentication(viewModel { NativeAuthModel(ClerkNativeAuthService()) })
}

/**
 * iOS `NativeAuthView`: the providers, the email and one Continue on the first page, then each step
 * an account needs on a page of its own. Clerk's own flow opens only for a step these do not have.
 */
@Composable
internal fun NativeAuthentication(model: NativeAuthModel) {
    LaunchedEffect(model) { model.shown() }
    var showsClerkFlow by rememberSavedBoolean()
    if (showsClerkFlow) {
        ClerkAuthentication(model.email.text.toString()) { showsClerkFlow = false }
        return
    }
    val focus = LocalFocusManager.current
    LaunchedEffect(model.step) { focus.clearFocus() }
    LiveDestinationBackHandler(model.step != NativeAuthModel.Step.Options) { model.back() }
    val shortWindow = isShortWindowHeight(currentWindowSizeDp().height)
    BoxWithConstraints(
        Modifier.fillMaxSize().pageGround(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            Modifier.verticalScroll(rememberScrollState())
                .widthIn(max = OkouControl.readableWidth + EntryPageInset * 2)
                .fillMaxWidth()
                .heightIn(min = maxHeight)
                .pageBottomInset()
                .padding(entryPagePadding(shortWindow)),
        ) {
            SignInNavigation(model)
            if (model.step == NativeAuthModel.Step.Options) SignInOptions(model)
            else SignInStep(model, openClerkFlow = { showsClerkFlow = true })
        }
    }
}

@Composable
private fun SignInNavigation(model: NativeAuthModel) {
    Box(Modifier.fillMaxWidth().height(OkouControl.minimumTarget)) {
        if (model.step == NativeAuthModel.Step.Options) {
            OkouWordmark(Modifier.align(Alignment.CenterStart), width = 76.dp)
        } else {
            OkouWordmark(Modifier.align(Alignment.Center), width = 60.dp)
            // The arrow, not its touch area, lines up with the page's edge.
            IconButton(
                onClick = model::back,
                modifier =
                    Modifier.align(Alignment.CenterStart)
                        .offset(x = -(OkouControl.minimumTarget - OkouIconSize.toolbar) / 2),
                enabled = !model.isWorking,
            ) {
                Icon(
                    painterResource(UiR.drawable.okou_ic_arrow_back),
                    stringResource(UiR.string.okou_back),
                    Modifier.size(OkouIconSize.toolbar),
                )
            }
        }
    }
}

@Composable
private fun ColumnScope.SignInOptions(model: NativeAuthModel) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val providers = remember(model) { model.service.providers }
    Spacer(Modifier.height(OkouSpace.xxxl))
    Spacer(Modifier.weight(1f))
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.lg),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            painterResource(UiR.drawable.okou_logomark),
            contentDescription = null,
            modifier = Modifier.size(SignInMark),
            tint = LocalOkouColors.current.primaryAction,
        )
        Text(
            stringResource(R.string.sign_in_welcome),
            Modifier.semantics { heading() },
            color = colors.onBackground,
            style = type.headlineMedium,
            textAlign = TextAlign.Center,
        )
        Text(
            stringResource(R.string.sign_in_subtitle),
            color = colors.onSurfaceVariant,
            style = type.bodyMedium,
            textAlign = TextAlign.Center,
        )
    }
    Spacer(Modifier.height(OkouSpace.xxxl))
    Spacer(Modifier.weight(1f))
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(OkouSpace.md)) {
        for (provider in providers) SignInProviderButton(provider, model)
        if (providers.isNotEmpty()) SignInSeparator()
        // The email is on this page, as on the web: one field and one Continue for logging in
        // and for a new account alike.
        SignInField(
            model.email,
            stringResource(R.string.sign_in_email),
            enabled = !model.isWorking,
            contentType = ContentType.EmailAddress,
            keyboardOptions =
                KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Email,
                    imeAction = ImeAction.Go,
                ),
            onDone = model::startEmail,
        )
        SignInAction(R.string.sign_in_continue, model, model.canSubmitEmail, model::startEmail)
        SignInError(model.error)
    }
    SignInLegal(model, Modifier.padding(top = OkouSpace.xl))
}

@Composable
private fun SignInProviderButton(provider: NativeAuthProvider, model: NativeAuthModel) {
    val focus = LocalFocusManager.current
    OkouProviderButton(
        onClick = {
            focus.clearFocus()
            model.startProvider(provider)
        },
        enabled = !model.isWorking,
    ) {
        // The title is centred across the button, whatever its mark, as on iOS.
        SignInProviderMark(provider)
        Text(
            stringResource(R.string.sign_in_continue_with, provider.name),
            Modifier.weight(1f).padding(horizontal = OkouSpace.sm),
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.size(OkouIconSize.providerMark))
    }
}

/** The providers Okou offers ship in the app, so their buttons never wait on a network. */
@Composable
private fun SignInProviderMark(provider: NativeAuthProvider) {
    val mark =
        when (provider.id) {
            "oauth_apple" -> R.drawable.okou_ic_auth_provider_apple
            "oauth_google" -> R.drawable.okou_ic_auth_provider_google
            "oauth_microsoft" -> R.drawable.okou_ic_auth_provider_microsoft
            "oauth_slack" -> R.drawable.okou_ic_auth_provider_slack
            else -> null
        }
    val own = mark != null && mark != R.drawable.okou_ic_auth_provider_apple
    Icon(
        painterResource(mark ?: UiR.drawable.okou_ic_account_circle),
        contentDescription = null,
        modifier = Modifier.size(OkouIconSize.providerMark),
        tint = if (own) Color.Unspecified else LocalContentColor.current,
    )
}

@Composable
private fun SignInSeparator() {
    Row(
        Modifier.fillMaxWidth().padding(vertical = OkouSpace.xs),
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.lg),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val line = LocalOkouColors.current.tokens.border
        HorizontalDivider(Modifier.weight(1f), color = line)
        Text(
            stringResource(R.string.sign_in_or),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelMedium,
        )
        HorizontalDivider(Modifier.weight(1f), color = line)
    }
}

@Composable
private fun SignInStep(model: NativeAuthModel, openClerkFlow: () -> Unit) {
    val email = model.email.text.toString()
    val title: Int
    val detail: String
    when (model.step) {
        NativeAuthModel.Step.Code -> {
            title = R.string.sign_in_code_title
            detail = stringResource(R.string.sign_in_code_detail, email)
        }
        NativeAuthModel.Step.Password -> {
            title = R.string.sign_in_password_title
            detail = email
        }
        NativeAuthModel.Step.Profile -> {
            title = R.string.sign_in_profile_title
            detail = stringResource(R.string.sign_in_profile_detail)
        }
        else -> {
            title = R.string.sign_in_more_title
            detail = stringResource(R.string.sign_in_more_detail)
        }
    }
    Column(
        Modifier.fillMaxWidth().padding(top = OkouSpace.section),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.xxl),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.md)) {
            Text(
                stringResource(title),
                Modifier.semantics { heading() },
                color = MaterialTheme.colorScheme.onBackground,
                style = MaterialTheme.typography.headlineMedium,
            )
            Text(
                detail,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        when (model.step) {
            NativeAuthModel.Step.Code -> SignInCodeForm(model)
            NativeAuthModel.Step.Password -> SignInPasswordForm(model, openClerkFlow)
            NativeAuthModel.Step.Profile -> SignInProfileForm(model)
            else -> SignInAction(R.string.sign_in_more_action, model, true, openClerkFlow)
        }
        SignInError(model.error)
    }
}

@Composable
private fun SignInCodeForm(model: NativeAuthModel) {
    Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.xl)) {
        SignInTextAction(
            stringResource(R.string.sign_in_change_email),
            !model.isWorking,
            fill = false,
            onClick = model::back,
        )
        SignInField(
            model.code,
            stringResource(R.string.sign_in_code),
            hint = stringResource(R.string.sign_in_code_hint),
            enabled = !model.isWorking,
            contentType = ContentType.SmsOtpCode,
            keyboardOptions =
                KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Go),
            onDone = { if (model.code.text.length >= CodeLength) model.verify() },
        )
        SignInAction(
            R.string.sign_in_verify,
            model,
            model.code.text.length >= CodeLength,
            model::verify,
        )
        if (model.canUsePassword) {
            SignInTextAction(
                stringResource(R.string.sign_in_use_password),
                !model.isWorking,
                onClick = model::usePassword,
            )
        }
        val wait by
            produceState(secondsUntil(model.resendAvailableAt), model.resendAvailableAt) {
                do {
                    value = secondsUntil(model.resendAvailableAt)
                    if (value > 0) delay(1.seconds)
                } while (value > 0)
            }
        SignInTextAction(
            if (wait == 0) stringResource(R.string.sign_in_resend)
            else stringResource(R.string.sign_in_resend_in, wait),
            wait == 0 && !model.isWorking,
            onClick = model::resendCode,
        )
    }
}

private fun secondsUntil(time: Long): Int =
    ((time - SystemClock.elapsedRealtime()).coerceAtLeast(0L) / 1000f).let(::ceil).toInt()

@Composable
private fun SignInPasswordForm(model: NativeAuthModel, openClerkFlow: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.lg)) {
        SignInSecretField(
            model.password,
            stringResource(R.string.sign_in_password),
            !model.isWorking,
            ContentType.Password,
            model::submitPassword,
        )
        SignInAction(
            R.string.sign_in_log_in,
            model,
            model.password.text.isNotEmpty(),
            model::submitPassword,
        )
        SignInTextAction(
            stringResource(R.string.sign_in_password_help),
            !model.isWorking,
            fill = false,
            onClick = openClerkFlow,
        )
    }
}

@Composable
private fun SignInProfileForm(model: NativeAuthModel) {
    val enabled = !model.isWorking
    val name = KeyboardOptions(capitalization = KeyboardCapitalization.Words)
    Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.lg)) {
        if (NativeAuthField.FirstName in model.requiredFields)
            SignInField(
                model.firstName,
                stringResource(R.string.sign_in_first_name),
                enabled = enabled,
                contentType = ContentType.PersonFirstName,
                keyboardOptions = name,
            )
        if (NativeAuthField.LastName in model.requiredFields)
            SignInField(
                model.lastName,
                stringResource(R.string.sign_in_last_name),
                enabled = enabled,
                contentType = ContentType.PersonLastName,
                keyboardOptions = name,
            )
        if (NativeAuthField.Username in model.requiredFields)
            SignInField(
                model.username,
                stringResource(R.string.sign_in_username),
                enabled = enabled,
                contentType = ContentType.NewUsername,
                keyboardOptions =
                    KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                    ),
            )
        if (NativeAuthField.Password in model.requiredFields)
            SignInSecretField(
                model.password,
                stringResource(R.string.sign_in_create_password),
                enabled,
                ContentType.NewPassword,
            )
        if (NativeAuthField.LegalAccepted in model.requiredFields) {
            val interactions = remember { MutableInteractionSource() }
            Row(
                Modifier.fillMaxWidth().toggleable(
                    model.legalAccepted,
                    interactions,
                    indication = null,
                    enabled = enabled,
                    role = Role.Switch,
                ) {
                    model.legalAccepted = it
                },
                horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.sign_in_agree),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                )
                OkouSwitch(model.legalAccepted, enabled, interactions)
            }
            SignInLegal(model)
        }
        SignInAction(
            R.string.sign_in_continue,
            model,
            model.canSubmitProfile,
            model::submitProfile,
        )
    }
}

@Composable
private fun SignInField(
    state: TextFieldState,
    label: String,
    enabled: Boolean,
    contentType: ContentType,
    keyboardOptions: KeyboardOptions,
    hint: String = label,
    onDone: (() -> Unit)? = null,
) {
    OkouOutlinedTextField(
        state,
        label,
        Modifier.semantics { this.contentType = contentType },
        showLabel = false,
        enabled = enabled,
        placeholder = { Text(hint) },
        reserveSupportingSpace = false,
        minInputHeight = OkouControl.largeHeight,
        keyboardOptions = keyboardOptions,
        onKeyboardAction = onDone?.let { done -> KeyboardActionHandler { done() } },
    )
}

@Composable
private fun SignInSecretField(
    state: TextFieldState,
    label: String,
    enabled: Boolean,
    contentType: ContentType,
    onDone: (() -> Unit)? = null,
) {
    OkouOutlinedSecureTextField(
        state,
        label,
        Modifier.semantics { this.contentType = contentType },
        showLabel = false,
        enabled = enabled,
        placeholder = { Text(label) },
        reserveSupportingSpace = false,
        keyboardOptions =
            KeyboardOptions(
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Password,
                imeAction = if (onDone == null) ImeAction.Default else ImeAction.Go,
            ),
        onKeyboardAction = onDone?.let { done -> KeyboardActionHandler { done() } },
    )
}

@Composable
private fun SignInAction(
    @StringRes title: Int,
    model: NativeAuthModel,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val focus = LocalFocusManager.current
    OkouActionButton(
        stringResource(if (model.isWorking) R.string.sign_in_wait else title),
        onClick = {
            focus.clearFocus()
            onClick()
        },
        modifier = Modifier.fillMaxWidth(),
        enabled = enabled && !model.isWorking,
        pending = model.isWorking,
        isCompact = false,
        isCapsule = false,
    )
}

@Composable
private fun SignInTextAction(
    label: String,
    enabled: Boolean,
    fill: Boolean = true,
    onClick: () -> Unit,
) {
    OkouActionButton(
        label = label,
        onClick = onClick,
        modifier = if (fill) Modifier.fillMaxWidth() else Modifier,
        enabled = enabled,
        treatment = OkouActionTreatment.Text,
        contentPadding = if (fill) null else PaddingValues(),
    )
}

@Composable
private fun SignInError(message: String?) {
    if (message == null) return
    Row(
        Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
    ) {
        val color = MaterialTheme.colorScheme.error
        val style = MaterialTheme.typography.bodySmall
        Icon(
            painterResource(UiR.drawable.okou_ic_circle_alert),
            contentDescription = null,
            modifier = Modifier.size(OkouIconSize.inline),
            tint = color,
        )
        Text(
            message.ifEmpty { stringResource(R.string.sign_in_failed) },
            color = color,
            style = style,
        )
    }
}

/** What continuing agrees to, on two centred lines, its two documents underlined. */
@Composable
private fun SignInLegal(model: NativeAuthModel, modifier: Modifier = Modifier) {
    val terms = model.service.termsUrl?.takeIf { it.startsWith("https://") } ?: return
    val privacy = model.service.privacyUrl?.takeIf { it.startsWith("https://") } ?: return
    val context = LocalContext.current
    var launchFailed by remember(model) { mutableStateOf(false) }
    fun openDocument(url: String) {
        launchFailed = !openWebLink(context, url)
    }

    val color = MaterialTheme.colorScheme.onSurfaceVariant
    val style = MaterialTheme.typography.labelMedium
    val underlined = TextLinkStyles(SpanStyle(textDecoration = TextDecoration.Underline))
    val documents = buildAnnotatedString {
        withLink(LinkAnnotation.Clickable("terms", underlined) { openDocument(terms) }) {
            append(stringResource(R.string.sign_in_terms))
        }
        append(" ${stringResource(R.string.sign_in_and)} ")
        withLink(
            LinkAnnotation.Clickable("privacy", underlined) { openDocument(privacy) },
        ) {
            append(stringResource(R.string.sign_in_privacy))
        }
    }
    Column(
        modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.xs),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            stringResource(R.string.sign_in_legal),
            color = color,
            style = style,
            textAlign = TextAlign.Center,
        )
        Text(documents, color = color, style = style, textAlign = TextAlign.Center)
        if (launchFailed) SignInError(stringResource(UiR.string.browser_unavailable))
    }
}

/**
 * Clerk's complete flow, for what the native steps do not cover: an extra verification the account
 * requires and password help.
 */
@Composable
private fun ClerkAuthentication(email: String, close: () -> Unit) {
    val shortWindow = isShortWindowHeight(currentWindowSizeDp().height)
    LiveDestinationBackHandler(onBack = close)
    Box(
        Modifier.fillMaxSize().pageGround(MaterialTheme.colorScheme.background).pageBottomInset(),
        contentAlignment = Alignment.TopCenter,
    ) {
        // Clerk 1.5 leaves 18dp on each side of its form; the rest of the inset is ours.
        // AuthView fills its incoming constraints before applying its modifier.
        Box(
            Modifier.widthIn(max = OkouControl.readableWidth + EntryPageInset * 2)
                .fillMaxSize()
                .padding(top = entryPagePadding(shortWindow).calculateTopPadding())
                .padding(horizontal = EntryPageInset - 18.dp),
        ) {
            AuthView(
                clerkTheme = signInClerkTheme(),
                logo = { OkouWordmark(width = 76.dp) },
                initialIdentifier = email,
                isDismissible = true,
                persistIdentifiers = false,
                onDismiss = close,
            )
        }
    }
}

/** Okou's look for Clerk's fallback `AuthView`, hiding borders against the page background. */
@Composable
private fun signInClerkTheme(): ClerkTheme {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val okou = LocalOkouColors.current
    return ClerkTheme(
        colors =
            ClerkColors(
                // Clerk shares primary between text actions (Resend) and filled buttons (Continue).
                primary = okou.tokens.brandText,
                primaryForeground = colors.background,
                background = colors.background,
                foreground = colors.onBackground,
                // Fields and provider buttons are tonal fills with no outline, as in the app.
                input = okou.fieldFill.compositeOver(colors.background),
                inputForeground = colors.onSurface,
                muted = colors.surfaceVariant,
                mutedForeground = colors.onSurfaceVariant,
                border = colors.background,
                ring = colors.onSurface,
                danger = colors.error,
                secondaryButtonBackground = okou.tonalFill.compositeOver(colors.background),
                secondaryButtonForeground = colors.onSurface,
                shadow = Color.Transparent,
            ),
        // iOS rounds the provider buttons, field and Continue at the control radius.
        design = ClerkDesign(borderRadius = OkouRadius.control),
        typography =
            ClerkTypography(
                displaySmall = type.displaySmall,
                headlineLarge = type.headlineLarge,
                headlineMedium = type.headlineMedium,
                headlineSmall = type.headlineSmall,
                titleMedium = type.titleMedium,
                titleSmall = type.titleSmall,
                bodyLarge = type.bodyLarge,
                bodyMedium = type.bodyMedium,
                bodySmall = type.bodySmall,
                labelMedium = type.labelMedium,
                labelSmall = type.labelSmall,
            ),
    )
}

private val SignInMark = 64.dp
private const val CodeLength = 6
