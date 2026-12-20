package app.giftiary.presentation.giftideas

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.giftiary.domain.model.DefaultCurrency
import app.giftiary.domain.model.GiftIdeaStatus
import app.giftiary.domain.model.Money
import app.giftiary.domain.model.Occasion
import app.giftiary.domain.model.Person
import app.giftiary.domain.model.PhotoEdit
import app.giftiary.domain.repository.GiftIdeaEntry
import app.giftiary.domain.repository.GiftIdeaNotFoundException
import app.giftiary.domain.repository.GiftIdeaRepository
import app.giftiary.domain.repository.GiftPhotoRepository
import app.giftiary.domain.repository.GiftPhotoUnavailableException
import app.giftiary.domain.repository.OccasionNotFoundException
import app.giftiary.domain.repository.OccasionRepository
import app.giftiary.domain.repository.PersonNotFoundException
import app.giftiary.domain.repository.PersonRepository
import app.giftiary.domain.usecase.GiftIdeaInput
import app.giftiary.domain.usecase.GiftIdeaInputError
import app.giftiary.domain.usecase.SaveGiftIdeaResult
import app.giftiary.domain.usecase.SaveGiftIdeaUseCase
import app.giftiary.presentation.gifts.GiftPhotoError
import app.giftiary.presentation.gifts.LoadedPhoto
import app.giftiary.presentation.gifts.PriceError
import app.giftiary.presentation.gifts.PriceFormat
import app.giftiary.presentation.gifts.fitsPerson
import app.giftiary.presentation.gifts.generalOccasions
import app.giftiary.presentation.gifts.occasionChoices
import app.giftiary.presentation.gifts.personChoices
import app.giftiary.presentation.gifts.toError
import app.giftiary.presentation.navigation.toUuidOrNull
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID

/**
 * Backs adding and editing a gift idea. Existing prices are pre-filled with the app's current
 * default locale. A picked or captured photo is stored on this device at once and becomes the
 * idea's only when it is saved.
 */
