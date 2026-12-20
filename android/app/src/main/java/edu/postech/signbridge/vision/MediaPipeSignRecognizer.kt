package edu.postech.signbridge.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageProxy
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import edu.postech.signbridge.ml.SignPreprocessor
import edu.postech.signbridge.ml.SignPreprocessor.Point
import edu.postech.signbridge.model.HandLandmarkPoint
import edu.postech.signbridge.model.SignDetectionResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Real sign recognizer: CameraX frame -> MediaPipe landmarks -> SignPreprocessor -> GRU (TFLite).
 *
 * Runs on the CameraX analysis executor (one thread), so no locking is needed inside
 * analyzeCameraFrame. Not compiled in the authoring environment: build and check Logcat.
 */
class MediaPipeSignRecognizer(context: Context) : SignRecognizer {

    companion object {
        private const val TAG = "SignBridgeRecognizer"
        private const val PERF_TAG = "SignBridgePerf"

        /** Classify every Nth analysed frame. */
        private const val STRIDE = 3

        /** Run pose + face every Nth frame; reuse the last result in between. */
        private const val BODY_EVERY = 5

        /** Flip if on-device accuracy is far below the notebook's 80.6%. */
        private const val SWAP_HANDS = false

        /** Sliding window length. Training clips: median 25 frames, about 1 s. */
        private const val WINDOW_MS = 1_200L

        /** Do not classify until this many frames in the window contain a hand. */
        private const val MIN_HAND_FRAMES = 6
    }

    private val handLandmarker: HandLandmarker
    private val poseLandmarker: PoseLandmarker
    private val faceLandmarker: FaceLandmarker
    private val interpreter: Interpreter
    private val words: List<String>

    private val inputBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(4 * SignPreprocessor.T * SignPreprocessor.FEAT)
            .order(ByteOrder.nativeOrder())
    private val output: Array<FloatArray>

    private val mutableDetectionResults = MutableStateFlow(SignDetectionResult())
    override val detectionResults: StateFlow<SignDetectionResult> =
        mutableDetectionResults.asStateFlow()

    @Volatile private var recognitionEnabled = true

    // Window of (timestamp ms, frame)
    private val window = ArrayDeque<Pair<Long, SignPreprocessor.Frame>>()
    private var frameCounter = 0L
    private var lastTimestampMs = 0L

    // Last body result, reused between BODY_EVERY frames
    private var leftShoulder = SignPreprocessor.MISSING
    private var rightShoulder = SignPreprocessor.MISSING
    private var forehead = SignPreprocessor.MISSING
    private var nose = SignPreprocessor.MISSING
    private var chin = SignPreprocessor.MISSING

    // Perf counters
    private var perfFrames = 0
    private var perfStartMs = SystemClock.elapsedRealtime()
    private var perfMediapipeMs = 0L
    private var perfModelMs = 0L
    private var perfModelRuns = 0
    private var perfHandFrames = 0      // frames where MediaPipe found at least one hand
    private var perfBodyRuns = 0
    private var perfPoseFound = 0
    private var perfFaceFound = 0
    private var loggedFrameInfo = false
    private var lastWord: String? = null
    private var lastConfidence = 0f

    init {
        fun base(asset: String) = BaseOptions.builder().setModelAssetPath(asset).build()

        handLandmarker = HandLandmarker.createFromOptions(
            context,
            HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(base("hand_landmarker.task"))
                .setRunningMode(RunningMode.VIDEO)
                .setNumHands(2)
                .build(),
        )
        poseLandmarker = PoseLandmarker.createFromOptions(
            context,
            PoseLandmarker.PoseLandmarkerOptions.builder()
                .setBaseOptions(base("pose_landmarker_lite.task"))
                .setRunningMode(RunningMode.VIDEO)
                .setNumPoses(1)
                .build(),
        )
        faceLandmarker = FaceLandmarker.createFromOptions(
            context,
            FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(base("face_landmarker.task"))
                .setRunningMode(RunningMode.VIDEO)
                .setNumFaces(1)
                .build(),
        )

        interpreter = Interpreter(loadAsset(context, "signbridge_v2.tflite"))

        val config = context.assets.open("preprocess_config_v2.json")
            .bufferedReader().use { JSONObject(it.readText()) }
        val arr = config.getJSONArray("words")
        words = List(arr.length()) { arr.getString(it) }
        output = arrayOf(FloatArray(words.size))

        val inShape = interpreter.getInputTensor(0).shape().joinToString("x")
        Log.i(TAG, "ready: ${words.size} words, input $inShape")
    }

