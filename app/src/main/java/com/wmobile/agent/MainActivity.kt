package com.wmobile.agent

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import com.wmobile.agent.ui.AgentApp
import com.wmobile.agent.ui.AgentViewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as AgentApplication).container
        setContent {
            val agentViewModel: AgentViewModel = viewModel(
                factory = object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : ViewModel> create(modelClass: Class<T>): T {
                        return AgentViewModel(
                            container.repository,
                            container.sessionManager,
                            container.storageManager,
                            container.gateway,
                            container.fileBrowser,
                            container.searchConfigStore,
                            container.webSearchService,
                            container.fetchConfigStore,
                            container.webFetchService,
                        ) as T
                    }
                },
            )
            AgentApp(agentViewModel)
        }
        container.webViewEngine.attach(this)
    }

    override fun onDestroy() {
        (application as AgentApplication).container.webViewEngine.detach(this)
        super.onDestroy()
    }
}
