package ai.okou.android.settings

import ai.okou.android.api.generated.settings.ImageToolVendor
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.feature.settings.R
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource

@DrawableRes
fun modelProviderIcon(provider: ModelProvider): Int =
    when (provider) {
        ModelProvider.BUILT_IN -> UiR.drawable.okou_logomark
        ModelProvider.CLAUDE -> R.drawable.okou_ic_brand_anthropic
        ModelProvider.CODEX -> R.drawable.okou_ic_brand_openai
        ModelProvider.ANTIGRAVITY -> R.drawable.okou_ic_brand_google
        ModelProvider.GROK -> R.drawable.okou_ic_brand_grok
    }

@DrawableRes
internal fun imageToolVendorIcon(vendor: ImageToolVendor): Int =
    when (vendor) {
        ImageToolVendor.OPEN_AI -> R.drawable.okou_ic_brand_openai
        ImageToolVendor.GOOGLE -> R.drawable.okou_ic_brand_gemini
        ImageToolVendor.BYTE_DANCE -> R.drawable.okou_ic_brand_bytedance
        ImageToolVendor.RECRAFT -> R.drawable.okou_ic_brand_recraft
        ImageToolVendor.ALIBABA -> R.drawable.okou_ic_brand_qwen
        ImageToolVendor.BLACK_FOREST_LABS -> R.drawable.okou_ic_brand_flux
    }

@DrawableRes
internal fun modelAccountProviderIcon(provider: ModelAccountProvider): Int =
    when (provider) {
        ModelAccountProvider.ChatGPT -> R.drawable.okou_ic_brand_openai
        ModelAccountProvider.Claude -> R.drawable.okou_ic_brand_anthropic
        ModelAccountProvider.GoogleAi -> R.drawable.okou_ic_brand_google
        ModelAccountProvider.Grok -> R.drawable.okou_ic_brand_grok
    }

/** The provider's mark before its section heading, at iOS's provider-mark size. */
@Composable
internal fun ModelAccountProviderIcon(provider: ModelAccountProvider) {
    Icon(
        painterResource(modelAccountProviderIcon(provider)),
        contentDescription = null,
        modifier = Modifier.size(OkouIconSize.providerMark),
    )
}
