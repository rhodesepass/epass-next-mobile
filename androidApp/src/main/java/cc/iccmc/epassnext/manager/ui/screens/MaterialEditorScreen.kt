package cc.iccmc.epassnext.manager.ui.screens

import android.graphics.Bitmap
import cc.iccmc.epassnext.manager.ui.components.ColorPickerDialog
import cc.iccmc.epassnext.manager.ui.components.FloatingError
import cc.iccmc.epassnext.manager.ui.components.FloatingFileError
import cc.iccmc.epassnext.manager.ui.components.colorToHex
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.net.Uri
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn as AndroidOptIn
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.layout
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import cc.iccmc.epassnext.manager.model.LogoPreset
import cc.iccmc.epassnext.manager.material.decodeMark
import cc.iccmc.epassnext.manager.material.pass.AndroidGlyphRasterizer
import cc.iccmc.epassnext.manager.material.pass.C8Assets
import cc.iccmc.epassnext.manager.material.pass.OPINFO_PASS_DURATION_US
import cc.iccmc.epassnext.manager.material.pass.OVERLAY_HEIGHT
import cc.iccmc.epassnext.manager.material.pass.OVERLAY_WIDTH
import cc.iccmc.epassnext.manager.material.pass.OpinfoSession
import cc.iccmc.epassnext.manager.material.pass.PASS_STEP_US
import cc.iccmc.epassnext.manager.material.pass.prepare
import cc.iccmc.epassnext.manager.material.pass.decodeOverlayImages
import cc.iccmc.epassnext.manager.model.MaterialCropCalculator
import cc.iccmc.epassnext.manager.model.MaterialEditorTab
import cc.iccmc.epassnext.manager.model.MaterialResolution
import cc.iccmc.epassnext.manager.model.MaterialVideoInfo
import cc.iccmc.epassnext.manager.model.OperatorClassPreset
import cc.iccmc.epassnext.manager.model.OverlayConfig
import cc.iccmc.epassnext.manager.model.OverlayType
import cc.iccmc.epassnext.manager.model.SegmentTarget
import cc.iccmc.epassnext.manager.model.TransitionConfig
import cc.iccmc.epassnext.manager.model.TransitionType
import cc.iccmc.epassnext.manager.model.VideoSegmentState
import cc.iccmc.epassnext.manager.ui.components.ImageCropDialog
import cc.iccmc.epassnext.manager.viewmodel.MaterialEditorUiState
import cc.iccmc.epassnext.manager.viewmodel.MaterialEditorViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

private typealias CropImage = suspend (Uri, MaterialResolution, Float, Float, Float) -> Uri?

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MaterialEditorScreen(
    viewModel: MaterialEditorViewModel,
    onBack: () -> Unit,
    onCreated: (String) -> Unit
) {
    val state by viewModel.uiState.collectAsState()
    val loopThumbs by viewModel.loopThumbnails.collectAsState()
    val introThumbs by viewModel.introThumbnails.collectAsState()
    val loopPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let { viewModel.onVideoPicked(SegmentTarget.Loop, it) }
    }
    val introPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let { viewModel.onVideoPicked(SegmentTarget.Intro, it) }
    }

    LaunchedEffect(state.createdUuid) {
        state.createdUuid?.let { uuid ->
            viewModel.consumeCreatedUuid()
            onCreated(uuid)
        }
    }

    Scaffold(
        snackbarHost = {
            val error = state.error
            if (error == null) FloatingError(state.notice, viewModel::clearError)
            else FloatingFileError(error.operation, error.path, error.reason, viewModel::clearError)
        },
        topBar = {
            TopAppBar(
                title = { Text("新建素材") },
                navigationIcon = {
                    IconButton(
                        enabled = !state.isExporting,
                        onClick = onBack
                    ) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    TextButton(
                        enabled = state.canExport,
                        onClick = viewModel::createMaterial
                    ) {
                        Text(if (state.isExporting) "生成中..." else "完成")
                    }
                },
                windowInsets = WindowInsets(0, 0, 0, 0)
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surface)
        ) {
            if (state.isLoadingVideo) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            if (state.loop.videoInfo == null) {
                EmptyPicker(
                    onPick = { loopPicker.launch(arrayOf("video/*")) }
                )
            } else {
                EditorBody(
                    state = state,
                    loopThumbs = loopThumbs,
                    introThumbs = introThumbs,
                    player = viewModel.player,
                    onPickLoop = { loopPicker.launch(arrayOf("video/*")) },
                    onPickIntro = { introPicker.launch(arrayOf("video/*")) },
                    onTogglePlayback = viewModel::togglePlayback,
                    onSeek = viewModel::seekTo,
                    onStartChange = viewModel::updateStartMs,
                    onEndChange = viewModel::updateEndMs,
                    onCropScaleChange = viewModel::updateCropScale,
                    onCropPositionChange = viewModel::updateCropPosition,
                    onNameChange = viewModel::updateMaterialName,
                    onDescriptionChange = viewModel::updateMaterialDescription,
                    onTabSelect = viewModel::selectTab,
                    onCancelExport = viewModel::cancelExport,
                    onSetIntroEnabled = viewModel::setIntroEnabled,
                    onUpdateTransitionIn = viewModel::updateTransitionIn,
                    onUpdateTransitionLoop = viewModel::updateTransitionLoop,
                    onUpdateOverlay = viewModel::updateOverlay,
                    cropImage = viewModel::cropMaterialImage,
                )
            }
        }
    }
}

@Composable
private fun EmptyPicker(onPick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = Icons.Default.VideoLibrary,
            contentDescription = null,
            modifier = Modifier.size(72.dp),
            tint = MaterialTheme.colorScheme.primary
        )
        Spacer(Modifier.height(16.dp))
        Text(
            text = "选择循环动画视频开始制作素材",
            style = MaterialTheme.typography.titleMedium
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "循环和入场动画均导出为 720×1280 的 H.265 视频。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(24.dp))
        Button(shape = MaterialTheme.shapes.small, onClick = onPick) {
            Text("选择循环视频")
        }
    }
}