@HiltViewModel(assistedFactory = GiftIdeaEditorViewModel.Factory::class)
class GiftIdeaEditorViewModel @AssistedInject constructor(
    @Assisted private val target: GiftIdeaEditorTarget,
    personRepository: PersonRepository,
    private val occasionRepository: OccasionRepository,
    private val giftIdeaRepository: GiftIdeaRepository,
    private val saveGiftIdea: SaveGiftIdeaUseCase,
    private val photos: GiftPhotoRepository,
) : ViewModel() {

    /** The photo the idea had when the editor opened. */
    private var openedPhotoPath: String? = null

    private val _uiState = MutableStateFlow(
        when (target) {
            is GiftIdeaEditorTarget.New -> GiftIdeaEditorUiState(
                isNew = true,
                status = GiftIdeaEditorStatus.EDITING,
                recipientId = target.personId,
                occasionId = target.occasionId,
            ).let { it.copy(pristine = it.form) }
            is GiftIdeaEditorTarget.Existing ->
                GiftIdeaEditorUiState(isNew = false, status = GiftIdeaEditorStatus.LOADING)
        },
    )
    val uiState: StateFlow<GiftIdeaEditorUiState> = _uiState.asStateFlow()

    init {
        if (target is GiftIdeaEditorTarget.Existing) load(target.giftIdeaId)
        viewModelScope.launch {
            personRepository.observePeople()
                .catch { _uiState.update { it.copy(status = GiftIdeaEditorStatus.LOAD_FAILED) } }
                .collect { people -> _uiState.update { it.withActivePeople(people) } }
        }
        observeOccasionsOfRecipient()
        observeGeneralOccasions()
        if (target is GiftIdeaEditorTarget.New && target.occasionId != null) dropUnavailablePrefill(target)
    }

    fun onRecipientChange(person: Person) {
        _uiState.update {
            val keepsOccasion = it.selectedOccasion?.fitsPerson(person.id) == true
            it.copy(
                recipientId = person.id,
                occasionId = if (keepsOccasion) it.occasionId else null,
                errors = it.errors - GiftIdeaInputError.RECIPIENT_REQUIRED,
                writeError = null,
            )
        }
    }

    fun onOccasionChange(occasion: Occasion?) {
        _uiState.update { it.copy(occasionId = occasion?.id, writeError = null) }
    }

    fun onNameChange(name: String) {
        _uiState.update { it.copy(name = name, errors = it.errors - GiftIdeaInputError.NAME_REQUIRED) }
    }

    fun onIdeaStatusChange(status: GiftIdeaStatus) {
        _uiState.update { it.copy(ideaStatus = status) }
    }

    fun onEstimatedPriceChange(price: String) {
        _uiState.update { it.copy(estimatedPrice = price, estimatedPriceError = null) }
    }

    fun onActualPriceChange(price: String) {
        _uiState.update { it.copy(actualPrice = price, actualPriceError = null) }
    }

    fun onProductUrlChange(url: String) {
        _uiState.update { it.copy(productUrl = url, errors = it.errors - GiftIdeaInputError.PRODUCT_URL_INVALID) }
    }

    fun onNoteChange(note: String) {
        _uiState.update { it.copy(note = note) }
    }

    fun onWriteErrorShown() {
        _uiState.update { it.copy(writeError = null) }
    }

    /** [source]: the content URI the photo picker returned. */
    fun onPhotoPicked(source: String) {
        if (_uiState.value.photoBusy) return
        importPhoto { photos.importPhoto(source) }
    }

    /** Where the camera app is to write a new photo; null if there is nowhere, which is reported. */
    fun newCaptureTarget(): String? = try {
        photos.newCaptureTarget()
    } catch (e: Exception) {
        _uiState.update { it.copy(photoError = GiftPhotoError.CAMERA_UNAVAILABLE) }
        null
    }

    /** The camera app wrote a photo into [target] (from [newCaptureTarget]). */
    fun onPhotoCaptured(target: String) {
        if (_uiState.value.photoBusy) {
            onCaptureCancelled(target)
            return
        }
        importPhoto { photos.importCapture(target) }
    }

    /** The camera app returned without a photo. */
    fun onCaptureCancelled(target: String) {
        viewModelScope.launch { photos.discardCapture(target) }
    }

    /** No camera app could be opened for [target]. */
    fun onCameraUnavailable(target: String) {
        onCaptureCancelled(target)
        _uiState.update { it.copy(photoError = GiftPhotoError.CAMERA_UNAVAILABLE) }
    }

    private fun importPhoto(import: suspend () -> String) {
        _uiState.update { it.copy(photoBusy = true, photoError = null) }
        viewModelScope.launch {
            try {
                val path = import()
                val bytes = photos.loadPhoto(path)
                _uiState.update {
                    it.copy(photoBusy = false, photoPath = path, photo = bytes?.let(::LoadedPhoto), photoEdit = PhotoEdit.Replace(path))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _uiState.update { it.copy(photoBusy = false, photoError = GiftPhotoError.UNREADABLE) }
            }
        }
    }

    fun onPhotoRemoved() {
        _uiState.update { it.copy(photoPath = null, photo = null, photoError = null, photoEdit = PhotoEdit.Remove) }
    }

    fun onPhotoErrorShown() {
        _uiState.update { it.copy(photoError = null) }
    }

    fun onDeleteRequested() {
        _uiState.update { if (target is GiftIdeaEditorTarget.Existing && it.status == GiftIdeaEditorStatus.EDITING) it.copy(confirmingDelete = true) else it }
    }

    fun onDeleteDismissed() {
        _uiState.update { it.copy(confirmingDelete = false) }
    }

    fun onDeleteConfirmed() {
        val giftIdeaId = (target as? GiftIdeaEditorTarget.Existing)?.giftIdeaId ?: return
        if (_uiState.value.status != GiftIdeaEditorStatus.EDITING || _uiState.value.isBusy) return

        _uiState.update { it.copy(confirmingDelete = false, isBusy = true, isDeleting = true, writeError = null) }
        viewModelScope.launch {
            try {
                giftIdeaRepository.deleteGiftIdea(giftIdeaId)
                _uiState.update { it.copy(status = GiftIdeaEditorStatus.DELETED) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _uiState.update { it.copy(isBusy = false, isDeleting = false, writeError = GiftIdeaWriteError.DELETE_FAILED) }
            }
        }
    }

    fun onFirstErrorRevealed() {
        _uiState.update { it.copy(revealFirstError = false) }
    }

    fun save() {
        val state = _uiState.value
        // A photo still being read would be left out; the save waits for it.
        if (state.status != GiftIdeaEditorStatus.EDITING || state.isBusy || state.photoBusy) return

        val estimated = PriceFormat.parse(state.estimatedPrice, state.estimatedCurrencyCode)
        val actual = PriceFormat.parse(state.actualPrice, state.actualCurrencyCode)
        val input = GiftIdeaInput(
            recipientPersonId = state.recipientId,
            occasionId = state.occasionId,
            name = state.name,
            status = state.ideaStatus,
            estimatedPrice = estimated.moneyOrNull(),
            actualPrice = actual.moneyOrNull(),
            productUrl = state.productUrl,
            note = state.note,
            photo = state.photoEdit,
        )
        val errors = saveGiftIdea.validate(input)
        val estimatedError = estimated.toError()
        val actualError = actual.toError()
        if (errors.isNotEmpty() || estimatedError != null || actualError != null) {
            _uiState.update {
                it.copy(errors = errors, estimatedPriceError = estimatedError, actualPriceError = actualError, revealFirstError = true)
            }
            return
        }

        _uiState.update { it.copy(isBusy = true, writeError = null) }
        viewModelScope.launch {
            try {
                val result = when (target) {
                    is GiftIdeaEditorTarget.New -> saveGiftIdea.add(input)
                    is GiftIdeaEditorTarget.Existing -> saveGiftIdea.update(target.giftIdeaId, input)
                }
                _uiState.update {
                    when (result) {
                        SaveGiftIdeaResult.Saved -> it.copy(status = GiftIdeaEditorStatus.CLOSED)
                        is SaveGiftIdeaResult.Invalid -> it.copy(isBusy = false, errors = result.errors, revealFirstError = true)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: GiftIdeaNotFoundException) {
                _uiState.update { it.copy(isBusy = false, status = GiftIdeaEditorStatus.NOT_FOUND) }
            } catch (_: PersonNotFoundException) {
                _uiState.update { it.copy(isBusy = false, writeError = GiftIdeaWriteError.PERSON_UNAVAILABLE) }
            } catch (_: OccasionNotFoundException) {
                _uiState.update { it.copy(isBusy = false, writeError = GiftIdeaWriteError.OCCASION_UNAVAILABLE) }
            } catch (_: GiftPhotoUnavailableException) {
                // Back to the photo the idea had, so the next save is not a silent removal.
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        photoPath = openedPhotoPath,
                        photo = null,
                        photoEdit = PhotoEdit.Unchanged,
                        writeError = GiftIdeaWriteError.PHOTO_UNAVAILABLE,
                    )
                }
                openedPhotoPath?.let(::showPhoto)
            } catch (_: Exception) {
                _uiState.update { it.copy(isBusy = false, writeError = GiftIdeaWriteError.FAILED) }
            }
        }
    }

    private fun load(id: UUID) {
        viewModelScope.launch {
            try {
                val entry = giftIdeaRepository.getGiftIdea(id)
                _uiState.update { if (entry == null) it.copy(status = GiftIdeaEditorStatus.NOT_FOUND) else it.loaded(entry) }
                openedPhotoPath = entry?.idea?.photoPath
                openedPhotoPath?.let(::showPhoto)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _uiState.update { it.copy(status = GiftIdeaEditorStatus.LOAD_FAILED) }
            }
        }
    }

    private fun showPhoto(path: String) {
        viewModelScope.launch {
            val bytes = try {
                photos.loadPhoto(path)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            // Only if the user has not picked or removed a photo meanwhile.
            _uiState.update { if (it.photoPath == path) it.copy(photo = bytes?.let(::LoadedPhoto)) else it }
        }
    }

    /**
     * An occasion handed in to start with, e.g. from its plan, stays selected only if it is one
     * the editor offers: the person's or a general one. One deleted meanwhile, or not the
     * person's, is dropped rather than shown blank; so is one that cannot be confirmed.
     */
    private fun dropUnavailablePrefill(target: GiftIdeaEditorTarget.New) {
        val prefill = target.occasionId ?: return
        viewModelScope.launch {
            val offered = try {
                val personOccasions = target.personId?.let { occasionRepository.observeOccasionsForPerson(it).first() }.orEmpty()
                personOccasions + generalOccasions(occasionRepository.observeOccasions().first())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            if (offered.none { it.id == prefill }) {
                // Only if the user has not chosen another meanwhile.
                // Dropped by the editor, not changed by the user.
                _uiState.update {
                    if (it.occasionId == prefill) it.copy(occasionId = null, pristine = it.pristine?.copy(occasionId = null)) else it
                }
            }
        }
    }

    // The user's own occasions fit any idea or gift; they are offered whoever it is for. A failed
    // read only leaves them out: the editor and any occasion it was loaded with stay usable.
    private fun observeGeneralOccasions() {
        viewModelScope.launch {
            occasionRepository.observeOccasions()
                .map(::generalOccasions)
                .catch { emit(emptyList()) }
                .collect { occasions -> _uiState.update { it.copy(generalOccasions = occasions) } }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeOccasionsOfRecipient() {
        viewModelScope.launch {
            _uiState.map { it.recipientId }
                .distinctUntilChanged()
                .flatMapLatest { personId ->
                    if (personId == null) flowOf(emptyList()) else occasionRepository.observeOccasionsForPerson(personId)
                }
                .catch { emit(emptyList()) }
                .collect { occasions -> _uiState.update { it.copy(recipientOccasions = occasions) } }
        }
    }

    @AssistedFactory
    interface Factory {
        fun create(target: GiftIdeaEditorTarget): GiftIdeaEditorViewModel
    }

    private companion object {

        fun GiftIdeaEditorUiState.withActivePeople(people: List<Person>): GiftIdeaEditorUiState {
            val selectedIsKnown =
                recipientId == null || people.any { it.id == recipientId } || historicalRecipient?.id == recipientId
            val keptRecipientId = if (selectedIsKnown || status == GiftIdeaEditorStatus.LOADING) recipientId else null
            return copy(
                activePeople = people,
                peopleLoaded = true,
                // A preselected person who is gone or not the user's is dropped rather than shown blank.
                recipientId = keptRecipientId,
                // Dropped by the editor, not changed by the user.
                pristine = if (pristine?.recipientId == recipientId) pristine?.copy(recipientId = keptRecipientId) else pristine,
            )
        }

        fun GiftIdeaEditorUiState.loaded(entry: GiftIdeaEntry): GiftIdeaEditorUiState {
            val idea = entry.idea
            val locale = Locale.getDefault()
            return copy(
                status = GiftIdeaEditorStatus.EDITING,
                recipientId = idea.recipientPersonId,
                historicalRecipient = entry.recipient,
                occasionId = idea.occasionId,
                historicalOccasion = entry.occasion,
                name = idea.name,
                savedName = idea.name,
                ideaStatus = idea.status,
                estimatedPrice = idea.estimatedPrice?.let { PriceFormat.formatForInput(it, locale) }.orEmpty(),
                estimatedCurrencyCode = idea.estimatedPrice?.currencyCode ?: DefaultCurrency.CODE,
                actualPrice = idea.actualPrice?.let { PriceFormat.formatForInput(it, locale) }.orEmpty(),
                actualCurrencyCode = idea.actualPrice?.currencyCode ?: DefaultCurrency.CODE,
                productUrl = idea.productUrl.orEmpty(),
                note = idea.note.orEmpty(),
                photoPath = idea.photoPath,
            ).let { it.copy(pristine = it.form) }
        }

        fun PriceFormat.ParseResult.moneyOrNull(): Money? = (this as? PriceFormat.ParseResult.Valid)?.money
    }
}

sealed interface GiftIdeaEditorTarget {
    /**
     * [personId] preselects the recipient, e.g. when adding from a person's page; [occasionId]
     * the occasion, e.g. when adding from the occasion's plan.
     */
    data class New(val personId: UUID? = null, val occasionId: UUID? = null) : GiftIdeaEditorTarget
    data class Existing(val giftIdeaId: UUID) : GiftIdeaEditorTarget

    companion object {
        /** Preselections from a route; a malformed one is ignored, the other still applies. */
        fun newFor(personId: String?, occasionId: String?): New = New(personId?.toUuidOrNull(), occasionId?.toUuidOrNull())
    }
}

data class GiftIdeaEditorUiState(
    val isNew: Boolean,
    val status: GiftIdeaEditorStatus,
    val recipientId: UUID? = null,
    val occasionId: UUID? = null,
    val name: String = "",
    val ideaStatus: GiftIdeaStatus = GiftIdeaStatus.IDEA,
    val estimatedPrice: String = "",
    val estimatedCurrencyCode: String = DefaultCurrency.CODE,
    val actualPrice: String = "",
    val actualCurrencyCode: String = DefaultCurrency.CODE,
    val productUrl: String = "",
    val note: String = "",
    /** The photo shown; null for none. */
    val photoPath: String? = null,
    /** What the save does to the photo: only a pick or a removal changes it. */
    val photoEdit: PhotoEdit = PhotoEdit.Unchanged,
    /** [photoPath]'s image once read; null while reading or if it is not available now. */
    val photo: LoadedPhoto? = null,
    /** A picked or captured photo is being stored. */
    val photoBusy: Boolean = false,
    val photoError: GiftPhotoError? = null,
    val activePeople: List<Person> = emptyList(),
    val peopleLoaded: Boolean = false,
    val recipientOccasions: List<Occasion> = emptyList(),
    val generalOccasions: List<Occasion> = emptyList(),
    /** The recipient and occasion the idea was loaded with; they may have been deleted since. */
    val historicalRecipient: Person? = null,
    val historicalOccasion: Occasion? = null,
    val errors: Set<GiftIdeaInputError> = emptySet(),
    /** A save just failed validation: the screen moves focus to the first error once, then reports it. */
    val revealFirstError: Boolean = false,
    val estimatedPriceError: PriceError? = null,
    val actualPriceError: PriceError? = null,
    /** A save or delete is in progress; further ones are ignored. */
    val isBusy: Boolean = false,
    /** The write in progress is a delete, not a save. */
    val isDeleting: Boolean = false,
    val writeError: GiftIdeaWriteError? = null,
    /** The name as stored, which the delete confirmation names even while [name] is being edited. */
    val savedName: String = "",
    val confirmingDelete: Boolean = false,
    /** The form as the editor opened, against which unsaved changes are told. */
    val pristine: GiftIdeaForm? = null,
) {
    val form: GiftIdeaForm
        get() = GiftIdeaForm(
            recipientId = recipientId,
            occasionId = occasionId,
            name = name.trim(),
            ideaStatus = ideaStatus,
            estimatedPrice = estimatedPrice.trim(),
            estimatedCurrencyCode = estimatedCurrencyCode,
            actualPrice = actualPrice.trim(),
            actualCurrencyCode = actualCurrencyCode,
            productUrl = productUrl.trim(),
            note = note.trim(),
            photoPath = photoPath,
        )

    /** Something entered differs from how the editor opened and is not saved yet. */
    val hasUnsavedChanges: Boolean
        get() = status == GiftIdeaEditorStatus.EDITING && pristine != null && form != pristine

    val recipientOptions: List<Person> get() = personChoices(activePeople, historicalRecipient, recipientId)

    val selectedRecipient: Person? get() = recipientOptions.find { it.id == recipientId }

    val occasionOptions: List<Occasion?> get() = occasionChoices(recipientOccasions, generalOccasions, historicalOccasion, occasionId)

    val selectedOccasion: Occasion? get() = occasionOptions.find { it?.id == occasionId && it != null }

    /**
     * The actual price matters once something is bought. It stays visible while it holds a
     * value, so moving the status back does not hide or discard what was entered.
     */
    val showsActualPrice: Boolean get() = ideaStatus == GiftIdeaStatus.PURCHASED || actualPrice.isNotBlank()

    /** Nobody to plan for yet; the user has to add a person first. */
    val needsPerson: Boolean get() = peopleLoaded && recipientOptions.isEmpty()
}

enum class GiftIdeaEditorStatus {
    LOADING,
    EDITING,
    NOT_FOUND,
    LOAD_FAILED,

    /** The idea was stored locally; the screen should close. */
    CLOSED,

    /** The idea was deleted; the screen should close, along with the idea's page. */
    DELETED,
}

enum class GiftIdeaWriteError {
    FAILED,

    /** The chosen person was deleted meanwhile. */
    PERSON_UNAVAILABLE,

    /** The chosen occasion was deleted meanwhile or does not belong to the recipient. */
    OCCASION_UNAVAILABLE,

    DELETE_FAILED,

    /** The picked photo is no longer on this device; it was dropped and the idea not saved. */
    PHOTO_UNAVAILABLE,
}

/** What the gift idea editor changes, as it would be saved. */
data class GiftIdeaForm(
    val recipientId: UUID?,
    val occasionId: UUID?,
    val name: String,
    val ideaStatus: GiftIdeaStatus,
    val estimatedPrice: String,
    val estimatedCurrencyCode: String,
    val actualPrice: String,
    val actualCurrencyCode: String,
    val productUrl: String,
    val note: String,
    val photoPath: String?,
)
