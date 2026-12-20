package app.giftiary.presentation.home

import android.content.Context
import android.content.res.Configuration
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ApplicationProvider
import app.giftiary.R
import app.giftiary.domain.model.SyncStatus
import app.giftiary.presentation.components.WidthClass
import app.giftiary.presentation.sync.SyncStatusContent
import app.giftiary.presentation.theme.DarkGiftiaryColors
import app.giftiary.presentation.theme.GiftiaryTheme
import app.giftiary.presentation.theme.LightGiftiaryColors
import app.giftiary.presentation.theme.LocalGiftiaryColors
import app.giftiary.testing.WithFontScale
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A11Y-001 on the laid-out Home hero: the hero is rendered with its words made transparent, so the
 * capture holds exactly the cropped photo and wash drawn behind them, and every line box the text
 * layout reports is checked pixel by pixel against the hero ink.
 *
 * Covered: compact widths 320/360/411 dp, English and Hungarian with each locale's longest date,
 * font scale 1, 1.5 and 2, light and dark, and status bar insets of 0, 24 and 48 dp. The line boxes
 * are the glyph line extents; the rotated handwriting uses its rotated bounds and the heart a box
 * from the row's layout, both widened by 2 dp. Anti-aliased glyph edges are not themselves sampled.
 *
 * A box can't pass by sampling nothing: each must be non-empty and lie wholly inside the hero as
 * laid out and captured, and the title and date must be laid out whole, breaking only between
 * words (U1.4c: at large text a long Hungarian word once broke mid-word).
 */
