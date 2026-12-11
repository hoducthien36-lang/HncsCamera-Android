package com.hncscam.app.storage

import android.graphics.Bitmap

object PhotoSessionCache {
    private var latestPhoto: Bitmap? = null
    private var latestStyleTag: String = "HNCS"

    @Synchronized
    fun store(photo: Bitmap, styleTag: String) {
        val prev = latestPhoto
        val scale = (3000f / maxOf(photo.width, photo.height)).coerceAtMost(1f)
        latestPhoto = if (scale < 0.99f) {
            Bitmap.createScaledBitmap(
                photo,
                (photo.width * scale).toInt().coerceAtLeast(128),
                (photo.height * scale).toInt().coerceAtLeast(128),
                true
            )
        } else {
            photo.copy(Bitmap.Config.ARGB_8888, false)
        }
        latestStyleTag = styleTag
        if (prev != null && !prev.isRecycled) prev.recycle()
    }

    /** Returns an exclusively owned copy so EnhanceStudioActivity NEVER races with background saves! */
    @Synchronized
    fun obtainOwnedCopy(): Pair<Bitmap, String>? {
        val src = latestPhoto ?: return null
        if (src.isRecycled) return null
        val copy = src.copy(Bitmap.Config.ARGB_8888, false) ?: return null
        return Pair(copy, latestStyleTag)
    }

    @Synchronized
    fun currentStyleTag(): String = latestStyleTag
}
