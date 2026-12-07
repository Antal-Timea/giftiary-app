package app.giftiary.presentation.people

import androidx.compose.ui.test.junit4.createComposeRule
import app.giftiary.presentation.theme.GiftiaryTheme
import app.giftiary.testing.FakeGiftIdeaRepository
import app.giftiary.testing.FakeGiftPhotoRepository
import app.giftiary.testing.FakeGiftRepository
import app.giftiary.testing.FakeOccasionRepository
import app.giftiary.testing.FakePersonRepository
import app.giftiary.testing.FakeWishlistRepository
import app.giftiary.testing.person
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A person's page never stays on "This person no longer exists": it leaves, as after deleting there. */
// SDK 34: Espresso, which the Compose test rule drives input through, does not run on later SDKs here.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PersonDetailGoneTest {

    @get:Rule
    val compose = createComposeRule()

    private val people = FakePersonRepository()
    private val anna = person("Anna")
    private var leaves = 0

    private fun showAnna() {
        val viewModel = PersonDetailViewModel(
            anna.id,
            people,
            FakeOccasionRepository(),
            FakeGiftRepository(),
            FakeGiftIdeaRepository(),
            FakeWishlistRepository(),
            FakeGiftPhotoRepository(),
        )
        compose.setContent {
            GiftiaryTheme {
                PersonDetailScreen(
                    viewModel = viewModel,
                    onBack = {},
                    onEditPerson = {},
                    onAddOccasion = {},
                    onEditOccasion = {},
                    onPlanGift = {},
                    onAddGift = {},
                    onOpenGift = {},
                    onAddGiftIdea = {},
                    onOpenGiftIdea = {},
                    onAddWishlist = {},
                    onOpenWishlist = {},
                    onDeleted = { leaves++ },
                )
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun `a person deleted elsewhere leaves their page once`() {
        people.givenPeople(anna)
        showAnna()
        assertEquals(0, leaves)

        compose.runOnIdle { people.givenPeople() }
        compose.waitForIdle()

        assertEquals(1, leaves)
    }

    @Test
    fun `a page opened for a person who is already gone leaves at once`() {
        showAnna()

        assertEquals(1, leaves)
    }
}
