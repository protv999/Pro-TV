package com.mytv.player

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.View
import android.widget.ImageView
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/** Простая загрузка логотипов каналов с кэшем в памяти. */
object Logos {
    private val cache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val failed = HashSet<String>()
    private val pool = Executors.newFixedThreadPool(4)
    private val main = Handler(Looper.getMainLooper())

    /** [fallback] (например, буква названия) виден, пока логотипа нет или он не загрузился. */
    fun load(view: ImageView, url: String, fallback: View? = null) {
        view.tag = url
        fallback?.visibility = View.VISIBLE
        if (url.isEmpty() || url in failed) { view.setImageDrawable(null); return }
        cache.get(url)?.let { view.setImageBitmap(it); fallback?.visibility = View.INVISIBLE; return }
        view.setImageDrawable(null)
        pool.execute {
            val bmp = try { fetch(url) } catch (_: Exception) { null }
            main.post {
                if (bmp == null) failed += url else cache.put(url, bmp)
                if (view.tag == url) {
                    view.setImageBitmap(bmp)
                    if (bmp != null) fallback?.visibility = View.INVISIBLE
                }
            }
        }
    }

    private fun fetch(url: String): Bitmap? {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000
        c.readTimeout = 8000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", "Pro-TV/${BuildConfig.VERSION_NAME} (Android)")
        try {
            if (c.responseCode !in 200..299) return null
            val bytes = c.inputStream.use { it.readBytes() }
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
            var s = 1
            while (o.outWidth / (s * 2) >= 128 && o.outHeight / (s * 2) >= 72) s *= 2
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = s })
        } finally {
            c.disconnect()
        }
    }
}
