package app.giftiary.presentation.gifts

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.test.core.app.ApplicationProvider
import app.giftiary.R
import app.giftiary.domain.model.Person
import app.giftiary.presentation.theme.GiftiaryTheme
import app.giftiary.testing.assertNear
import app.giftiary.testing.assertNoClippedText
import app.giftiary.testing.assertNotEllipsized
import app.giftiary.testing.person
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The gift editor's person chooser at large text (A11Y-008): people whose names start alike stay
 * told apart. Robolectric's default screen is 320 dp wide, the narrowest phone width.
 */
// SDK 34: Espresso, which the Compose test rule drives input through, does not run on later SDKs here.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
// Real text measurement, so a squeezed or cut-off name shows.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GiftPersonChooserTest {

    @get:Rule
    val compose = createComposeRule()

    private val chosen = mutableListOf<String>()
    private var added = 0
    private var selectedId by mutableStateOf<UUID?>(null)

    private fun show(people: List<Person>, selected: Person? = null) {
        selectedId = selected?.id
        compose.setContent {
            GiftiaryTheme {
                GiftPersonChooser(
                    people = people,
                    selectedId = selectedId,
                    query = "",
                    onQueryChange = {},
                    onSelect = { chosen += it.name; selectedId = it.id },
                    onAddPerson = { added++ },
                    enabled = true,
                    errorMessage = null,
                )
            }
        }
    }

    private val numbered = (24..29).map { person("Person $it") }

    private fun scrollTo(name: String) = compose.onNode(hasScrollAction()).performScrollToNode(hasText(name))

    @Test
    fun `at the default text size each choice keeps the approved 60dp column`() {
        show(numbered)

        assertNear(60.dp, compose.onNodeWithText("Person 26").getBoundsInRoot().width, "choice width")
        compose.onNodeWithText("Person 26", useUnmergedTree = true).assertNotEllipsized()
    }

    @Test
    fun `with large text Person 26 and Person 27 are shown whole, each inside its own choice`() {
        RuntimeEnvironment.setFontScale(2f)
        assertWholeNames(numbered, "Person 26", "Person 27")
    }

    @Test
    @Config(qualifiers = "hu")
    fun `with large text in Hungarian Person 26 and Person 27 are shown whole, each inside its own choice`() {
        RuntimeEnvironment.setFontScale(2f)
        assertWholeNames(numbered, "Person 26", "Person 27")
    }

    @Test
    @Config(qualifiers = "hu")
    fun `with large text names that start alike still differ where they differ`() {
        RuntimeEnvironment.setFontScale(2f)
        val names = listOf("Szabó-Kovács Erzsébet", "Szabó-Kovács Eszter")
        assertWholeNames(names.map { person(it) }, *names.toTypedArray())
    }

    private fun assertWholeNames(people: List<Person>, vararg names: String) {
        show(people)
        val choices = names.map { name ->
            scrollTo(name)
            val choice = compose.onNodeWithText(name).getBoundsInRoot()
            val text = compose.onNodeWithText(name, useUnmergedTree = true)
            text.assertNotEllipsized()
            text.assertNoClippedText()
            val bounds = text.getBoundsInRoot()
            assertTrue("'$name' $bounds inside its choice $choice", bounds.left >= choice.left && bounds.right <= choice.right)
            assertTrue("'$name' choice is a 48dp target: $choice", choice.width >= 48.dp && choice.height >= 48.dp)
            choice
        }
        // Side by side, never overlapping, so each name belongs to one choice.
        choices.zipWithNext().forEach { (a, b) -> assertTrue("$a and $b do not overlap", a.right <= b.left || b.right <= a.left) }
    }

    @Test
    fun `with large text the row still scrolls to every choice, keeps the chosen one marked, and adds`() {
        RuntimeEnvironment.setFontScale(2f)
        show(numbered, selected = numbered[2])
        compose.onNodeWithText("Person 26").assertIsSelected()

        scrollTo("Person 29")
        compose.onNodeWithText("Person 29").performClick()
        assertEquals(listOf("Person 29"), chosen)
        // The chosen person leads the row.
        scrollTo("Person 29")
        compose.onNodeWithText("Person 29").assertIsSelected()
        scrollTo("Person 26")
        compose.onNodeWithText("Person 26").assertIsNotSelected()

        val context = ApplicationProvider.getApplicationContext<Context>()
        val newPerson = context.getString(R.string.gift_editor_new_person_description)
        compose.onNode(hasScrollAction()).performScrollToNode(hasContentDescription(newPerson))
        compose.onNodeWithContentDescription(newPerson).performClick()
        assertEquals(1, added)
    }
}
