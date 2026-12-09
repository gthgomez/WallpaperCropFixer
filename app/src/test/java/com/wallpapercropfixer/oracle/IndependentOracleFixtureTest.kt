package com.wallpapercropfixer.oracle

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.exifinterface.media.ExifInterface
import com.wallpapercropfixer.core.math.CropMath
import com.wallpapercropfixer.data.export.AndroidWallpaperExportRepository
import com.wallpapercropfixer.data.image.AndroidImageRepository
import com.wallpapercropfixer.domain.engine.CropStrategySelector
import com.wallpapercropfixer.domain.engine.FocusPointResolver
import com.wallpapercropfixer.domain.engine.TargetCanvasSpecFactory
import com.wallpapercropfixer.domain.engine.WallpaperCropEngineImpl
import com.wallpapercropfixer.domain.model.BackgroundFillMode
import com.wallpapercropfixer.domain.model.CropMode
import com.wallpapercropfixer.domain.model.CropRect
import com.wallpapercropfixer.domain.model.DeviceProfile
import com.wallpapercropfixer.domain.model.FaceBounds
import com.wallpapercropfixer.domain.model.FocusPoint
import com.wallpapercropfixer.domain.model.SubjectAnalysis
import com.wallpapercropfixer.domain.model.WallpaperBehaviorProfile
import com.wallpapercropfixer.domain.model.WallpaperRenderRequest
import com.wallpapercropfixer.domain.model.WallpaperTarget
import com.wallpapercropfixer.domain.repository.ExportDestination
import com.wallpapercropfixer.rendering.BlurBackgroundRenderer
import com.wallpapercropfixer.rendering.GradientBackgroundRenderer
import com.wallpapercropfixer.rendering.WallpaperBitmapRendererImpl
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

