package com.spotywoop.kt.ui

import androidx.compose.runtime.remember
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import com.spotywoop.kt.R
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.spotywoop.kt.BuildConfig
import com.spotywoop.kt.data.AppLog
import com.spotywoop.kt.data.AppUpdateManager
import com.spotywoop.kt.data.UpdateStatus
import com.spotywoop.kt.ui.theme.SpotyColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.outlined.Translate
import com.spotywoop.kt.data.AppSettings
import com.spotywoop.kt.data.TransliterationMode

@Composable
fun SettingsScreen(
    onClose: () -> Unit,
    onOpenJam: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val scrollState = rememberScrollState()

    Column(
        modifier
            .background(SpotyColors.Background)
            .fillMaxSize()
            // L'écran recouvre l'accueil : il absorbe les appuis pour qu'ils ne lancent pas un titre derrière.
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
            .statusBarsPadding()
            .verticalScroll(scrollState)
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Spacer(Modifier.height(8.dp))

        // Header
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) {
                Icon(Icons.Outlined.ArrowBack, "Retour", tint = SpotyColors.TextPrimary)
            }
            Spacer(Modifier.width(8.dp))
            Text(
                "Paramètres",
                color = SpotyColors.TextPrimary,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
            )
        }

        // --- SECTION JAM EN DIRECT (CODE À 6 CHIFFRES) ---
        JamEntryCard(onOpenJam = onOpenJam)

        // --- SECTION COMPTE & SYNCHRO CLOUD ---
        AccountSettingsCard()

        // --- SECTION TRANSLITTÉRATION (JAPONAIS / ASIATIQUE) ---
        TransliterationSettingsCard()

        // --- SECTION MISE À JOUR (IN-APP UPDATER) ---
        UpdateCard()

        LogCard()

        Spacer(Modifier.height(8.dp))

        Column(
            modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Image(
                painter = painterResource(id = R.drawable.ic_spotywoop_logo_badge),
                contentDescription = "Logo Spotywoop",
                modifier = Modifier
                    .size(64.dp)
                    .clip(CircleShape),
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "Spotywoop",
                color = SpotyColors.TextPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(
                "Version ${BuildConfig.VERSION_NAME} (Native HQ)",
                color = SpotyColors.TextMuted,
                fontSize = 12.sp,
            )
        }
    }
}

@Composable
private fun JamEntryCard(onOpenJam: () -> Unit) {
    val jam by com.spotywoop.kt.data.JamManager.state.collectAsStateWithLifecycle()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(SpotyColors.Surface, RoundedCornerShape(12.dp))
            .clickable { onOpenJam() }
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                if (jam.code != null) "Jam en cours · ${jam.code}" else "Jam en direct",
                color = if (jam.code != null) SpotyColors.SpotifyGreen else SpotyColors.TextPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                if (jam.code != null) "${jam.members.size} participant(s) connecté(s)" else "Écoute synchronisée par code à 6 chiffres",
                color = SpotyColors.TextSecondary,
                fontSize = 12.sp,
            )
        }
        Button(
            onClick = onOpenJam,
            colors = ButtonDefaults.buttonColors(containerColor = SpotyColors.SpotifyGreen, contentColor = Color.Black),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
        ) {
            Text(if (jam.code != null) "Ouvrir" else "Lancer", fontWeight = FontWeight.Bold, fontSize = 13.sp)
        }
    }
}

