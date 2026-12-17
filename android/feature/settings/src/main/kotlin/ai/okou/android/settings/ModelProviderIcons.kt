package ai.okou.android.settings

import ai.okou.android.api.generated.ImageToolVendor
import ai.okou.android.api.generated.UserModelsModelsItemProvider
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp

@DrawableRes
internal fun modelProviderIcon(provider: UserModelsModelsItemProvider): Int =
    when (provider) {
        UserModelsModelsItemProvider.BUILT_IN -> UiR.drawable.okou_logomark
        UserModelsModelsItemProvider.CLAUDE -> R.drawable.ic_brand_anthropic
        UserModelsModelsItemProvider.CODEX -> R.drawable.ic_brand_openai
        UserModelsModelsItemProvider.ANTIGRAVITY -> R.drawable.ic_brand_gemini
    }

@DrawableRes
internal fun imageToolVendorIcon(vendor: ImageToolVendor): Int =
    when (vendor) {
        ImageToolVendor.OPEN_AI -> R.drawable.ic_brand_openai
        ImageToolVendor.GOOGLE -> R.drawable.ic_brand_gemini
        ImageToolVendor.BYTE_DANCE -> R.drawable.ic_brand_bytedance
        ImageToolVendor.RECRAFT -> R.drawable.ic_brand_recraft
        ImageToolVendor.ALIBABA -> R.drawable.ic_brand_qwen
        ImageToolVendor.BLACK_FOREST_LABS -> R.drawable.ic_brand_flux
    }

@DrawableRes
internal fun modelAccountProviderIcon(provider: ModelAccountProvider): Int =
    when (provider) {
        ModelAccountProvider.ChatGPT -> R.drawable.ic_brand_openai
        ModelAccountProvider.Claude -> R.drawable.ic_brand_anthropic
        ModelAccountProvider.GoogleAi -> R.drawable.ic_brand_gemini
    }

@Composable
internal fun ModelAccountProviderIcon(provider: ModelAccountProvider) {
    Icon(
        painterResource(modelAccountProviderIcon(provider)),
        contentDescription = null,
        modifier = Modifier.size(16.dp),
    )
}
