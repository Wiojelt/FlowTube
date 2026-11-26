package io.github.aedev.flow.ui.screens.settings.integrations

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.aedev.flow.data.auth.GoogleAuthState
import io.github.aedev.flow.ui.components.settings.SettingsListScope
import io.github.aedev.flow.ui.components.shared.FlowAlertDialog

import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import io.github.aedev.flow.R
import io.github.aedev.flow.data.auth.YouTubeAuthManager
import io.github.aedev.flow.data.auth.getYouTubeAuthManager

fun SettingsListScope.googleAccountSection(
    viewModel: IntegrationsViewModel,
) {
    item(key = "integrations.google_auth") {
        GoogleAccountCard(viewModel = viewModel)
    }
}

@Composable
fun GoogleAccountCard(
    viewModel: IntegrationsViewModel,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.googleAuthState.collectAsStateWithLifecycle()
    GoogleAccountCardContent(
        state = state,
        onStartLogin = viewModel::startGoogleLogin,
        onCancelLogin = viewModel::cancelGoogleLogin,
        onLogout = viewModel::logoutGoogle,
        onSyncSubscriptions = viewModel::syncGoogleSubscriptions,
        modifier = modifier,
    )
}

@Composable
fun GoogleAccountCard(
    authManager: YouTubeAuthManager,
    modifier: Modifier = Modifier,
) {
    val state by authManager.authState.collectAsStateWithLifecycle()
    GoogleAccountCardContent(
        state = state,
        onStartLogin = authManager::startLogin,
        onCancelLogin = authManager::cancelLogin,
        onLogout = authManager::logout,
        onSyncSubscriptions = authManager::syncSubscriptions,
        modifier = modifier,
    )
}

@Composable
fun GoogleAccountDialog(
    onDismissRequest: () -> Unit,
) {
    val context = LocalContext.current
    val authManager = remember { getYouTubeAuthManager(context) }
    FlowAlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text("Google / YouTube Hesabı") },
        text = {
            GoogleAccountCard(authManager = authManager)
        },
        confirmButton = {
            Button(onClick = onDismissRequest) {
                Text(stringResource(R.string.close))
            }
        },
    )
}

@Composable
fun GoogleAccountCardContent(
    state: GoogleAuthState,
    onStartLogin: () -> Unit,
    onCancelLogin: () -> Unit,
    onLogout: () -> Unit,
    onSyncSubscriptions: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.AccountCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(32.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Google / YouTube Hesabı",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = when (state) {
                            is GoogleAuthState.LoggedIn -> state.accountLabel
                            is GoogleAuthState.Syncing -> state.message
                            is GoogleAuthState.CodePending -> "Ekranda kod bekleniyor..."
                            is GoogleAuthState.Error -> "Hata: ${state.message}"
                            GoogleAuthState.LoggedOut -> "Abonelikleri, geçmişi ve beğenileri senkronize edin"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (state is GoogleAuthState.LoggedIn) {
                    Icon(
                        imageVector = Icons.Default.CheckCircle,
                        contentDescription = "Bağlı",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }

            when (state) {
                is GoogleAuthState.LoggedOut -> {
                    Button(
                        onClick = onStartLogin,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Text("Google ile Giriş Yap (TV Kodu)")
                    }
                }

                is GoogleAuthState.Syncing -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(state.message, style = MaterialTheme.typography.bodyMedium)
                    }
                }

                is GoogleAuthState.CodePending -> {
                    FlowAlertDialog(
                        onDismissRequest = onCancelLogin,
                        title = { Text("Google Giriş Kodu") },
                        text = {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(16.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = "1. Tarayıcınızda veya telefonunuzda şu adrese gidin:",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                OutlinedButton(
                                    onClick = { runCatching { uriHandler.openUri(state.verificationUrl) } },
                                    shape = RoundedCornerShape(8.dp),
                                ) {
                                    Text(state.verificationUrl)
                                }
                                Text(
                                    text = "2. Açılan sayfaya bu kodu girip onaylayın:",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    modifier = Modifier.clip(RoundedCornerShape(8.dp)),
                                ) {
                                    Text(
                                        text = state.userCode,
                                        style = MaterialTheme.typography.headlineMedium.copy(
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight.Bold,
                                            letterSpacing = 2.sp,
                                        ),
                                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    )
                                }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.Center,
                                ) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = "Onay bekleniyor...",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        },
                        confirmButton = {
                            Button(
                                onClick = {
                                    val clip = ClipData.newPlainText("Google Auth Code", state.userCode)
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(clip)
                                    Toast.makeText(context, "Kod kopyalandı!", Toast.LENGTH_SHORT).show()
                                },
                            ) {
                                Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Kodu Kopyala")
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = onCancelLogin) {
                                Text("İptal")
                            }
                        },
                    )
                }

                is GoogleAuthState.LoggedIn -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = onSyncSubscriptions,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Icon(Icons.Default.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Aboneleri Al")
                        }
                        OutlinedButton(
                            onClick = onLogout,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text("Çıkış Yap")
                        }
                    }
                }

                is GoogleAuthState.Error -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(
                            onClick = onStartLogin,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Yeniden Dene")
                        }
                        OutlinedButton(
                            onClick = onCancelLogin,
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text("Kapat")
                        }
                    }
                }
            }
        }
    }
}
