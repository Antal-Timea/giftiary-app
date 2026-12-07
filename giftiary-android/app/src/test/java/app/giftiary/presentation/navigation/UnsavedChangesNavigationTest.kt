package app.giftiary.presentation.navigation

import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.dialog
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import app.giftiary.domain.model.Money
import app.giftiary.domain.usecase.SaveGiftUseCase
import app.giftiary.domain.usecase.SavePersonUseCase
import app.giftiary.presentation.components.LocalUnsavedChangesGate
import app.giftiary.presentation.components.ProvideWidthClass
import app.giftiary.presentation.components.UnsavedChangesGate
import app.giftiary.presentation.giftideas.MarkGiftIdeaGivenScreen
import app.giftiary.presentation.giftideas.MarkGiftIdeaGivenViewModel
import app.giftiary.presentation.gifts.GiftEditorScreen
import app.giftiary.presentation.gifts.GiftEditorTarget
import app.giftiary.presentation.gifts.GiftEditorViewModel
import app.giftiary.presentation.people.EditorStatus
import app.giftiary.presentation.people.PersonEditorScreen
import app.giftiary.presentation.people.PersonEditorViewModel
import app.giftiary.presentation.theme.GiftiaryTheme
import app.giftiary.testing.FakeGiftIdeaRepository
import app.giftiary.testing.FakeGiftPhotoRepository
import app.giftiary.testing.FakeGiftRepository
import app.giftiary.testing.FakeOccasionRepository
import app.giftiary.testing.FakePersonRepository
import app.giftiary.testing.MainDispatcherRule
import app.giftiary.testing.MutableClock
import app.giftiary.testing.ideaDetails
import app.giftiary.testing.ideaEntry
import app.giftiary.testing.person
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.time.Instant
import java.util.UUID
import kotlin.reflect.KClass

/**
 * Leaving editors with unsaved changes in the navigation as the app builds it: the rail beside the
 * NavHost on a wide window, sections that keep and restore their stacks, Quick Add over Home, and
 * Mark as given in its own dialog window. The editors are the real screens and view models.
 */
// SDK 34: Espresso, which the Compose test rule drives input through, does not run on later SDKs here.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1280dp-h900dp")
class UnsavedChangesNavigationTest {

    @get:Rule(order = 0)
    val mainDispatcherRule = MainDispatcherRule()

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val question = "Discard changes?"
    private val anna = person("Anna")
    private val people = FakePersonRepository().apply { givenPeople(anna) }
    private val gifts = FakeGiftRepository().apply { this.people[anna.id] = anna }
    private val ideas = FakeGiftIdeaRepository().apply { this.people[anna.id] = anna }
    private val photos = FakeGiftPhotoRepository()
    private val clock = MutableClock(Instant.parse("2026-05-01T12:00:00Z"))

    private lateinit var navController: NavHostController
    private val giftEditors = mutableListOf<GiftEditorViewModel>()
    private val personEditors = mutableListOf<PersonEditorViewModel>()
    private val markGiven = mutableListOf<MarkGiftIdeaGivenViewModel>()

    private val routes = listOf(
        HomeRoute::class, PeopleRoute::class, AddPersonRoute::class, EditPersonRoute::class,
        GiftHistoryRoute::class, AddGiftRoute::class, GiftIdeaDetailRoute::class, MarkGiftIdeaGivenRoute::class,
        WishlistsRoute::class, SettingsRoute::class,
    )

