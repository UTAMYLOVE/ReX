package io.github.xeno_hf.rex.ui

import kotlinx.coroutines.launch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSURL
import platform.UIKit.UIApplication
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UIKit.UIStatusBarStyleDarkContent
import platform.UIKit.UIStatusBarStyleLightContent
import platform.UIKit.setStatusBarStyle
import platform.UniformTypeIdentifiers.UTTypeData
import platform.darwin.NSObject
import io.github.xeno_hf.rex.IosGps
import io.github.xeno_hf.rex.readFile
import io.github.xeno_hf.rex.topViewController

private class PickerDelegate(val onPicked: (String?, ByteArray) -> Unit) : NSObject(), UIDocumentPickerDelegateProtocol {
    override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) {
        val url = didPickDocumentsAtURLs.firstOrNull() as? NSURL ?: return
        io.github.xeno_hf.rex.RexIos.repo.scope.launch {
        val access = url.startAccessingSecurityScopedResource()
        try {
            val bytes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { url.path?.let(::readFile) } ?: error("Cannot read file (maximum 128 MiB)")
            onPicked(url.lastPathComponent, bytes)
        } catch (e: Exception) { Toasts.show(e.message ?: "Import failed") }
        finally { if (access) url.stopAccessingSecurityScopedResource() }
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
@Composable
actual fun rememberFilePicker(onPicked: (name: String?, bytes: ByteArray) -> Unit): () -> Unit {
    val delegate = remember { PickerDelegate(onPicked) }
    return {
        val picker = UIDocumentPickerViewController(forOpeningContentTypes = listOf(UTTypeData), asCopy = true)
        picker.delegate = delegate
        topViewController()?.presentViewController(picker, animated = true, completion = null)
    }
}

private class CopyPickerDelegate(val dest: kotlinx.io.files.Path, val onPicked: (String?) -> Unit) : NSObject(), UIDocumentPickerDelegateProtocol {
    @OptIn(ExperimentalForeignApi::class)
    override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) {
        val url = didPickDocumentsAtURLs.firstOrNull() as? NSURL ?: return
        io.github.xeno_hf.rex.RexIos.repo.scope.launch {
            val access = url.startAccessingSecurityScopedResource()
            try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                    val fm = platform.Foundation.NSFileManager.defaultManager
                    val target = dest.toString()
                    fm.removeItemAtPath(target, null)
                    dest.parent?.let { kotlinx.io.files.SystemFileSystem.createDirectories(it) }
                    val src = url.path ?: error("Cannot read file")
                    check(fm.copyItemAtPath(src, target, null)) { "Cannot copy file" }
                }
                onPicked(url.lastPathComponent)
            } catch (e: Exception) { Toasts.show(e.message ?: "Import failed") }
            finally { if (access) url.stopAccessingSecurityScopedResource() }
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
@Composable
actual fun rememberFileCopyPicker(dest: kotlinx.io.files.Path, onPicked: (name: String?) -> Unit): () -> Unit {
    val delegate = remember(dest) { CopyPickerDelegate(dest, onPicked) }
    return {
        val picker = UIDocumentPickerViewController(forOpeningContentTypes = listOf(UTTypeData), asCopy = true)
        picker.delegate = delegate
        topViewController()?.presentViewController(picker, animated = true, completion = null)
    }
}

// iOS 的區網權限由系統在第一次連線時自己問（Info.plist 的 NSLocalNetworkUsageDescription），App 這邊不用做什麼。
@Composable
actual fun rememberLocalNetworkAccess(): LocalNetworkAccess = remember { LocalNetworkAccess(granted = true, request = {}) }

@Composable
actual fun rememberLocationPermission(onResult: () -> Unit): () -> Unit {
    val gps = LocalRepo.current.platform.gps as? IosGps
    return { gps?.requestPermission(onResult) ?: onResult() }
}

@Suppress("DEPRECATION")
@Composable
actual fun PlatformSystemBars(p: RxPalette) {
    // Info.plist：UIViewControllerBasedStatusBarAppearance=NO，才能由這裡統一設定
    UIApplication.sharedApplication.setStatusBarStyle(if (p.light) UIStatusBarStyleDarkContent else UIStatusBarStyleLightContent)
}
