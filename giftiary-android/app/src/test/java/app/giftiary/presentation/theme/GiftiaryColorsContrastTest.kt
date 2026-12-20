package app.giftiary.presentation.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min

/**
 * Guards WCAG AA contrast for the color pairs the screens actually render, so palette tweaks
 * cannot silently make text unreadable. Normal text needs 4.5:1; 3:1 is only for genuinely large
 * text (24sp, or 18.66sp bold) and for non-text UI. The Home hero's words over its photograph are
 * checked on the laid-out screen in HomeHeroContrastTest.
 */
class GiftiaryColorsContrastTest {

    @Test
    fun `text meets normal-size contrast on the surfaces it is shown on`() {
        forEachTheme { colors ->
            listOf(
                "textPrimary on background" to (colors.textPrimary to colors.background),
                "textPrimary on surfaceElevated" to (colors.textPrimary to colors.surfaceElevated),
                "textPrimary on surfaceContext" to (colors.textPrimary to colors.surfaceContext),
                "textLabel on surfaceContext" to (colors.textLabel to colors.surfaceContext),
                "textPrimary on surfaceAlt" to (colors.textPrimary to colors.surfaceAlt),
                "selected chip text on selected" to (colors.background to colors.selected),
                "navigationUnselected on navigationSurface" to (colors.navigationUnselected to colors.navigationSurface),
                "directionGiven on background" to (colors.directionGiven to colors.background),
                "directionReceived on background" to (colors.directionReceived to colors.background),
                "textSecondary on background" to (colors.textSecondary to colors.background),
                "textSecondary on surfaceElevated" to (colors.textSecondary to colors.surfaceElevated),
                "textMuted on background" to (colors.textMuted to colors.background),
                "textLabel on inputSurface" to (colors.textLabel to colors.inputSurface),
                "error on inputSurface" to (colors.error to colors.inputSurface),
                "error on background" to (colors.error to colors.background),
                "onPrimaryAction on primaryAction" to (colors.onPrimaryAction to colors.primaryAction),
                "primaryActionText on surfaceElevated" to (colors.primaryActionText to colors.surfaceElevated),
            ).forEach { (name, pair) -> assertContrast(name, pair, minimum = 4.5) }
        }
    }

    @Test
    fun `U1_4a consumers meet normal-text contrast on their actual backgrounds`() {
        forEachTheme { colors ->
            // Get (shared wishlist) and Add wish (wishlist detail): 13sp bold on the page background.
            assertContrast("Get / Add wish: primaryActionText on background", colors.primaryActionText to colors.background, 4.5)
            // "No ideas yet" in Coming up and person detail: 12sp on the aqua band.
            assertContrast("No ideas yet: attentionText on surfaceContext", colors.attentionText to colors.surfaceContext, 4.5)
            // The gift editor's step number: 12sp bold on the aqua badge.
            assertContrast("step badge: onSupport on support", colors.onSupport to colors.support, 4.5)
            // Gift history price: 12sp on the page, or on the band when the row is selected.
            assertContrast("price: textSecondary on background", colors.textSecondary to colors.background, 4.5)
            assertContrast("price: textSecondary on selected row", colors.textSecondary to colors.surfaceContext, 4.5)
            // Gift editor name examples: 11.5sp on the editor background.
            assertContrast("name examples: textMuted on background", colors.textMuted to colors.background, 4.5)
            // Placeholders (search fields, examples) sit on the opaque input container, enabled or not.
            assertContrast("placeholder on inputSurface", colors.placeholder to colors.inputSurface, 4.5)
            // Field guidance, e.g. the password rule, is written under the field on the page.
            assertContrast("supporting text: textSecondary on background", colors.textSecondary to colors.background, 4.5)
        }
    }

    @Test
    fun `hero text is the same ink in both themes, over the same photograph`() {
        assertEquals(LightGiftiaryColors.heroFallback, DarkGiftiaryColors.heroFallback)
        assertEquals(LightGiftiaryColors.onHero, DarkGiftiaryColors.onHero)
        forEachTheme { colors ->
            assertContrast("onHero on heroFallback", colors.onHero to colors.heroFallback, 4.5)
        }
    }

    @Test
    fun `interactive elements are distinguishable from the background`() {
        forEachTheme { colors ->
            assertContrast("primaryAction on background", colors.primaryAction to colors.background, minimum = 3.0)
            assertContrast("inputFocused on inputSurface", colors.inputFocused to colors.inputSurface, minimum = 3.0)
            assertContrast("caret on inputSurface", colors.caret to colors.inputSurface, minimum = 3.0)
        }
    }

    @Test
    fun `the light caret is the action coral, not the teal of the focus border`() {
        assertEquals(LightGiftiaryColors.primaryAction, LightGiftiaryColors.caret)
        assertNotEquals(LightGiftiaryColors.inputFocused, LightGiftiaryColors.caret)
    }

    private fun forEachTheme(block: (GiftiaryColors) -> Unit) {
        block(LightGiftiaryColors)
        block(DarkGiftiaryColors)
    }

    private fun contrast(a: Color, b: Color): Double {
        val lighter = max(a.luminance(), b.luminance())
        val darker = min(a.luminance(), b.luminance())
        return (lighter + 0.05) / (darker + 0.05)
    }

    private fun assertContrast(name: String, pair: Pair<Color, Color>, minimum: Double) {
        val ratio = contrast(pair.first, pair.second)
        assertTrue("$name has contrast %.2f, expected at least $minimum".format(ratio), ratio >= minimum)
    }
}
