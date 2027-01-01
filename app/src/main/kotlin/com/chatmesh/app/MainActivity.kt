package com.chatmesh.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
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

    private val notifications by lazy { ChatNotifications(applicationContext) }
    private val localStore by lazy { SharedPreferencesLocalStore(applicationContext) }
    private val appContainer by lazy {
        AppContainer(
            localStore = localStore,
            onIncomingMessageNotification = { conversationId, senderName, preview ->
                notifications.showIncomingMessage(conversationId, senderName, preview)
            }
        )
    }

    private var pendingConversationId by mutableStateOf<String?>(null)
    private var pendingInvite by mutableStateOf<Pair<String, String>?>(null)

    private val requestNotificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Permissão concedida ou recusada pelo usuário */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestNotificationPermissionIfNeeded()
        consumeIntentExtras(intent)
        enableEdgeToEdge()
        setContent {
            ChatMeshTheme(dynamicColor = false) {
                ChatMeshNavRoot(
                    container = appContainer,
                    initialLoggedIn = localStore.currentIdentitySnapshot != null,
                    pendingConversationId = pendingConversationId,
                    onConsumePendingConversation = { pendingConversationId = null },
                    pendingInvite = pendingInvite,
                    onConsumePendingInvite = { pendingInvite = null }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeIntentExtras(intent)
    }

    private fun consumeIntentExtras(intent: Intent?) {
        val convId = intent?.getStringExtra(ChatNotifications.EXTRA_CONVERSATION_ID)
        if (!convId.isNullOrBlank()) {
            pendingConversationId = convId
        }
        val data = intent?.data
        if (data != null && data.scheme == "chatmesh" && data.host == "add") {
            val handle = data.getQueryParameter("handle")?.trim()?.lowercase()?.removePrefix("@")
            if (!handle.isNullOrBlank()) {
                val name = data.getQueryParameter("name")?.trim().orEmpty().ifEmpty { handle }
                pendingInvite = name to handle
            }
        }
    }

    override fun onStart() {
        super.onStart()
        appContainer.isAppInForeground = true
    }

    override fun onStop() {
        appContainer.isAppInForeground = false
        super.onStop()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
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
    initialLoggedIn: Boolean,
    pendingConversationId: String?,
    onConsumePendingConversation: () -> Unit,
    pendingInvite: Pair<String, String>?,
    onConsumePendingInvite: () -> Unit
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
        container.relayClient.observeIncomingEvents(
            recipientUserId = myUserId,
            onEnvelopeAvailable = {
                container.syncIncomingMessages()
            },
            onDeliveryReceipt = { envelopeId ->
                container.markMessageDelivered(envelopeId)
            }
        )
    }

    LaunchedEffect(Unit) {
        while (true) {
            container.purgeExpiredMessages()
            delay(1_000L)
        }
    }

    LaunchedEffect(pendingConversationId, identity?.userId) {
        val targetId = pendingConversationId ?: return@LaunchedEffect
        if (identity != null) {
            navController.navigate(Routes.chat(targetId)) {
                launchSingleTop = true
            }
            onConsumePendingConversation()
        }
    }

    LaunchedEffect(pendingInvite, identity?.userId) {
        val invite = pendingInvite ?: return@LaunchedEffect
        if (identity != null) {
            val id = container.createConversation(invite.first, invite.second)
            navController.navigate(Routes.chat(id)) {
                launchSingleTop = true
            }
            onConsumePendingInvite()
        }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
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

            DisposableEffect(conversationId) {
                container.activeConversationId = conversationId
                onDispose {
                    if (container.activeConversationId == conversationId) {
                        container.activeConversationId = null
                    }
                }
            }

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
                },
                onDeleteConversation = {
                    scope.launch {
                        container.deleteConversation(conversationId)
                        navController.popBackStack()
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
}
