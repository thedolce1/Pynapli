package com.pynapli.app.profile

import androidx.compose.runtime.Immutable
import com.pynapli.app.grid.GridProfileCardUi
import com.pynapli.app.media.MediaAlbumItemUi
import com.pynapli.app.media.OwnPreviewPhoto
import com.pynapli.shared.network.dto.LinkedPartnerMiniDto
import com.pynapli.shared.network.dto.PublicProfileDto
import com.pynapli.shared.profile.ProfileTagSet

@Immutable
data class ProfileDetailUiState(
    val selectedCard: GridProfileCardUi? = null,
    val profile: PublicProfileDto? = null,
    val isLoading: Boolean = false,
    val isSendingFlirt: Boolean = false,
    val isRequestingAlbum: Boolean = false,
    val isLoadingPrivateAlbum: Boolean = false,
    val isBlocking: Boolean = false,
    val isHiding: Boolean = false,
    val isReporting: Boolean = false,
    val privateAlbumItems: List<MediaAlbumItemUi> = emptyList(),
    val flirtFeedback: String? = null,
    val albumFeedback: String? = null,
    val reportFeedback: String? = null,
    // Reported in this sheet: the card leaves Grid/Swipe/Psync when the sheet is closed (the server
    // has already hidden them), so the confirmation stays readable until then.
    val reportedTargetUserId: String? = null,
    val blockedTargetUserId: String? = null,
    val hiddenTargetUserId: String? = null,
    val errorMessage: String? = null,
    // G3-C: the server refused a Spark or album request toward someone in another city
    // (DESTINATION_SELECT_REQUIRED); the profile shows the Select upgrade instead of an error.
    val destinationSelectRequired: Boolean = false,
    // Origin of the surface that opened this profile, carried onto a subsequent flirt so the
    // recipient's Activity feed can show a "via Playing Tonight" label. Null for normal opens.
    val flirtSource: String? = null,
    // True when the viewer opened their OWN public profile from the Hub "Preview profile" row:
    // the sheet renders read-only (no block/hide/report, no message/spark/album actions).
    val isOwnProfile: Boolean = false,
    // Own preview only: the owner's profile photos from their own album listing, including ones
    // still being reviewed (labelled in the hero). Empty for everyone else's profile.
    val ownPreviewPhotos: List<OwnPreviewPhoto> = emptyList(),
    // Opened from a like in Likes You: the Activity event the sheet's "Like back" answers.
    val likeBackEventId: String? = null,
    // AC-7 (A20): opened from an Activity row or tile: the event its "Remove from Activity" removes.
    val removableActivityEventId: String? = null,
    // P-3b R6: the profile's own "Like back" (PublicProfileDto.likeBackAvailable): in flight, answered,
    // and what the answer said.
    val isLikingBack: Boolean = false,
    val likedBack: Boolean = false,
    val likeBackFeedback: String? = null,
    val isTogglingFavorite: Boolean = false,
    // The viewer's own saved tags when this profile opened (G3-A "in common"); null for the own
    // preview and until the viewer's profile has loaded, which then flags nothing.
    val viewerTags: ProfileTagSet? = null,
    // MC-2: the signed-in viewer, so the Block dialog never offers to "also block" the viewer themselves
    // (their own partner's profile names them as the partner). Null until the viewer's profile has loaded.
    val viewerUserId: String? = null,
) {
    val visible: Boolean
        get() = selectedCard != null

    /**
     * P-3b R6: the "Like back" this profile offers on its own (the server says the viewer's Likes You
     * reveals a live like from this person), whatever surface opened it. Null: none.
     */
    val profileLikeBackOffer: LikeBackUi?
        get() =
            if (profile?.likeBackAvailable == true || likedBack) {
                LikeBackUi(done = likedBack || isLikingBack, feedback = likeBackFeedback)
            } else {
                null
            }

    /**
     * MC-2 (M14): the linked partner the Block dialog may offer to block too ("Also block {name}"). Only the
     * partner the server put on this profile for this viewer (PublicProfileDto.linkedPartner, which is null for
     * a hidden link), never the viewer, never on the viewer's own preview. Null: no offer.
     */
    val blockPartnerOffer: LinkedPartnerMiniDto?
        get() {
            val shown = profile ?: return null
            if (isOwnProfile) return null
            return shown.linkedPartner?.takeIf { it.userId != viewerUserId && it.userId != shown.userId }
        }
}
