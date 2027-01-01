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
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val notifications by lazy { ChatNotifications(applicationContext) }
    private val localStore by lazy { SharedPreferencesLocalStore(applicationContext) }
    private val meshManager: NearbyMeshManager by lazy {
        NearbyMeshManager(applicationContext) { envelope, _ ->
            lifecycleScope.launch {
                appContainer.handleIncomingMeshEnvelope(envelope)
            }
        }
    }
    private val appContainer: AppContainer by lazy {
        AppContainer(
            localStore = localStore,
            onIncomingMessageNotification = { conversationId, senderName, preview ->
                notifications.showIncomingMessage(conversationId, senderName, preview)
            }
        ).also { it.meshManager = meshManager }
    }

    private var pendingConversationId by mutableStateOf<String?>(null)
    private var pendingInvite by mutableStateOf<Pair<String, String>?>(null)

    private val requestNotificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Permissão concedida ou recusada pelo usuário */ }

    private val requestMeshPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.all { it }) {
            lifecycleScope.launch { meshManager.startDiscovery() }
        }
    }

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
                    onConsumePendingInvite = { pendingInvite = null },
                    onEnsureMeshPermissionsAndStart = { endpointName, maxHops ->
                        meshManager.configure(endpointName, maxHops)
                        if (hasMeshPermissions()) {
                            lifecycleScope.launch { meshManager.startDiscovery() }
                        } else {
                            requestMeshPermissions.launch(requiredMeshPermissions())
                        }
                    },
                    onStopMesh = {
                        lifecycleScope.launch { meshManager.stopDiscovery() }
                    }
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

    override fun onDestroy() {
        lifecycleScope.launch { meshManager.stopDiscovery() }
        super.onDestroy()
    }

    private fun requiredMeshPermissions(): Array<String> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_ADVERTISE)
            add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.NEARBY_WIFI_DEVICES)
        }
    }.toTypedArray()

    private fun hasMeshPermissions(): Boolean =
        requiredMeshPermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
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
    onConsumePendingInvite: () -> Unit,
    onEnsureMeshPermissionsAndStart: (endpointName: String, maxHops: Int) -> Unit,
    onStopMesh: () -> Unit
) {
    val navController = rememberNavController()
    val scope = rememberCoroutineScope()

    val identity by container.deviceIdentity.collectAsState(initial = null)
    val conversations by container.conversations.collectAsState(initial = emptyList())
    val settings by container.settings.collectAsState(initial = MeshSettings())
    val directoryUsers by container.directoryUsers.collectAsState(initial = emptyList())
    val isLoadingDirectory by container.isLoadingDirectory.collectAsState(initial = false)
    val meshConnectedPeers by container.meshConnectedPeerCount.collectAsState(initial = 0)

    LaunchedEffect(
        settings.enableNearbyMeshRelay,
        settings.restrictOnLowBattery,
        settings.maxHopCount,
        identity?.handle
    ) {
        val handle = identity?.handle
        val batteryBlocked = settings.restrictOnLowBattery && (container.meshManager?.isBatteryTooLow() == true)
        if (settings.enableNearbyMeshRelay && !handle.isNullOrBlank() && !batteryBlocked) {
            onEnsureMeshPermissionsAndStart(handle, settings.maxHopCount)
        } else {
            onStopMesh()
        }
    }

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
                meshConnectedPeers = meshConnectedPeers,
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
