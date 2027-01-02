package dev.translate.installer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.translate.installer.audit.MessageCode
import dev.translate.installer.audit.OperationPhase
import dev.translate.installer.domain.GameProfile
import dev.translate.installer.installer.ReceiptStatus
import dev.translate.installer.ui.theme.*

@Composable
internal fun ContentTabs(profile: GameProfile, enabled: Boolean, onSelect: (GameProfile) -> Unit) {
    val voices = profile.dubbingProfile ?: return
    val shape = RoundedCornerShape(12.dp)
    Row(
        Modifier.fillMaxWidth().selectableGroup().background(CafeSurface, shape).padding(4.dp),
    ) {
        listOf(profile.translationProfile, voices).forEach { target ->
            val active = target == profile
            Box(
                Modifier.weight(1f).heightIn(min = 48.dp).clip(shape)
                    .background(if (active) MaterialTheme.colorScheme.primaryContainer else CafeSurface)
                    .selectable(active, enabled = enabled, role = Role.Tab) {
                        if (!active) onSelect(target)
                    }.padding(8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (target.isDubbing) "Dublagem" else "Tradução",
                    color = if (active) LatteGoldBright else CafeMuted,
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
    }
}

@Composable
internal fun DubbingStep(
    state: ImportUiState,
    select: () -> Unit,
    confirmClosed: (Boolean) -> Unit,
    download: () -> Unit,
    onRemove: () -> Unit,
) {
    val profile = state.selectedProfile ?: return
    val summary = state.catalog[profile]
    ChoiceRow("PT-BR", "KeiBr", state.keiBrSelected, !state.isWorking, select)

    if (state.isWorking) {
        Text(when (state.currentPhase) {
            OperationPhase.DOWNLOAD -> "Baixando dublagem…"
            OperationPhase.COMMIT -> "Instalando dublagem…"
            OperationPhase.CLEANUP -> "Finalizando…"
            else -> "Verificando dublagem…"
        })
        val progress = state.progress
        if (progress == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else LinearProgressIndicator({ progress.coerceIn(0f, 1f) }, Modifier.fillMaxWidth())
        return
    }

    val error = state.installerFailureCode ?: state.installerCapabilities?.takeUnless { it.available }?.reasonCode
    when {
        error == "VOICE_BACKUP_INVALID" ->
            Notice("Cópia de voz ausente ou danificada",
                "Não foi possível verificar o áudio anterior. Os arquivos do jogo foram preservados.",
                error = true)
        state.installationReceipt?.status == ReceiptStatus.PENDING ->
            Notice("Instalação interrompida", "Revise a dublagem antes de tentar novamente.", error = true)
        state.failureCode != null ->
            Notice("Falha ao baixar a dublagem", failureMessage(state.failureCode)
                .replace("traduções", "dublagens").replace("tradução", "dublagem"), error = true)
        error != null -> {
            val message = when (error) {
                "TARGET_CHANGED" -> "Os dados de voz mudaram. Atualize o jogo e baixe a dublagem novamente."
                "TARGET_FILE_MISSING", "TARGET_UNAVAILABLE" ->
                    "Baixe os dados de voz no jogo e feche o jogo antes de tentar novamente."
                else -> installerFailureMessage(error).replace("tradução", "dublagem")
            }
            Notice("Dublagem", message, error = true)
            if (state.importedBundle != null) TextButton(download) { Text("Tentar novamente") }
        }
        state.importedBundle != null -> Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .toggleable(state.gameClosedConfirmed, role = Role.Checkbox, onValueChange = confirmClosed),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Checkbox(state.gameClosedConfirmed, onCheckedChange = null)
            val client = if (profile.isBetterFgo) "BetterFGO" else "Fate/Grand Order"
            Column {
                Text("Fechei o $client (${profile.regionCode})")
                Text("Para preservar as vozes anteriores, remova a dublagem antes de desinstalar o Fate Café ou limpar seus dados.",
                    style = MaterialTheme.typography.bodySmall, color = CafeMuted)
            }
        }
        state.isInstalled -> {
            Text(if (summary?.updateAvailable == true) "Atualização disponível" else "Dublagem instalada",
                color = CafeSage)
            if (summary?.updateAvailable != true) TextButton(download) { Text("Reinstalar dublagem") }
        }
        state.events.lastOrNull()?.messageCode == MessageCode.UNINSTALL_SUCCEEDED ->
            Text("Dublagem removida", color = CafeSage)
    }
    if (state.isInstalled && state.importedBundle == null) {
        TextButton(onRemove) { Text("Remover dublagem", color = MaterialTheme.colorScheme.error) }
    }
}
