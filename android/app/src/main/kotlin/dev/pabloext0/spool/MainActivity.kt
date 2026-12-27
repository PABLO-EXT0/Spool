package dev.pabloext0.spool

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import dev.pabloext0.spool.ui.SpoolNavHost
import dev.pabloext0.spool.ui.SpoolViewModel
import dev.pabloext0.spool.ui.theme.CinemaSheetTheme

class MainActivity : ComponentActivity() {
    private val viewModel: SpoolViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        setContent {
            CinemaSheetTheme {
                SpoolNavHost(actions = viewModel)
            }
        }
    }
}
