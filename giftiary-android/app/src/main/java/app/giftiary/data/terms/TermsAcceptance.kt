package app.giftiary.data.terms

import android.content.Context
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Which accounts accepted the current version of the published Terms of Service on this device.
 * Recorded locally only, per account: someone else signing in here is asked themselves, and a new
 * [CURRENT_VERSION] asks everyone again.
 */
@Singleton
class TermsAcceptance @Inject constructor(@ApplicationContext context: Context) {

    private val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    private val _acceptedBy = MutableStateFlow(
        preferences.all.mapNotNullTo(mutableSetOf()) { (key, value) ->
            val userId = key.removePrefix(KEY_PREFIX).takeIf { key.startsWith(KEY_PREFIX) }
            if (userId != null && value is Int && value >= CURRENT_VERSION) runCatching { UUID.fromString(userId) }.getOrNull() else null
        }.toSet(),
    )
    val acceptedBy: StateFlow<Set<UUID>> = _acceptedBy.asStateFlow()

    fun accept(userId: UUID) {
        preferences.edit { putInt(KEY_PREFIX + userId, CURRENT_VERSION) }
        _acceptedBy.update { it + userId }
    }

    companion object {
        /** The Terms effective 19 December 2026. Raise it when the published Terms change materially. */
        const val CURRENT_VERSION = 1
        private const val PREFERENCES_NAME = "giftiary_terms"
        private const val KEY_PREFIX = "accepted_version_"
    }
}