@Composable
private fun EditorBody(
    state: MaterialEditorUiState,
    loopThumbs: List<Bitmap>,
    introThumbs: List<Bitmap>,
    player: ExoPlayer,
    onPickLoop: () -> Unit,
    onPickIntro: () -> Unit,
    onTogglePlayback: () -> Unit,
    onSeek: (Long) -> Unit,
    onStartChange: (SegmentTarget, Long) -> Unit,
    onEndChange: (SegmentTarget, Long) -> Unit,
    onCropScaleChange: (SegmentTarget, Float) -> Unit,
    onCropPositionChange: (SegmentTarget, Float, Float) -> Unit,
    onNameChange: (String) -> Unit,
    onDescriptionChange: (String) -> Unit,
    onTabSelect: (MaterialEditorTab) -> Unit,
    onCancelExport: () -> Unit,
    onSetIntroEnabled: (Boolean) -> Unit,
    onUpdateTransitionIn: (TransitionConfig) -> Unit,
    onUpdateTransitionLoop: (TransitionConfig) -> Unit,
    onUpdateOverlay: (OverlayConfig) -> Unit,
    cropImage: CropImage,
) {
    val target = state.currentTarget
    val segment = state.activeSegment
    val thumbnails = if (target == SegmentTarget.Intro) introThumbs else loopThumbs
    val showSegmentControls = segment.videoInfo != null
    // 导出时隐藏 overlay 预览，避免布局抖动
    val showOverlayPreview = !state.isExporting && (
        state.activeTab == MaterialEditorTab.Trim ||
            state.activeTab == MaterialEditorTab.Overlay
        )

    val density = LocalDensity.current
    val minExtraPx = with(density) { (-140.dp).toPx() }
    val maxExtraPx = with(density) { 360.dp.toPx() }
    var tabExtraPx by remember { mutableStateOf(0f) }
    val tabExtraDp = with(density) { tabExtraPx.toDp() }
    var overlayAnimPreviewNonce by remember { mutableStateOf(0) }

    LaunchedEffect(state.overlay.type) {
        if (state.overlay is OverlayConfig.None) {
            overlayAnimPreviewNonce = 0
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = true)
                .heightIn(min = 180.dp)
                .background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            if (showSegmentControls) {
                PlayerWithCropOverlay(
                    player = player,
                    info = segment.videoInfo!!,
                    segment = segment,
                    overlay = state.overlay.takeIf { showOverlayPreview },
                    materialName = state.materialName,
                    materialDescription = state.materialDescription,
                    isLoopPlaying = state.isPlaying && target == SegmentTarget.Loop,
                    currentLoopOffsetMs = (state.currentPositionMs - segment.startMs).coerceAtLeast(0L),
                    manualAnimNonce = overlayAnimPreviewNonce,
                    enabled = !state.isExporting,
                    onCropScaleChange = { onCropScaleChange(target, it) },
                    onCropPositionChange = { x, y -> onCropPositionChange(target, x, y) },
                )
            } else {
                SegmentPlaceholder(
                    activeTab = state.activeTab,
                    introEnabled = state.introEnabled,
                    onPickIntro = onPickIntro,
                    onEnableIntro = { onSetIntroEnabled(true) },
                    enabled = !state.isExporting,
                )
            }
        }

        if (showSegmentControls) {
            PlaybackBar(
                isPlaying = state.isPlaying,
                currentMs = state.currentPositionMs,
                startMs = segment.startMs,
                endMs = segment.endMs,
                enabled = !state.isExporting,
                onToggle = onTogglePlayback,
            )

            VideoTimeline(
                durationMs = segment.videoInfo!!.durationMs,
                startMs = segment.startMs,
                endMs = segment.endMs,
                currentMs = state.currentPositionMs,
                thumbnails = thumbnails,
                enabled = !state.isExporting,
                onStartChange = { onStartChange(target, it) },
                onEndChange = { onEndChange(target, it) },
                onSeek = onSeek,
            )
        }

        if (state.isExporting) {
            ExportProgress(state, onCancel = onCancelExport)
        }

        TabDragHandle(
            state = when {
                tabExtraPx > 0f -> TabHandleState.Expanded
                tabExtraPx < 0f -> TabHandleState.Collapsed
                else -> TabHandleState.Neutral
            },
            onDrag = { deltaY ->
                tabExtraPx = (tabExtraPx - deltaY).coerceIn(minExtraPx, maxExtraPx)
            },
            onDoubleTap = {
                tabExtraPx = when {
                    tabExtraPx > 0f -> 0f
                    tabExtraPx < 0f -> 0f
                    else -> maxExtraPx
                }
            },
        )

        EditorTabs(
            selected = state.activeTab,
            onSelect = onTabSelect,
        )

        TabContent(
            state = state,
            extraHeightDp = tabExtraDp,
            overlayAnimPreviewNonce = overlayAnimPreviewNonce,
            onToggleOverlayAnimPreview = {
                overlayAnimPreviewNonce = if (overlayAnimPreviewNonce == 0) 1 else 0
            },
            onRestartOverlayAnimPreview = {
                overlayAnimPreviewNonce = if (overlayAnimPreviewNonce <= 0) 1 else overlayAnimPreviewNonce + 1
            },
            onPickLoop = onPickLoop,
            onPickIntro = onPickIntro,
            onNameChange = onNameChange,
            onDescriptionChange = onDescriptionChange,
            onSetIntroEnabled = onSetIntroEnabled,
            onUpdateTransitionIn = onUpdateTransitionIn,
            onUpdateTransitionLoop = onUpdateTransitionLoop,
            onUpdateOverlay = onUpdateOverlay,
            cropImage = cropImage,
        )
    }
}

private enum class TabHandleState { Collapsed, Neutral, Expanded }

@Composable
private fun TabDragHandle(
    state: TabHandleState,
    onDrag: (Float) -> Unit,
    onDoubleTap: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f))
            .height(20.dp)
            .pointerInput(Unit) {
                detectVerticalDragGestures { _, deltaY -> onDrag(deltaY) }
            }
            .pointerInput(Unit) {
                detectTapGestures(onDoubleTap = { onDoubleTap() })
            },
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .width(48.dp)
                .height(4.dp)
                .clip(MaterialTheme.shapes.small)
                .background(
                    when (state) {
                        TabHandleState.Expanded -> MaterialTheme.colorScheme.primary
                        TabHandleState.Collapsed -> MaterialTheme.colorScheme.secondary
                        TabHandleState.Neutral -> MaterialTheme.colorScheme.outline
                    }
                )
        )
    }
}

