package moe.flinty.oamail

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import moe.flinty.oamail.ui.OAMailApp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // No token / TLS handling here: the app container owns secrets, the UI only sees redacted state.
        val dependencies = (application as OAMailApplication).container
        setContent {
            OAMailApp(dependencies = dependencies)
        }
    }
}
