import java.security.MessageDigest
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.library")
    kotlin("android")
}

val ledgerAbi = providers.gradleProperty("ledgerAbi").getOrElse("arm64-v8a")
require(ledgerAbi == "arm64-v8a") { "Unsupported ledger ABI: $ledgerAbi" }

android {
    namespace = "com.paddle.ocr"
    compileSdk = 36
    defaultConfig {
        minSdk = 30
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
    }
}

// Keep pinned originals intact; apply memory & native-resource safety adaptations in a generated copy.
val generated = layout.buildDirectory.dir("generated/ledger-ort-memory")
val generatedAssets = layout.buildDirectory.dir("generated/ledger-ort-memory-assets")
val generateMemoryAdapter = tasks.register("generateLedgerOrtMemoryAdapter") {
    inputs.dir(layout.projectDirectory.dir("src/main/java"))
    inputs.file(layout.projectDirectory.file("build.gradle.kts"))
    outputs.dir(generated)
    outputs.dir(generatedAssets)
    doLast {
        fun replaceExactOnce(source: String, label: String, target: String, replacement: String): String {
            val normalizedSource = source.replace("\r\n", "\n")
            val normalizedTarget = target.replace("\r\n", "\n")
            val parts = normalizedSource.split(normalizedTarget)
            require(parts.size == 2) { "Pinned SDK anchor mismatch in $label (matches=${parts.size - 1}); review adapter" }
            return parts[0] + replacement.replace("\r\n", "\n") + parts[1]
        }

        val sourceRoot = layout.projectDirectory.dir("src/main/java").asFile
        val ortOriginal = sourceRoot.resolve("com/paddle/ocr/engine/ORTSessionManager.kt")
        val ortSource = ortOriginal.readText()
        val ortAdapted = replaceExactOnce(
            source = ortSource,
            label = "ORTSessionManager.kt",
            target = "            setIntraOpNumThreads(config.numThreads)",
            replacement = "            setIntraOpNumThreads(config.numThreads)\n            setCPUArenaAllocator(false) // Avoid retaining large scratch arenas.",
        )

        val bitmapOriginal = sourceRoot.resolve("com/paddle/ocr/util/BitmapUtils.kt")
        val bitmapAdapted = replaceExactOnce(
            source = bitmapOriginal.readText(),
            label = "BitmapUtils.kt",
            target = """
                |    private fun bitmapToMat(bitmap: Bitmap, colorConversionCode: Int): Mat {
                |        val bmp = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                |        val rgba = Mat(bmp.height, bmp.width, CvType.CV_8UC4)
                |        val dst = Mat()
                |        return try {
                |            Utils.bitmapToMat(bmp, rgba)
                |            Imgproc.cvtColor(rgba, dst, colorConversionCode)
                |            dst
                |        } catch (t: Throwable) {
                |            dst.release()
                |            throw t
                |        } finally {
                |            bmp.recycle()
                |            rgba.release()
                |        }
                |    }
            """.trimMargin(),
            replacement = """
                |    fun shouldReuseConfigName(configName: String?): Boolean = configName == "ARGB_8888"
                |
                |    private fun bitmapToMat(bitmap: Bitmap, colorConversionCode: Int): Mat {
                |        check(!bitmap.isRecycled) { "Input bitmap is already recycled" }
                |        val reuse = shouldReuseConfigName(bitmap.config?.name)
                |        val bmp = if (reuse) {
                |            bitmap
                |        } else {
                |            bitmap.copy(Bitmap.Config.ARGB_8888, false)
                |                ?: throw IllegalStateException("Failed to copy bitmap to ARGB_8888")
                |        }
                |        var rgba: Mat? = null
                |        var dst: Mat? = null
                |        return try {
                |            val rgbaMat = Mat(bmp.height, bmp.width, CvType.CV_8UC4)
                |            rgba = rgbaMat
                |            Utils.bitmapToMat(bmp, rgbaMat)
                |            val dstMat = Mat()
                |            dst = dstMat
                |            Imgproc.cvtColor(rgbaMat, dstMat, colorConversionCode)
                |            dst = null
                |            dstMat
                |        } catch (t: Throwable) {
                |            dst?.release()
                |            throw t
                |        } finally {
                |            rgba?.release()
                |            if (!reuse) bmp.recycle()
                |        }
                |    }
            """.trimMargin(),
        )

        val recOriginal = sourceRoot.resolve("com/paddle/ocr/preprocess/RecPreprocessor.kt")
        val recAdapted = replaceExactOnce(
            source = recOriginal.readText(),
            label = "RecPreprocessor.kt",
            target = """
                |    fun preprocessBatch(crops: List<Mat>): RecPreprocessResult {
                |        // Convert BGR to RGB and resize to fixed height while preserving aspect ratio
                |        val resizedMats = mutableListOf<Mat>()
                |        for (crop in crops) {
                |            // Convert BGR to RGB (model expects RGB input)
                |            val rgb = Mat()
                |            Imgproc.cvtColor(crop, rgb, Imgproc.COLOR_BGR2RGB)
                |            val h = rgb.rows()
                |            val w = rgb.cols()
                |            val aspectRatio = if (h > 0) w.toDouble() / h else 1.0
                |            val newW = ceil(FIXED_HEIGHT * aspectRatio).toInt().coerceAtMost(MAX_IMG_W)
                |            val dst = Mat()
                |            Imgproc.resize(rgb, dst, Size(newW.toDouble(), FIXED_HEIGHT.toDouble()), 0.0, 0.0, Imgproc.INTER_LINEAR)
                |            rgb.release()
                |            resizedMats.add(dst)
                |        }
                |
                |        // Convert to float and normalize: (x / 255 - 0.5) / 0.5 = x / 127.5 - 1
                |        val floatMats = mutableListOf<Mat>()
                |        for (mat in resizedMats) {
                |            val floatMat = Mat(mat.rows(), mat.cols(), CvType.CV_32FC3)
                |            mat.convertTo(floatMat, CvType.CV_32F)
                |            // Use Scalar with all 3 channels set — single-value Scalar only sets val[0]!
                |            Core.divide(floatMat, org.opencv.core.Scalar(127.5, 127.5, 127.5), floatMat)
                |            Core.subtract(floatMat, org.opencv.core.Scalar(1.0, 1.0, 1.0), floatMat)
                |
                |            floatMats.add(floatMat)
                |            mat.release()  // Release resized mat
                |        }
                |        resizedMats.clear()
                |
                |        val maxW = floatMats.maxOf { it.cols() }
                |        val n = floatMats.size
                |
                |        // Pad to max width
                |        val paddedMats = mutableListOf<Mat>()
                |        for (mat in floatMats) {
                |            if (mat.cols() == maxW) {
                |                paddedMats.add(mat)
                |            } else {
                |                val padded = Mat(FIXED_HEIGHT, maxW, CvType.CV_32FC3, org.opencv.core.Scalar(0.0))
                |                val roi = padded.submat(0, FIXED_HEIGHT, 0, mat.cols())
                |                mat.copyTo(roi)
                |                roi.release()
                |                mat.release()
                |                paddedMats.add(padded)
                |            }
                |        }
                |        floatMats.clear()
                |
                |        // Build tensor data
                |        val channelSize = FIXED_HEIGHT * maxW
                |        val tensorData = FloatArray(n * 3 * channelSize)
                |        for (b in 0 until n) {
                |            val mat = paddedMats[b]
                |            val channels = mutableListOf<Mat>()
                |            Core.split(mat, channels)
                |            for (c in 0..2) {
                |                val buf = FloatArray(channelSize)
                |                channels[c].get(0, 0, buf)
                |                System.arraycopy(buf, 0, tensorData, (b * 3 + c) * channelSize, channelSize)
                |                channels[c].release()
                |            }
                |            mat.release()
                |        }
                |        paddedMats.clear()
                |
                |        return RecPreprocessResult(
                |            tensorData = tensorData,
                |            shape = longArrayOf(n.toLong(), 3, FIXED_HEIGHT.toLong(), maxW.toLong()),
                |        )
                |    }
            """.trimMargin(),
            replacement = """
                |    fun computeTargetWidth(width: Int, height: Int): Int {
                |        val aspectRatio = if (height > 0) width.toDouble() / height else 1.0
                |        return ceil(FIXED_HEIGHT * aspectRatio).toInt().coerceAtLeast(1).coerceAtMost(MAX_IMG_W)
                |    }
                |
                |    fun preprocessBatch(crops: List<Mat>): RecPreprocessResult {
                |        val resizedMats = mutableListOf<Mat>()
                |        val floatMats = mutableListOf<Mat>()
                |        val paddedMats = mutableListOf<Mat>()
                |        try {
                |            // Convert BGR to RGB and resize to fixed height while preserving aspect ratio
                |            for (crop in crops) {
                |                val rgb = Mat()
                |                var dst: Mat? = null
                |                try {
                |                    Imgproc.cvtColor(crop, rgb, Imgproc.COLOR_BGR2RGB)
                |                    val newW = computeTargetWidth(rgb.cols(), rgb.rows())
                |                    val resized = Mat()
                |                    dst = resized
                |                    Imgproc.resize(rgb, resized, Size(newW.toDouble(), FIXED_HEIGHT.toDouble()), 0.0, 0.0, Imgproc.INTER_LINEAR)
                |                    resizedMats.add(resized)
                |                    dst = null
                |                } finally {
                |                    dst?.release()
                |                    rgb.release()
                |                }
                |            }
                |
                |            // Convert to float and normalize: (x / 255 - 0.5) / 0.5 = x / 127.5 - 1
                |            for (mat in resizedMats) {
                |                var floatMat: Mat? = null
                |                try {
                |                    val converted = Mat(mat.rows(), mat.cols(), CvType.CV_32FC3)
                |                    floatMat = converted
                |                    mat.convertTo(converted, CvType.CV_32F)
                |                    // Use Scalar with all 3 channels set — single-value Scalar only sets val[0]!
                |                    Core.divide(converted, org.opencv.core.Scalar(127.5, 127.5, 127.5), converted)
                |                    Core.subtract(converted, org.opencv.core.Scalar(1.0, 1.0, 1.0), converted)
                |                    floatMats.add(converted)
                |                    floatMat = null
                |                } finally {
                |                    floatMat?.release()
                |                }
                |            }
                |            resizedMats.forEach { it.release() }
                |            resizedMats.clear()
                |
                |            val maxW = floatMats.maxOf { it.cols() }
                |            val n = floatMats.size
                |
                |            // Pad to max width
                |            val floatIter = floatMats.iterator()
                |            while (floatIter.hasNext()) {
                |                val mat = floatIter.next()
                |                floatIter.remove()
                |                if (mat.cols() == maxW) {
                |                    paddedMats.add(mat)
                |                } else {
                |                    var padded: Mat? = null
                |                    var roi: Mat? = null
                |                    try {
                |                        val paddedMat = Mat(FIXED_HEIGHT, maxW, CvType.CV_32FC3, org.opencv.core.Scalar(0.0))
                |                        padded = paddedMat
                |                        val roiMat = paddedMat.submat(0, FIXED_HEIGHT, 0, mat.cols())
                |                        roi = roiMat
                |                        mat.copyTo(roiMat)
                |                        paddedMats.add(paddedMat)
                |                        padded = null
                |                    } finally {
                |                        roi?.release()
                |                        padded?.release()
                |                        mat.release()
                |                    }
                |                }
                |            }
                |
                |            // Build tensor data
                |            val channelSize = FIXED_HEIGHT * maxW
                |            val tensorData = FloatArray(n * 3 * channelSize)
                |            for (b in 0 until n) {
                |                val mat = paddedMats[b]
                |                val channels = mutableListOf<Mat>()
                |                try {
                |                    Core.split(mat, channels)
                |                    for (c in 0..2) {
                |                        val buf = FloatArray(channelSize)
                |                        channels[c].get(0, 0, buf)
                |                        System.arraycopy(buf, 0, tensorData, (b * 3 + c) * channelSize, channelSize)
                |                    }
                |                } finally {
                |                    channels.forEach { it.release() }
                |                }
                |            }
                |
                |            return RecPreprocessResult(
                |                tensorData = tensorData,
                |                shape = longArrayOf(n.toLong(), 3, FIXED_HEIGHT.toLong(), maxW.toLong()),
                |            )
                |        } finally {
                |            resizedMats.forEach { it.release() }
                |            resizedMats.clear()
                |            floatMats.forEach { it.release() }
                |            floatMats.clear()
                |            paddedMats.forEach { it.release() }
                |            paddedMats.clear()
                |        }
                |    }
            """.trimMargin(),
        )

        val cropOriginal = sourceRoot.resolve("com/paddle/ocr/postprocess/QuadTextCrop.kt")
        val cropAdapted = replaceExactOnce(
            source = cropOriginal.readText(),
            label = "QuadTextCrop.kt",
            target = """
                |    fun crop(src: Mat, box: OCRBox): Mat {
                |        // Align with PaddleX CropByPolys.get_minarea_rect_crop: recompute minAreaRect
                |        // from the detected quad before perspective transform.
                |        val rectPoints = box.points.map { Point(it.x.toDouble(), it.y.toDouble()) }
                |        val rectInput = MatOfPoint2f()
                |        rectInput.fromList(rectPoints)
                |        val boundingBox = Imgproc.minAreaRect(rectInput)
                |        rectInput.release()
                |
                |        val boxPoints = Array(4) { Point() }
                |        boundingBox.points(boxPoints)
                |        val ordered = QuadGeometry.orderMinAreaRectPoints(boxPoints)
                |
                |        val widthTop = hypot(ordered[0].x - ordered[1].x, ordered[0].y - ordered[1].y)
                |        val widthBottom = hypot(ordered[2].x - ordered[3].x, ordered[2].y - ordered[3].y)
                |        val heightLeft = hypot(ordered[0].x - ordered[3].x, ordered[0].y - ordered[3].y)
                |        val heightRight = hypot(ordered[1].x - ordered[2].x, ordered[1].y - ordered[2].y)
                |
                |        val dstW = max(widthTop, widthBottom).toInt().coerceAtLeast(1)
                |        val dstH = max(heightLeft, heightRight).toInt().coerceAtLeast(1)
                |
                |        val srcPts = MatOfPoint2f()
                |        srcPts.fromList(ordered)
                |        val dstPts = MatOfPoint2f()
                |        dstPts.fromList(
                |            listOf(
                |                Point(0.0, 0.0),
                |                Point(dstW.toDouble(), 0.0),
                |                Point(dstW.toDouble(), dstH.toDouble()),
                |                Point(0.0, dstH.toDouble()),
                |            )
                |        )
                |        val m = Imgproc.getPerspectiveTransform(srcPts, dstPts)
                |        srcPts.release()
                |        dstPts.release()
                |
                |        val dst = Mat(dstH, dstW, CvType.CV_8UC3)
                |        Imgproc.warpPerspective(
                |            src,
                |            dst,
                |            m,
                |            Size(dstW.toDouble(), dstH.toDouble()),
                |            Imgproc.INTER_CUBIC,
                |            Core.BORDER_REPLICATE,
                |        )
                |        m.release()
                |
                |        if (dst.rows().toDouble() / dst.cols() >= VERTICAL_CROP_RATIO) {
                |            val rotated = Mat()
                |            Core.rotate(dst, rotated, Core.ROTATE_90_COUNTERCLOCKWISE)
                |            dst.release()
                |            return rotated
                |        }
                |        return dst
                |    }
            """.trimMargin(),
            replacement = """
                |    fun computeCropDimensions(ordered: List<Point>): Pair<Int, Int> {
                |        val widthTop = hypot(ordered[0].x - ordered[1].x, ordered[0].y - ordered[1].y)
                |        val widthBottom = hypot(ordered[2].x - ordered[3].x, ordered[2].y - ordered[3].y)
                |        val heightLeft = hypot(ordered[0].x - ordered[3].x, ordered[0].y - ordered[3].y)
                |        val heightRight = hypot(ordered[1].x - ordered[2].x, ordered[1].y - ordered[2].y)
                |        val dstW = max(widthTop, widthBottom).toInt().coerceAtLeast(1)
                |        val dstH = max(heightLeft, heightRight).toInt().coerceAtLeast(1)
                |        return dstW to dstH
                |    }
                |
                |    fun crop(src: Mat, box: OCRBox): Mat {
                |        // Align with PaddleX CropByPolys.get_minarea_rect_crop: recompute minAreaRect
                |        // from the detected quad before perspective transform.
                |        val rectPoints = box.points.map { Point(it.x.toDouble(), it.y.toDouble()) }
                |        val boundingBox = MatOfPoint2f().let { rectInput ->
                |            try {
                |                rectInput.fromList(rectPoints)
                |                Imgproc.minAreaRect(rectInput)
                |            } finally {
                |                rectInput.release()
                |            }
                |        }
                |
                |        val boxPoints = Array(4) { Point() }
                |        boundingBox.points(boxPoints)
                |        val ordered = QuadGeometry.orderMinAreaRectPoints(boxPoints)
                |        val (dstW, dstH) = computeCropDimensions(ordered)
                |
                |        var srcPts: MatOfPoint2f? = null
                |        var dstPts: MatOfPoint2f? = null
                |        var m: Mat? = null
                |        var dst: Mat? = null
                |        var rotated: Mat? = null
                |        return try {
                |            val srcMat = MatOfPoint2f()
                |            srcPts = srcMat
                |            srcMat.fromList(ordered)
                |            val dstMatPts = MatOfPoint2f()
                |            dstPts = dstMatPts
                |            dstMatPts.fromList(
                |                listOf(
                |                    Point(0.0, 0.0),
                |                    Point(dstW.toDouble(), 0.0),
                |                    Point(dstW.toDouble(), dstH.toDouble()),
                |                    Point(0.0, dstH.toDouble()),
                |                )
                |            )
                |            val transform = Imgproc.getPerspectiveTransform(srcMat, dstMatPts)
                |            m = transform
                |
                |            val warped = Mat(dstH, dstW, CvType.CV_8UC3)
                |            dst = warped
                |            Imgproc.warpPerspective(
                |                src,
                |                warped,
                |                transform,
                |                Size(dstW.toDouble(), dstH.toDouble()),
                |                Imgproc.INTER_CUBIC,
                |                Core.BORDER_REPLICATE,
                |            )
                |
                |            if (warped.rows().toDouble() / warped.cols() >= VERTICAL_CROP_RATIO) {
                |                val rotMat = Mat()
                |                rotated = rotMat
                |                Core.rotate(warped, rotMat, Core.ROTATE_90_COUNTERCLOCKWISE)
                |                rotated = null
                |                rotMat
                |            } else {
                |                dst = null
                |                warped
                |            }
                |        } finally {
                |            rotated?.release()
                |            dst?.release()
                |            m?.release()
                |            dstPts?.release()
                |            srcPts?.release()
                |        }
                |    }
            """.trimMargin(),
        )

        val detOriginal = sourceRoot.resolve("com/paddle/ocr/preprocess/DetPreprocessor.kt")
        val detAdapted = replaceExactOnce(
            source = detOriginal.readText(),
            label = "DetPreprocessor.kt",
            target = """
                |        val originalH = src.rows()
                |        val originalW = src.cols()
                |        val input = if (imgMode.uppercase() == "RGB") {
                |            Mat().also { Imgproc.cvtColor(src, it, Imgproc.COLOR_BGR2RGB) }
                |        } else {
                |            src
                |        }
                |
                |        val resized = ImageUtils.resizeToMultipleOf32(input, limitSideLen, limitType, maxSideLimit)
                |        if (input !== src) input.release()
                |
                |        val h = resized.rows()
                |        val w = resized.cols()
                |        val floatMat = Mat(h, w, CvType.CV_32FC3)
                |        resized.convertTo(floatMat, CvType.CV_32F)
                |
                |        val channels = mutableListOf<Mat>()
                |        Core.split(floatMat, channels)
                |        for (c in 0..2) {
                |            Core.multiply(channels[c], Scalar(scale), channels[c])
                |            Core.subtract(channels[c], Scalar(mean[c]), channels[c])
                |            Core.divide(channels[c], Scalar(std[c]), channels[c])
                |        }
                |        resized.release()
                |        floatMat.release()
                |
                |        val channelSize = h * w
                |        val tensorData = FloatArray(3 * channelSize)
                |        for (c in 0..2) {
                |            val chan = channels[c]
                |            val buf = FloatArray(channelSize)
                |            chan.get(0, 0, buf)
                |            System.arraycopy(buf, 0, tensorData, c * channelSize, channelSize)
                |            chan.release()
                |        }
                |
                |        return DetPreprocessResult(
                |            tensorData = tensorData,
                |            shape = longArrayOf(1, 3, h.toLong(), w.toLong()),
                |            originalH = originalH,
                |            originalW = originalW,
                |        )
            """.trimMargin(),
            replacement = """
                |        val originalH = src.rows()
                |        val originalW = src.cols()
                |        var convertedInput: Mat? = null
                |        var resized: Mat? = null
                |        var floatMat: Mat? = null
                |        val channels = mutableListOf<Mat>()
                |        try {
                |            val input = if (imgMode.uppercase() == "RGB") {
                |                Mat().also {
                |                    convertedInput = it
                |                    Imgproc.cvtColor(src, it, Imgproc.COLOR_BGR2RGB)
                |                }
                |            } else {
                |                src
                |            }
                |
                |            val resizedMat = ImageUtils.resizeToMultipleOf32(input, limitSideLen, limitType, maxSideLimit)
                |            resized = resizedMat
                |            convertedInput?.release()
                |            convertedInput = null
                |
                |            val h = resizedMat.rows()
                |            val w = resizedMat.cols()
                |            val floatM = Mat(h, w, CvType.CV_32FC3)
                |            floatMat = floatM
                |            resizedMat.convertTo(floatM, CvType.CV_32F)
                |
                |            Core.split(floatM, channels)
                |            for (c in 0..2) {
                |                Core.multiply(channels[c], Scalar(scale), channels[c])
                |                Core.subtract(channels[c], Scalar(mean[c]), channels[c])
                |                Core.divide(channels[c], Scalar(std[c]), channels[c])
                |            }
                |            resizedMat.release()
                |            resized = null
                |            floatM.release()
                |            floatMat = null
                |
                |            val channelSize = h * w
                |            val tensorData = FloatArray(3 * channelSize)
                |            for (c in 0..2) {
                |                val chan = channels[c]
                |                val buf = FloatArray(channelSize)
                |                chan.get(0, 0, buf)
                |                System.arraycopy(buf, 0, tensorData, c * channelSize, channelSize)
                |            }
                |
                |            return DetPreprocessResult(
                |                tensorData = tensorData,
                |                shape = longArrayOf(1, 3, h.toLong(), w.toLong()),
                |                originalH = originalH,
                |                originalW = originalW,
                |            )
                |        } finally {
                |            channels.forEach { it.release() }
                |            channels.clear()
                |            floatMat?.release()
                |            resized?.release()
                |            convertedInput?.release()
                |        }
            """.trimMargin(),
        )

        val adaptedByFile = mapOf(
            ortOriginal to ortAdapted,
            bitmapOriginal to bitmapAdapted,
            recOriginal to recAdapted,
            cropOriginal to cropAdapted,
            detOriginal to detAdapted,
        )
        sourceRoot.walkTopDown().filter { it.isFile && it.extension in listOf("kt", "java") }.forEach {
            val target = generated.get().asFile.resolve(it.relativeTo(sourceRoot))
            target.parentFile.mkdirs()
            val adaptedText = adaptedByFile[it]
            if (adaptedText != null) target.writeText(adaptedText) else target.writeBytes(it.readBytes())
        }
        fun sha(text: String) = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        val assets = generatedAssets.get().asFile
        assets.mkdirs()
        assets.resolve("paddle-runtime-policy.json").writeText(
            """{"cpuArena":false,"arenaShrink":false,"detectionOnlyNoArena":false,"detectionCpuArena":false,"recognitionCpuArena":false,"originalSourceSha256":"${sha(ortSource)}","adaptedSourceSha256":"${sha(ortAdapted)}","change":"setCPUArenaAllocator(false), reuse non-hardware ARGB_8888 bitmaps with null-safe copy, clamp RecPreprocessor width >= 1, and release intermediate OpenCV Mats in try/finally"}""",
        )
        assets.resolve("licenses").mkdirs()
        assets.resolve("licenses/PaddleOCR-memory-adapter.txt").writeText(
            """
            ORTSessionManager, BitmapUtils, RecPreprocessor, QuadTextCrop, and DetPreprocessor
            derived from pinned PaddlePaddle/PaddleOCR Apache-2.0 source.
            Copyright (c) 2026 PaddlePaddle Authors. Original copyright and license retained.
            QingJian modifications:
            - ORTSessionManager: setCPUArenaAllocator(false).
            - BitmapUtils: reuse non-hardware ARGB_8888 bitmaps, null-check temporary copy, recycle only internal copy.
            - RecPreprocessor: clamp target width >= 1 and release intermediate Mats in try/finally.
            - QuadTextCrop & DetPreprocessor: release intermediate Mats in try/finally.
            Original pinned SDK source files remain unchanged; generated adapter replaces only these classes.
            """.trimIndent() + "\n",
        )
    }
}

android.sourceSets.getByName("main").java.setSrcDirs(listOf(generated))
kotlin.sourceSets.getByName("main").kotlin.setSrcDirs(listOf(generated))
android.sourceSets.getByName("main").assets.srcDir(generatedAssets)
tasks.matching { it.name.startsWith("compile") && it.name.endsWith("Kotlin") }.configureEach {
    dependsOn(generateMemoryAdapter)
}
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }.configureEach {
    dependsOn(generateMemoryAdapter)
}

dependencies {
    for (runtime in listOf("onnxruntime-reduced", "opencv-minimal")) {
        // compileOnly here so :paddle-ocr-sdk:assembleDebug builds a valid AAR under AGP 8.9+;
        // :app declares implementation() on the same pinned reduced AARs so classes and 16KB-aligned .so libs are packaged into the APK.
        compileOnly(
            files(
                rootProject.file(".tools/ocr-native/$runtime-$ledgerAbi.aar").also {
                    require(it.isFile) { "Run scripts/prepare-ledger-build.py before Gradle" }
                },
            ),
        )
    }
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}