@Composable
private fun SegmentPlaceholder(
    activeTab: MaterialEditorTab,
    introEnabled: Boolean,
    onPickIntro: () -> Unit,
    onEnableIntro: () -> Unit,
    enabled: Boolean,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        when (activeTab) {
            MaterialEditorTab.Intro -> {
                if (!introEnabled) {
                    Text(
                        text = "入场动画未启用",
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "启用后可单独编辑入场视频，并写入 intro 段。",
                        color = Color.White.copy(alpha = 0.7f),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(shape = MaterialTheme.shapes.small, onClick = onEnableIntro, enabled = enabled) {
                        Text("启用入场动画")
                    }
                } else {
                    Text(
                        text = "请选择入场视频",
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(shape = MaterialTheme.shapes.small, onClick = onPickIntro, enabled = enabled) {
                        Text("选择视频")
                    }
                }
            }
            else -> {
                Text(
                    text = "暂无预览",
                    color = Color.White,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }
    }
}

@AndroidOptIn(UnstableApi::class)
@Composable
private fun PlayerWithCropOverlay(
    player: ExoPlayer,
    info: MaterialVideoInfo,
    segment: VideoSegmentState,
    overlay: OverlayConfig?,
    materialName: String,
    materialDescription: String,
    isLoopPlaying: Boolean,
    currentLoopOffsetMs: Long,
    manualAnimNonce: Int,
    enabled: Boolean,
    onCropScaleChange: (Float) -> Unit,
    onCropPositionChange: (Float, Float) -> Unit,
) {
    BoxWithConstraints(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        val containerWidthPx = with(LocalDensity.current) { maxWidth.toPx() }
        val containerHeightPx = with(LocalDensity.current) { maxHeight.toPx() }
        val videoRect = remember(containerWidthPx, containerHeightPx, info.width, info.height) {
            fitRect(containerWidthPx, containerHeightPx, info.width, info.height)
        }

        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    this.player = player
                }
            },
            update = { view ->
                view.player = player
            },
            modifier = Modifier.fillMaxSize()
        )

        val scaleState = rememberUpdatedState(segment.cropScale)
        val xState = rememberUpdatedState(segment.cropX)
        val yState = rememberUpdatedState(segment.cropY)

        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(
                    if (enabled) Modifier.pointerInput(info, videoRect) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            val currentScale = scaleState.value
                            val newScale = (currentScale * zoom).coerceIn(0.25f, 1f)

                            val maxCrop = MaterialCropCalculator.calculate(
                                sourceWidth = info.width,
                                sourceHeight = info.height,
                                scale = newScale,
                                xFraction = xState.value,
                                yFraction = yState.value,
                            )
                            val maxLeft = (info.width - maxCrop.width).coerceAtLeast(1f)
                            val maxTop = (info.height - maxCrop.height).coerceAtLeast(1f)

                            val sourceDx = pan.x * info.width / videoRect.width.coerceAtLeast(1f)
                            val sourceDy = pan.y * info.height / videoRect.height.coerceAtLeast(1f)

                            val nextLeft = (maxCrop.left + sourceDx).coerceIn(0f, maxLeft)
                            val nextTop = (maxCrop.top + sourceDy).coerceIn(0f, maxTop)

                            val nextX = nextLeft / maxLeft
                            val nextY = nextTop / maxTop

                            if (newScale != currentScale) onCropScaleChange(newScale)
                            onCropPositionChange(nextX, nextY)
                        }
                    } else Modifier
                )
        ) {
            val crop = MaterialCropCalculator.calculate(
                sourceWidth = info.width,
                sourceHeight = info.height,
                scale = segment.cropScale,
                xFraction = segment.cropX,
                yFraction = segment.cropY,
            )
            val scaleX = videoRect.width / info.width
            val scaleY = videoRect.height / info.height
            val cropPxLeft = videoRect.left + crop.left * scaleX
            val cropPxTop = videoRect.top + crop.top * scaleY
            val cropPxWidth = crop.width * scaleX
            val cropPxHeight = crop.height * scaleY

            // overlay 叠加：用固定 measure 大小 + graphicsLayer translate 平移到 crop 区域；
            // measure 阶段强制 layout 大小为 0，避免影响兄弟元素和 player view 的测量，
            // 也避免 isExporting / 父容器尺寸变化时 overlay 抖动。
            if (overlay != null && overlay !is OverlayConfig.None &&
                cropPxWidth > 1f && cropPxHeight > 1f
            ) {
                val overlayWidthInt = cropPxWidth.toInt().coerceAtLeast(1)
                val overlayHeightInt = cropPxHeight.toInt().coerceAtLeast(1)
                Box(
                    modifier = Modifier
                        .layout { measurable, _ ->
                            val constraints = androidx.compose.ui.unit.Constraints.fixed(
                                overlayWidthInt,
                                overlayHeightInt,
                            )
                            val placeable = measurable.measure(constraints)
                            layout(0, 0) { placeable.place(0, 0) }
                        }
                        .graphicsLayer {
                            translationX = cropPxLeft
                            translationY = cropPxTop
                            transformOrigin = TransformOrigin(0f, 0f)
                        }
                ) {
                    OverlayPreview(
                        overlay = overlay,
                        materialName = materialName,
                        materialDescription = materialDescription,
                        isLoopPlaying = isLoopPlaying,
                        currentLoopOffsetMs = currentLoopOffsetMs,
                        manualAnimNonce = manualAnimNonce,
                    )
                }
            }

            Canvas(modifier = Modifier.fillMaxSize()) {
                val dim = Color(0x99000000)
                drawRect(dim, Offset(0f, 0f), Size(size.width, cropPxTop))
                drawRect(
                    dim,
                    Offset(0f, cropPxTop + cropPxHeight),
                    Size(size.width, size.height - cropPxTop - cropPxHeight)
                )
                drawRect(dim, Offset(0f, cropPxTop), Size(cropPxLeft, cropPxHeight))
                drawRect(
                    dim,
                    Offset(cropPxLeft + cropPxWidth, cropPxTop),
                    Size(size.width - cropPxLeft - cropPxWidth, cropPxHeight)
                )

                val stroke = Stroke(width = 3.dp.toPx())
                drawRect(
                    color = Color(0xFFFFC107),
                    topLeft = Offset(cropPxLeft, cropPxTop),
                    size = Size(cropPxWidth, cropPxHeight),
                    style = stroke,
                )

                val gridColor = Color(0x66FFFFFF)
                val gridStrokePx = 1.dp.toPx()
                for (i in 1..2) {
                    val gx = cropPxLeft + cropPxWidth * i / 3f
                    drawLine(
                        gridColor,
                        Offset(gx, cropPxTop),
                        Offset(gx, cropPxTop + cropPxHeight),
                        gridStrokePx
                    )
                    val gy = cropPxTop + cropPxHeight * i / 3f
                    drawLine(
                        gridColor,
                        Offset(cropPxLeft, gy),
                        Offset(cropPxLeft + cropPxWidth, gy),
                        gridStrokePx
                    )
                }

                val handleSize = 10.dp.toPx()
                val handleStroke = 3.dp.toPx()
                drawHandle(cropPxLeft, cropPxTop, handleSize, handleStroke, corner = 0)
                drawHandle(cropPxLeft + cropPxWidth, cropPxTop, handleSize, handleStroke, corner = 1)
                drawHandle(cropPxLeft, cropPxTop + cropPxHeight, handleSize, handleStroke, corner = 2)
                drawHandle(
                    cropPxLeft + cropPxWidth, cropPxTop + cropPxHeight,
                    handleSize, handleStroke, corner = 3
                )
            }
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawHandle(
    x: Float,
    y: Float,
    size: Float,
    strokeWidth: Float,
    corner: Int,
) {
    val color = Color(0xFFFFC107)
    val (sx, sy) = when (corner) {
        0 -> Pair(1f, 1f)
        1 -> Pair(-1f, 1f)
        2 -> Pair(1f, -1f)
        else -> Pair(-1f, -1f)
    }
    drawLine(color, Offset(x, y), Offset(x + size * sx, y), strokeWidth)
    drawLine(color, Offset(x, y), Offset(x, y + size * sy), strokeWidth)
}

private fun OverlayConfig.appearTimeUs(): Long = when (this) {
    is OverlayConfig.None -> 0L
    is OverlayConfig.Image -> appearTimeMs.coerceAtLeast(1L) * 1000L
    is OverlayConfig.Arknights -> appearTimeMs.coerceAtLeast(1L) * 1000L
    is OverlayConfig.Profile -> appearTimeMs.coerceAtLeast(1L) * 1000L
}

private fun OverlayConfig.restingElapsedUs(): Long = when (this) {
    is OverlayConfig.Image -> durationMs.coerceAtLeast(1L) * 1000L
    else -> OPINFO_PASS_DURATION_US
}

private fun OverlayConfig.quantizeElapsedUs(elapsedUs: Long): Long {
    val step = if (this is OverlayConfig.Image) 20_000L else PASS_STEP_US
    return (elapsedUs.coerceAtLeast(0L) / step) * step
}

@Composable
private fun OverlayPreview(
    overlay: OverlayConfig,
    materialName: String,
    materialDescription: String,
    isLoopPlaying: Boolean,
    currentLoopOffsetMs: Long,
    manualAnimNonce: Int,
) {
    if (overlay is OverlayConfig.None) return

    val context = LocalContext.current
    val rasterizer = remember(context) { AndroidGlyphRasterizer(context.assets) }
    val session = remember { OpinfoSession() }
    val mutex = remember { Mutex() }
    val bitmap = remember {
        Bitmap.createBitmap(OVERLAY_WIDTH, OVERLAY_HEIGHT, Bitmap.Config.ARGB_8888)
    }
    val drawPaint = remember { Paint(Paint.FILTER_BITMAP_FLAG) }
    val dstRect = remember { android.graphics.RectF() }

    var preparedGen by remember { mutableStateOf(0) }
    var frameTick by remember { mutableStateOf(0) }
    var visible by remember { mutableStateOf(false) }
    var offsetY by remember { mutableStateOf(0) }

    val latestOverlay by rememberUpdatedState(overlay)
    val latestOffsetMs by rememberUpdatedState(currentLoopOffsetMs)

    suspend fun renderAt(targetElapsedUs: Long?) {
        if (targetElapsedUs == null) {
            visible = false
            return
        }
        val res = withContext(Dispatchers.Default) {
            mutex.withLock {
                val r = session.render(targetElapsedUs)
                if (r.visible) {
                    bitmap.setPixels(session.argb32, 0, OVERLAY_WIDTH, 0, 0, OVERLAY_WIDTH, OVERLAY_HEIGHT)
                }
                r
            }
        }
        visible = res.visible
        offsetY = res.offsetY
        if (res.visible) {
            frameTick++
        }
    }

    LaunchedEffect(overlay, materialName, materialDescription) {
        withContext(Dispatchers.Default) {
            val c8Assets = C8Assets.fromAssetManager(context.assets)
            val decoded = decodeOverlayImages(context, overlay)
            mutex.withLock {
                session.prepare(
                    overlay = overlay,
                    materialName = materialName,
                    materialDescription = materialDescription,
                    images = decoded,
                    c8Assets = c8Assets,
                    glyphRasterizer = rasterizer,
                )
            }
        }
        preparedGen++
    }

    LaunchedEffect(preparedGen, isLoopPlaying, manualAnimNonce) {
        if (preparedGen == 0) return@LaunchedEffect
        if (!isLoopPlaying && manualAnimNonce <= 0) {
            renderAt(latestOverlay.restingElapsedUs())
            return@LaunchedEffect
        }

        val startMonoNs = SystemClock.elapsedRealtimeNanos()
        val initialVirtualUs = if (isLoopPlaying) latestOffsetMs * 1000L else latestOverlay.appearTimeUs()
        var lastQuantizedUs = Long.MIN_VALUE

        while (true) {
            withFrameNanos { }
            val wallElapsedUs = ((SystemClock.elapsedRealtimeNanos() - startMonoNs) / 1_000L).coerceAtLeast(0L)
            val virtualLoopUs = initialVirtualUs + wallElapsedUs
            val ov = latestOverlay
            val appearUs = ov.appearTimeUs()
            if (virtualLoopUs < appearUs) {
                if (lastQuantizedUs != -1L) {
                    lastQuantizedUs = -1L
                    renderAt(null)
                }
            } else {
                val q = ov.quantizeElapsedUs(virtualLoopUs - appearUs)
                if (q != lastQuantizedUs) {
                    lastQuantizedUs = q
                    renderAt(q)
                }
            }
        }
    }

    if (!visible || frameTick == 0) return

    Canvas(modifier = Modifier.fillMaxSize()) {
        // 读取 frameTick 驱动重绘，复用同一张 720×1280 ARGB_8888 位图避免逐帧分配
        if (frameTick <= 0) return@Canvas
        val topPx = size.height * (offsetY.toFloat() / OVERLAY_HEIGHT.toFloat())
        drawIntoCanvas { canvas ->
            val native = canvas.nativeCanvas
            native.save()
            native.clipRect(0f, 0f, size.width, size.height)
            dstRect.set(0f, topPx, size.width, topPx + size.height)
            native.drawBitmap(bitmap, null, dstRect, drawPaint)
            native.restore()
        }
    }
}

@Composable
private fun PlaybackBar(
    isPlaying: Boolean,
    currentMs: Long,
    startMs: Long,
    endMs: Long,
    enabled: Boolean,
    onToggle: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(
            onClick = onToggle,
            enabled = enabled,
            modifier = Modifier.size(36.dp),
        ) {
            Icon(
                imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                contentDescription = if (isPlaying) "暂停" else "播放"
            )
        }
        Spacer(Modifier.width(6.dp))
        val rel = (currentMs - startMs).coerceAtLeast(0L)
        val len = (endMs - startMs).coerceAtLeast(0L)
        Text(
            text = "${formatDuration(rel)} / ${formatDuration(len)}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun VideoTimeline(
    durationMs: Long,
    startMs: Long,
    endMs: Long,
    currentMs: Long,
    thumbnails: List<Bitmap>,
    enabled: Boolean,
    onStartChange: (Long) -> Unit,
    onEndChange: (Long) -> Unit,
    onSeek: (Long) -> Unit,
) {
    val handlePad = 12.dp
    val timelineHeight = 44.dp

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 2.dp)
            .height(timelineHeight)
    ) {
        val totalWidthPx = with(LocalDensity.current) { maxWidth.toPx() }
        val handlePadPx = with(LocalDensity.current) { handlePad.toPx() }
        val trackWidthPx = (totalWidthPx - handlePadPx * 2).coerceAtLeast(1f)
        val safeDuration = durationMs.coerceAtLeast(1L).toFloat()

        Box(
            modifier = Modifier
                .padding(horizontal = handlePad)
                .fillMaxHeight()
                .fillMaxWidth()
                .background(Color(0xFF1A1A1A))
        ) {
            ThumbnailStrip(thumbnails = thumbnails)
        }

        val startMsState = rememberUpdatedState(startMs)
        val endMsState = rememberUpdatedState(endMs)

        Canvas(modifier = Modifier.fillMaxSize()) {
            val leftX = handlePadPx + trackWidthPx * startMs / safeDuration
            val rightX = handlePadPx + trackWidthPx * endMs / safeDuration
            val playX = handlePadPx + trackWidthPx * currentMs.coerceIn(0L, durationMs) / safeDuration

            val dim = Color(0xCC000000)
            drawRect(dim, Offset(handlePadPx, 0f), Size((leftX - handlePadPx).coerceAtLeast(0f), size.height))
            drawRect(
                dim,
                Offset(rightX, 0f),
                Size((handlePadPx + trackWidthPx - rightX).coerceAtLeast(0f), size.height)
            )

            val accent = Color(0xFFFFC107)
            val borderStroke = 2.dp.toPx()
            drawRect(
                color = accent,
                topLeft = Offset(leftX, 0f),
                size = Size((rightX - leftX).coerceAtLeast(0f), size.height),
                style = Stroke(width = borderStroke)
            )

            val handleWidth = 6.dp.toPx()
            drawRect(accent, Offset(leftX - handleWidth, 0f), Size(handleWidth, size.height))
            drawRect(accent, Offset(rightX, 0f), Size(handleWidth, size.height))

            drawLine(
                color = Color.White,
                start = Offset(playX, 0f),
                end = Offset(playX, size.height),
                strokeWidth = 2.dp.toPx()
            )
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(
                    if (enabled) Modifier.pointerInput(durationMs) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val touchSlop = 18.dp.toPx()
                            val startX = handlePadPx + trackWidthPx * startMsState.value / safeDuration
                            val endX = handlePadPx + trackWidthPx * endMsState.value / safeDuration
                            val mode = when {
                                abs(down.position.x - startX) <= touchSlop -> TimelineMode.Start
                                abs(down.position.x - endX) <= touchSlop -> TimelineMode.End
                                else -> TimelineMode.Seek
                            }
                            if (mode == TimelineMode.Seek) {
                                val ms = positionToMs(down.position.x, handlePadPx, trackWidthPx, safeDuration)
                                onSeek(ms)
                            }
                            down.consume()
                            drag(down.id) { change: PointerInputChange ->
                                change.consume()
                                when (mode) {
                                    TimelineMode.Start -> {
                                        val ms = positionToMs(change.position.x, handlePadPx, trackWidthPx, safeDuration)
                                        onStartChange(ms)
                                    }
                                    TimelineMode.End -> {
                                        val ms = positionToMs(change.position.x, handlePadPx, trackWidthPx, safeDuration)
                                        onEndChange(ms)
                                    }
                                    TimelineMode.Seek -> {
                                        val delta = change.positionChange().x
                                        if (abs(delta) > 0.5f) {
                                            val ms = positionToMs(change.position.x, handlePadPx, trackWidthPx, safeDuration)
                                            onSeek(ms)
                                        }
                                    }
                                }
                            }
                        }
                    } else Modifier
                )
        )
    }
}

