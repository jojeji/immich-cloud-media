package codes.dreaming.cloudmedia.provider

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Point
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.util.Log
import codes.dreaming.cloudmedia.R
import codes.dreaming.cloudmedia.network.ApiClient
import codes.dreaming.cloudmedia.network.ImmichAsset
import codes.dreaming.cloudmedia.network.ImmichRepository
import java.io.FileNotFoundException
import java.text.DateFormatSymbols
import java.util.Locale

private const val TAG = "ImmichDocuments"

private const val ROOT_ID = "immich"
private const val DOC_ROOT = "root"
private const val DOC_TIMELINE = "timeline"
private const val DOC_ALBUMS = "albums"
private const val DOC_PEOPLE = "people"
private const val PREFIX_YEAR = "year:"
private const val PREFIX_MONTH = "month:"
private const val PREFIX_ALBUM = "album:"
private const val PREFIX_PERSON = "person:"
private const val PREFIX_ASSET = "asset:"

private val DEFAULT_ROOT_PROJECTION = arrayOf(
  Root.COLUMN_ROOT_ID,
  Root.COLUMN_FLAGS,
  Root.COLUMN_ICON,
  Root.COLUMN_TITLE,
  Root.COLUMN_SUMMARY,
  Root.COLUMN_DOCUMENT_ID,
  Root.COLUMN_MIME_TYPES
)

private val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
  Document.COLUMN_DOCUMENT_ID,
  Document.COLUMN_MIME_TYPE,
  Document.COLUMN_DISPLAY_NAME,
  Document.COLUMN_LAST_MODIFIED,
  Document.COLUMN_FLAGS,
  Document.COLUMN_SIZE
)

/**
 * Shows the Immich library in the system file picker ("Open from"), next to Drive and Photos.
 *
 * Unlike the photo picker, the file picker does not cache a synced copy: every folder is read
 * live from the server, so new photos (also from partners) show up right away.
 *
 * Layout: Timeline / <year> / <month>, Albums / <album>, People / <person>.
 */
class ImmichDocumentsProvider : DocumentsProvider() {

  override fun onCreate(): Boolean {
    val ctx = context ?: return false
    ImmichRepository.initialize(ctx)
    return true
  }

