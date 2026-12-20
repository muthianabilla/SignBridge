package edu.postech.signbridge

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import edu.postech.signbridge.turn.SignBridgeViewModel
import edu.postech.signbridge.ui.UnifiedBridgeScreen
import edu.postech.signbridge.ui.theme.SignBridgeTheme
import edu.postech.signbridge.vision.MediaPipeSignRecognizer

class MainActivity : ComponentActivity() {

    private val viewModel: SignBridgeViewModel by viewModels {
        SignBridgeViewModel.provideFactory(
            applicationContext = applicationContext,
            signRecognizer = MediaPipeSignRecognizer(applicationContext),
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
            edu.postech.signbridge.ml.NativeLibSmokeTest.run(applicationContext)
        // The child signs without touching the phone, so the normal screen timeout
        // would dim and lock it mid-conversation.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableEdgeToEdge()
        setContent {
            SignBridgeTheme {
                UnifiedBridgeScreen(viewModel = viewModel)
            }
        }
    }
}
