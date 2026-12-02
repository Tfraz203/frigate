package ai.frigate.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.remember
import androidx.lifecycle.viewmodel.compose.viewModel
import ai.frigate.android.data.FleetRepository
import ai.frigate.android.ui.FleetViewModel
import ai.frigate.android.ui.NvrApp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val repo = remember { FleetRepository(applicationContext) }
            val model: FleetViewModel = viewModel(factory = remember { FleetViewModel.factory(repo) })
            NvrApp(model)
        }
    }
}
