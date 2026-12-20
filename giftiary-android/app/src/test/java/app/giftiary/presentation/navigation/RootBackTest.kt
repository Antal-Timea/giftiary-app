package app.giftiary.presentation.navigation

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import app.giftiary.presentation.components.ProvideWidthClass
import app.giftiary.presentation.theme.GiftiaryTheme
import java.util.UUID
import kotlin.reflect.KClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * System Back through the signed-in frame: it walks back to Home, and on Home nothing in the app
 * takes it, so Android's own root behaviour applies (no exit question, no double-back).
 */
// SDK 34: Espresso, which the Compose test rule drives input through, does not run on later SDKs here.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h800dp")
class RootBackTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private lateinit var navController: NavHostController
    private val routes = listOf(
        HomeRoute::class,
        PeopleRoute::class,
        PersonDetailRoute::class,
        GiftHistoryRoute::class,
        WishlistsRoute::class,
        SettingsRoute::class,
    )

    private fun showApp() = compose.setContent {
        GiftiaryTheme {
            ProvideWidthClass {
                navController = rememberNavController()
                val entry by navController.currentBackStackEntryAsState()
                // The real frame, bar and rail included, so a back handler added there is seen too.
                AdaptiveNavigationFrame(
                    selected = entry?.destination?.section(),
                    onSelect = { navController.navigateToSection(it) },
                    showBar = entry?.destination?.showsNavigationBar() == true,
                ) {
                    NavHost(navController = navController, startDestination = HomeRoute) {
                        composable<HomeRoute> { Text("Home") }
                        composable<PeopleRoute> { Text("People") }
                        composable<PersonDetailRoute> { Text("Person") }
                        composable<GiftHistoryRoute> { Text("Gifts") }
                        composable<WishlistsRoute> { Text("Lists") }
                        composable<SettingsRoute> { Text("Settings") }
                    }
                }
            }
        }
    }

    private fun stack(): List<KClass<*>> = compose.runOnIdle {
        @Suppress("UNCHECKED_CAST")
        navController.currentBackStack.value
            .mapNotNull { entry -> routes.firstOrNull { entry.destination.hasRoute(it as KClass<Any>) } }
    }

    private fun systemBack() = compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }

    /** Whether anything in the app would take system Back; if not, Android handles it at the root. */
    private val backIsTaken: Boolean
        get() = compose.runOnIdle { compose.activity.onBackPressedDispatcher.hasEnabledCallbacks() }

    private fun tap(section: AppSection) = compose.runOnIdle { navController.navigateToSection(section) }

    @Test
    fun `on Home, nothing in the app takes Back, so Android's own root behaviour applies`() {
        showApp()

        assertEquals(listOf(HomeRoute::class), stack())
        assertFalse(backIsTaken)
    }

    @Test
    fun `Back from each section's root returns Home, and then is Android's again`() {
        showApp()
        for (section in listOf(AppSection.PEOPLE, AppSection.GIFTS, AppSection.WISHLISTS, AppSection.SETTINGS)) {
            tap(section)
            assertTrue(section.name, backIsTaken)

            systemBack()

            assertEquals(section.name, listOf(HomeRoute::class), stack())
            assertFalse(section.name, backIsTaken)
        }
    }

    @Test
    fun `Back from a page walks back through its section, then Home`() {
        showApp()
        tap(AppSection.PEOPLE)
        compose.runOnIdle { navController.navigate(PersonDetailRoute(UUID.randomUUID().toString())) }
        assertEquals(listOf(HomeRoute::class, PeopleRoute::class, PersonDetailRoute::class), stack())

        systemBack()
        assertEquals(listOf(HomeRoute::class, PeopleRoute::class), stack())
        systemBack()
        assertEquals(listOf(HomeRoute::class), stack())
        assertFalse(backIsTaken)
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun `beside the rail too, Back from a section returns Home and Home leaves Back to Android`() {
        showApp()
        tap(AppSection.SETTINGS)

        systemBack()

        assertEquals(listOf(HomeRoute::class), stack())
        assertFalse(backIsTaken)
    }
}
