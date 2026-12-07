package app.giftiary.presentation.navigation

import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import app.giftiary.presentation.components.LeaveWhenGone
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import kotlin.reflect.KClass

/**
 * A tap on a section in the bar or rail lands in that section: its own pages come back as they
 * were left, but never a page of another section that happened to lie on top of them.
 */
// SDK 34: Espresso, which the Compose test rule drives input through, does not run on later SDKs here.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SectionNavigationTest {

    @get:Rule
    val compose = createComposeRule()

    private lateinit var navController: NavHostController
    private val routes = listOf(
        HomeRoute::class,
        OwnOccasionsRoute::class,
        PeopleRoute::class,
        AddPersonRoute::class,
        PersonDetailRoute::class,
        GiftHistoryRoute::class,
        GiftDetailRoute::class,
        WishlistsRoute::class,
        SettingsRoute::class,
    )

    private val deletedPeople = mutableStateListOf<String>()

    // A new key starts a new app: a fresh controller with nothing saved.
    private var launch by mutableIntStateOf(0)

    private fun showNavHost() {
        compose.setContent {
            key(launch) {
                navController = rememberNavController()
                NavHost(navController = navController, startDestination = HomeRoute) {
                    composable<HomeRoute> { Text("Home") }
                    composable<OwnOccasionsRoute> { Text("Your occasions") }
                    composable<PeopleRoute> { Text("People") }
                    composable<AddPersonRoute> { Text("Add person") }
                    composable<PersonDetailRoute> { entry ->
                        // As the real page does: it leaves once its person is gone.
                        val personId = entry.toRoute<PersonDetailRoute>().personId
                        LeaveWhenGone(gone = personId in deletedPeople, leave = navController.popBackStackUnlessPaused())
                        Text("Person")
                    }
                    composable<GiftHistoryRoute> { Text("Gifts") }
                    composable<GiftDetailRoute> { Text("Gift") }
                    composable<WishlistsRoute> { Text("Lists") }
                    composable<SettingsRoute> { Text("Settings") }
                }
            }
        }
    }

    private fun stack(): List<KClass<*>> = compose.runOnIdle {
        @Suppress("UNCHECKED_CAST")
        navController.currentBackStack.value
            .mapNotNull { entry -> routes.firstOrNull { entry.destination.hasRoute(it as KClass<Any>) } }
    }

    private fun tap(section: AppSection) = compose.runOnIdle { navController.navigateToSection(section) }

    private fun open(route: Any) = compose.runOnIdle { navController.navigate(route) }

    private fun addPersonFromQuickAdd(): String {
        val personId = UUID.randomUUID()
        compose.runOnIdle { navController.openQuickAdd(QuickAddAction.PERSON) }
        compose.runOnIdle { navController.openCreatedPerson(personId) }
        return personId.toString()
    }

    private fun delete(personId: String) {
        compose.runOnIdle { deletedPeople += personId }
        compose.waitForIdle()
    }

    @Test
    fun `Home after a person added from Quick Add on Home shows Home itself`() {
        showNavHost()
        addPersonFromQuickAdd()
        assertEquals(listOf(HomeRoute::class, PersonDetailRoute::class), stack())

        tap(AppSection.HOME)

        assertEquals(listOf(HomeRoute::class), stack())
    }

    @Test
    fun `a person page left over Home never comes back with Home, however the sections are crossed`() {
        showNavHost()
        val personId = addPersonFromQuickAdd()

        // Deleted from People: their page, saved with Home's stack, must not return.
        tap(AppSection.GIFTS)
        tap(AppSection.PEOPLE)
        delete(personId)
        tap(AppSection.HOME)
        assertEquals(listOf(HomeRoute::class), stack())

        tap(AppSection.HOME)
        assertEquals(listOf(HomeRoute::class), stack())
        tap(AppSection.GIFTS)
        assertEquals(listOf(HomeRoute::class, GiftHistoryRoute::class), stack())
        tap(AppSection.HOME)
        assertEquals(listOf(HomeRoute::class), stack())
    }

    @Test
    fun `every section is reached from a person page opened over Home`() {
        showNavHost()
        AppSection.entries.forEach { section ->
            compose.runOnIdle { launch++ }
            addPersonFromQuickAdd()

            tap(section)

            assertEquals(section, compose.runOnIdle { navController.currentDestination?.section() })
            assertEquals(section.root::class, stack().last())
        }
    }

    @Test
    fun `each section keeps its own pages while another is open`() {
        showNavHost()
        tap(AppSection.PEOPLE)
        open(PersonDetailRoute(UUID.randomUUID().toString()))
        tap(AppSection.GIFTS)
        open(GiftDetailRoute(UUID.randomUUID().toString()))

        tap(AppSection.PEOPLE)
        assertEquals(listOf(HomeRoute::class, PeopleRoute::class, PersonDetailRoute::class), stack())
        tap(AppSection.GIFTS)
        assertEquals(listOf(HomeRoute::class, GiftHistoryRoute::class, GiftDetailRoute::class), stack())
        tap(AppSection.HOME)
        assertEquals(listOf(HomeRoute::class), stack())
        tap(AppSection.PEOPLE)
        assertEquals(listOf(HomeRoute::class, PeopleRoute::class, PersonDetailRoute::class), stack())
    }

    @Test
    fun `Home keeps a page of its own while another section is open`() {
        showNavHost()
        open(OwnOccasionsRoute)
        tap(AppSection.GIFTS)

        tap(AppSection.HOME)

        assertEquals(listOf(HomeRoute::class, OwnOccasionsRoute::class), stack())
    }

    @Test
    fun `a section comes back without the other section's page that was opened from it`() {
        showNavHost()
        tap(AppSection.GIFTS)
        open(GiftDetailRoute(UUID.randomUUID().toString()))
        open(PersonDetailRoute(UUID.randomUUID().toString()))
        tap(AppSection.WISHLISTS)

        tap(AppSection.GIFTS)

        assertEquals(listOf(HomeRoute::class, GiftHistoryRoute::class, GiftDetailRoute::class), stack())
    }

    @Test
    fun `a person deleted elsewhere is not shown again when their section comes back`() {
        showNavHost()
        tap(AppSection.PEOPLE)
        val personId = UUID.randomUUID().toString()
        open(PersonDetailRoute(personId))
        tap(AppSection.GIFTS)

        delete(personId)
        tap(AppSection.PEOPLE)
        compose.waitForIdle()

        assertEquals(listOf(HomeRoute::class, PeopleRoute::class), stack())
    }

    @Test
    fun `a person deleted while their page is shown leaves it, and the bar still works`() {
        showNavHost()
        val personId = addPersonFromQuickAdd()

        delete(personId)

        assertEquals(listOf(HomeRoute::class), stack())
        tap(AppSection.PEOPLE)
        assertEquals(listOf(HomeRoute::class, PeopleRoute::class), stack())
        tap(AppSection.HOME)
        assertEquals(listOf(HomeRoute::class), stack())
    }
}
