package com.pokegrade.app.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.Rect
import android.graphics.ImageFormat
import android.graphics.BitmapRegionDecoder
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size as GeoSize
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.material.icons.filled.Collections
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.core.content.FileProvider
import androidx.compose.material.icons.filled.PhotoCamera
import android.util.Size
import androidx.camera.core.Camera
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.ui.input.pointer.pointerInput
import com.pokegrade.app.camera.BackCamera
import com.pokegrade.app.camera.BackCameras
import java.util.concurrent.TimeUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import kotlin.math.max
import kotlin.math.roundToInt

/** Card guide: 63:88 aspect, this share of the preview width. */
private const val GUIDE_WIDTH = 0.74f
private const val CARD_ASPECT = 63f / 88f
/** Space kept clear for the top buttons and the bottom controls, in dp. */
private const val TOP_RESERVE_DP = 140f
private const val BOTTOM_RESERVE_DP = 250f

/** Where the card frame sits on screen: between the top and bottom controls. */
private data class GuideRect(val left: Float, val top: Float, val width: Float, val height: Float) {
    val centerX get() = left + width / 2
    val centerY get() = top + height / 2
}

private fun guideRect(w: Float, h: Float, density: Float): GuideRect {
    val top = TOP_RESERVE_DP * density
    val avail = (h - top - BOTTOM_RESERVE_DP * density).coerceAtLeast(h * 0.35f)
    var gw = w * GUIDE_WIDTH
    var gh = gw / CARD_ASPECT
    if (gh > avail) { gh = avail; gw = gh * CARD_ASPECT }
    return GuideRect((w - gw) / 2, top + (avail - gh) / 2, gw, gh)
}
private const val MAX_LOAD = 4000

