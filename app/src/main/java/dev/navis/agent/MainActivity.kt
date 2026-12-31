package dev.navis.agent

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dev.navis.agent.runtime.NavisRuntime
import dev.navis.agent.ui.NavisShell
import dev.navis.agent.ui.NavisTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val runtime = NavisRuntime.getOrInit(applicationContext)
        setContent { NavisTheme { NavisShell(runtime) } }
    }
}