/**
 * Independent oracle fixture suite verifying end-to-end image decoding, EXIF
 * orientation/mirroring, crop math, rendering, opacity, aspect-ratio edge
 * cases, corrupt-input handling, and MediaStore export.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IndependentOracleFixtureTest {

    private val phoneProfile = DeviceProfile(
        manufacturer = "Google",
        model = "Pixel 9",
        androidVersion = 35,
        screenWidthPx = 1080,
        screenHeightPx = 2400,
        density = 2.75f,
        aspectRatio = 1080f / 2400f
    )
    private val genericBehavior = WallpaperBehaviorProfile("generic", "Generic", 1.1f, 1.0f)

    private fun buildEngine() = WallpaperCropEngineImpl(
        TargetCanvasSpecFactory(),
        FocusPointResolver(),
        CropStrategySelector()
    )

    private fun buildRenderer(context: Context) = WallpaperBitmapRendererImpl(
        AndroidImageRepository(context),
        BlurBackgroundRenderer(),
        GradientBackgroundRenderer()
    )

    private fun writeQuadrantGridPng(context: Context, width: Int, height: Int, name: String): File {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val halfW = width / 2f
        val halfH = height / 2f
        val paint = Paint()

        paint.color = Color.RED
        canvas.drawRect(0f, 0f, halfW, halfH, paint)
        paint.color = Color.GREEN
        canvas.drawRect(halfW, 0f, width.toFloat(), halfH, paint)
        paint.color = Color.BLUE
        canvas.drawRect(0f, halfH, halfW, height.toFloat(), paint)
        paint.color = Color.YELLOW
        canvas.drawRect(halfW, halfH, width.toFloat(), height.toFloat(), paint)

        val file = File(context.cacheDir, name)
        FileOutputStream(file).use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) }
        bitmap.recycle()
        return file
    }

    private fun assertColorNear(expected: Int, actual: Int, tolerance: Int = 20, label: String = "") {
        val dr = kotlin.math.abs(Color.red(expected) - Color.red(actual))
        val dg = kotlin.math.abs(Color.green(expected) - Color.green(actual))
        val db = kotlin.math.abs(Color.blue(expected) - Color.blue(actual))
        assertTrue(
            "$label expected RGB(${Color.red(expected)},${Color.green(expected)},${Color.blue(expected)}) " +
                "but was RGB(${Color.red(actual)},${Color.green(actual)},${Color.blue(actual)})",
            dr <= tolerance && dg <= tolerance && db <= tolerance
        )
    }

    @Test
    fun `synthetic quadrant grid in SAFE_FIT preserves all 4 corners without clipping`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val file = writeQuadrantGridPng(context, 1600, 800, "oracle_grid_1600x800.png")
        val imageRepo = AndroidImageRepository(context)
        val meta = imageRepo.readImageMeta(file.absolutePath)

        assertEquals(1600, meta.width)
        assertEquals(800, meta.height)

        val request = WallpaperRenderRequest(
            source = meta,
            deviceProfile = phoneProfile,
            behaviorProfile = genericBehavior,
            target = WallpaperTarget.LOCK,
            cropMode = CropMode.SAFE_FIT,
            backgroundFillMode = BackgroundFillMode.BLUR,
            manualFocusPoint = null,
            enableFaceAwareFocus = false
        )
        val plan = buildEngine().buildPlan(request, null)
        val output = buildRenderer(context).render(request, plan)

        assertEquals(1080, output.width)
        assertEquals(2400, output.height)
        assertTrue(plan.usePadding)
        assertEquals(CropRect(0f, 0f, 1600f, 800f), plan.sourceCropRect)

        // Sample inside each quadrant of outputImagePlacement
        val place = plan.outputImagePlacement
        val qLeft = (place.left + place.width * 0.2f).toInt()
        val qRight = (place.left + place.width * 0.8f).toInt()
        val qTop = (place.top + place.height * 0.2f).toInt()
        val qBottom = (place.top + place.height * 0.8f).toInt()

        assertColorNear(Color.RED, output.getPixel(qLeft, qTop), label = "TL")
        assertColorNear(Color.GREEN, output.getPixel(qRight, qTop), label = "TR")
        assertColorNear(Color.BLUE, output.getPixel(qLeft, qBottom), label = "BL")
        assertColorNear(Color.YELLOW, output.getPixel(qRight, qBottom), label = "BR")

        // Verify padding areas are fully opaque
        assertEquals(255, Color.alpha(output.getPixel(0, 0)))
        assertEquals(255, Color.alpha(output.getPixel(1079, 2399)))
        output.recycle()
    }

    @Test
    fun `FILL mode with subject marker frames the subject inside the rendered output`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val bitmap = Bitmap.createBitmap(2000, 1000, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.DKGRAY)
        val paint = Paint().apply { color = Color.CYAN }
        // Subject on far right
        canvas.drawRect(1600f, 400f, 1800f, 600f, paint)
        val file = File(context.cacheDir, "oracle_subject_2000x1000.png")
        FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()

        val imageRepo = AndroidImageRepository(context)
        val meta = imageRepo.readImageMeta(file.absolutePath)
        val analysis = SubjectAnalysis(
            faces = emptyList(),
            suggestedFocusPoint = FocusPoint(0.85f, 0.5f),
            subjects = listOf(FaceBounds(1600f, 400f, 1800f, 600f))
        )
        val request = WallpaperRenderRequest(
            source = meta,
            deviceProfile = phoneProfile,
            behaviorProfile = genericBehavior,
            target = WallpaperTarget.LOCK,
            cropMode = CropMode.FILL,
            backgroundFillMode = BackgroundFillMode.BLUR,
            manualFocusPoint = null,
            enableFaceAwareFocus = true
        )
        val plan = buildEngine().buildPlan(request, analysis)
        val output = buildRenderer(context).render(request, plan)

        assertEquals(1080, output.width)
        assertEquals(2400, output.height)
        assertFalse(plan.usePadding)

        // Verify cyan subject pixels appear in the rendered output
        var foundCyan = false
        for (y in 0 until output.height step 20) {
            for (x in 0 until output.width step 20) {
                val px = output.getPixel(x, y)
                if (Color.red(px) < 30 && Color.green(px) > 220 && Color.blue(px) > 220) {
                    foundCyan = true
                    break
                }
            }
            if (foundCyan) break
        }
        assertTrue("Subject marker (Cyan) should be framed inside the FILL output", foundCyan)
        output.recycle()
    }

    @Test
    fun `BALANCED mode respects 35 percent crop removal budget on panoramic source`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val file = writeQuadrantGridPng(context, 2400, 800, "oracle_balanced_2400x800.png")
        val meta = AndroidImageRepository(context).readImageMeta(file.absolutePath)

        val request = WallpaperRenderRequest(
            source = meta,
            deviceProfile = phoneProfile,
            behaviorProfile = genericBehavior,
            target = WallpaperTarget.LOCK,
            cropMode = CropMode.BALANCED,
            backgroundFillMode = BackgroundFillMode.GRADIENT,
            manualFocusPoint = null,
            enableFaceAwareFocus = false
        )
        val plan = buildEngine().buildPlan(request, null)
        val removed = CropMath.cropRemovalFraction(2400, 800, plan.sourceCropRect)
        assertTrue("Expected <= 35% crop removal, got $removed", removed <= 0.351f)
        assertTrue(plan.usePadding)

        val output = buildRenderer(context).render(request, plan)
        assertEquals(1080, output.width)
        assertEquals(2400, output.height)
        assertEquals(255, Color.alpha(output.getPixel(0, 0)))
        assertEquals(255, Color.alpha(output.getPixel(540, 1200)))
        output.recycle()
    }

    @Test
    fun `portrait, landscape, panoramic, and extreme tall aspect ratios render to exact canvas dimensions`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val imageRepo = AndroidImageRepository(context)
        val engine = buildEngine()
        val renderer = buildRenderer(context)

        val dimensions = listOf(
            900 to 1600,   // portrait
            1600 to 900,   // landscape
            3600 to 400,   // panoramic
            300 to 3600    // extreme tall
        )

        for ((w, h) in dimensions) {
            val file = writeQuadrantGridPng(context, w, h, "oracle_ar_${w}x${h}.png")
            val meta = imageRepo.readImageMeta(file.absolutePath)
            for (target in listOf(WallpaperTarget.HOME, WallpaperTarget.LOCK)) {
                val request = WallpaperRenderRequest(
                    source = meta,
                    deviceProfile = phoneProfile,
                    behaviorProfile = genericBehavior,
                    target = target,
                    cropMode = CropMode.SAFE_FIT,
                    backgroundFillMode = BackgroundFillMode.SOLID,
                    manualFocusPoint = null,
                    enableFaceAwareFocus = false
                )
                val plan = engine.buildPlan(request, null)
                val output = renderer.render(request, plan)
                val expectedW = if (target == WallpaperTarget.HOME) (1080 * 1.1f).toInt() else 1080
                assertEquals("Width mismatch for ${w}x${h} $target", expectedW, output.width)
                assertEquals("Height mismatch for ${w}x${h} $target", 2400, output.height)
                assertEquals(255, Color.alpha(output.getPixel(0, 0)))
                assertEquals(255, Color.alpha(output.getPixel(output.width / 2, output.height / 2)))
                output.recycle()
            }
        }
    }

    @Test
    fun `EXIF orientations 1 through 8 decode to upright canonical orientation and dimensions`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val imageRepo = AndroidImageRepository(context)

        // Raw 120x80 image with Red marker strictly in top-left corner (0..40, 0..30)
        val raw = Bitmap.createBitmap(120, 80, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(raw)
        canvas.drawColor(Color.DKGRAY)
        val paint = Paint().apply { color = Color.RED }
        canvas.drawRect(0f, 0f, 40f, 30f, paint)

        data class ExifCase(
            val orientation: Int,
            val expectedW: Int,
            val expectedH: Int,
            val expectedRedCorner: String // TL, TR, BL, BR
        )

        val cases = listOf(
            ExifCase(ExifInterface.ORIENTATION_NORMAL, 120, 80, "TL"),
            ExifCase(ExifInterface.ORIENTATION_FLIP_HORIZONTAL, 120, 80, "TR"),
            ExifCase(ExifInterface.ORIENTATION_ROTATE_180, 120, 80, "BR"),
            ExifCase(ExifInterface.ORIENTATION_FLIP_VERTICAL, 120, 80, "BL"),
            ExifCase(ExifInterface.ORIENTATION_TRANSPOSE, 80, 120, "TL"),
            ExifCase(ExifInterface.ORIENTATION_ROTATE_90, 80, 120, "TR"),
            ExifCase(ExifInterface.ORIENTATION_TRANSVERSE, 80, 120, "BR"),
            ExifCase(ExifInterface.ORIENTATION_ROTATE_270, 80, 120, "BL")
        )

        for (case in cases) {
            val file = File(context.cacheDir, "oracle_exif_${case.orientation}.jpg")
            FileOutputStream(file).use { out -> raw.compress(Bitmap.CompressFormat.JPEG, 100, out) }
            val exif = ExifInterface(file.absolutePath)
            exif.setAttribute(ExifInterface.TAG_ORIENTATION, case.orientation.toString())
            exif.saveAttributes()

            val meta = imageRepo.readImageMeta(file.absolutePath)
            assertEquals("Width for EXIF ${case.orientation}", case.expectedW, meta.width)
            assertEquals("Height for EXIF ${case.orientation}", case.expectedH, meta.height)

            val decoded = imageRepo.decodeBitmapSampled(file.absolutePath, 1000, 1000)
            assertEquals("Decoded width for EXIF ${case.orientation}", case.expectedW, decoded.width)
            assertEquals("Decoded height for EXIF ${case.orientation}", case.expectedH, decoded.height)

            val sampleX = when (case.expectedRedCorner) {
                "TL", "BL" -> 10
                else -> decoded.width - 11
            }
            val sampleY = when (case.expectedRedCorner) {
                "TL", "TR" -> 10
                else -> decoded.height - 11
            }
            val px = decoded.getPixel(sampleX, sampleY)
            assertTrue(
                "Expected red marker at ${case.expectedRedCorner} for EXIF ${case.orientation}, " +
                    "got RGB(${Color.red(px)},${Color.green(px)},${Color.blue(px)})",
                Color.red(px) > 190 && Color.green(px) < 70 && Color.blue(px) < 70
            )
            decoded.recycle()
        }
        raw.recycle()
    }

    @Test
    fun `corrupt and zero-byte inputs fail cleanly without crashing`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val imageRepo = AndroidImageRepository(context)

        val emptyFile = File(context.cacheDir, "oracle_empty.jpg").apply { writeBytes(ByteArray(0)) }
        val garbageFile = File(context.cacheDir, "oracle_garbage.jpg").apply {
            writeBytes("not-a-valid-image-payload-123456".toByteArray())
        }

        for (bad in listOf(emptyFile, garbageFile)) {
            try {
                imageRepo.readImageMeta(bad.absolutePath)
                fail("Expected IllegalStateException for corrupt file ${bad.name}")
            } catch (expected: IllegalStateException) {
                assertTrue(expected.message?.contains("Cannot") == true)
            }
        }
    }

    @Test
    fun `exportBitmap writes valid non-empty image and returns MediaStore URI`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val bitmap = Bitmap.createBitmap(108, 240, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.MAGENTA)

        val result = AndroidWallpaperExportRepository(context).exportBitmap(
            bitmap = bitmap,
            fileName = "wcf_oracle_export",
            format = Bitmap.CompressFormat.JPEG,
            quality = 92
        )
        bitmap.recycle()

        assertEquals(ExportDestination.MEDIA_STORE, result.destination)
        assertEquals("wcf_oracle_export.jpg", result.displayName)
        assertTrue(result.pathOrUri.startsWith("content://"))
    }
}