@Composable
fun CameraScreen(
    onPhoto: (Bitmap) -> Unit,
    onSettings: () -> Unit,
    onCollection: (() -> Unit)? = null,
    hint: String = "Card in the frame · dark, plain surface · no sleeve or glare",
) {
    val context = LocalContext.current
    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    LaunchedEffect(Unit) { if (!granted) permission.launch(Manifest.permission.CAMERA) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri?.let { loadBitmap(context, it) }?.let(onPhoto)
    }

    // The phone's own camera app: full manufacturer processing, same quality as gallery photos.
    val phoneShot = remember {
        val dir = java.io.File(context.cacheDir, "captures").apply { mkdirs() }
        val file = java.io.File(dir, "card.jpg")
        FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    }
    val phoneCamera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { saved ->
        if (saved) loadBitmap(context, phoneShot)?.let(onPhoto)
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (granted) {
            CameraPreview(onPhoto, hint)
        } else {
            Column(
                Modifier.fillMaxSize().padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("Camera access is needed to scan cards.", color = Color.White, textAlign = TextAlign.Center)
                Spacer(Modifier.height(12.dp))
                Button(onClick = { permission.launch(Manifest.permission.CAMERA) }) { Text("Allow camera") }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 36.dp, start = 8.dp, end = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            IconButton(onClick = {
                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }) { Icon(Icons.Default.PhotoLibrary, "Pick from gallery", tint = Color.White) }
            TextButton(onClick = { runCatching { phoneCamera.launch(phoneShot) } }) {
                Icon(Icons.Default.PhotoCamera, null, tint = Color.White)
                Spacer(Modifier.width(6.dp))
                Text("Phone camera", color = Color.White)
            }
            Row {
                onCollection?.let { open ->
                    IconButton(onClick = open) { Icon(Icons.Default.Collections, "My cards", tint = Color.White) }
                }
                IconButton(onClick = onSettings) { Icon(Icons.Default.Settings, "Settings", tint = Color.White) }
            }
        }
    }
}

@Composable
private fun CameraPreview(onPhoto: (Bitmap) -> Unit, hint: String) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val previewView = remember { PreviewView(context).apply { scaleType = PreviewView.ScaleType.FILL_CENTER } }
    // Full-sensor (e.g. 50 MP) capture, remembered across launches.
    val prefs = remember { context.getSharedPreferences("pokegrade", Context.MODE_PRIVATE) }
    var highRes by remember { mutableStateOf(prefs.getBoolean("camera_high_res", false)) }
    /** Size of the last photo actually captured, so users can see what they got. */
    var lastMp by remember { mutableStateOf<Double?>(null) }
    val capture = remember(highRes) {
        val selector = if (highRes) {
            // Ask for the sensor's full resolution. Phones may still only offer apps
            // a binned (e.g. 12 MP) mode; the screen shows what was actually captured.
            ResolutionSelector.Builder()
                .setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                .build()
        } else {
            // Sharpest 4:3 photo up to ~12 MP: plenty for a card and quick to capture.
            ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(
                    ResolutionStrategy(Size(4032, 3024), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER),
                )
                .build()
        }
        ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setResolutionSelector(selector)
            .build()
    }
    var viewSize by remember { mutableStateOf(IntSize.Zero) }
    val densityValue = LocalDensity.current.density
    var busy by remember { mutableStateOf(false) }
    var cameras by remember { mutableStateOf<List<BackCamera>>(emptyList()) }
    var selectedId by remember { mutableStateOf(BackCameras.savedId(context)) }
    var camera by remember { mutableStateOf<Camera?>(null) }
    var zoom by remember { mutableStateOf(1f) }
    var torch by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    /** Name of the phone maker's processing mode in use, if any. */
    var enhanced by remember { mutableStateOf<String?>(null) }

    DisposableEffect(lifecycleOwner, selectedId, highRes) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            val provider = future.get()
            val list = runCatching { BackCameras.list(provider) }.getOrDefault(emptyList())
            cameras = list
            val chosen = list.firstOrNull { it.id == selectedId } ?: list.firstOrNull()
            if (chosen != null && selectedId != chosen.id) selectedId = chosen.id
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
            val base = chosen?.selector ?: CameraSelector.DEFAULT_BACK_CAMERA
            // Use the phone maker's processing (multi-frame, sharpening, HDR) when offered.
            val extFuture = ExtensionsManager.getInstanceAsync(context, provider)
            extFuture.addListener({
                val ext = runCatching { extFuture.get() }.getOrNull()
                val mode = if (highRes) null else listOf(ExtensionMode.AUTO, ExtensionMode.HDR).firstOrNull { m ->
                    runCatching { ext?.isExtensionAvailable(base, m) == true }.getOrDefault(false)
                }
                val selector = if (ext != null && mode != null) ext.getExtensionEnabledCameraSelector(base, mode) else base
                enhanced = when (mode) { ExtensionMode.AUTO -> "Auto"; ExtensionMode.HDR -> "HDR"; else -> null }
                provider.unbindAll()
                camera = runCatching {
                    provider.bindToLifecycle(lifecycleOwner, selector, preview, capture)
                }.recoverCatching {
                    enhanced = null
                    provider.unbindAll()
                    provider.bindToLifecycle(lifecycleOwner, base, preview, capture)
                }.getOrElse {
                    provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture)
                }
                zoom = 1f
                torch = false
            }, ContextCompat.getMainExecutor(context))
        }, ContextCompat.getMainExecutor(context))
        onDispose { runCatching { future.get().unbindAll() } }
    }

    fun focusAt(x: Float, y: Float, then: (() -> Unit)? = null) {
        val cam = camera
        if (cam == null) {
            then?.invoke()
            return
        }
        val point = previewView.meteringPointFactory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(4, TimeUnit.SECONDS)
            .build()
        val result = cam.cameraControl.startFocusAndMetering(action)
        if (then != null) {
            // Capture once focus settles, or after 1.5 s if the lens never reports back.
            var done = false
            val go = Runnable { if (!done) { done = true; then() } }
            result.addListener(go, ContextCompat.getMainExecutor(context))
            previewView.postDelayed(go, 1500)
        }
    }

    Box(Modifier.fillMaxSize().onSizeChanged { viewSize = it }) {
        AndroidView({ previewView }, Modifier.fillMaxSize())
        GuideOverlay()
        // Transparent layer above the preview: tap anywhere to focus there.
        Box(Modifier.fillMaxSize().pointerInput(camera) { detectTapGestures { focusAt(it.x, it.y) } })

        // Camera picker + torch, below the gallery/settings row.
        Row(
            Modifier.align(Alignment.TopCenter).padding(top = 88.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (cameras.size > 1) {
                Box {
                    TextButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Default.Cameraswitch, null, tint = Color.White)
                        Spacer(Modifier.width(6.dp))
                        Text(cameras.firstOrNull { it.id == selectedId }?.label ?: "Camera", color = Color.White)
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        cameras.forEach { cam ->
                            DropdownMenuItem(
                                text = { Text(cam.label + if (cam.id == selectedId) "  ✓" else "") },
                                onClick = {
                                    menuOpen = false
                                    BackCameras.save(context, cam.id)
                                    selectedId = cam.id
                                },
                            )
                        }
                    }
                }
            } else {
                cameras.firstOrNull()?.let { Text(it.label, color = Color.White, style = MaterialTheme.typography.labelMedium) }
            }
            // Full-resolution option for high-megapixel sensors.
            val sensorMp = cameras.firstOrNull { it.id == selectedId }?.megapixels ?: 0.0
            if (sensorMp >= 20) {
                // Two clear options instead of one toggle.
                listOf(false to "12 MP", true to "${"%.0f".format(sensorMp)} MP").forEach { (hi, label) ->
                    FilterChip(
                        selected = highRes == hi,
                        onClick = {
                            if (highRes != hi) {
                                highRes = hi
                                prefs.edit().putBoolean("camera_high_res", hi).apply()
                                lastMp = null
                            }
                        },
                        label = { Text(label) },
                    )
                }
            }
            if (camera?.cameraInfo?.hasFlashUnit() == true) {
                IconButton(onClick = { torch = !torch; camera?.cameraControl?.enableTorch(torch) }) {
                    Icon(if (torch) Icons.Default.FlashOn else Icons.Default.FlashOff, "Light", tint = Color.White)
                }
            }
        }

        Column(
            Modifier.align(Alignment.BottomCenter).padding(bottom = 36.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Zoom presets. 2x often switches to the telephoto lens, which gives a
            // flatter, less distorted card photo from a bit further away.
            val maxZoom = camera?.cameraInfo?.zoomState?.value?.maxZoomRatio ?: 1f
            if (maxZoom >= 1.5f) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(1f, 1.5f, 2f, 3f).filter { it <= maxZoom }.forEach { z ->
                        FilterChip(
                            selected = zoom == z,
                            onClick = { zoom = z; camera?.cameraControl?.setZoomRatio(z) },
                            label = { Text("${if (z % 1f == 0f) z.toInt().toString() else z.toString()}x") },
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
            Text(hint, color = Color.White, textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 24.dp))
            Text(
                "Tap to focus · " + (enhanced?.let { "Enhanced mode: $it" } ?: "Sharpest photos: \"Phone camera\" at the top") +
                    (lastMp?.let { " · Last photo: ${"%.1f".format(it)} MP" } ?: ""),
                color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 24.dp),
            )
            Spacer(Modifier.height(16.dp))
            Box(
                Modifier.size(76.dp).border(4.dp, Color.White, CircleShape).padding(8.dp)
                    .background(if (busy) Color.Gray else Color.White, CircleShape),
            ) {
                IconButton(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        // Focus on the card (centre of the guide) before taking the photo.
                        focusAt(viewSize.width / 2f, viewSize.height / 2f) {
                            capture.takePicture(ContextCompat.getMainExecutor(context), object : ImageCapture.OnImageCapturedCallback() {
                                override fun onCaptureSuccess(image: ImageProxy) {
                                    lastMp = image.width.toDouble() * image.height / 1_000_000
                                    // Decode only the framed area at full resolution: a whole
                                    // 50 MP frame would need ~200 MB of memory.
                                    val photo = runCatching { decodeGuideRegion(image, viewSize, densityValue) }.getOrNull()
                                        ?: cropToGuide(image.toUprightBitmap(), viewSize, densityValue)
                                    image.close()
                                    busy = false
                                    onPhoto(photo)
                                }

                                override fun onError(exception: ImageCaptureException) {
                                    busy = false
                                }
                            })
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                ) {}
            }
        }
    }
}