private fun positionToMs(x: Float, handlePadPx: Float, trackWidthPx: Float, safeDuration: Float): Long {
    val clamped = ((x - handlePadPx) / trackWidthPx).coerceIn(0f, 1f)
    return (clamped * safeDuration).roundToLong()
}

@Composable
private fun ThumbnailStrip(thumbnails: List<Bitmap>) {
    if (thumbnails.isEmpty()) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "正在生成缩略图...",
                style = MaterialTheme.typography.bodySmall,
                color = Color.White.copy(alpha = 0.6f)
            )
        }
        return
    }
    Row(modifier = Modifier.fillMaxSize()) {
        thumbnails.forEach { bmp ->
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            )
        }
    }
}

@Composable
private fun ExportProgress(
    state: MaterialEditorUiState,
    onCancel: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        LinearProgressIndicator(
            progress = { state.exportProgress },
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "${state.exportStage ?: "导出中"} ${(state.exportProgress * 100).toInt()}%",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            TextButton(onClick = onCancel) {
                Text("取消")
            }
        }
    }
}

@Composable
private fun EditorTabs(
    selected: MaterialEditorTab,
    onSelect: (MaterialEditorTab) -> Unit,
) {
    val tabs = MaterialEditorTab.values().toList()
    TabRow(
        selectedTabIndex = tabs.indexOf(selected),
        modifier = Modifier.fillMaxWidth()
    ) {
        tabs.forEach { tab ->
            Tab(
                selected = tab == selected,
                onClick = { onSelect(tab) },
                text = { Text(tab.title) }
            )
        }
    }
}

