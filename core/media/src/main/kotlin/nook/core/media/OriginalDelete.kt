package nook.core.media

import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.io.FileNotFoundException

/**
 * After a photo picked from the phone's gallery was copied into Nook: offering to delete the original (FR-MEDIA-9,
 * INTIMATE_MEDIA_PROTECTION.md leak path 4). Nook never deletes silently: on API 30 and later the system's own
 * confirmation asks the person (MediaStore.createDeleteRequest); a document address is deleted through its provider;
 * where Android refuses (a photo picker address may not be a media store item), the person is told to delete it by
 * hand. Nothing is read or written. O(1).
 */
object OriginalDelete {
    /** What happened when asked to delete an original. */
    sealed interface Route {
        /** The system asks the person: launch [sender] and wait for its answer. */
        class SystemAsks(val sender: IntentSender) : Route {
            override fun toString(): String = "SystemAsks"
        }

        data object Deleted : Route

        /** Android did not let Nook delete it: the person deletes it in their gallery or files app. */
        data object Manual : Route
    }

    fun request(context: Context, uri: Uri): Route {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && uri.authority == MediaStore.AUTHORITY) {
            try {
                val ask = MediaStore.createDeleteRequest(context.contentResolver, listOf(uri))
                return Route.SystemAsks(ask.intentSender)
            } catch (_: IllegalArgumentException) {
                // A photo picker address is not a media store item: fall through.
            } catch (_: SecurityException) {
                // Not allowed for this address: fall through.
            }
        }
        if (DocumentsContract.isDocumentUri(context, uri)) {
            try {
                if (DocumentsContract.deleteDocument(context.contentResolver, uri)) return Route.Deleted
            } catch (_: FileNotFoundException) {
                return Route.Deleted
            } catch (_: SecurityException) {
                // The provider refuses: by hand.
            } catch (_: UnsupportedOperationException) {
                // The provider cannot delete: by hand.
            } catch (_: IllegalArgumentException) {
                // Not a deletable document: by hand.
            }
        }
        return Route.Manual
    }
}
