package com.chatmesh.features.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.chatmesh.core.model.DeviceIdentity
import com.chatmesh.core.model.MeshSettings

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    identity: DeviceIdentity?,
    settings: MeshSettings,
    onBack: () -> Unit,
    onUpdateSettings: ((MeshSettings) -> MeshSettings) -> Unit,
    onResetIdentity: () -> Unit,
    modifier: Modifier = Modifier
) {
    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = "Voltar"
                        )
                    }
                },
                title = { Text("Configurações", fontWeight = FontWeight.SemiBold) }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
        ) {
            SectionHeader("Identidade do dispositivo")
            if (identity != null) {
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Text(
                        text = "${identity.displayName} (@${identity.handle})",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Impressão digital da chave: ${identity.publicKeyFingerprint}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    TextButton(onClick = onResetIdentity) {
                        Text("Trocar identidade local (demo)")
                    }
                }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
            SectionHeader("Privacidade")
            SettingsSwitchRow(
                title = "Apagar no relay após entrega",
                subtitle = "Remove o envelope cifrado do servidor assim que o aparelho confirmar o recebimento.",
                checked = settings.autoDeleteRelayAfterDelivery,
                onCheckedChange = { enabled ->
                    onUpdateSettings { it.copy(autoDeleteRelayAfterDelivery = enabled) }
                }
            )
            SettingsSwitchRow(
                title = "Confirmações de leitura",
                subtitle = "Envia sinal quando uma mensagem é visualizada.",
                checked = settings.showReadReceipts,
                onCheckedChange = { enabled ->
                    onUpdateSettings { it.copy(showReadReceipts = enabled) }
                }
            )
            DisappearingTimerSelector(
                selectedSeconds = settings.disappearingMessagesSeconds,
                onSelect = { seconds ->
                    onUpdateSettings { it.copy(disappearingMessagesSeconds = seconds) }
                }
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
            SectionHeader("Rede e bateria")
            SettingsSwitchRow(
                title = "Permitir dados móveis para relay",
                subtitle = "Desligado por padrão para economizar franquia.",
                checked = settings.allowMobileDataForRelay,
                onCheckedChange = { enabled ->
                    onUpdateSettings { it.copy(allowMobileDataForRelay = enabled) }
                }
            )
            SettingsSwitchRow(
                title = "Restringir com bateria baixa",
                subtitle = "Pausa sincronização em segundo plano abaixo de 20%.",
                checked = settings.restrictOnLowBattery,
                onCheckedChange = { enabled ->
                    onUpdateSettings { it.copy(restrictOnLowBattery = enabled) }
                }
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
            SectionHeader("Malha P2P (Fase 3 — futuro)")
            SettingsSwitchRow(
                title = "Encaminhamento opcional entre aparelhos próximos",
                subtitle = "Exige consentimento explícito e ainda está desabilitado neste MVP.",
                checked = settings.enableNearbyMeshRelay,
                enabled = false,
                onCheckedChange = { enabled ->
                    onUpdateSettings { it.copy(enableNearbyMeshRelay = enabled) }
                }
            )

            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DisappearingTimerSelector(
    selectedSeconds: Int,
    onSelect: (Int) -> Unit
) {
    val options = listOf(
        0 to "Desligado",
        30 to "30s",
        300 to "5 min",
        3600 to "1h",
        86400 to "24h"
    )
    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
        Text(
            text = "Mensagens temporárias (autodestruição)",
            style = MaterialTheme.typography.bodyLarge
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = "Apaga automaticamente mensagens enviadas e recebidas nos dois aparelhos após o tempo escolhido.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            options.forEach { (seconds, label) ->
                FilterChip(
                    selected = selectedSeconds == seconds,
                    onClick = { onSelect(seconds) },
                    label = { Text(label) }
                )
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp)
    )
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                }
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled
        )
    }
}