    override fun analyzeCameraFrame(imageProxy: ImageProxy) {
        try {
            if (!recognitionEnabled) {
                window.clear()   // cleared here, on the analysis thread, not in the setter
                return
            }

            val t0 = SystemClock.elapsedRealtime()
            val bitmap = uprightBitmap(imageProxy)
            if (!loggedFrameInfo) {
                loggedFrameInfo = true
                Log.i(
                    TAG,
                    "first frame: raw ${imageProxy.width}x${imageProxy.height} " +
                        "rotation=${imageProxy.imageInfo.rotationDegrees} " +
                        "upright ${bitmap.width}x${bitmap.height}",
                )
            }
            val image = BitmapImageBuilder(bitmap).build()

            // VIDEO mode needs strictly increasing timestamps.
            var ts = SystemClock.uptimeMillis()
            if (ts <= lastTimestampMs) ts = lastTimestampMs + 1
            lastTimestampMs = ts

            val hands = handLandmarker.detectForVideo(image, ts)

            if (frameCounter % BODY_EVERY == 0L) {
                val pose = poseLandmarker.detectForVideo(image, ts).landmarks().firstOrNull()
                leftShoulder = pose?.getOrNull(SignPreprocessor.POSE_LEFT_SHOULDER).toPoint()
                rightShoulder = pose?.getOrNull(SignPreprocessor.POSE_RIGHT_SHOULDER).toPoint()

                val face = faceLandmarker.detectForVideo(image, ts).faceLandmarks().firstOrNull()
                forehead = face?.getOrNull(SignPreprocessor.FACE_FOREHEAD).toPoint()
                nose = face?.getOrNull(SignPreprocessor.FACE_NOSE).toPoint()
                chin = face?.getOrNull(SignPreprocessor.FACE_CHIN).toPoint()

                perfBodyRuns++
                if (pose != null) perfPoseFound++
                if (face != null) perfFaceFound++
            }
            perfMediapipeMs += SystemClock.elapsedRealtime() - t0

            // Split hands into left / right using MediaPipe's handedness label.
            var left = List(SignPreprocessor.N_HAND) { SignPreprocessor.MISSING }
            var right = List(SignPreprocessor.N_HAND) { SignPreprocessor.MISSING }
            val overlay = mutableListOf<List<HandLandmarkPoint>>()
            if (hands.landmarks().isNotEmpty()) perfHandFrames++
            hands.landmarks().forEachIndexed { i, lm ->
                val pts = lm.map { Point(it.x(), it.y()) }
                overlay += lm.map { HandLandmarkPoint(it.x(), it.y()) }
                val label = hands.handedness().getOrNull(i)?.firstOrNull()?.categoryName()
                val isLeft = (label == "Left") != SWAP_HANDS
                if (isLeft) left = pts else right = pts
            }

            val frame = SignPreprocessor.Frame(
                leftHand = left,
                rightHand = right,
                leftShoulder = leftShoulder,
                rightShoulder = rightShoulder,
                forehead = forehead,
                nose = nose,
                chin = chin,
            )
            window.addLast(ts to frame)
            while (window.isNotEmpty() && ts - window.first().first > WINDOW_MS) window.removeFirst()

            val handFrames = window.count { (_, f) -> f.leftHand[0].valid || f.rightHand[0].valid }

            if (handFrames < MIN_HAND_FRAMES) {
                lastWord = null
                lastConfidence = 0f
            } else if (frameCounter % STRIDE == 0L) {
                classify()
            }

            mutableDetectionResults.value = SignDetectionResult(
                recognizedWord = lastWord,
                confidenceScore = lastConfidence,
                detectedHands = overlay,
                timestampMilliseconds = System.currentTimeMillis(),
            )

            frameCounter++
            logPerf()
        } catch (error: Throwable) {
            Log.e(TAG, "frame failed", error)
        } finally {
            imageProxy.close()
        }
    }

    private fun classify() {
        val t0 = SystemClock.elapsedRealtime()
        val input = SignPreprocessor.buildInput(window.map { it.second })
        inputBuffer.rewind()
        inputBuffer.asFloatBuffer().put(input)
        inputBuffer.rewind()
        interpreter.run(inputBuffer, output)

        val probs = output[0]
        var best = 0
        for (i in probs.indices) if (probs[i] > probs[best]) best = i
        lastWord = words[best]
        lastConfidence = probs[best]

        perfModelMs += SystemClock.elapsedRealtime() - t0
        perfModelRuns++
    }

    /** CameraX gives sensor orientation; MediaPipe and the training data expect upright. */
    private fun uprightBitmap(imageProxy: ImageProxy): Bitmap {
        val raw = imageProxy.toBitmap()
        val rotation = imageProxy.imageInfo.rotationDegrees
        if (rotation == 0) return raw
        val m = Matrix().apply { postRotate(rotation.toFloat()) }
        return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
    }

    private fun logPerf() {
        perfFrames++
        if (perfFrames < 60) return
        val secs = (SystemClock.elapsedRealtime() - perfStartMs) / 1000f
        Log.i(
            PERF_TAG,
            ("fps=%.1f mediapipe=%.1fms/frame model=%.1fms/run top=%s %.2f " +
                "hands=%d/%d pose=%d/%d face=%d/%d").format(
                perfFrames / secs,
                perfMediapipeMs.toFloat() / perfFrames,
                if (perfModelRuns > 0) perfModelMs.toFloat() / perfModelRuns else 0f,
                lastWord, lastConfidence,
                perfHandFrames, perfFrames,
                perfPoseFound, perfBodyRuns,
                perfFaceFound, perfBodyRuns,
            ),
        )
        perfFrames = 0; perfMediapipeMs = 0; perfModelMs = 0; perfModelRuns = 0
        perfHandFrames = 0; perfBodyRuns = 0; perfPoseFound = 0; perfFaceFound = 0
        perfStartMs = SystemClock.elapsedRealtime()
    }

    override fun setRecognitionEnabled(isEnabled: Boolean) {
        recognitionEnabled = isEnabled
        if (!isEnabled) {
            mutableDetectionResults.value =
                SignDetectionResult(timestampMilliseconds = System.currentTimeMillis())
        }
    }

    override fun release() {
        runCatching { handLandmarker.close() }
        runCatching { poseLandmarker.close() }
        runCatching { faceLandmarker.close() }
        runCatching { interpreter.close() }
        mutableDetectionResults.value = SignDetectionResult()
    }

    private fun NormalizedLandmark?.toPoint(): Point =
        if (this == null) SignPreprocessor.MISSING else Point(x(), y())

    private fun loadAsset(context: Context, name: String) =
        context.assets.openFd(name).use { fd ->
            FileInputStream(fd.fileDescriptor).use { s ->
                s.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
            }
        }
}
