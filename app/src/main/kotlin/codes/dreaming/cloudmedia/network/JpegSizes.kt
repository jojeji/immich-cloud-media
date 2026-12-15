package codes.dreaming.cloudmedia.network

import android.content.Context
import android.util.Log
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val TAG = "JpegSizes"

/**
 * AVIF originals delivered as JPEG.
 *
 * Setups running immich-upload-optimizer with DOWNLOAD_JPG_FROM_AVIF store photos as AVIF and
 * convert them to JPEG (avifdec -q 95) on every download. The picker needs the file size before
 * the JPEG exists, so a server-side job precomputes it and stores it as asset metadata:
 *
 *   key "iuo.jpeg", value {"size": <bytes>, "q": 95}   (or {"error": "..."})
 *
 * With that size known, an AVIF asset is listed as image/jpeg with the JPEG's exact size and a
 * ".jpg" name; the download through the optimizer then matches byte for byte. AVIF assets
 * without a size yet are held back from the photo picker (a wrong size truncates the image)
 * and announced with the next change check once the size shows up.
 *
 * Servers without such metadata are unaffected: lookups come back empty and AVIF assets
 * are listed as before.
 */
object JpegSizes {
  private const val METADATA_KEY = "iuo.jpeg"
  private const val AVIF = "image/avif"
  private const val MISSING = 0L      // no metadata yet: ask again later
  private const val UNSUPPORTED = -1L // conversion failed on the server: keep the AVIF

  private lateinit var cacheFile: File
  private val sizes = ConcurrentHashMap<String, Long>()
  private val pending = ConcurrentHashMap.newKeySet<String>()
  @Volatile private var enabled: Boolean? = null // true once any precomputed size was seen

  fun initialize(context: Context) {
    cacheFile = File(context.filesDir, "jpeg_sizes.txt")
    if (sizes.isNotEmpty()) return
    try {
      if (cacheFile.exists()) cacheFile.forEachLine { line ->
        val parts = line.split(' ')
        if (parts.size == 2) parts[1].toLongOrNull()?.let { sizes[parts[0]] = it }
      }
      if (sizes.values.any { it > 0 }) enabled = true
      Log.d(TAG, "loaded ${sizes.size} cached sizes")
    } catch (e: Exception) {
      Log.e(TAG, "cache load failed", e)
    }
  }

  /**
   * Lists AVIF assets as JPEG where the size is known. With [dropUnknown], AVIF assets whose
   * size is not computed yet are left out (photo picker); otherwise they are kept as JPEG
   * with an unknown size (-1), which the file picker accepts.
   */
  fun apply(assets: List<ImmichAsset>, dropUnknown: Boolean): List<ImmichAsset> {
    val avifIds = assets.filter { it.mimeType == AVIF }.map { it.id }
    if (avifIds.isEmpty()) return assets
    lookup(avifIds.filter { (sizes[it] ?: MISSING) == MISSING })
    // Server without precomputed sizes: leave AVIF as it is.
    if (enabled != true) return assets
    return assets.mapNotNull { asset ->
      if (asset.mimeType != AVIF) return@mapNotNull asset
      when (val size = sizes[asset.id] ?: MISSING) {
        UNSUPPORTED -> asset
        MISSING -> {
          pending.add(asset.id)
          if (dropUnknown) null else asJpeg(asset, -1L)
        }
        else -> {
          pending.remove(asset.id)
          asJpeg(asset, size)
        }
      }
    }
  }

  /** True if sizes arrived for assets held back earlier, so the picker should sync again. */
  fun resolvePending(): Boolean {
    if (pending.isEmpty()) return false
    val batch = pending.take(500)
    lookup(batch)
    val resolved = batch.filter { (sizes[it] ?: MISSING) != MISSING }
    pending.removeAll(resolved.toSet())
    if (resolved.isNotEmpty()) Log.d(TAG, "resolvePending: ${resolved.size} sizes arrived, ${pending.size} still pending")
    return resolved.isNotEmpty()
  }

  private fun asJpeg(asset: ImmichAsset, size: Long): ImmichAsset {
    val name = asset.originalFileName
      ?.removeSuffix(".jpg")
      ?.let { if (it.endsWith(".avif", ignoreCase = true)) it.dropLast(5) + ".jpg" else "$it.jpg" }
    return asset.copy(mimeType = "image/jpeg", sizeBytes = size, originalFileName = name)
  }

  private fun lookup(ids: List<String>) {
    if (ids.isEmpty()) return
    val pool = Executors.newFixedThreadPool(8)
    val found = ConcurrentHashMap<String, Long>()
    try {
      ids.forEach { id -> pool.execute { fetch(id)?.let { found[id] = it } } }
      pool.shutdown()
      pool.awaitTermination(5, TimeUnit.MINUTES)
    } finally {
      pool.shutdownNow()
    }
    if (found.isEmpty()) return
    // Remember that this server has precomputed sizes; until the first one shows up AVIF stays AVIF.
    enabled = true
    sizes.putAll(found)
    try {
      cacheFile.appendText(found.entries.joinToString("") { "${it.key} ${it.value}\n" })
    } catch (e: Exception) {
      Log.e(TAG, "cache write failed", e)
    }
    Log.d(TAG, "lookup: ${found.size} of ${ids.size} sizes found")
  }

  // Size in bytes, UNSUPPORTED for a failed conversion, or null if the server has no entry (yet).
  private fun fetch(assetId: String): Long? {
    val url = ApiClient.buildUrl("/assets/$assetId/metadata/$METADATA_KEY") ?: return null
    return try {
      ApiClient.getClient().newCall(Request.Builder().url(url).get().build()).execute().use { response ->
        if (!response.isSuccessful) return null
        val value = JSONObject(response.body?.string() ?: "{}").optJSONObject("value") ?: return null
        when {
          value.has("size") -> value.optLong("size", MISSING).takeIf { it > 0 }
          value.has("error") -> UNSUPPORTED
          else -> null
        }
      }
    } catch (e: Exception) {
      Log.w(TAG, "fetch $assetId failed: ${e.message}")
      null
    }
  }

  fun clear() {
    sizes.clear()
    pending.clear()
    enabled = null
    if (::cacheFile.isInitialized) cacheFile.delete()
  }
}
