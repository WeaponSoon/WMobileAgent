package com.wmobile.agent

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.wmobile.agent.data.ShareManager
import com.wmobile.agent.ui.AgentApp
import com.wmobile.agent.ui.AgentViewModel

class MainActivity : ComponentActivity() {
    private val container
        get() = (application as AgentApplication).container

    private val agentViewModel: AgentViewModel by viewModels {
        AgentViewModelFactory((application as AgentApplication).container)
    }

    private var shareIntentConsumed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        shareIntentConsumed = savedInstanceState?.getBoolean(KEY_SHARE_INTENT_CONSUMED, false) ?: false
        if (!shareIntentConsumed) {
            val startIntent = intent
            if (startIntent != null && ShareManager.isShareIntent(startIntent)) {
                shareIntentConsumed = true
                agentViewModel.handleIncomingShareIntent(startIntent)
            }
        }
        setContent {
            AgentApp(agentViewModel)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (ShareManager.isShareIntent(intent)) {
            shareIntentConsumed = true
            agentViewModel.handleIncomingShareIntent(intent)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_SHARE_INTENT_CONSUMED, shareIntentConsumed)
    }

    private companion object {
        const val KEY_SHARE_INTENT_CONSUMED = "share_intent_consumed"
    }
}

private class AgentViewModelFactory(private val container: AppContainer) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        return AgentViewModel(
            container.repository,
            container.sessionManager,
            container.commandTaskManager,
            container.gitAuthManager,
            container.gitCommandService,
            container.storageManager,
            container.gateway,
            container.fileBrowser,
            container.searchConfigStore,
            container.webSearchService,
            container.fetchConfigStore,
            container.webFetchService,
            container.providerQuotaService,
            container.shareManager,
            container.textReadingProgressStore,
            container.ttsManager,
        ) as T
    }
}