@Composable
private fun GuideOverlay() {
    Canvas(
        Modifier.fillMaxSize().graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen },
    ) {
        val g = guideRect(size.width, size.height, density)
        val gw = g.width
        val gh = g.height
        val tl = Offset(g.left, g.top)
        val corner = CornerRadius(gw * 0.048f)
        drawRect(Color.Black.copy(alpha = 0.55f))
        drawRoundRect(Color.Transparent, tl, GeoSize(gw, gh), corner, blendMode = BlendMode.Clear)
        drawRoundRect(Color(0xFFF5CD28), tl, GeoSize(gw, gh), corner, style = Stroke(width = 3.dp.toPx()))
    }
}

private fun ImageProxy.toUprightBitmap(): Bitmap {
    val bmp = toBitmap()
    val rotation = imageInfo.rotationDegrees
    if (rotation == 0) return bmp
    val m = Matrix().apply { postRotate(rotation.toFloat()) }
    return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
}

/**
 * The preview shows the camera image scaled to fill the view (center-crop).
 * Map the on-screen guide back to image pixels and crop it with a margin so
 * the card's outline is surrounded by some background.
 */
/**
 * Decode just the card frame (plus margin) from a JPEG capture, at full
 * resolution, then rotate it upright. Returns null for non-JPEG frames.
 */
