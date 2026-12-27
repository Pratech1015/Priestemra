package com.priestemra

import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import com.priestemra.ui.camera.CameraScreen
import com.priestemra.ui.theme.PriestemraTheme
import com.priestemra.ui.theme.SamsungBlack
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

class MainActivity : ComponentActivity() {

    private val _volumeShutterEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val volumeShutterEvents = _volumeShutterEvents.asSharedFlow()

    var volumeKeyShutterEnabled: Boolean = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            PriestemraTheme(darkTheme = true) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = SamsungBlack
                ) {
                    CameraScreen()
                }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (volumeKeyShutterEnabled &&
            (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP)
        ) {
            if (event?.repeatCount == 0) {
                _volumeShutterEvents.tryEmit(Unit)
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
