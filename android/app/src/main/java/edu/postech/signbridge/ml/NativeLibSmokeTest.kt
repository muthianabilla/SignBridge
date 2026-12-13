package edu.postech.signbridge.ml

import android.content.Context
import android.util.Log
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

object NativeLibSmokeTest {

    private const val TAG = "SmokeTest"

    fun run(context: Context) {
        checkHandLandmarker(context)
        checkInterpreter(context)
    }

    private fun checkHandLandmarker(context: Context) {
        try {
            val options = HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(
                    BaseOptions.builder()
                        .setModelAssetPath("hand_landmarker.task")
                        .build()
                )
                .setRunningMode(RunningMode.IMAGE)
                .setNumHands(2)
                .build()

            HandLandmarker.createFromOptions(context, options).use {
                Log.i(TAG, "MediaPipe OK: hand landmarker created and closed")
            }
        } catch (error: Throwable) {
            Log.e(TAG, "MediaPipe FAILED", error)
        }
    }

    private fun checkInterpreter(context: Context) {
        try {
            val interpreter = Interpreter(loadAsset(context, "signbridge_v2.tflite"))
            val inputShape = interpreter.getInputTensor(0).shape().joinToString()
            val outputShape = interpreter.getOutputTensor(0).shape().joinToString()
            Log.i(TAG, "LiteRT OK: input [$inputShape], output [$outputShape]")
            interpreter.close()
        } catch (error: Throwable) {
            Log.e(TAG, "LiteRT FAILED", error)
        }
    }

    private fun loadAsset(context: Context, assetName: String): MappedByteBuffer {
        context.assets.openFd(assetName).use { descriptor ->
            FileInputStream(descriptor.fileDescriptor).use { stream ->
                return stream.channel.map(
                    FileChannel.MapMode.READ_ONLY,
                    descriptor.startOffset,
                    descriptor.declaredLength,
                )
            }
        }
    }
}
