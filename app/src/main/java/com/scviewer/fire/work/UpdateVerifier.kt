package com.scviewer.fire.work

import android.content.Context
import android.content.pm.PackageManager
import java.io.File

/** L'APK scaricato deve avere lo stesso package e la stessa firma dell'app installata. */
object UpdateVerifier {
    @Suppress("DEPRECATION")
    fun isTrusted(context: Context, apk: File): Boolean = runCatching {
        val pm = context.packageManager
        val flags = PackageManager.GET_SIGNATURES
        val candidate = pm.getPackageArchiveInfo(apk.absolutePath, flags) ?: return@runCatching false
        val installed = pm.getPackageInfo(context.packageName, flags)
        val offered = candidate.signatures?.toSet().orEmpty()
        candidate.packageName == context.packageName &&
            offered.isNotEmpty() && offered == installed.signatures?.toSet()
    }.getOrDefault(false)
}