    /** As [GiftiaryNavHost] wires it: the rail asks the editor in front before it changes section. */
    private fun showApp() {
        compose.setContent {
            GiftiaryTheme {
                ProvideWidthClass {
                    navController = rememberNavController()
                    val entry by navController.currentBackStackEntryAsState()
                    val gate = remember { UnsavedChangesGate() }
                    CompositionLocalProvider(LocalUnsavedChangesGate provides gate) {
                        AdaptiveNavigationFrame(
                            selected = entry?.destination?.section(),
                            onSelect = { section -> gate.leave { navController.navigateToSection(section) } },
                            showBar = false,
                            onAdd = {},
                        ) {
                            NavHost(navController, startDestination = HomeRoute) {
                                composable<HomeRoute> { Text("Home page") }
                                composable<PeopleRoute> { Text("People page") }
                                composable<GiftHistoryRoute> { Text("Gifts page") }
                                composable<WishlistsRoute> { Text("Lists page") }
                                composable<SettingsRoute> { Text("Settings page") }
                                composable<GiftIdeaDetailRoute> { Text("Idea page") }
                                composable<AddGiftRoute> {
                                    GiftEditorScreen(
                                        viewModel = viewModel {
                                            GiftEditorViewModel(
                                                GiftEditorTarget.New(), people, FakeOccasionRepository(), gifts,
                                                SaveGiftUseCase(gifts), photos, clock,
                                            ).also { giftEditors += it }
                                        },
                                        onClose = navController.popBackStackUnlessPaused(),
                                        onOpenPeople = { navController.navigate(PeopleRoute) },
                                        onAddPerson = { navController.navigate(AddPersonRoute(openWhenSaved = false)) },
                                    )
                                }
                                composable<AddPersonRoute> { PersonEditorDestination(null) }
                                composable<EditPersonRoute> { e -> PersonEditorDestination(UUID.fromString(e.toRoute<EditPersonRoute>().personId)) }
                                dialog<MarkGiftIdeaGivenRoute>(
                                    dialogProperties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
                                ) { e ->
                                    MarkGiftIdeaGivenScreen(
                                        viewModel = viewModel {
                                            val id = UUID.fromString(e.toRoute<MarkGiftIdeaGivenRoute>().giftIdeaId)
                                            MarkGiftIdeaGivenViewModel(id, ideas, clock).also { markGiven += it }
                                        },
                                        onBack = navController.popBackStackUnlessPaused(),
                                        onGiven = {},
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun PersonEditorDestination(personId: UUID?) {
        PersonEditorScreen(
            viewModel = viewModel(key = "person-$personId") {
                PersonEditorViewModel(personId, people, SavePersonUseCase(people), photos).also { personEditors += it }
            },
            onClose = navController.popBackStackUnlessPaused(),
            onCreated = null,
        )
    }

    private fun stack(): List<KClass<*>> = compose.runOnIdle {
        @Suppress("UNCHECKED_CAST")
        navController.currentBackStack.value
            .mapNotNull { entry -> routes.firstOrNull { entry.destination.hasRoute(it as KClass<Any>) } }
    }

    private fun open(route: Any) {
        compose.runOnIdle { navController.navigate(route) }
        compose.waitForIdle()
    }

    private fun rail(label: String) {
        compose.onNode(hasText(label) and hasAnyAncestor(hasTestTag(NAVIGATION_RAIL_TAG))).performClick()
        compose.waitForIdle()
    }

    private fun answer(label: String) {
        compose.onNodeWithText(label).performClick()
        compose.waitForIdle()
    }

    private fun questions() = compose.onAllNodesWithText(question).fetchSemanticsNodes().size

    private fun systemBack() {
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    private fun typeGiftName(name: String) {
        compose.runOnIdle { giftEditors.last().onNameChange(name) }
        compose.waitForIdle()
    }

    // ---- Quick Add and the rail ----

    @Test
    fun `a gift from Quick Add over Home asks on a section tap, keeps the edit when kept, and is gone once discarded`() {
        showApp()
        compose.runOnIdle { navController.openQuickAdd(QuickAddAction.GIFT_GIVEN) }
        compose.waitForIdle()
        assertEquals(listOf(HomeRoute::class, AddGiftRoute::class), stack())
        typeGiftName("Book")

        rail("People")
        assertEquals(1, questions())
        assertEquals("nothing navigated while asking", listOf(HomeRoute::class, AddGiftRoute::class), stack())

        answer("Keep editing")
        assertEquals(listOf(HomeRoute::class, AddGiftRoute::class), stack())
        compose.onNodeWithText("Book").assertExists()
        assertEquals("the same editor, not a new one", 1, giftEditors.size)

        rail("People")
        answer("Discard")
        assertEquals(listOf(HomeRoute::class, PeopleRoute::class), stack())
        compose.onNodeWithText("People page").assertExists()

        rail("Home")
        assertEquals(listOf(HomeRoute::class), stack())
        compose.onNodeWithText("Home page").assertExists()
        assertEquals(0, questions())
        assertTrue("nothing was saved", gifts.lastSaved == null)
    }

    @Test
    fun `a discarded editor does not come back with its section's saved pages`() {
        showApp()
        rail("Gifts")
        open(AddGiftRoute())

        // Untouched, the editor is one of the section's pages and comes back with it.
        rail("People")
        assertEquals(0, questions())
        rail("Gifts")
        assertEquals(listOf(HomeRoute::class, GiftHistoryRoute::class, AddGiftRoute::class), stack())

        typeGiftName("Book")
        rail("People")
        answer("Discard")
        assertEquals(listOf(HomeRoute::class, PeopleRoute::class), stack())

        rail("Gifts")
        assertEquals(listOf(HomeRoute::class, GiftHistoryRoute::class), stack())
        compose.onNodeWithText("Gifts page").assertExists()
        compose.onNodeWithText("Book").assertDoesNotExist()
    }

    @Test
    fun `back to the section after discarding shows the section, and its editor opens fresh`() {
        showApp()
        rail("Gifts")
        open(AddGiftRoute())
        typeGiftName("Book")
        rail("Lists")
        answer("Discard")

        rail("Gifts")
        open(AddGiftRoute())

        assertEquals("", compose.runOnIdle { giftEditors.last().uiState.value.name })
        assertEquals(0, questions())
    }

    // ---- which editor answers ----

    @Test
    fun `only the editor in front answers for the rail`() {
        showApp()
        rail("Gifts")
        open(AddGiftRoute())
        typeGiftName("Book")

        // The gift editor opens Add person over itself: that untouched editor is in front.
        open(AddPersonRoute(openWhenSaved = false))
        rail("Lists")
        assertEquals("the changed editor beneath does not ask", 0, questions())
        assertEquals(WishlistsRoute::class, stack().last())

        // Add person is a People page, so Gifts comes back without it, at the gift editor and its edit.
        rail("Gifts")
        assertEquals(listOf(HomeRoute::class, GiftHistoryRoute::class, AddGiftRoute::class), stack())
        compose.onNodeWithText("Book").assertExists()
        assertEquals("the same gift editor", 1, giftEditors.size)

        // Both changed: only the one in front asks, once.
        open(AddPersonRoute(openWhenSaved = false))
        compose.runOnIdle { personEditors.last().onNameChange("Béla") }
        rail("People")
        assertEquals("one question, from the editor in front", 1, questions())
        answer("Discard")
        assertEquals(listOf(HomeRoute::class, PeopleRoute::class), stack())
    }

    @Test
    fun `an editor asks again once it is back in front`() {
        showApp()
        rail("Gifts")
        open(AddGiftRoute())
        typeGiftName("Book")

        open(PeopleRoute)
        systemBack()
        assertEquals(AddGiftRoute::class, stack().last())

        rail("Lists")
        assertEquals(1, questions())
        answer("Keep editing")
        assertEquals(AddGiftRoute::class, stack().last())
        compose.onNodeWithText("Book").assertExists()
    }

    // ---- saving and entries that go away ----

    @Test
    fun `a saved gift closes without asking`() {
        showApp()
        rail("Gifts")
        open(AddGiftRoute())
        compose.runOnIdle {
            giftEditors.last().onPersonChange(anna)
            giftEditors.last().onNameChange("Book")
            giftEditors.last().save()
        }
        compose.waitForIdle()

        assertEquals(0, questions())
        assertEquals(listOf(HomeRoute::class, GiftHistoryRoute::class), stack())
        assertEquals("Book", gifts.lastSaved?.name)
    }

    @Test
    fun `a person deleted while being edited leaves without asking once the editor knows`() {
        showApp()
        rail("People")
        open(EditPersonRoute(anna.id.toString()))
        compose.runOnIdle { personEditors.last().onNameChange("Anna K.") }

        compose.runOnIdle { people.givenPeople() }
        compose.runOnIdle { personEditors.last().save() }
        compose.waitForIdle()
        assertEquals(EditorStatus.NOT_FOUND, personEditors.last().uiState.value.status)

        rail("Lists")
        assertEquals(0, questions())
        assertEquals(listOf(HomeRoute::class, WishlistsRoute::class), stack())
    }

    // ---- Mark as given, in its own window ----

    private fun openMarkAsGiven(): ComponentDialog {
        val scarf = ideaEntry(ideaDetails(anna, estimatedPrice = Money(10000, "HUF")), anna)
        ideas.givenIdeas(scarf)
        rail("Gifts")
        open(GiftIdeaDetailRoute(scarf.idea.id.toString()))
        open(MarkGiftIdeaGivenRoute(scarf.idea.id.toString()))
        return ShadowDialog.getLatestDialog() as ComponentDialog
    }

    private fun changePrice() {
        compose.runOnIdle { markGiven.last().onPriceChange("9900") }
        compose.waitForIdle()
    }

    @Test
    fun `mark as given closes at once while untouched, by Cancel, system Back or a tap outside`() {
        showApp()
        openMarkAsGiven()
        answer("Cancel")
        assertEquals(GiftIdeaDetailRoute::class, stack().last())

        val sheet = openMarkAsGiven()
        compose.runOnIdle { sheet.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertEquals(GiftIdeaDetailRoute::class, stack().last())

        openMarkAsGiven()
        tapOutsideSheet()
        assertEquals(GiftIdeaDetailRoute::class, stack().last())
        assertEquals(0, questions())
    }

    @Test
    fun `a changed mark as given asks on Cancel, system Back and a tap outside, and keeps the price when kept`() {
        showApp()
        val sheet = openMarkAsGiven()
        changePrice()

        answer("Cancel")
        assertEquals(1, questions())
        answer("Keep editing")

        compose.runOnIdle { sheet.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertEquals(1, questions())
        answer("Keep editing")

        tapOutsideSheet()
        assertEquals(1, questions())
        answer("Keep editing")

        assertEquals(MarkGiftIdeaGivenRoute::class, stack().last())
        assertEquals("9900", markGiven.last().uiState.value.price)
        compose.onNodeWithText("9900").assertExists()

        answer("Cancel")
        answer("Discard")
        assertEquals(GiftIdeaDetailRoute::class, stack().last())
        assertEquals("the idea is not given", 0, ideas.markAsGivenCalls)
    }

    private fun tapOutsideSheet() {
        compose.onNode(isRoot() and hasAnyDescendant(hasText("Mark as given")))
            .performTouchInput { click(Offset(centerX, 20f)) }
        compose.waitForIdle()
    }
}
