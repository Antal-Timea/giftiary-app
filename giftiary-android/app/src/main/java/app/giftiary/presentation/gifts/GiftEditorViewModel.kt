package app.giftiary.presentation.gifts

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.giftiary.domain.model.DefaultCurrency
import app.giftiary.domain.model.GiftDirection
import app.giftiary.domain.model.Money
import app.giftiary.domain.model.Occasion
import app.giftiary.domain.model.Person
import app.giftiary.domain.repository.GiftEntry
import app.giftiary.domain.repository.GiftNotFoundException
import app.giftiary.domain.repository.GiftPhotoRepository
import app.giftiary.domain.repository.GiftPhotoUnavailableException
import app.giftiary.domain.repository.GiftRepository
import app.giftiary.domain.repository.OccasionNotFoundException
import app.giftiary.domain.repository.OccasionRepository
import app.giftiary.domain.repository.PersonNotFoundException
import app.giftiary.domain.repository.PersonRepository
import app.giftiary.domain.usecase.GiftInput
import app.giftiary.domain.usecase.GiftInputError
import app.giftiary.domain.usecase.SaveGiftResult
import app.giftiary.domain.usecase.SaveGiftUseCase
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
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.UUID

/**
 * Backs adding and editing a gift. The editor covers the two everyday cases, "I gave" and
 * "I received", so it edits one person; the other side is the user.
 *
 * Existing prices are pre-filled with the app's current default locale.
 */