@Composable
private fun AccountSettingsCard() {
    val account by com.spotywoop.kt.data.AccountManager.state.collectAsStateWithLifecycle()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current

    var isRegister by remember { androidx.compose.runtime.mutableStateOf(false) }
    var username by remember { androidx.compose.runtime.mutableStateOf("") }
    var displayName by remember { androidx.compose.runtime.mutableStateOf("") }
    var password by remember { androidx.compose.runtime.mutableStateOf("") }
    var errorMsg by remember { androidx.compose.runtime.mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(SpotyColors.Surface, RoundedCornerShape(12.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Compte & Synchro cloud", color = SpotyColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        if (account.user != null) {
            Text(
                "Connecté en tant que ${account.user!!.displayName} (@${account.user!!.username})",
                color = SpotyColors.SpotifyGreen,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = {
                        scope.launch {
                            com.spotywoop.kt.data.AccountManager.syncPush()
                                .onSuccess { android.widget.Toast.makeText(context, "Bibliothèque envoyée !", android.widget.Toast.LENGTH_SHORT).show() }
                                .onFailure { android.widget.Toast.makeText(context, it.message ?: "Erreur", android.widget.Toast.LENGTH_SHORT).show() }
                        }
                    },
                    enabled = !account.busy,
                    colors = ButtonDefaults.buttonColors(containerColor = SpotyColors.SpotifyGreen, contentColor = Color.Black),
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Envoyer", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            com.spotywoop.kt.data.AccountManager.syncPull()
                                .onSuccess { android.widget.Toast.makeText(context, "Bibliothèque synchronisée !", android.widget.Toast.LENGTH_SHORT).show() }
                                .onFailure { android.widget.Toast.makeText(context, it.message ?: "Erreur", android.widget.Toast.LENGTH_SHORT).show() }
                        }
                    },
                    enabled = !account.busy,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Récupérer", color = SpotyColors.TextPrimary, fontSize = 12.sp)
                }
            }
            TextButton(onClick = { com.spotywoop.kt.data.AccountManager.logout() }) {
                Text("Se déconnecter", color = Color(0xFFFF6B6B), fontSize = 12.sp)
            }
        } else {
            Text(
                "Synchronise tes titres aimés et playlists entre ton téléphone et spotiwoop.molo.dpdns.org.",
                color = SpotyColors.TextSecondary,
                fontSize = 12.sp,
            )
            OutlinedTextField(
                value = username,
                onValueChange = { username = it },
                label = { Text("Identifiant") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            if (isRegister) {
                OutlinedTextField(
                    value = displayName,
                    onValueChange = { displayName = it },
                    label = { Text("Nom affiché (optionnel)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text("Mot de passe") },
                singleLine = true,
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
            errorMsg?.let { Text(it, color = Color(0xFFFF6B6B), fontSize = 12.sp) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = {
                        errorMsg = null
                        scope.launch {
                            val res = if (isRegister) {
                                com.spotywoop.kt.data.AccountManager.register(username, password, displayName)
                            } else {
                                com.spotywoop.kt.data.AccountManager.login(username, password)
                            }
                            res.onSuccess {
                                password = ""
                                com.spotywoop.kt.data.AccountManager.syncPull()
                                android.widget.Toast.makeText(context, "Bienvenue ${it.displayName} !", android.widget.Toast.LENGTH_SHORT).show()
                            }.onFailure {
                                errorMsg = it.message ?: "Erreur de connexion"
                            }
                        }
                    },
                    enabled = !account.busy && username.isNotBlank() && password.length >= 6,
                    colors = ButtonDefaults.buttonColors(containerColor = SpotyColors.SpotifyGreen, contentColor = Color.Black),
                ) {
                    Text(if (isRegister) "Créer" else "Connexion", fontWeight = FontWeight.Bold)
                }
                TextButton(onClick = { isRegister = !isRegister; errorMsg = null }) {
                    Text(if (isRegister) "J'ai déjà un compte" else "Créer un compte", color = SpotyColors.TextSecondary, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun UpdateCard() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val updateStatus by AppUpdateManager.status.collectAsStateWithLifecycle()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(SpotyColors.Surface, RoundedCornerShape(12.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                Text(
                    "Mises à jour",
                    color = SpotyColors.TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "Version actuelle : v${BuildConfig.VERSION_NAME}",
                    color = SpotyColors.TextSecondary,
                    fontSize = 12.sp,
                )
            }

            when (updateStatus) {
                is UpdateStatus.Checking -> {
                    CircularProgressIndicator(
                        color = SpotyColors.SpotifyGreen,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(20.dp),
                    )
                }
                is UpdateStatus.Downloading -> { }
                else -> {
                    IconButton(
                        onClick = { AppUpdateManager.checkForUpdates(silent = false) },
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(
                            Icons.Outlined.Refresh,
                            contentDescription = "Vérifier",
                            tint = SpotyColors.SpotifyGreen,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }

        when (val s = updateStatus) {
            is UpdateStatus.Available -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF162B1D), RoundedCornerShape(8.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Outlined.SystemUpdate,
                            contentDescription = null,
                            tint = SpotyColors.SpotifyGreen,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "Nouvelle version : ${s.info.tagName}",
                            color = SpotyColors.SpotifyGreen,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    if (s.info.changelog.isNotBlank()) {
                        Text(
                            text = s.info.changelog,
                            color = Color.White.copy(alpha = 0.8f),
                            fontSize = 11.sp,
                            maxLines = 3,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                    }
                    Button(
                        onClick = { AppUpdateManager.downloadAndInstall(context, s.info) },
                        colors = ButtonDefaults.buttonColors(containerColor = SpotyColors.SpotifyGreen),
                        modifier = Modifier.fillMaxWidth().height(40.dp),
                        shape = RoundedCornerShape(8.dp),
                    ) {
                        Text(
                            "Télécharger et Installer (${s.info.assetSize / 1024 / 1024} Mo)",
                            color = Color.Black,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                        )
                    }
                }
            }
            is UpdateStatus.Downloading -> {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val pct = (s.progress * 100).toInt()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Téléchargement de la mise à jour...", color = SpotyColors.TextSecondary, fontSize = 12.sp)
                        Text("$pct%", color = SpotyColors.SpotifyGreen, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                    LinearProgressIndicator(
                        progress = { s.progress },
                        modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                        color = SpotyColors.SpotifyGreen,
                        trackColor = Color.DarkGray,
                    )
                }
            }
            is UpdateStatus.ReadyToInstall -> {
                Button(
                    onClick = { AppUpdateManager.launchInstaller(context, s.apkFile) },
                    colors = ButtonDefaults.buttonColors(containerColor = SpotyColors.SpotifyGreen),
                    modifier = Modifier.fillMaxWidth().height(42.dp),
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Text("Ouvrir l'installateur Android", color = Color.Black, fontWeight = FontWeight.Bold)
                }
            }
            is UpdateStatus.UpToDate -> {
                Text(
                    "✓ Votre application est à jour",
                    color = Color(0xFF81C784),
                    fontSize = 12.sp,
                )
            }
            is UpdateStatus.Error -> {
                Text(
                    s.message,
                    color = Color(0xFFE57373),
                    fontSize = 12.sp,
                )
            }
            is UpdateStatus.Checking -> {
                Text(
                    "Recherche des mises à jour sur GitHub...",
                    color = SpotyColors.TextSecondary,
                    fontSize = 12.sp,
                )
            }
            else -> {}
        }
    }
}

/** Journal de l'appli : à partager quand quelque chose ne marche pas, pour retrouver ce qui s'est passé. */
@Composable
private fun LogCard() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var size by androidx.compose.runtime.remember { androidx.compose.runtime.mutableLongStateOf(AppLog.totalBytes()) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(SpotyColors.Surface, RoundedCornerShape(12.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Journal de l'appli", color = SpotyColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Text(
            "Tout ce que fait l'appli est noté (${AppLog.files().size} fichiers, ${if (size < 1_048_576) "${size / 1024} Ko" else "%.1f Mo".format(size / 1_048_576.0)}). " +
                "Partage-le quand quelque chose ne marche pas.",
            color = SpotyColors.TextSecondary,
            fontSize = 12.sp,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = {
                    scope.launch {
                        val zip = withContext(Dispatchers.IO) { AppLog.zip(context) }
                        val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", zip)
                        val send = android.content.Intent(android.content.Intent.ACTION_SEND)
                            .setType("application/zip")
                            .putExtra(android.content.Intent.EXTRA_STREAM, uri)
                            .putExtra(android.content.Intent.EXTRA_SUBJECT, "Journal Spotywoop v${BuildConfig.VERSION_NAME}")
                            .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        context.startActivity(android.content.Intent.createChooser(send, "Partager le journal"))
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = SpotyColors.SpotifyGreen),
                shape = RoundedCornerShape(8.dp),
            ) {
                Text("Partager", color = Color.Black, fontWeight = FontWeight.Bold)
            }
            OutlinedButton(
                onClick = {
                    scope.launch {
                        withContext(Dispatchers.IO) { AppLog.clear() }
                        size = AppLog.totalBytes()
                    }
                },
                shape = RoundedCornerShape(8.dp),
            ) {
                Text("Effacer", color = SpotyColors.TextPrimary)
            }
        }
    }
}

/** Carte de réglage de la translittération des titres et artistes japonais / asiatiques */
@Composable
private fun TransliterationSettingsCard() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val currentMode by AppSettings.transliterationMode.collectAsStateWithLifecycle()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(SpotyColors.Surface, RoundedCornerShape(12.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Outlined.Translate,
                contentDescription = null,
                tint = SpotyColors.SpotifyGreen,
                modifier = Modifier.size(22.dp),
            )
            Spacer(Modifier.width(10.dp))
            Column {
                Text(
                    "Titres asiatiques & japonais",
                    color = SpotyColors.TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "Translittération en alphabet latin (Romaji)",
                    color = SpotyColors.TextSecondary,
                    fontSize = 12.sp,
                )
            }
        }

        Spacer(Modifier.height(4.dp))

        TransliterationMode.values().forEach { mode ->
            val selected = mode == currentMode
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .selectable(
                        selected = selected,
                        onClick = { AppSettings.setTransliterationMode(context, mode) },
                    )
                    .padding(vertical = 6.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = selected,
                    onClick = { AppSettings.setTransliterationMode(context, mode) },
                    colors = RadioButtonDefaults.colors(
                        selectedColor = SpotyColors.SpotifyGreen,
                        unselectedColor = SpotyColors.TextMuted,
                    ),
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = mode.label,
                        color = if (selected) SpotyColors.SpotifyGreen else SpotyColors.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    )
                    Text(
                        text = "Ex : ${mode.example}",
                        color = SpotyColors.TextSecondary,
                        fontSize = 11.sp,
                    )
                }
            }
        }
    }
}

