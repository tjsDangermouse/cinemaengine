package dev.cinemaengine.ui

import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import dev.cinemaengine.R

/** PNG variants prefiltered for their intended on-screen size. */
enum class CinemaEngineLogoVariant(internal val resourceId: Int) {
    Header(R.drawable.logo_header),
    Splash(R.drawable.logo_splash),
}

@Composable
fun CinemaEngineLogo(
    variant: CinemaEngineLogoVariant,
    modifier: Modifier = Modifier,
) {
    Image(
        painter = painterResource(variant.resourceId),
        contentDescription = "CinemaEngine",
        modifier = modifier,
    )
}
