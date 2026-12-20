@file:UseSerializers(UuidSerializer::class)

package app.giftiary.data.remote.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import java.util.UUID

/** A row that names a photo: only what a photo reference lookup reads of it. */
@Serializable
data class RemotePhotoReference(
    val id: UUID,
    @SerialName("owner_user_id") val ownerUserId: UUID,
    @SerialName("photo_path") val photoPath: String,
)