private fun decodeGuideRegion(image: ImageProxy, view: IntSize, density: Float): Bitmap? {
    if (image.format != ImageFormat.JPEG || view.width == 0) return null
    val buf = image.planes[0].buffer.duplicate().apply { rewind() }
    val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
    val rot = image.imageInfo.rotationDegrees
    val rawW = image.width; val rawH = image.height
    val upW = if (rot % 180 == 0) rawW else rawH
    val upH = if (rot % 180 == 0) rawH else rawW
    val (l, t, r, b) = guideCropRect(upW, upH, view, density)
    // Map the upright rectangle back to the sensor-oriented JPEG.
    val m = Matrix().apply { postRotate(rot.toFloat()) }
    val bounds = RectF(0f, 0f, rawW.toFloat(), rawH.toFloat()).also { m.mapRect(it) }
    m.postTranslate(-bounds.left, -bounds.top)
    val inv = Matrix().also { m.invert(it) }
    val raw = RectF(l.toFloat(), t.toFloat(), r.toFloat(), b.toFloat()).also { inv.mapRect(it) }
    val rect = Rect(
        raw.left.toInt().coerceIn(0, rawW - 1), raw.top.toInt().coerceIn(0, rawH - 1),
        raw.right.toInt().coerceIn(1, rawW), raw.bottom.toInt().coerceIn(1, rawH),
    )
    @Suppress("DEPRECATION")
    val decoder = if (Build.VERSION.SDK_INT >= 31) BitmapRegionDecoder.newInstance(bytes, 0, bytes.size)
    else BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)
    val opts = BitmapFactory.Options().apply {
        // Keep the framed area under ~4000 px on its long side.
        var s = 1
        while (maxOf(rect.width(), rect.height()) / (s * 2) >= MAX_LOAD) s *= 2
        inSampleSize = s
    }
    val region = decoder.decodeRegion(rect, opts) ?: return null
    decoder.recycle()
    if (rot == 0) return region
    return Bitmap.createBitmap(region, 0, 0, region.width, region.height, Matrix().apply { postRotate(rot.toFloat()) }, true)
}

/** The card frame plus margin, in upright image pixels: (left, top, right, bottom). */
private fun guideCropRect(imgW: Int, imgH: Int, view: IntSize, density: Float): List<Int> {
    val scale = max(view.width.toFloat() / imgW, view.height.toFloat() / imgH)
    val g = guideRect(view.width.toFloat(), view.height.toFloat(), density)
    val margin = 0.14f
    val vw = g.width * (1 + 2 * margin)
    val vh = g.height * (1 + 2 * margin)
    fun toImgX(x: Float) = (x - view.width / 2f) / scale + imgW / 2f
    fun toImgY(y: Float) = (y - view.height / 2f) / scale + imgH / 2f
    val l = toImgX(g.centerX - vw / 2).roundToInt().coerceIn(0, imgW - 1)
    val t = toImgY(g.centerY - vh / 2).roundToInt().coerceIn(0, imgH - 1)
    val r = toImgX(g.centerX + vw / 2).roundToInt().coerceIn(l + 1, imgW)
    val b = toImgY(g.centerY + vh / 2).roundToInt().coerceIn(t + 1, imgH)
    return listOf(l, t, r, b)
}

private fun cropToGuide(img: Bitmap, view: IntSize, density: Float): Bitmap {
    if (view.width == 0 || view.height == 0) return img
    val scale = max(view.width.toFloat() / img.width, view.height.toFloat() / img.height)
    val g = guideRect(view.width.toFloat(), view.height.toFloat(), density)
    val gw = g.width
    val gh = g.height
    val margin = 0.14f
    val vw = gw * (1 + 2 * margin)
    val vh = gh * (1 + 2 * margin)
    fun toImgX(x: Float) = (x - view.width / 2f) / scale + img.width / 2f
    fun toImgY(y: Float) = (y - view.height / 2f) / scale + img.height / 2f
    val l = toImgX(g.centerX - vw / 2).roundToInt().coerceIn(0, img.width - 1)
    val t = toImgY(g.centerY - vh / 2).roundToInt().coerceIn(0, img.height - 1)
    val r = toImgX(g.centerX + vw / 2).roundToInt().coerceIn(l + 1, img.width)
    val b = toImgY(g.centerY + vh / 2).roundToInt().coerceIn(t + 1, img.height)
    return Bitmap.createBitmap(img, l, t, r - l, b - t)
}

private fun loadBitmap(context: Context, uri: Uri): Bitmap? = runCatching {
    if (Build.VERSION.SDK_INT >= 28) {
        val src = ImageDecoder.createSource(context.contentResolver, uri)
        ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            // 50-200 MP photos would need hundreds of MB; ~4000 px is plenty for a card.
            val long = maxOf(info.size.width, info.size.height)
            if (long > MAX_LOAD) {
                val k = MAX_LOAD.toDouble() / long
                decoder.setTargetSize((info.size.width * k).toInt(), (info.size.height * k).toInt())
            }
        }
    } else {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_LOAD) sample *= 2
        context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        }
    }
}.getOrNull()
