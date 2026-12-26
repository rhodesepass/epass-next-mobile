package cc.iccmc.epassnext.manager.viewmodel

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import cc.iccmc.epassnext.manager.dispimg.RemoteDispImgStore
import cc.iccmc.epassnext.manager.image.ImageCropper
import cc.iccmc.epassnext.manager.model.DispImgInfo
import cc.iccmc.epassnext.manager.model.MaterialResolution
import cc.iccmc.epassnext.manager.model.TransferProgress
import cc.iccmc.epassnext.manager.ui.FileFailure
import cc.iccmc.epassnext.manager.ui.components.selectedImageName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DispImgViewModel(
    private val application: Application,
) : ViewModel() {
    @Volatile
    private var store: RemoteDispImgStore? = null
    private var currentPeer: JSONObject? = null
    private var refreshGeneration = 0

    private val _images = MutableStateFlow<List<DispImgInfo>>(emptyList())
    val images: StateFlow<List<DispImgInfo>> = _images

    private val _cardMeta = MutableStateFlow<Map<String, RemoteDispImgStore.CardMeta>>(emptyMap())
    val cardMeta: StateFlow<Map<String, RemoteDispImgStore.CardMeta>> = _cardMeta

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading

    private val _isRemoteAvailable = MutableStateFlow(false)
    val isRemoteAvailable: StateFlow<Boolean> = _isRemoteAvailable

    private val _error = MutableStateFlow<FileFailure?>(null)
    val error: StateFlow<FileFailure?> = _error

    private val _activeTransfer = MutableStateFlow<TransferProgress?>(null)
    val activeTransfer: StateFlow<TransferProgress?> = _activeTransfer

    data class Preview(val path: String, val file: File)

    private val _preview = MutableStateFlow<Preview?>(null)
    val preview: StateFlow<Preview?> = _preview

    fun setDevice(peer: JSONObject?) {
        if (peer === currentPeer) return
        currentPeer = peer
        refreshGeneration++
        _error.value = null
        _activeTransfer.value = null
        _preview.value = null
        _isRemoteAvailable.value = peer != null
        if (peer == null) {
            store = null
            _images.value = emptyList()
            _cardMeta.value = emptyMap()
            _isLoading.value = false
            return
        }
        _images.value = emptyList()
        _cardMeta.value = emptyMap()
        store = RemoteDispImgStore(application, peer, application.cacheDir)
        refresh(rescan = false)
    }

    fun refresh(rescan: Boolean = true) {
        val s = store ?: run {
            _images.value = emptyList()
            _cardMeta.value = emptyMap()
            return
        }
        val gen = ++refreshGeneration
        viewModelScope.launch {
            _isLoading.value = true
            _error.value = null
            try {
                val warning = if (rescan) withContext(Dispatchers.IO) { s.rescan() } else null
                val list = withContext(Dispatchers.IO) { s.list() }
                if (s !== store || gen != refreshGeneration) return@launch
                _preview.value = null
                _cardMeta.value = emptyMap()
                _images.value = list
                if (warning != null) _error.value = FileFailure("重扫扩列图", "/dispimg", warning)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (s !== store || gen != refreshGeneration) return@launch
                Log.e(TAG, "Failed to list dispimg", e)
                _error.value = FileFailure("加载扩列图列表", "/dispimg", e.message ?: "无法读取目录")
            } finally {
                if (s === store && gen == refreshGeneration) _isLoading.value = false
            }
        }
    }

    suspend fun loadCardMeta(name: String): FileFailure? {
        if (name in _cardMeta.value) return null
        val s = store ?: return null
        val gen = refreshGeneration
        return try {
            val meta = withContext(Dispatchers.IO) { s.loadCardMeta(name) }
            if (s === store && gen == refreshGeneration) {
                _cardMeta.update { it + (name to meta) }
                _images.update { list ->
                    list.map { if (it.name == name) it.copy(sizeBytes = meta.sizeBytes) else it }
                }
            }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load thumbnail/stat for $name", e)
            if (s === store && gen == refreshGeneration) {
                FileFailure("读取扩列图缩略图", "/dispimg/$name", e.message ?: "无法加载缩略图")
            } else null
        }
    }

    fun onPickerError(e: Exception) {
        _error.value = FileFailure("选择扩列图", "", e.message ?: "无法打开图片选择器")
    }

    /**
     * @param uriContext 必须能访问 [uri] 的 ContentResolver（通常为收到相册/Photo Picker 结果的 Activity，
     * 不能用 Application：系统对 `content://media/picker/...` 的读权限只授予该 Activity）。
     */
    fun addCropped(
        uriContext: Context,
        uri: Uri,
        resolution: MaterialResolution,
        scale: Float,
        xFraction: Float,
        yFraction: Float,
        rotationDegrees: Int = 0,
        fitFullImage: Boolean = false,
    ) {
        val s = store ?: run {
            _error.value = FileFailure("上传扩列图", uri.toString(), "请先连接蓝牙设备后再上传")
            return
        }
        viewModelScope.launch {
            _isLoading.value = true
            _error.value = null
            var targetPath: String? = null
            try {
                val (jpegBytes, thumbBytes) = withContext(Dispatchers.IO) {
                    val base = ImageCropper.load(uriContext, uri)
                    val oriented = if (rotationDegrees == 0) base else {
                        try {
                            ImageCropper.rotate(base, rotationDegrees)
                        } finally {
                            base.bitmap.recycle()
                        }
                    }
                    try {
                        val cropped = ImageCropper.cropBitmap(
                            loaded = oriented,
                            resolution = resolution,
                            scale = scale,
                            xFraction = xFraction,
                            yFraction = yFraction,
                            fitFullImage = fitFullImage,
                        )
                        try {
                            val full = ByteArrayOutputStream().use { out ->
                                check(cropped.compress(Bitmap.CompressFormat.JPEG, 90, out)) { "图片编码失败" }
                                out.toByteArray()
                            }
                            val thumbH = RemoteDispImgStore.MAX_THUMB_SIDE
                            val thumbW = (resolution.width * thumbH + resolution.height / 2) / resolution.height
                            val thumbBmp = Bitmap.createScaledBitmap(cropped, thumbW.coerceAtLeast(1), thumbH, true)
                            val thumb = try {
                                ByteArrayOutputStream().use { out ->
                                    check(thumbBmp.compress(Bitmap.CompressFormat.JPEG, 80, out)) { "缩略图编码失败" }
                                    out.toByteArray()
                                }
                            } finally {
                                if (thumbBmp !== cropped) thumbBmp.recycle()
                            }
                            full to thumb
                        } finally {
                            cropped.recycle()
                        }
                    } finally {
                        oriented.bitmap.recycle()
                    }
                }
                if (s !== store) return@launch
                val name = nextDefaultFileName()
                targetPath = "/dispimg/$name"
                _activeTransfer.value = TransferProgress(name, 0L, jpegBytes.size.toLong(), true)
                val meta = withContext(Dispatchers.IO) {
                    s.upload(name, jpegBytes, thumbBytes) { current, total ->
                        if (s === store) _activeTransfer.value = TransferProgress(name, current, total, true)
                    }
                }
                if (s !== store) return@launch
                // Show the committed item even when the subsequent scan or local cache failed.
                _cardMeta.update { if (meta.thumbFile == null) it - name else it + (name to meta) }
                _images.update { rows ->
                    (rows.filterNot { it.name == name } + DispImgInfo(name, meta.sizeBytes)).sortedBy { it.name }
                }
                meta.warning?.let { _error.value = FileFailure("上传后处理", "/dispimg/$name", it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to upload dispimg from $uri", e)
                if (s !== store) return@launch
                _activeTransfer.value = null
                val sourceName = selectedImageName(uriContext, uri)
                if (s !== store) return@launch
                _error.value = if (targetPath == null) {
                    FileFailure("处理扩列图", sourceName, e.message ?: "无法读取或裁剪图片")
                } else {
                    FileFailure("上传扩列图", "$targetPath\n来源图片：$sourceName", e.message ?: "上传失败")
                }
            } finally {
                if (s === store) {
                    _activeTransfer.value = null
                    _isLoading.value = false
                }
            }
        }
    }

    fun openPreview(name: String) {
        val s = store ?: run {
            _error.value = FileFailure("读取扩列图原图", "/dispimg/$name", "请先连接蓝牙设备")
            return
        }
        if (_isLoading.value || _activeTransfer.value != null) return
        val knownDigest = _cardMeta.value[name]?.digest
        val gen = refreshGeneration
        viewModelScope.launch {
            _isLoading.value = true
            _error.value = null
            try {
                val file = withContext(Dispatchers.IO) {
                    s.fetchFullFile(name, knownDigest) { current, total ->
                        if (s === store) _activeTransfer.value = TransferProgress(name, current, total, false)
                    }
                }
                if (s === store && gen == refreshGeneration) _preview.value = Preview("/dispimg/$name", file)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to preview dispimg $name", e)
                if (s === store) {
                    _error.value = FileFailure("读取扩列图原图", "/dispimg/$name", e.message ?: "无法读取原图")
                }
            } finally {
                if (s === store) {
                    _activeTransfer.value = null
                    _isLoading.value = false
                }
            }
        }
    }

    fun closePreview() {
        _preview.value = null
    }

    fun delete(name: String) {
        val s = store ?: run {
            _error.value = FileFailure("删除扩列图", "/dispimg/$name", "请先连接蓝牙设备")
            return
        }
        viewModelScope.launch {
            _isLoading.value = true
            _error.value = null
            try {
                val known = _cardMeta.value[name]?.digest
                val warning = withContext(Dispatchers.IO) { s.delete(name, known) }
                if (s === store) {
                    refreshGeneration++
                    if (_preview.value?.path == "/dispimg/$name") _preview.value = null
                    warning?.let { _error.value = FileFailure("删除后重扫", "/dispimg/$name", it) }
                    _cardMeta.update { it - name }
                    _images.update { list -> list.filterNot { it.name == name } }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to delete dispimg $name", e)
                if (s === store) {
                    _error.value = FileFailure("删除扩列图", "/dispimg/$name", e.message ?: "无法删除图片")
                }
            } finally {
                if (s === store) _isLoading.value = false
            }
        }
    }

    fun clearError() {
        _error.value = null
    }

    private fun nextDefaultFileName(): String {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val suffix = System.currentTimeMillis() % 1_000_000L
        return "IMG_${ts}_$suffix.jpg"
    }

    class Factory(
        private val application: Application,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return DispImgViewModel(application) as T
        }
    }

    private companion object {
        const val TAG = "DispImgViewModel"
    }
}