@Composable
private fun TabContent(
    state: MaterialEditorUiState,
    extraHeightDp: Dp,
    overlayAnimPreviewNonce: Int,
    onToggleOverlayAnimPreview: () -> Unit,
    onRestartOverlayAnimPreview: () -> Unit,
    onPickLoop: () -> Unit,
    onPickIntro: () -> Unit,
    onNameChange: (String) -> Unit,
    onDescriptionChange: (String) -> Unit,
    onSetIntroEnabled: (Boolean) -> Unit,
    onUpdateTransitionIn: (TransitionConfig) -> Unit,
    onUpdateTransitionLoop: (TransitionConfig) -> Unit,
    onUpdateOverlay: (OverlayConfig) -> Unit,
    cropImage: CropImage,
) {
    val minTabH = (160.dp + extraHeightDp).coerceAtLeast(56.dp)
    val maxTabH = (360.dp + extraHeightDp).coerceAtLeast(minTabH)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = minTabH, max = maxTabH)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        when (state.activeTab) {
            MaterialEditorTab.Trim -> TrimTabContent(
                state = state,
                onPickLoop = onPickLoop,
                onNameChange = onNameChange,
                onDescriptionChange = onDescriptionChange,
            )
            MaterialEditorTab.Intro -> IntroTabContent(
                state = state,
                onPickIntro = onPickIntro,
                onSetIntroEnabled = onSetIntroEnabled,
            )
            MaterialEditorTab.Transition -> TransitionTabContent(
                transitionIn = state.transitionIn,
                transitionLoop = state.transitionLoop,
                transitionLoopEnabled = state.introEnabled,
                isExporting = state.isExporting,
                resolution = MaterialResolution.R720,
                cropImage = cropImage,
                onUpdateTransitionIn = onUpdateTransitionIn,
                onUpdateTransitionLoop = onUpdateTransitionLoop,
            )
            MaterialEditorTab.Overlay -> OverlayTabContent(
                overlay = state.overlay,
                isExporting = state.isExporting,
                animPreviewActive = overlayAnimPreviewNonce > 0,
                onToggleAnimPreview = onToggleOverlayAnimPreview,
                onRestartAnimPreview = onRestartOverlayAnimPreview,
                resolution = MaterialResolution.R720,
                cropImage = cropImage,
                onUpdateOverlay = onUpdateOverlay,
            )
        }
    }
}

@Composable
private fun TrimTabContent(
    state: MaterialEditorUiState,
    onPickLoop: () -> Unit,
    onNameChange: (String) -> Unit,
    onDescriptionChange: (String) -> Unit,
) {
    val info = state.loop.videoInfo ?: return
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        OutlinedTextField(
            value = state.materialName,
            onValueChange = onNameChange,
            label = { Text("素材名称") },
            enabled = !state.isExporting,
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = state.materialDescription,
            onValueChange = onDescriptionChange,
            label = { Text("素材描述（可选，最多两行，支持 \\n 强制换行）") },
            enabled = !state.isExporting,
            minLines = 2,
            maxLines = 3,
            modifier = Modifier.fillMaxWidth()
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "源 ${info.width}×${info.height}，总时长 ${formatDuration(info.durationMs)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                val crop = state.loop.cropRect
                if (crop != null) {
                    Text(
                        text = "裁切 ${crop.width.toInt()}×${crop.height.toInt()} → H.265 · 720×1280",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    text = "选区 ${formatDuration(state.loop.startMs)} - ${formatDuration(state.loop.endMs)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            OutlinedButton(
                shape = MaterialTheme.shapes.small,
                enabled = !state.isExporting,
                onClick = onPickLoop
            ) {
                Text("更换视频")
            }
        }
    }
}

@Composable
private fun IntroTabContent(
    state: MaterialEditorUiState,
    onPickIntro: () -> Unit,
    onSetIntroEnabled: (Boolean) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("启用入场动画", style = MaterialTheme.typography.titleSmall)
                Text(
                    "启用后会在 epconfig.json 写入 intro 段，并单独导出 intro.mp4。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = state.introEnabled,
                onCheckedChange = onSetIntroEnabled,
                enabled = !state.isExporting,
            )
        }

        if (state.introEnabled) {
            val info = state.intro.videoInfo
            if (info == null) {
                Button(
                    shape = MaterialTheme.shapes.small,
                    enabled = !state.isExporting,
                    onClick = onPickIntro,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("选择入场视频")
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "源 ${info.width}×${info.height}，总时长 ${formatDuration(info.durationMs)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    val crop = state.intro.cropRect
                    if (crop != null) {
                        Text(
                            "裁切 ${crop.width.toInt()}×${crop.height.toInt()}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    val len = (state.intro.endMs - state.intro.startMs).coerceAtLeast(0L)
                    Text(
                        "入场时长 ${formatDuration(len)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedButton(
                        shape = MaterialTheme.shapes.small,
                        enabled = !state.isExporting,
                        onClick = onPickIntro,
                    ) {
                        Text("更换入场视频")
                    }
                }
            }
        }
    }
}