  override fun queryRoots(projection: Array<out String>?): Cursor {
    val cursor = MatrixCursor(projection ?: DEFAULT_ROOT_PROJECTION)
    if (!ApiClient.isLoggedIn) return cursor
    cursor.newRow().apply {
      add(Root.COLUMN_ROOT_ID, ROOT_ID)
      add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_IS_CHILD)
      add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
      add(Root.COLUMN_TITLE, "Immich")
      add(Root.COLUMN_SUMMARY, ImmichRepository.getAccountName())
      add(Root.COLUMN_DOCUMENT_ID, DOC_ROOT)
      add(Root.COLUMN_MIME_TYPES, "image/*\nvideo/*")
    }
    return cursor
  }

  override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
    val cursor = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
    when {
      documentId == DOC_ROOT -> addFolder(cursor, DOC_ROOT, "Immich")
      documentId == DOC_TIMELINE -> addFolder(cursor, DOC_TIMELINE, "Timeline")
      documentId == DOC_ALBUMS -> addFolder(cursor, DOC_ALBUMS, "Alben")
      documentId == DOC_PEOPLE -> addFolder(cursor, DOC_PEOPLE, "Personen")
      documentId.startsWith(PREFIX_YEAR) -> addFolder(cursor, documentId, documentId.removePrefix(PREFIX_YEAR))
      documentId.startsWith(PREFIX_MONTH) -> addFolder(cursor, documentId, monthLabel(documentId.removePrefix(PREFIX_MONTH)))
      documentId.startsWith(PREFIX_ALBUM) -> {
        val id = documentId.removePrefix(PREFIX_ALBUM)
        val name = ImmichRepository.queryAlbums().firstOrNull { it.id == id }?.displayName ?: "Album"
        addFolder(cursor, documentId, name)
      }
      documentId.startsWith(PREFIX_PERSON) -> {
        val id = documentId.removePrefix(PREFIX_PERSON)
        val name = ImmichRepository.queryPeople().firstOrNull { it.id == id }?.name ?: "Person"
        addFolder(cursor, documentId, name)
      }
      documentId.startsWith(PREFIX_ASSET) -> {
        val asset = ImmichRepository.queryAsset(documentId.removePrefix(PREFIX_ASSET))
          ?: throw FileNotFoundException("Unknown asset: $documentId")
        addAsset(cursor, asset)
      }
      else -> throw FileNotFoundException("Unknown document: $documentId")
    }
    return cursor
  }

  override fun queryChildDocuments(
    parentDocumentId: String,
    projection: Array<out String>?,
    sortOrder: String?
  ): Cursor {
    val cursor = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
    when {
      parentDocumentId == DOC_ROOT -> {
        addFolder(cursor, DOC_TIMELINE, "Timeline")
        addFolder(cursor, DOC_ALBUMS, "Alben")
        addFolder(cursor, DOC_PEOPLE, "Personen")
      }
      parentDocumentId == DOC_TIMELINE -> {
        ImmichRepository.queryTimelineMonths()
          .map { it.substring(0, 4) }
          .distinct()
          .sortedDescending()
          .forEach { year -> addFolder(cursor, "$PREFIX_YEAR$year", year) }
      }
      parentDocumentId.startsWith(PREFIX_YEAR) -> {
        val year = parentDocumentId.removePrefix(PREFIX_YEAR)
        ImmichRepository.queryTimelineMonths()
          .filter { it.startsWith("$year-") }
          .sortedDescending()
          .forEach { month -> addFolder(cursor, "$PREFIX_MONTH$month", monthLabel(month)) }
      }
      parentDocumentId.startsWith(PREFIX_MONTH) -> {
        ImmichRepository.queryMonthAssets(parentDocumentId.removePrefix(PREFIX_MONTH))
          .forEach { addAsset(cursor, it) }
      }
      parentDocumentId == DOC_ALBUMS -> {
        ImmichRepository.queryAlbums()
          .sortedBy { it.displayName.lowercase(Locale.getDefault()) }
          .forEach { addFolder(cursor, "$PREFIX_ALBUM${it.id}", it.displayName) }
      }
      parentDocumentId.startsWith(PREFIX_ALBUM) -> {
        collectAllPages { token ->
          ImmichRepository.queryAlbumAssets(parentDocumentId.removePrefix(PREFIX_ALBUM), pageToken = token)
        }.forEach { addAsset(cursor, it) }
      }
      parentDocumentId == DOC_PEOPLE -> {
        ImmichRepository.queryPeople()
          .forEach { addFolder(cursor, "$PREFIX_PERSON${it.id}", it.name) }
      }
      parentDocumentId.startsWith(PREFIX_PERSON) -> {
        collectAllPages { token ->
          ImmichRepository.queryPersonAssets(parentDocumentId.removePrefix(PREFIX_PERSON), pageToken = token)
        }.forEach { addAsset(cursor, it) }
      }
      else -> throw FileNotFoundException("Not a folder: $parentDocumentId")
    }
    return cursor
  }

  override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
    if (parentDocumentId == DOC_ROOT) return true
    return when {
      parentDocumentId == DOC_TIMELINE -> documentId.startsWith(PREFIX_YEAR) || documentId.startsWith(PREFIX_MONTH) ||
        documentId.startsWith(PREFIX_ASSET)
      parentDocumentId.startsWith(PREFIX_YEAR) -> documentId.startsWith(PREFIX_MONTH + parentDocumentId.removePrefix(PREFIX_YEAR)) ||
        documentId.startsWith(PREFIX_ASSET)
      parentDocumentId == DOC_ALBUMS -> documentId.startsWith(PREFIX_ALBUM) || documentId.startsWith(PREFIX_ASSET)
      parentDocumentId == DOC_PEOPLE -> documentId.startsWith(PREFIX_PERSON) || documentId.startsWith(PREFIX_ASSET)
      parentDocumentId.startsWith(PREFIX_MONTH) || parentDocumentId.startsWith(PREFIX_ALBUM) ||
        parentDocumentId.startsWith(PREFIX_PERSON) -> documentId.startsWith(PREFIX_ASSET)
      else -> false
    }
  }

  override fun getDocumentType(documentId: String): String =
    if (documentId.startsWith(PREFIX_ASSET)) {
      ImmichRepository.queryAsset(documentId.removePrefix(PREFIX_ASSET))?.mimeType ?: "application/octet-stream"
    } else {
      Document.MIME_TYPE_DIR
    }

  override fun openDocument(
    documentId: String,
    mode: String,
    signal: CancellationSignal?
  ): ParcelFileDescriptor {
    if (!documentId.startsWith(PREFIX_ASSET)) throw FileNotFoundException("Not a file: $documentId")
    if (mode.contains('w')) throw UnsupportedOperationException("Immich documents are read-only")
    val assetId = documentId.removePrefix(PREFIX_ASSET)
    Log.d(TAG, "openDocument: $assetId")
    return ImmichRepository.openMedia(assetId)
      ?: throw FileNotFoundException("Failed to open: $documentId")
  }

  override fun openDocumentThumbnail(
    documentId: String,
    sizeHint: Point,
    signal: CancellationSignal?
  ): AssetFileDescriptor {
    if (!documentId.startsWith(PREFIX_ASSET)) throw FileNotFoundException("No thumbnail: $documentId")
    val fd = ImmichRepository.openPreview(documentId.removePrefix(PREFIX_ASSET), sizeHint)
      ?: throw FileNotFoundException("Failed to load thumbnail: $documentId")
    return AssetFileDescriptor(fd, 0, AssetFileDescriptor.UNKNOWN_LENGTH)
  }

  private fun collectAllPages(fetch: (String?) -> codes.dreaming.cloudmedia.network.QueryResult): List<ImmichAsset> {
    val all = mutableListOf<ImmichAsset>()
    var token: String? = null
    do {
      val result = fetch(token)
      all.addAll(result.assets)
      token = result.nextPageToken
    } while (token != null)
    return all
  }

  private fun addFolder(cursor: MatrixCursor, id: String, name: String) {
    cursor.newRow().apply {
      add(Document.COLUMN_DOCUMENT_ID, id)
      add(Document.COLUMN_MIME_TYPE, Document.MIME_TYPE_DIR)
      add(Document.COLUMN_DISPLAY_NAME, name)
      add(Document.COLUMN_FLAGS, 0)
    }
  }

  private fun addAsset(cursor: MatrixCursor, asset: ImmichAsset) {
    val extension = asset.mimeType.substringAfter('/', "").substringBefore(';')
    cursor.newRow().apply {
      add(Document.COLUMN_DOCUMENT_ID, PREFIX_ASSET + asset.id)
      add(Document.COLUMN_MIME_TYPE, asset.mimeType)
      add(Document.COLUMN_DISPLAY_NAME, asset.originalFileName ?: "${asset.id}.$extension")
      add(Document.COLUMN_LAST_MODIFIED, asset.dateTakenMillis)
      // -1: JPEG size not computed yet; the file picker allows an unknown size.
      add(Document.COLUMN_SIZE, asset.sizeBytes.takeIf { it > 0 })
      add(Document.COLUMN_FLAGS, Document.FLAG_SUPPORTS_THUMBNAIL)
    }
  }

  // "2026-12" -> "Dezember 2026" (in the device language)
  private fun monthLabel(month: String): String {
    val index = month.substring(5, 7).toIntOrNull()?.minus(1) ?: return month
    val name = DateFormatSymbols.getInstance(Locale.getDefault()).months.getOrNull(index) ?: return month
    return "$name ${month.substring(0, 4)}"
  }

  companion object {
    fun authority(context: Context): String = "${context.packageName}.documents"

    // Login and logout add or remove the root, so the file picker has to read the roots again.
    fun notifyRootsChanged(context: Context) {
      context.contentResolver.notifyChange(DocumentsContract.buildRootsUri(authority(context)), null)
    }
  }
}
