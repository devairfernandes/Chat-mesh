package com.chatmesh.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.chatmesh.app.theme.ChatMeshTheme
import com.chatmesh.core.model.MeshSettings
import com.chatmesh.features.chat.ChatScreen
import com.chatmesh.features.conversations.ConversationsScreen
import com.chatmesh.features.login.LoginScreen
import com.chatmesh.features.settings.SettingsScreen
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val localStore by lazy { SharedPreferencesLocalStore(applicationContext) }
    private val appContainer by lazy { AppContainer(localStore = localStore) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            ChatMeshTheme(dynamicColor = false) {
                ChatMeshNavRoot(
                    container = appContainer,
                    initialLoggedIn = localStore.currentIdentitySnapshot != null
                )
            }
        }
    }
}

private object Routes {
    const val LOGIN = "login"
    const val CONVERSATIONS = "conversations"
    const val CHAT = "chat/{conversationId}"
    const val SETTINGS = "settings"

    fun chat(conversationId: String) = "chat/$conversationId"
}

@Composable
private fun ChatMeshNavRoot(
    container: AppContainer,
    initialLoggedIn: Boolean
) {
    val navController = rememberNavController()
    val scope = rememberCoroutineScope()

    val identity by container.deviceIdentity.collectAsState(initial = null)
    val conversations by container.conversations.collectAsState(initial = emptyList())
    val settings by container.settings.collectAsState(initial = MeshSettings())
    val directoryUsers by container.directoryUsers.collectAsState(initial = emptyList())
    val isLoadingDirectory by container.isLoadingDirectory.collectAsState(initial = false)

    val startDestination = remember {
        if (initialLoggedIn) Routes.CONVERSATIONS else Routes.LOGIN
    }

    LaunchedEffect(identity?.userId) {
        val myUserId = identity?.userId ?: return@LaunchedEffect
        container.ensureRegisteredOnRelay()
        container.syncIncomingMessages()
        container.relayClient.observeIncomingEvents(myUserId) {
            container.syncIncomingMessages()
        }
    }

    NavHost(
        navController = navController,
        startDestination = startDestination
    ) {
        composable(Routes.LOGIN) {
            LoginScreen(
                onRegisterDevice = { displayName, handle ->
                    scope.launch {
                        container.registerDevice(displayName, handle)
                        navController.navigate(Routes.CONVERSATIONS) {
                            popUpTo(Routes.LOGIN) { inclusive = true }
                        }
                    }
                }
            )
        }

        composable(Routes.CONVERSATIONS) {
            ConversationsScreen(
                currentHandle = identity?.handle.orEmpty(),
                conversations = conversations,
                directoryUsers = directoryUsers,
                isLoadingDirectory = isLoadingDirectory,
                onRefreshDirectory = {
                    scope.launch { container.refreshDirectory() }
                },
                onConversationClick = { conversationId ->
                    navController.navigate(Routes.chat(conversationId))
                },
                onCreateConversation = { name, handle ->
                    scope.launch {
                        val id = container.createConversation(name, handle)
                        navController.navigate(Routes.chat(id))
                    }
                },
                onOpenSettings = {
                    navController.navigate(Routes.SETTINGS)
                }
            )
        }

        composable(
            route = Routes.CHAT,
            arguments = listOf(navArgument("conversationId") { type = NavType.StringType })
        ) { backStackEntry ->
            val conversationId = backStackEntry.arguments?.getString("conversationId").orEmpty()
            val conversation = conversations.firstOrNull { it.id == conversationId }
            val messages by container.observeMessages(conversationId).collectAsState(initial = emptyList())

            LaunchedEffect(conversationId, messages.size) {
                container.markConversationRead(conversationId)
            }

            ChatScreen(
                peerName = conversation?.peer?.displayName ?: "Conversa",
                peerHandle = conversation?.peer?.handle.orEmpty(),
                peerFingerprint = conversation?.peer?.publicKeyFingerprint.orEmpty(),
                messages = messages,
                onBack = { navController.popBackStack() },
                onSendMessage = { text ->
                    scope.launch {
                        container.sendMessage(conversationId, text)
                    }
                }
            )
        }

        composable(Routes.SETTINGS) {
            SettingsScreen(
                identity = identity,
                settings = settings,
                onBack = { navController.popBackStack() },
                onUpdateSettings = { transform ->
                    scope.launch {
                        container.updateSettings(transform)
                    }
                },
                onResetIdentity = {
                    scope.launch {
                        container.resetIdentity()
                        navController.navigate(Routes.LOGIN) {
                            popUpTo(0) { inclusive = true }
                        }
                    }
                }
            )
        }
    }
}