@Composable
private fun TransitionTabContent(
    transitionIn: TransitionConfig,
    transitionLoop: TransitionConfig,
    transitionLoopEnabled: Boolean,
    isExporting: Boolean,
    resolution: MaterialResolution,
    cropImage: CropImage,
    onUpdateTransitionIn: (TransitionConfig) -> Unit,
    onUpdateTransitionLoop: (TransitionConfig) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        TransitionCard(
            title = "transition_in · 进入素材过渡",
            config = transitionIn,
            enabled = !isExporting,
            resolution = resolution,
            cropImage = cropImage,
            onChange = onUpdateTransitionIn,
        )
        TransitionCard(
            title = "transition_loop · 入场→循环过渡",
            config = transitionLoop,
            enabled = !isExporting && transitionLoopEnabled,
            disabledHint = if (!transitionLoopEnabled) "需先在「入场」Tab 启用入场动画后生效" else null,
            resolution = resolution,
            cropImage = cropImage,
            onChange = onUpdateTransitionLoop,
        )
    }
}

@Composable
private fun TransitionCard(
    title: String,
    config: TransitionConfig,
    enabled: Boolean,
    disabledHint: String? = null,
    resolution: MaterialResolution,
    cropImage: CropImage,
    onChange: (TransitionConfig) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var pendingCropUri by remember { mutableStateOf<Uri?>(null) }
    val imagePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        pendingCropUri = uri
    }

    pendingCropUri?.let { src ->
        ImageCropDialog(
            sourceUri = src,
            initialResolution = resolution,
            allowResolutionChange = false,
            onDismiss = { pendingCropUri = null },
            onConfirm = { res, scale, x, y ->
                pendingCropUri = null
                scope.launch {
                    cropImage(src, res, scale, x, y)?.let { onChange(config.copy(imageUri = it)) }
                }
            },
        )
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            if (disabledHint != null) {
                Text(
                    disabledHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
            TransitionTypeChips(
                selected = config.type,
                enabled = enabled,
                onSelect = { onChange(config.copy(type = it)) },
            )
            if (config.type != TransitionType.None) {
                DurationField(
                    label = "过渡时长 (ms，每步)",
                    ms = config.durationMs,
                    enabled = enabled,
                    helper = "建议 ≥300 ms",
                    onChange = { onChange(config.copy(durationMs = it)) },
                )
                ImagePickerRow(
                    label = "过渡图片（可选）",
                    uri = config.imageUri,
                    enabled = enabled,
                    onPick = { imagePicker.launch(arrayOf("image/*")) },
                    onClear = { onChange(config.copy(imageUri = null)) },
                )
                ColorField(
                    label = "背景颜色",
                    color = config.backgroundColor,
                    enabled = enabled,
                    onChange = { onChange(config.copy(backgroundColor = it)) },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TransitionTypeChips(
    selected: TransitionType,
    enabled: Boolean,
    onSelect: (TransitionType) -> Unit,
) {
    val items = TransitionType.values().toList()
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        items.forEachIndexed { index, type ->
            SegmentedButton(
                selected = type == selected,
                onClick = { if (enabled) onSelect(type) },
                shape = SegmentedButtonDefaults.itemShape(index, items.size),
                enabled = enabled,
            ) {
                Text(type.title)
            }
        }
    }
}

@Composable
private fun OverlayTabContent(
    overlay: OverlayConfig,
    isExporting: Boolean,
    animPreviewActive: Boolean,
    onToggleAnimPreview: () -> Unit,
    onRestartAnimPreview: () -> Unit,
    resolution: MaterialResolution,
    cropImage: CropImage,
    onUpdateOverlay: (OverlayConfig) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        OverlayTypeMenu(
            selected = overlay.type,
            enabled = !isExporting,
            onSelect = { newType ->
                val next = when (newType) {
                    OverlayType.None -> OverlayConfig.None
                    OverlayType.Image -> (overlay as? OverlayConfig.Image) ?: OverlayConfig.Image()
                    OverlayType.Arknights -> OverlayConfig.Arknights()
                    else -> if (overlay is OverlayConfig.Profile && overlay.type.labels.isNotEmpty() && newType.labels.isNotEmpty()) {
                        overlay.copy(type = newType, color = if (overlay.color == overlay.type.accent) newType.accent else overlay.color)
                    } else OverlayConfig.Profile(newType)
                }
                onUpdateOverlay(next)
            },
        )

        if (overlay !is OverlayConfig.None) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(
                    shape = MaterialTheme.shapes.small,
                    onClick = onToggleAnimPreview,
                    enabled = !isExporting,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = if (animPreviewActive) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(if (animPreviewActive) "静止终态" else "预览入场与待机动画")
                }
                if (animPreviewActive) {
                    IconButton(onClick = onRestartAnimPreview, enabled = !isExporting) {
                        Icon(Icons.Default.Refresh, contentDescription = "重播动画")
                    }
                }
            }
        }

        when (overlay) {
            is OverlayConfig.None -> {
                Text(
                    "未配置叠加 UI。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            is OverlayConfig.Image -> OverlayImageForm(
                config = overlay,
                isExporting = isExporting,
                resolution = resolution,
                cropImage = cropImage,
                onChange = onUpdateOverlay,
            )
            is OverlayConfig.Profile -> ProfileForm(overlay, !isExporting, cropImage, onUpdateOverlay)
            is OverlayConfig.Arknights -> OverlayArknightsForm(
                config = overlay,
                isExporting = isExporting,
                onChange = onUpdateOverlay,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OverlayTypeMenu(
    selected: OverlayType,
    enabled: Boolean,
    onSelect: (OverlayType) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(shape = MaterialTheme.shapes.small, onClick = { open = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
            Text("通行证模板 · " + selected.title + "  ▾")
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            OverlayType.entries.forEach { type ->
                DropdownMenuItem(
                    text = { Text(type.title) },
                    onClick = {
                        open = false
                        if (type != selected) onSelect(type)
                    },
                )
            }
        }
    }
}

@Composable
private fun ProfileForm(
    config: OverlayConfig.Profile,
    enabled: Boolean,
    cropImage: CropImage,
    onChange: (OverlayConfig) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var target by remember { mutableStateOf("") }
    var crop by remember { mutableStateOf<Uri?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            if (target == "image") crop = uri
            else onChange(config.copy(images = config.images + (target to uri)))
        }
    }
    crop?.let { uri ->
        ImageCropDialog(
            sourceUri = uri,
            initialResolution = MaterialResolution.R720,
            allowResolutionChange = false,
            onDismiss = { crop = null },
            onConfirm = { res, scale, x, y ->
                crop = null
                scope.launch {
                    cropImage(uri, res, scale, x, y)?.let { onChange(config.copy(images = config.images + ("image" to it))) }
                }
            },
        )
    }
    DurationField("出现时间 (ms)", config.appearTimeMs, enabled, "从循环开始计时，须大于 0") {
        onChange(config.copy(appearTimeMs = it))
    }
    val images = if (config.type == OverlayType.BlueArchive) {
        mapOf("image" to "整图（选择后替代资料排版）") + if (config.fullImage) emptyMap() else config.type.marks
    } else config.type.marks
    images.forEach { (key, label) ->
        ImagePickerRow(
            label, config.images[key], enabled,
            onPick = {
                target = key
                picker.launch(arrayOf("image/*"))
            },
            onClear = { onChange(config.copy(images = config.images - key)) },
            onOnline = if (key == "image") null else { uri ->
                onChange(config.copy(images = config.images + (key to uri)))
            },
        )
    }
    if (config.fullImage) return
    Text(
        "预览按设备 720×1280 C8 调色板与模板绘制通行证及动画；叠加层在运行时合成，不烧录进循环视频。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    config.type.fields.forEach { (key, label) ->
        OutlinedTextField(
            value = config.text[key].orEmpty(),
            onValueChange = { onChange(config.copy(text = config.text + (key to it))) },
            label = { Text(label) },
            singleLine = true,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth(),
        )
    }
    if (config.type == OverlayType.Endfield) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("不透明信息牌", Modifier.weight(1f))
            Switch(config.opaquePanel, { onChange(config.copy(opaquePanel = it)) }, enabled = enabled)
        }
    } else if (config.type.labels.isNotEmpty()) {
        Text("星级  ·  ${config.rating}")
        androidx.compose.material3.Slider(
            value = config.rating.toFloat(),
            onValueChange = { onChange(config.copy(rating = it.roundToLong().toInt())) },
            steps = 4, valueRange = 0f..5f, enabled = enabled,
        )
    }
    ColorField("主题色", config.color, enabled) { onChange(config.copy(color = it)) }
}

@Composable
private fun OverlayImageForm(
    config: OverlayConfig.Image,
    isExporting: Boolean,
    resolution: MaterialResolution,
    cropImage: CropImage,
    onChange: (OverlayConfig) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var pendingCropUri by remember { mutableStateOf<Uri?>(null) }
    val imagePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri -> pendingCropUri = uri }

    pendingCropUri?.let { src ->
        ImageCropDialog(
            sourceUri = src,
            initialResolution = resolution,
            allowResolutionChange = false,
            onDismiss = { pendingCropUri = null },
            onConfirm = { res, scale, x, y ->
                pendingCropUri = null
                scope.launch {
                    cropImage(src, res, scale, x, y)?.let { onChange(config.copy(imageUri = it)) }
                }
            },
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        DurationField(
            label = "出现时机 appear_time (ms)",
            ms = config.appearTimeMs,
            enabled = !isExporting,
            helper = "loop 开始后多久才显示叠加图层",
            onChange = { onChange(config.copy(appearTimeMs = it)) },
        )
        DurationField(
            label = "上滑动画时长 duration (ms)",
            ms = config.durationMs,
            enabled = !isExporting,
            helper = "图片 UI 从屏幕底部向上移动进入图层所用的时长",
            onChange = { onChange(config.copy(durationMs = it)) },
        )
        ImagePickerRow(
            label = "叠加图片",
            uri = config.imageUri,
            enabled = !isExporting,
            onPick = { imagePicker.launch(arrayOf("image/*")) },
            onClear = { onChange(config.copy(imageUri = null)) },
        )
    }
}

@Composable
private fun OverlayArknightsForm(
    config: OverlayConfig.Arknights,
    isExporting: Boolean,
    onChange: (OverlayConfig) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        DurationField(
            label = "出现时机 appear_time (ms)",
            ms = config.appearTimeMs,
            enabled = !isExporting,
            helper = "loop 开始后多久才显示叠加图层",
            onChange = { onChange(config.copy(appearTimeMs = it)) },
        )
        OutlinedTextField(
            value = config.operatorName,
            onValueChange = { onChange(config.copy(operatorName = it)) },
            label = { Text("operator_name") },
            singleLine = true,
            enabled = !isExporting,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = config.operatorCode,
            onValueChange = { onChange(config.copy(operatorCode = it)) },
            label = { Text("operator_code") },
            singleLine = true,
            enabled = !isExporting,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = config.barcodeText,
            onValueChange = { onChange(config.copy(barcodeText = it)) },
            label = { Text("barcode_text") },
            singleLine = true,
            enabled = !isExporting,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = config.auxText,
            onValueChange = { onChange(config.copy(auxText = it)) },
            label = { Text("aux_text（可换行，最多 3 行）") },
            enabled = !isExporting,
            modifier = Modifier.fillMaxWidth(),
            minLines = 2,
            maxLines = 4,
        )
        OutlinedTextField(
            value = config.staffText,
            onValueChange = { onChange(config.copy(staffText = it)) },
            label = { Text("staff_text") },
            singleLine = true,
            enabled = !isExporting,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = config.topLeftRhodesText,
            onValueChange = { onChange(config.copy(topLeftRhodesText = it)) },
            label = { Text("top_left_rhodes（左上替代 RHODES，留空走默认图）") },
            singleLine = true,
            enabled = !isExporting,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = config.topRightBarText,
            onValueChange = { onChange(config.copy(topRightBarText = it)) },
            label = { Text("top_right_bar_text（空格分两段：前段加粗）") },
            singleLine = true,
            enabled = !isExporting,
            modifier = Modifier.fillMaxWidth(),
        )
        ColorField(
            label = "渐变颜色",
            color = config.color,
            enabled = !isExporting,
            onChange = { onChange(config.copy(color = it)) },
        )
        LogoPresetChips(
            selected = config.logoPreset.takeIf { config.customLogo == null },
            enabled = !isExporting,
            onSelect = { onChange(config.copy(logoPreset = it, customLogo = null)) },
        )
        CustomMarkRow("自定义 Logo", config.customLogo, !isExporting) { onChange(config.copy(customLogo = it)) }
        OperatorClassPresetGrid(
            selected = config.operatorClassPreset.takeIf { config.customClassIcon == null },
            enabled = !isExporting,
            onSelect = { onChange(config.copy(operatorClassPreset = it, customClassIcon = null)) },
        )
        CustomMarkRow("自定义职业", config.customClassIcon, !isExporting) { onChange(config.copy(customClassIcon = it)) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LogoPresetChips(
    selected: LogoPreset?,
    enabled: Boolean,
    onSelect: (LogoPreset) -> Unit,
) {
    val items = LogoPreset.values().toList()
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("logo（右下角）", style = MaterialTheme.typography.bodyMedium)
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            items.forEachIndexed { index, preset ->
                SegmentedButton(
                    selected = preset == selected,
                    onClick = { if (enabled) onSelect(preset) },
                    shape = SegmentedButtonDefaults.itemShape(index, items.size),
                    enabled = enabled,
                ) { Text(preset.title) }
            }
        }
    }
}

@Composable
private fun OperatorClassPresetGrid(
    selected: OperatorClassPreset?,
    enabled: Boolean,
    onSelect: (OperatorClassPreset) -> Unit,
) {
    val items = OperatorClassPreset.values().toList()
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("operator_class_icon（左下职业）", style = MaterialTheme.typography.bodyMedium)
        items.chunked(4).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.forEach { preset ->
                    PresetIconChip(
                        preset = preset,
                        selected = preset == selected,
                        enabled = enabled,
                        onSelect = { onSelect(preset) },
                        modifier = Modifier.weight(1f)
                    )
                }
                repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun PresetIconChip(
    preset: OperatorClassPreset,
    selected: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bitmap = rememberAssetBitmap(preset.assetPath)
    val borderColor = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent
    Column(
        modifier = modifier
            .clip(MaterialTheme.shapes.small)
            .border(2.dp, borderColor, MaterialTheme.shapes.small)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(enabled = enabled, onClick = onSelect)
            .padding(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .background(Color(0xFF222222), MaterialTheme.shapes.small),
            contentAlignment = Alignment.Center
        ) {
            if (bitmap != null) {
                Image(bitmap = bitmap, contentDescription = preset.title, modifier = Modifier.size(32.dp))
            }
        }
        Text(
            preset.title,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun DurationField(
    label: String,
    ms: Long,
    enabled: Boolean,
    helper: String? = null,
    onChange: (Long) -> Unit,
) {
    var text by remember(ms) { mutableStateOf(ms.toString()) }
    Column {
        OutlinedTextField(
            value = text,
            onValueChange = { raw ->
                val filtered = raw.filter { it.isDigit() }.take(9)
                text = filtered
                filtered.toLongOrNull()?.let(onChange)
            },
            label = { Text(label) },
            enabled = enabled,
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        if (helper != null) {
            Text(
                helper,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp, top = 2.dp)
            )
        }
    }
}

@Composable
private fun CustomMarkRow(label: String, uri: Uri?, enabled: Boolean, onChange: (Uri?) -> Unit) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) onChange(it)
    }
    ImagePickerRow(
        label, uri, enabled,
        onPick = { picker.launch(arrayOf("image/*")) },
        onClear = { onChange(null) },
        onOnline = onChange,
    )
}

@Composable
private fun ImagePickerRow(
    label: String,
    uri: Uri?,
    enabled: Boolean,
    onPick: () -> Unit,
    onClear: () -> Unit,
    onOnline: ((Uri) -> Unit)? = null,
) {
    val bitmap = rememberContentBitmap(uri)
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(MaterialTheme.shapes.small)
                    .background(Color(0xFF222222)),
                contentAlignment = Alignment.Center
            ) {
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap,
                        contentDescription = null,
                        contentScale = if (onOnline == null) ContentScale.Crop else ContentScale.Fit,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Icon(
                        imageVector = Icons.Default.Image,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.6f)
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = uri?.lastPathSegment?.substringAfterLast('/') ?: "未选择",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (onOnline != null) OnlineIconButton(enabled, onOnline)
            TextButton(onClick = onPick, enabled = enabled) {
                if (onOnline != null) Text("本地") else {
                    Icon(Icons.Default.Add, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text(if (uri == null) "选择" else "更换")
                }
            }
            if (uri != null) {
                IconButton(onClick = onClear, enabled = enabled) {
                    Icon(Icons.Default.Close, contentDescription = "清除")
                }
            }
        }
    }
}

@Composable
private fun ColorField(
    label: String,
    color: Long,
    enabled: Boolean,
    onChange: (Long) -> Unit,
) {
    var text by remember(color) { mutableStateOf(colorToHex(color)) }
    val parsed = parseHexColor(text) ?: color
    var pickerOpen by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            OutlinedTextField(
                value = text,
                onValueChange = { raw ->
                    val clean = raw.uppercase(Locale.US).take(7)
                    text = clean
                    parseHexColor(clean)?.let(onChange)
                },
                label = { Text(label) },
                singleLine = true,
                enabled = enabled,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(MaterialTheme.shapes.small)
                    .background(Color((parsed or 0xFF000000L).toInt()))
                    .border(1.dp, MaterialTheme.colorScheme.outline, MaterialTheme.shapes.small)
                    .clickable(enabled = enabled) { pickerOpen = true }
            )
        }
        ColorPresetRow(
            selected = parsed,
            enabled = enabled,
            onSelect = { c ->
                onChange(c)
                text = colorToHex(c)
            },
        )
    }

    if (pickerOpen) {
        ColorPickerDialog(
            initial = parsed,
            onConfirm = { c ->
                onChange(c)
                text = colorToHex(c)
                pickerOpen = false
            },
            onDismiss = { pickerOpen = false },
        )
    }
}

@Composable
private fun ColorPresetRow(
    selected: Long,
    enabled: Boolean,
    onSelect: (Long) -> Unit,
) {
    val presets = remember {
        listOf(
            0xFFFF0000L, 0xFFFF8C00L, 0xFFFFD700L, 0xFF00C853L, 0xFF00BCD4L,
            0xFF2196F3L, 0xFF9C27B0L, 0xFFE91E63L, 0xFFFFFFFFL, 0xFF000000L,
        )
    }
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        presets.forEach { c ->
            val isSelected = c == (selected or 0xFF000000L)
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .clip(MaterialTheme.shapes.small)
                    .background(Color((c or 0xFF000000L).toInt()))
                    .border(
                        width = if (isSelected) 2.dp else 1.dp,
                        color = if (isSelected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.outlineVariant,
                        shape = MaterialTheme.shapes.small,
                    )
                    .clickable(enabled = enabled) { onSelect(c) },
            )
        }
    }
}

