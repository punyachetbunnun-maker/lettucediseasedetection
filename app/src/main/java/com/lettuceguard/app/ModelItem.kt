package com.lettuceguard.app

import java.io.Serializable

data class ModelItem(
    val id: String,
    val displayName: String,
    val fileName: String,
    val filePath: String?,
    val isAsset: Boolean,
    val sizeBytes: Long,
    val inputShape: String,
    val outputShape: String,
    val numClasses: Int = 3,
    val addedTimestamp: Long = System.currentTimeMillis()
) : Serializable {

    fun getFormattedSize(): String {
        val mb = sizeBytes / (1024.0 * 1024.0)
        return String.format("%.1f MB", mb)
    }
}