// SDK 34: Espresso, which the Compose test rule drives input through, does not run on later SDKs here.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w420dp-h1600dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeHeroContrastTest {

    @get:Rule
    val compose = createComposeRule()

    private data class Case(val widthDp: Int, val locale: Locale, val fontScale: Float, val dark: Boolean, val statusBarDp: Int) {
        // The longest date each language writes: "Wednesday, 30 September", "szeptember 24., csütörtök".
        val date: LocalDate = if (locale.language == "hu") LocalDate.of(2026, 9, 24) else LocalDate.of(2026, 9, 30)

        override fun toString() = "${widthDp}dp ${locale.language} x$fontScale ${if (dark) "dark" else "light"} inset ${statusBarDp}dp"
    }

    private class Worst(var ratio: Double = Double.MAX_VALUE, var case: Case? = null)

    private var case by mutableStateOf(Case(320, Locale.ENGLISH, 1f, false, 0))
    private lateinit var view: View

    @Test
    fun `every line of hero text keeps contrast over the pixels drawn behind it`() {
        compose.setContent {
            val base = LocalContext.current
            val configuration = Configuration(LocalConfiguration.current).apply { setLocale(case.locale) }
            view = LocalView.current
            CompositionLocalProvider(LocalContext provides base.createConfigurationContext(configuration), LocalConfiguration provides configuration) {
                WithFontScale(case.fontScale) {
                    GiftiaryTheme(darkTheme = case.dark) {
                        CompositionLocalProvider(LocalGiftiaryColors provides GiftiaryTheme.colors.copy(onHero = Color.Transparent)) {
                            Box(Modifier.width(case.widthDp.dp).fillMaxHeight()) {
                                HomeScreen(
                                    syncStatus = SyncStatusContent.Loaded(SyncStatus(waitingCount = 0, attention = emptyList())),
                                    comingUp = ComingUpContent.Loaded(emptyList()),
                                    onOpenComingUp = {},
                                    reminderCard = ReminderCardState.Off,
                                    reminderActions = ReminderCardActions({}, {}, {}, {}),
                                    recentGifts = RecentGiftsContent.Loaded(emptyList()),
                                    onOpenGift = {},
                                    onOpenAllGifts = {},
                                    onOpenOwnOccasions = {},
                                    onOpenSyncAttention = {},
                                    accountName = "Anna",
                                    onOpenProfile = {},
                                    widthClass = WidthClass.COMPACT,
                                    today = case.date,
                                )
                            }
                        }
                    }
                }
            }
        }

        val worst = linkedMapOf("wordmark" to Worst(), "title" to Worst(), "date" to Worst(), "handwriting and heart" to Worst())
        val failures = mutableListOf<String>()
        for (widthDp in listOf(320, 360, 411)) for (locale in listOf(Locale.ENGLISH, Locale.forLanguageTag("hu"))) for (fontScale in listOf(1f, 1.5f, 2f))
            for (dark in listOf(false, true)) for (statusBarDp in listOf(0, 24, 48)) {
                val next = Case(widthDp, locale, fontScale, dark, statusBarDp)
                case = next
                compose.waitForIdle()
                applyStatusBar(statusBarDp)
                compose.waitForIdle()
                failures += layoutProblems(next)
                measure(next).forEach { (name, ratio) ->
                    val w = worst.getValue(name)
                    if (ratio < w.ratio) { w.ratio = ratio; w.case = next }
                    val minimum = if (name == "title") 3.0 else 4.5
                    if (ratio < minimum) failures += "$name at $next: %.2f < $minimum".format(ratio)
                }
            }
        worst.forEach { (name, w) -> println("U1.4a hero worst: $name %.2f at ${w.case}".format(w.ratio)) }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    private fun applyStatusBar(dp: Int) {
        compose.runOnUiThread {
            val px = (dp * view.resources.displayMetrics.density).roundToInt()
            ViewCompat.dispatchApplyWindowInsets(
                view,
                WindowInsetsCompat.Builder().setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, px, 0, 0)).build(),
            )
        }
    }

    private fun measure(case: Case): Map<String, Double> {
        val context = localized(case.locale)
        val ink = if (case.dark) DarkGiftiaryColors.onHero else LightGiftiaryColors.onHero
        val density = view.resources.displayMetrics.density
        val pixels = compose.onRoot().captureToImage().toPixelMap()
        val hero = compose.onNodeWithTag(HOME_HERO_TAG, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("hero inside the capture at $case: $hero", hero.left >= 0f && hero.top >= 0f && hero.right <= pixels.width && hero.bottom <= pixels.height)

        val wordmark = lineBoxes(context.getString(R.string.app_name).uppercase())
        val titleNode = compose.onNodeWithText(context.getString(R.string.home_title), useUnmergedTree = true)
        val titleStyle = layout(titleNode).layoutInput.style
        // 22sp bold is large text (at least 18.66sp bold); only that earns the 3:1 threshold.
        assertEquals(22.sp, titleStyle.fontSize)
        assertTrue(titleStyle.fontWeight!! >= FontWeight.Bold)
        val title = lineBoxes(context.getString(R.string.home_title))
        val date = lineBoxes(case.date.format(DateTimeFormatter.ofPattern(context.getString(R.string.home_date_pattern), case.locale)))

        val script = compose.onNodeWithText(context.getString(R.string.home_script), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val margin = 2 * density
        // The heart: 6dp after the line, 15dp square, 4dp above the row's bottom.
        val heart = Rect(script.right + 6 * density, script.bottom - 19 * density, script.right + 21 * density, script.bottom - 4 * density)
        val handwriting = listOf(script, heart).map { Rect(it.left - margin, it.top - margin, it.right + margin, it.bottom + margin) }

        // The status bar inset really moves the words: the wordmark sits below it.
        assertTrue("inset applied at $case", wordmark.first().top >= case.statusBarDp * density)

        fun worstOver(name: String, boxes: List<Rect>): Double {
            assertTrue("$name has no line boxes at $case", boxes.isNotEmpty())
            var worst = Double.MAX_VALUE
            for (box in boxes) {
                // Wholly on the hero: a box off it, or clipped by it, would check pixels that are not behind the words.
                assertTrue("$name box $box is not inside the hero $hero at $case", box.left >= hero.left && box.top >= hero.top && box.right <= hero.right && box.bottom <= hero.bottom)
                var sampled = 0
                for (y in box.top.toInt() until box.bottom.toInt()) {
                    for (x in box.left.toInt() until box.right.toInt()) {
                        worst = min(worst, contrast(ink, pixels[x, y]))
                        sampled++
                    }
                }
                assertTrue("$name box $box sampled no pixels at $case", sampled > 0)
            }
            return worst
        }
        return mapOf(
            "wordmark" to worstOver("wordmark", wordmark),
            "title" to worstOver("title", title),
            "date" to worstOver("date", date),
            "handwriting and heart" to worstOver("handwriting and heart", handwriting),
        )
    }

    /** The title and date laid out whole, each line ending between words. */
    private fun layoutProblems(case: Case): List<String> {
        val context = localized(case.locale)
        val texts = listOf(
            context.getString(R.string.home_title),
            case.date.format(DateTimeFormatter.ofPattern(context.getString(R.string.home_date_pattern), case.locale)),
        )
        val density = view.resources.displayMetrics.density
        return texts.flatMapIndexed { index, text ->
            val node = compose.onNodeWithText(text, useUnmergedTree = true)
            val result = layout(node)
            buildList {
                // The approved 180dp measure holds at the default size, and always for the date;
                // only a title word too wide for it at large text may widen the title.
                val width = node.fetchSemanticsNode().size.width / density
                if ((case.fontScale == 1f || index == 1) && width > 180f + 0.5f) add("'$text' is ${width}dp wide, past the approved 180dp, at $case")
                // Height only: a line's width is checked by its box having to lie on the hero.
                if (result.didOverflowHeight) add("'$text' is not laid out whole at $case")
                for (line in 0 until result.lineCount - 1) {
                    val end = result.getLineEnd(line)
                    if (!text[end - 1].isWhitespace()) add("'$text' breaks mid-word after '${text.substring(0, end)}' at $case")
                }
            }
        }
    }

    /** The glyph extent of each laid-out line of the text, in root pixels. */
    private fun lineBoxes(text: String): List<Rect> {
        val node = compose.onNodeWithText(text, useUnmergedTree = true)
        val origin = node.fetchSemanticsNode().positionInRoot
        val result = layout(node)
        return (0 until result.lineCount).map { line ->
            Rect(
                origin.x + result.getLineLeft(line),
                origin.y + result.getLineTop(line),
                origin.x + result.getLineRight(line),
                origin.y + result.getLineBottom(line),
            )
        }
    }

    private fun layout(node: androidx.compose.ui.test.SemanticsNodeInteraction): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        node.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(results)
        return results.single()
    }

    private fun localized(locale: Locale): Context {
        val app = ApplicationProvider.getApplicationContext<Context>()
        return app.createConfigurationContext(Configuration(app.resources.configuration).apply { setLocale(locale) })
    }

    private fun contrast(a: Color, b: Color): Double {
        val lighter = max(a.luminance(), b.luminance())
        val darker = min(a.luminance(), b.luminance())
        return (lighter + 0.05) / (darker + 0.05)
    }
}
