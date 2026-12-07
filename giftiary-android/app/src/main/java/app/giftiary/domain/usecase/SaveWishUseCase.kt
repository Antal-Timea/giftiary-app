package app.giftiary.domain.usecase

import app.giftiary.domain.model.Money
import app.giftiary.domain.model.ProductUrl
import app.giftiary.domain.repository.WishDetails
import app.giftiary.domain.repository.WishlistRepository
import java.util.UUID
import javax.inject.Inject

/**
 * Validates and normalizes user-entered wish details before they are stored: the name is
 * required, a product link must be a web address, and optional text left blank is stored as nothing.
 */
class SaveWishUseCase @Inject constructor(
    private val repository: WishlistRepository,
) {

    /**
     * @throws app.giftiary.domain.repository.WishlistNotFoundException if the wishlist is gone.
     * @throws app.giftiary.domain.repository.GiftPhotoUnavailableException if the photo is not on this device.
     */
    suspend fun add(wishlistId: UUID, input: WishInput): SaveWishResult {
        input.problem()?.let { return it }
        repository.addWish(wishlistId, input.toDetails())
        return SaveWishResult.SAVED
    }

    /**
     * @throws app.giftiary.domain.repository.WishNotFoundException if the wish is gone.
     * @throws app.giftiary.domain.repository.WishlistNotFoundException if its wishlist is gone.
     * @throws app.giftiary.domain.repository.GiftPhotoUnavailableException if a new photo is not on this device.
     */
    suspend fun update(id: UUID, input: WishInput): SaveWishResult {
        input.problem()?.let { return it }
        repository.updateWish(id, input.toDetails())
        return SaveWishResult.SAVED
    }

    private fun WishInput.problem(): SaveWishResult? = when {
        name.isBlank() -> SaveWishResult.BLANK_NAME
        productUrl.trimToNull()?.let(ProductUrl::isValid) == false -> SaveWishResult.INVALID_PRODUCT_URL
        else -> null
    }

    private fun WishInput.toDetails() = WishDetails(
        name = name.trim(),
        note = note.trimToNull(),
        estimatedPrice = estimatedPrice,
        productUrl = productUrl.trimToNull(),
        photoPath = photoPath,
    )

    private fun String.trimToNull(): String? = trim().ifEmpty { null }
}

data class WishInput(
    val name: String,
    val note: String,
    val estimatedPrice: Money?,
    val productUrl: String,
    val photoPath: String?,
)

enum class SaveWishResult {
    SAVED,
    BLANK_NAME,

    /** The product link is not a web address; see [ProductUrl]. */
    INVALID_PRODUCT_URL,
}