@Composable
private fun rememberContentBitmap(uri: Uri?, box: Pair<Int, Int>? = null, pad: Boolean = true): ImageBitmap? {
    if (uri == null) return null
    val context = LocalContext.current
    var bitmap by remember(uri, box, pad) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(uri, box, pad) {
        bitmap = withContext(Dispatchers.IO) {
            runCatching {
                if (box != null) return@runCatching decodeMark(context, uri, box, pad).asImageBitmap()
                val source = android.graphics.ImageDecoder.createSource(context.contentResolver, uri)
                android.graphics.ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                    val size = info.size
                    val scale = minOf(1.0, 720.0 / size.width, 1280.0 / size.height)
                    decoder.setTargetSize(
                        (size.width * scale).toInt().coerceAtLeast(1),
                        (size.height * scale).toInt().coerceAtLeast(1),
                    )
                }.asImageBitmap()
            }.getOrNull()
        }
    }
    return bitmap
}

@Composable
private fun rememberAssetBitmap(assetPath: String): ImageBitmap? {
    val context = LocalContext.current
    var bitmap by remember(assetPath) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(assetPath) {
        bitmap = withContext(Dispatchers.IO) {
            runCatching {
                context.assets.open(assetPath).use { stream ->
                    BitmapFactory.decodeStream(stream)?.asImageBitmap()
                }
            }.getOrNull()
        }
    }
    return bitmap
}

