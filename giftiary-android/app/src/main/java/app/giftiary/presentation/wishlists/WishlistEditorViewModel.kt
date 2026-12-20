package app.giftiary.presentation.wishlists

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.giftiary.domain.model.Person
import app.giftiary.domain.repository.PersonNotFoundException
import app.giftiary.domain.repository.PersonRepository
import app.giftiary.domain.repository.WishlistNotFoundException
import app.giftiary.domain.repository.WishlistRepository
import app.giftiary.domain.usecase.SaveWishlistResult
import app.giftiary.domain.usecase.SaveWishlistUseCase
import app.giftiary.presentation.navigation.toUuidOrNull
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Backs creating a wishlist, for the user or one of their people, and renaming one. Who a
 * wishlist is for is chosen only when it is created; renaming shows it but cannot change it.
 */
@HiltViewModel(assistedFactory = WishlistEditorViewModel.Factory::class)
class WishlistEditorViewModel @AssistedInject constructor(
    @Assisted private val target: WishlistEditorTarget,
    private val wishlistRepository: WishlistRepository,
    private val personRepository: PersonRepository,
    private val saveWishlist: SaveWishlistUseCase,
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        when (target) {
            is WishlistEditorTarget.New ->
                WishlistEditorUiState(isNew = true, status = WishlistEditorStatus.EDITING, personId = target.personId)
                    .let { it.copy(pristine = it.form) }
            is WishlistEditorTarget.Existing ->
                WishlistEditorUiState(isNew = false, status = WishlistEditorStatus.LOADING)
        },
    )
    val uiState: StateFlow<WishlistEditorUiState> = _uiState.asStateFlow()

    init {
        when (target) {
            is WishlistEditorTarget.New -> observePeople()
            is WishlistEditorTarget.Existing -> load(target.wishlistId)
        }
    }

    fun onNameChange(name: String) {
        _uiState.update { it.copy(name = name, showNameRequired = false) }
    }

    /** Only while creating; null means the user's own wishlist. */
    fun onPersonChange(person: Person?) {
        if (target !is WishlistEditorTarget.New) return
        _uiState.update { it.copy(personId = person?.id, writeError = null) }
    }

    fun onWriteErrorShown() {
        _uiState.update { it.copy(writeError = null) }
    }

    /** Only while editing; the confirmation says how many wishes go with the list. */
    fun onDeleteRequested() {
        val wishlistId = (target as? WishlistEditorTarget.Existing)?.wishlistId ?: return
        val state = _uiState.value
        if (state.status != WishlistEditorStatus.EDITING || state.isBusy) return
        viewModelScope.launch {
            val wishCount = try {
                wishlistRepository.observeWishes(wishlistId).first().size
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Asking still works; the message just cannot count the wishes.
                0
            }
            _uiState.update { it.copy(confirmingDelete = true, deleteWishCount = wishCount) }
        }
    }

    fun onDeleteDismissed() {
        _uiState.update { it.copy(confirmingDelete = false) }
    }

    fun onDeleteConfirmed() {
        val wishlistId = (target as? WishlistEditorTarget.Existing)?.wishlistId ?: return
        if (_uiState.value.status != WishlistEditorStatus.EDITING || _uiState.value.isBusy) return

        _uiState.update { it.copy(confirmingDelete = false, isDeleting = true, writeError = null) }
        viewModelScope.launch {
            try {
                wishlistRepository.deleteWishlist(wishlistId)
                _uiState.update { it.copy(status = WishlistEditorStatus.DELETED) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _uiState.update { it.copy(isDeleting = false, writeError = WishlistWriteError.DELETE_FAILED) }
            }
        }
    }

    fun onFirstErrorRevealed() {
        _uiState.update { it.copy(revealFirstError = false) }
    }

    fun save() {
        val state = _uiState.value
        if (state.status != WishlistEditorStatus.EDITING || state.isBusy) return
        // Until the people are known, a preselected person may be shown as the user's own list.
        if (target is WishlistEditorTarget.New && !state.peopleLoaded) return

        _uiState.update { it.copy(isSaving = true, writeError = null) }
        viewModelScope.launch {
            try {
                val result = when (target) {
                    is WishlistEditorTarget.New -> saveWishlist.add(state.personId, state.name)
                    is WishlistEditorTarget.Existing -> saveWishlist.rename(target.wishlistId, state.name)
                }
                _uiState.update {
                    when (result) {
                        is SaveWishlistResult.Saved ->
                            it.copy(status = WishlistEditorStatus.SAVED, savedWishlistId = result.wishlistId)
                        SaveWishlistResult.BlankName -> it.copy(isSaving = false, showNameRequired = true, revealFirstError = true)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: PersonNotFoundException) {
                _uiState.update { it.copy(isSaving = false, writeError = WishlistWriteError.PERSON_UNAVAILABLE) }
            } catch (_: WishlistNotFoundException) {
                _uiState.update { it.copy(isSaving = false, status = WishlistEditorStatus.NOT_FOUND) }
            } catch (_: Exception) {
                _uiState.update { it.copy(isSaving = false, writeError = WishlistWriteError.FAILED) }
            }
        }
    }

    // A person handed in to start with, or chosen and deleted meanwhile, is dropped rather than
    // kept: a wishlist is only ever created for one of the account's active people.
    private fun observePeople() {
        viewModelScope.launch {
            personRepository.observePeople()
                .catch { _uiState.update { it.withPerson(null).copy(peopleLoaded = true) } }
                .collect { people ->
                    _uiState.update { state ->
                        state.withPerson(state.personId?.takeIf { id -> people.any { it.id == id } })
                            .copy(activePeople = people, peopleLoaded = true)
                    }
                }
        }
    }

    private fun load(id: UUID) {
        viewModelScope.launch {
            try {
                val wishlist = wishlistRepository.getWishlist(id)
                if (wishlist == null) {
                    _uiState.update { it.copy(status = WishlistEditorStatus.NOT_FOUND) }
                    return@launch
                }
                val owner = when (val personId = wishlist.personId) {
                    null -> WishlistOwner.Me
                    else -> personRepository.getPerson(personId)?.let { WishlistOwner.Person(it.name) } ?: WishlistOwner.PersonRemoved
                }
                _uiState.update {
                    it.copy(status = WishlistEditorStatus.EDITING, name = wishlist.name, savedName = wishlist.name, owner = owner)
                        .let { loaded -> loaded.copy(pristine = loaded.form) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _uiState.update { it.copy(status = WishlistEditorStatus.LOAD_FAILED) }
            }
        }
    }

    @AssistedFactory
    interface Factory {
        fun create(target: WishlistEditorTarget): WishlistEditorViewModel
    }
}

sealed interface WishlistEditorTarget {
    /** [personId] preselects who the new wishlist is for; it is used only if it is an active person. */
    data class New(val personId: UUID? = null) : WishlistEditorTarget
    data class Existing(val wishlistId: UUID) : WishlistEditorTarget

    companion object {
        /** From a route argument: a malformed person id is ignored, leaving the user's own wishlist. */
        fun newFor(personId: String?): New = New(personId?.toUuidOrNull())
    }
}

data class WishlistEditorUiState(
    val isNew: Boolean,
    val status: WishlistEditorStatus,
    val name: String = "",
    /** While creating: who the wishlist is for, null for the user's own. */
    val personId: UUID? = null,
    val activePeople: List<Person> = emptyList(),
    val peopleLoaded: Boolean = false,
    /** While renaming: who the wishlist is for, which cannot change. */
    val owner: WishlistOwner? = null,
    val showNameRequired: Boolean = false,
    /** A save just failed validation: the screen moves focus to the first error once, then reports it. */
    val revealFirstError: Boolean = false,
    val isSaving: Boolean = false,
    val writeError: WishlistWriteError? = null,
    /** Set once saved; a new wishlist opens next. */
    val savedWishlistId: UUID? = null,
    /** The name as stored, which the delete confirmation names even while [name] is being edited. */
    val savedName: String = "",
    val confirmingDelete: Boolean = false,
    /** The wishes deleted with the list, for the confirmation. */
    val deleteWishCount: Int = 0,
    val isDeleting: Boolean = false,
    /** The form as the editor opened, against which unsaved changes are told. */
    val pristine: WishlistForm? = null,
) {
    /** A save or delete is in progress; further ones are ignored. */
    val isBusy: Boolean get() = isSaving || isDeleting

    val form: WishlistForm get() = WishlistForm(name.trim(), personId)

    /** Something entered differs from how the editor opened and is not saved yet. */
    val hasUnsavedChanges: Boolean
        get() = status == WishlistEditorStatus.EDITING && pristine != null && form != pristine

    /** [personId] dropped by the editor itself, not changed by the user. */
    internal fun withPerson(personId: UUID?): WishlistEditorUiState = copy(
        personId = personId,
        pristine = if (pristine?.personId == this.personId) pristine?.copy(personId = personId) else pristine,
    )

    /** Null stands for the user's own wishlist, offered first. */
    val personOptions: List<Person?> get() = listOf(null) + activePeople

    val selectedPerson: Person? get() = activePeople.find { it.id == personId }
}

enum class WishlistEditorStatus {
    LOADING,
    EDITING,
    NOT_FOUND,
    LOAD_FAILED,

    /** Stored locally; the screen should close, or open the new wishlist. */
    SAVED,

    /** The wishlist was deleted; the screen should close, along with the list's page. */
    DELETED,
}

enum class WishlistWriteError {
    FAILED,
    PERSON_UNAVAILABLE,
    DELETE_FAILED,
}

/** What the wishlist editor changes, as it would be saved. */
data class WishlistForm(val name: String, val personId: UUID?)
