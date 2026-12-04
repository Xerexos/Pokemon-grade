package com.pokegrade.app.analysis

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.pokegrade.core.grading.GradeModelBlend
import com.pokegrade.core.grading.GradeModelInfo
import com.pokegrade.core.grading.GradeResult
import com.pokegrade.core.grading.ModelGrade
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * The trained grading model (tools/model/train_grade_model.py). It is added
 * to the app at build time when one has been published; without it the app
 * grades from its measurements alone.
 */
class GradeModel private constructor(private val interpreter: Interpreter, val info: GradeModelInfo) {

    private val input = ByteBuffer.allocateDirect(4 * info.inputWidth * info.inputHeight * 3).order(ByteOrder.nativeOrder())
    private val output = Array(1) { FloatArray(info.grades.size) }
    private val pixels = IntArray(info.inputWidth * info.inputHeight)

    /** The model's grade for a card cropped to its outline. */
    @Synchronized
    fun predict(card: Bitmap): ModelGrade {
        val scaled = Bitmap.createScaledBitmap(card, info.inputWidth, info.inputHeight, true)
        scaled.getPixels(pixels, 0, info.inputWidth, 0, 0, info.inputWidth, info.inputHeight)
        if (scaled !== card) scaled.recycle()
        input.rewind()
        for (p in pixels) {
            // The model takes 0-255 RGB; its own first layer rescales.
            input.putFloat(((p shr 16) and 0xFF).toFloat())
            input.putFloat(((p shr 8) and 0xFF).toFloat())
            input.putFloat((p and 0xFF).toFloat())
        }
        input.rewind()
        interpreter.run(input, output)
        return ModelGrade(info.grades, output[0])
    }

    /** Blend the model into a measured grade; returns [grade] unchanged if anything goes wrong. */
    fun refine(grade: GradeResult, card: Bitmap): GradeResult =
        runCatching { GradeModelBlend.apply(grade, predict(card), info) }
            .onFailure { Log.w(TAG, "Grading model failed", it) }
            .getOrDefault(grade)

    companion object {
        private const val TAG = "GradeModel"
        const val MODEL_ASSET = "grade_model.tflite"
        const val INFO_ASSET = "grade_model.json"

        /** Loads the bundled model, or null when the app was built without one. */
        fun load(context: Context): GradeModel? = runCatching {
            val info = context.assets.open(INFO_ASSET).use { GradeModelInfo.parse(it.readBytes().decodeToString()) }
            val buffer = context.assets.openFd(MODEL_ASSET).use { fd ->
                FileInputStream(fd.fileDescriptor).channel.use { ch ->
                    ch.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
                }
            }
            GradeModel(Interpreter(buffer, Interpreter.Options().setNumThreads(2)), info)
        }.onFailure { Log.i(TAG, "No grading model bundled: grading from measurements only") }.getOrNull()
    }
}
