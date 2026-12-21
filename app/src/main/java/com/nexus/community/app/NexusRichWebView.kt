package com.nexus.community.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.AttributeSet
import android.util.Base64
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.webkit.WebView
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import java.io.ByteArrayOutputStream
import kotlin.math.min

/**
 * Custom WebView that explicitly declares image MIME support to Android Gboard / Samsung Keyboard.
 * Permanently eliminates "This app does not support images here" and pipes stickers/GIFs/clipboard
 * photos straight into Nexus JS (`window.__nxReceiveNativeImage`).
 */
class NexusRichWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.webViewStyle
) : WebView(context, attrs, defStyleAttr) {

    @Suppress("DEPRECATION")
    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val baseIc = super.onCreateInputConnection(outAttrs) ?: return null

        EditorInfoCompat.setContentMimeTypes(
            outAttrs,
            arrayOf("image/gif", "image/webp", "image/png", "image/jpeg", "image/*")
        )

        val callback = InputConnectionCompat.OnCommitContentListener { inputContentInfo, flags, _ ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1 &&
                (flags and InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION) != 0
            ) {
                try {
                    inputContentInfo.requestPermission()
                } catch (_: Exception) {
                    return@OnCommitContentListener false
                }
            }

            val contentUri = inputContentInfo.contentUri
            val rawMime = if (inputContentInfo.description.mimeTypeCount > 0) {
                inputContentInfo.description.getMimeType(0)
            } else {
                context.contentResolver.getType(contentUri) ?: "image/png"
            }

            Thread {
                try {
                    // v1.9.32 OOM SHIELD: Strictly cap stream read at 5MB (never loads giant 20MB clipboard photos into RAM!)
                    val maxBytes = 5 * 1024 * 1024
                    val bytes = context.contentResolver.openInputStream(contentUri)?.use { inp ->
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(16384)
                        var total = 0
                        var overflow = false
                        while (true) {
                            val n = inp.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > maxBytes) { overflow = true; break }
                            out.write(buf, 0, n)
                        }
                        if (overflow) null else out.toByteArray()
                    }
                    if (bytes != null && bytes.isNotEmpty()) {
                        var outMime = rawMime.lowercase().replace(Regex("[^a-z0-9/+.-]"), "")
                        if (!outMime.startsWith("image/")) outMime = "image/png"
                        var finalBytes = bytes

                        // Keep animated GIF & WebP stickers intact if <= 650 KB; downsample big static screenshots safely with inSampleSize
                        val isAnimatedFormat = outMime == "image/gif" || outMime == "image/webp"

                        if (!isAnimatedFormat || bytes.size > 650 * 1024) {
                            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                            var sample = 1
                            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
                            while (maxDim / sample > 1560) sample *= 2
                            val decOpts = BitmapFactory.Options().apply { inSampleSize = sample }
                            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decOpts)
                            if (bmp != null) {
                                val maxSide = 780f
                                val scale = min(1f, maxSide / maxOf(bmp.width, bmp.height).toFloat())
                                val target = if (scale < 1f) {
                                    Bitmap.createScaledBitmap(
                                        bmp,
                                        (bmp.width * scale).toInt().coerceAtLeast(1),
                                        (bmp.height * scale).toInt().coerceAtLeast(1),
                                        true
                                    )
                                } else {
                                    bmp
                                }
                                val baos = ByteArrayOutputStream()
                                target.compress(Bitmap.CompressFormat.JPEG, 76, baos)
                                finalBytes = baos.toByteArray()
                                outMime = "image/jpeg"
                                if (target !== bmp) target.recycle()
                                bmp.recycle()
                            }
                        }

                        val b64 = Base64.encodeToString(finalBytes, Base64.NO_WRAP)
                        val dataUrl = "data:$outMime;base64,$b64"
                        val js = "window.__nxReceiveNativeImage && window.__nxReceiveNativeImage('$dataUrl', '$outMime', 'Gboard Sticker');"
                        post {
                            evaluateJavascript(js, null)
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    try {
                        inputContentInfo.releasePermission()
                    } catch (_: Exception) {
                    }
                }
            }.start()

            true
        }

        return InputConnectionCompat.createWrapper(baseIc, outAttrs, callback)
    }
}
