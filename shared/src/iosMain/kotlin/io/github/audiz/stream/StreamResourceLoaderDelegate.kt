package io.github.audiz.stream

import platform.AVFoundation.AVAssetResourceLoaderDelegateProtocol

/** Удерживает Objective-C делегат и действие отмены всех его запросов. */
class StreamResourceLoaderDelegate(
    val avDelegate: AVAssetResourceLoaderDelegateProtocol,
    private val cancelAction: () -> Unit,
) {
    fun cancelAll() = cancelAction()
}