private fun fitRect(
    containerWidth: Float,
    containerHeight: Float,
    sourceWidth: Int,
    sourceHeight: Int,
): Rect {
    if (containerWidth <= 0f || containerHeight <= 0f || sourceWidth <= 0 || sourceHeight <= 0) {
        return Rect(0f, 0f, containerWidth.coerceAtLeast(0f), containerHeight.coerceAtLeast(0f))
    }
    val srcAspect = sourceWidth.toFloat() / sourceHeight
    val containerAspect = containerWidth / containerHeight
    val (w, h) = if (containerAspect > srcAspect) {
        val h = containerHeight
        val w = h * srcAspect
        w to h
    } else {
        val w = containerWidth
        val h = w / srcAspect
        w to h
    }
    val left = (containerWidth - w) / 2f
    val top = (containerHeight - h) / 2f
    return Rect(left, top, left + w, top + h)
}

private fun parseHexColor(text: String): Long? {
    val clean = text.trim().removePrefix("#")
    if (clean.length != 6) return null
    return try {
        0xFF000000L or clean.toLong(16)
    } catch (_: NumberFormatException) {
        null
    }
}

private enum class TimelineMode { Start, End, Seek }

private fun formatDuration(ms: Long): String {
    val totalSeconds = ms / 1000
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    val tenths = (ms % 1000) / 100
    return String.format(Locale.US, "%02d:%02d.%d", minutes, seconds, tenths)
}