@HiltViewModel(assistedFactory = GiftEditorViewModel.Factory::class)
class GiftEditorViewModel @AssistedInject constructor(
    @Assisted private val target: GiftEditorTarget,
    personRepository: PersonRepository,
    private val occasionRepository: OccasionRepository,
    private val giftRepository: GiftRepository,
    private val saveGift: SaveGiftUseCase,
    private val photos: GiftPhotoRepository,
    clock: Clock,
) : ViewModel() {

    private val _uiState = MutableStateFlow(initialState(clock))
    val uiState: StateFlow<GiftEditorUiState> = _uiState.asStateFlow()

    init {
        if (target is GiftEditorTarget.Existing) load(target.giftId)
        viewModelScope.launch {
            personRepository.observePeople()
                .catch { _uiState.update { it.copy(status = GiftEditorStatus.LOAD_FAILED) } }
                .collect { people -> _uiState.update { it.withActivePeople(people) } }
        }
        observeOccasionsOfSelectedPerson()
        observeGeneralOccasions()
    }

    fun onDirectionChange(direction: GiftDirection) {
        _uiState.update {
            if (it.direction == direction) {
                it
            } else {
                it.copy(
                    direction = direction,
                    // Another person on the user's side only makes sense for the direction it came with.
                    otherParticipantId = null,
                    errors = it.errors - GiftInputError.RECIPIENT_REQUIRED - GiftInputError.GIVER_REQUIRED,
                )
            }
        }
    }

    fun onPersonChange(person: Person) {
        _uiState.update {
            val keepsOccasion = it.selectedOccasion?.fitsPerson(person.id) == true
            it.copy(
                personId = person.id,
                occasionId = if (keepsOccasion) it.occasionId else null,
                errors = it.errors - GiftInputError.RECIPIENT_REQUIRED - GiftInputError.GIVER_REQUIRED,
                writeError = null,
            )
        }
    }

    fun onOccasionChange(occasion: Occasion?) {
        _uiState.update { it.copy(occasionId = occasion?.id, writeError = null) }
    }

    fun onNameChange(name: String) {
        _uiState.update { it.copy(name = name, errors = it.errors - GiftInputError.NAME_REQUIRED) }
    }

    fun onDateChange(date: LocalDate) {
        _uiState.update { it.copy(givenAt = date) }
    }

    fun onPriceChange(price: String) {
        _uiState.update { it.copy(price = price, priceError = null) }
    }

    fun onProductUrlChange(url: String) {
        _uiState.update { it.copy(productUrl = url, errors = it.errors - GiftInputError.PRODUCT_URL_INVALID) }
    }

    fun onNoteChange(note: String) {
        _uiState.update { it.copy(note = note) }
    }

    fun onWriteErrorShown() {
        _uiState.update { it.copy(writeError = null) }
    }

    fun onDeleteRequested() {
        _uiState.update { if (target is GiftEditorTarget.Existing && it.status == GiftEditorStatus.EDITING) it.copy(confirmingDelete = true) else it }
    }

    fun onDeleteDismissed() {
        _uiState.update { it.copy(confirmingDelete = false) }
    }

    fun onDeleteConfirmed() {
        val giftId = (target as? GiftEditorTarget.Existing)?.giftId ?: return
        if (_uiState.value.status != GiftEditorStatus.EDITING || _uiState.value.isBusy) return

        _uiState.update { it.copy(confirmingDelete = false, isBusy = true, isDeleting = true, writeError = null) }
        viewModelScope.launch {
            try {
                giftRepository.deleteGift(giftId)
                _uiState.update { it.copy(status = GiftEditorStatus.DELETED) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _uiState.update { it.copy(isBusy = false, isDeleting = false, writeError = GiftWriteError.DELETE_FAILED) }
            }
        }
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
                // Stored on this device at once; the gift takes it only when saved.
                val path = import()
                val bytes = photos.loadPhoto(path)
                _uiState.update { it.copy(photoBusy = false, photoPath = path, photo = bytes?.let(::LoadedPhoto)) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _uiState.update { it.copy(photoBusy = false, photoError = GiftPhotoError.UNREADABLE) }
            }
        }
    }

    fun onPhotoRemoved() {
        _uiState.update { it.copy(photoPath = null, photo = null, photoError = null) }
    }

    fun onPhotoErrorShown() {
        _uiState.update { it.copy(photoError = null) }
    }

    fun onFirstErrorRevealed() {
        _uiState.update { it.copy(revealFirstError = false) }
    }

    fun save() {
        val state = _uiState.value
        if (state.status != GiftEditorStatus.EDITING || state.isBusy) return

        val priceResult = PriceFormat.parse(state.price, state.currencyCode)
        val price = (priceResult as? PriceFormat.ParseResult.Valid)?.money
        val input = state.toInput(price)
        val errors = saveGift.validate(input)
        val priceError = priceResult.toError()
        if (errors.isNotEmpty() || priceError != null) {
            _uiState.update { it.copy(errors = errors, priceError = priceError, revealFirstError = true) }
            return
        }

        _uiState.update { it.copy(isBusy = true, writeError = null) }
        viewModelScope.launch {
            try {
                val result = when (target) {
                    is GiftEditorTarget.New -> saveGift.add(input)
                    is GiftEditorTarget.Existing -> saveGift.update(target.giftId, input)
                }
                _uiState.update {
                    when (result) {
                        SaveGiftResult.Saved -> it.copy(status = GiftEditorStatus.CLOSED)
                        is SaveGiftResult.Invalid -> it.copy(isBusy = false, errors = result.errors, revealFirstError = true)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: GiftNotFoundException) {
                _uiState.update { it.copy(isBusy = false, status = GiftEditorStatus.NOT_FOUND) }
            } catch (_: PersonNotFoundException) {
                _uiState.update { it.copy(isBusy = false, writeError = GiftWriteError.PERSON_UNAVAILABLE) }
            } catch (_: OccasionNotFoundException) {
                _uiState.update { it.copy(isBusy = false, writeError = GiftWriteError.OCCASION_UNAVAILABLE) }
            } catch (_: GiftPhotoUnavailableException) {
                _uiState.update { it.copy(isBusy = false, photoPath = null, photo = null, writeError = GiftWriteError.PHOTO_UNAVAILABLE) }
            } catch (_: Exception) {
                _uiState.update { it.copy(isBusy = false, writeError = GiftWriteError.FAILED) }
            }
        }
    }

    private fun load(id: UUID) {
        viewModelScope.launch {
            try {
                val entry = giftRepository.getGift(id)
                _uiState.update { if (entry == null) it.copy(status = GiftEditorStatus.NOT_FOUND) else it.loaded(entry) }
                entry?.gift?.photoPath?.let { path ->
                    val bytes = photos.loadPhoto(path)
                    // Only if the user has not picked or removed a photo meanwhile.
                    _uiState.update { if (it.photoPath == path) it.copy(photo = bytes?.let(::LoadedPhoto)) else it }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _uiState.update { it.copy(status = GiftEditorStatus.LOAD_FAILED) }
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
    private fun observeOccasionsOfSelectedPerson() {
        viewModelScope.launch {
            _uiState.map { it.personId }
                .distinctUntilChanged()
                .flatMapLatest { personId ->
                    if (personId == null) flowOf(emptyList()) else occasionRepository.observeOccasionsForPerson(personId)
                }
                .catch { emit(emptyList()) }
                .collect { occasions -> _uiState.update { it.copy(personOccasions = occasions) } }
        }
    }

    private fun initialState(clock: Clock): GiftEditorUiState {
        val today = clock.instant().atZone(ZoneId.systemDefault()).toLocalDate()
        return when (target) {
            is GiftEditorTarget.New -> GiftEditorUiState(
                isNew = true,
                status = GiftEditorStatus.EDITING,
                direction = target.direction ?: GiftDirection.GIVEN,
                personId = target.personId,
                givenAt = today,
            ).let { it.copy(pristine = it.form) }
            is GiftEditorTarget.Existing -> GiftEditorUiState(isNew = false, status = GiftEditorStatus.LOADING, givenAt = today)
        }
    }

    @AssistedFactory
    interface Factory {
        fun create(target: GiftEditorTarget): GiftEditorViewModel
    }

    private companion object {

        fun GiftEditorUiState.withActivePeople(people: List<Person>): GiftEditorUiState {
            val selectedIsKnown = personId == null || people.any { it.id == personId } || historicalPerson?.id == personId
            val keptPersonId = if (selectedIsKnown || status == GiftEditorStatus.LOADING) personId else null
            return copy(
                activePeople = people,
                peopleLoaded = true,
                // A preselected person who is gone or not the user's is dropped rather than shown blank.
                personId = keptPersonId,
                // Dropped by the editor, not changed by the user.
                pristine = if (pristine?.personId == personId) pristine?.copy(personId = keptPersonId) else pristine,
            )
        }

        fun GiftEditorUiState.loaded(entry: GiftEntry): GiftEditorUiState {
            val gift = entry.gift
            val isGiven = gift.direction == GiftDirection.GIVEN
            return copy(
                status = GiftEditorStatus.EDITING,
                direction = gift.direction,
                personId = if (isGiven) gift.recipientPersonId else gift.giverPersonId,
                otherParticipantId = if (isGiven) gift.giverPersonId else gift.recipientPersonId,
                historicalPerson = if (isGiven) entry.recipient else entry.giver,
                occasionId = gift.occasionId,
                historicalOccasion = entry.occasion,
                name = gift.name,
                savedName = gift.name,
                givenAt = gift.givenAt,
                price = gift.price?.let { PriceFormat.formatForInput(it, Locale.getDefault()) }.orEmpty(),
                currencyCode = gift.price?.currencyCode ?: DefaultCurrency.CODE,
                productUrl = gift.productUrl.orEmpty(),
                note = gift.note.orEmpty(),
                photoPath = gift.photoPath,
            ).let { it.copy(pristine = it.form) }
        }

        fun GiftEditorUiState.toInput(price: Money?): GiftInput {
            val isGiven = direction == GiftDirection.GIVEN
            return GiftInput(
                direction = direction,
                giverPersonId = if (isGiven) otherParticipantId else personId,
                recipientPersonId = if (isGiven) personId else otherParticipantId,
                occasionId = occasionId,
                name = name,
                givenAt = givenAt,
                price = price,
                productUrl = productUrl,
                note = note,
                photoPath = photoPath,
            )
        }
    }
}

sealed interface GiftEditorTarget {
    /** [direction] and [personId] preselect the editor, e.g. when adding from a person's page. */
    data class New(val direction: GiftDirection? = null, val personId: UUID? = null) : GiftEditorTarget
    data class Existing(val giftId: UUID) : GiftEditorTarget
}

data class GiftEditorUiState(
    val isNew: Boolean,
    val status: GiftEditorStatus,
    val givenAt: LocalDate,
    val direction: GiftDirection = GiftDirection.GIVEN,
    /** The person the user gave to or received from. */
    val personId: UUID? = null,
    /** Set only for gifts between two other people, which this editor keeps but cannot create. */
    val otherParticipantId: UUID? = null,
    val occasionId: UUID? = null,
    val name: String = "",
    val price: String = "",
    val currencyCode: String = DefaultCurrency.CODE,
    val productUrl: String = "",
    val note: String = "",
    val activePeople: List<Person> = emptyList(),
    val peopleLoaded: Boolean = false,
    val personOccasions: List<Occasion> = emptyList(),
    val generalOccasions: List<Occasion> = emptyList(),
    /** The person and occasion the gift was loaded with; they may have been deleted since. */
    val historicalPerson: Person? = null,
    val historicalOccasion: Occasion? = null,
    val errors: Set<GiftInputError> = emptySet(),
    val priceError: PriceError? = null,
    /** A save just failed validation: the screen moves focus to the first error once, then reports it. */
    val revealFirstError: Boolean = false,
    /** A save or delete is in progress; further ones are ignored. */
    val isBusy: Boolean = false,
    /** The write in progress is a delete, not a save. */
    val isDeleting: Boolean = false,
    val writeError: GiftWriteError? = null,
    /** The name as stored, which the delete confirmation names even while [name] is being edited. */
    val savedName: String = "",
    val confirmingDelete: Boolean = false,
    /** The photo the gift will be saved with; null for none. */
    val photoPath: String? = null,
    /** Its image, once read; null while loading or if it is not available now. */
    val photo: LoadedPhoto? = null,
    /** A picked image is being prepared. */
    val photoBusy: Boolean = false,
    val photoError: GiftPhotoError? = null,
    /** The form as the editor opened, against which unsaved changes are told. */
    val pristine: GiftForm? = null,
) {
    val form: GiftForm
        get() = GiftForm(
            direction = direction,
            personId = personId,
            otherParticipantId = otherParticipantId,
            occasionId = occasionId,
            name = name.trim(),
            givenAt = givenAt,
            price = price.trim(),
            currencyCode = currencyCode,
            productUrl = productUrl.trim(),
            note = note.trim(),
            photoPath = photoPath,
        )

    /** Something entered differs from how the editor opened and is not saved yet. */
    val hasUnsavedChanges: Boolean
        get() = status == GiftEditorStatus.EDITING && pristine != null && form != pristine

    /** Active people, plus the gift's original person while it stays selected, even if deleted. */
    val personOptions: List<Person>
        get() = personChoices(activePeople, historicalPerson, personId)

    val selectedPerson: Person? get() = personOptions.find { it.id == personId }

    /** "No occasion", the selected person's active occasions, the general ones and, while selected, the original one. */
    val occasionOptions: List<Occasion?>
        get() = occasionChoices(personOccasions, generalOccasions, historicalOccasion, occasionId)

    val selectedOccasion: Occasion? get() = occasionOptions.find { it?.id == occasionId && it != null }

    /** Nobody to give to or receive from yet; the user has to add a person first. */
    val needsPerson: Boolean get() = peopleLoaded && personOptions.isEmpty()
}

enum class GiftEditorStatus {
    LOADING,
    EDITING,
    NOT_FOUND,
    LOAD_FAILED,

    /** The gift was stored locally; the screen should close. */
    CLOSED,

    /** The gift was deleted; the screen should close, along with the gift's page. */
    DELETED,
}

enum class GiftPhotoError {
    /** The picked or captured file could not be read as an image. */
    UNREADABLE,

    /** No camera app could take the photo. */
    CAMERA_UNAVAILABLE,
}

enum class GiftWriteError {
    FAILED,

    /** The chosen person was deleted meanwhile. */
    PERSON_UNAVAILABLE,

    /** The chosen occasion was deleted meanwhile or no longer fits the person. */
    OCCASION_UNAVAILABLE,

    /** The picked photo is no longer on this device; pick it again. */
    PHOTO_UNAVAILABLE,

    DELETE_FAILED,
}

/** What the gift editor changes, as it would be saved. */
data class GiftForm(
    val direction: GiftDirection,
    val personId: UUID?,
    val otherParticipantId: UUID?,
    val occasionId: UUID?,
    val name: String,
    val givenAt: LocalDate,
    val price: String,
    val currencyCode: String,
    val productUrl: String,
    val note: String,
    val photoPath: String?,
)
