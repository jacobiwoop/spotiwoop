package com.spotywoop.kt.ui

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.spotywoop.kt.data.AccountManager
import com.spotywoop.kt.data.JamManager
import com.spotywoop.kt.data.SpotifyClient
import com.spotywoop.kt.data.TrackResult
import com.spotywoop.kt.ui.theme.SpotyColors
import kotlinx.coroutines.launch

@Composable
fun JamScreen(
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val jam by JamManager.state.collectAsStateWithLifecycle()
    val account by AccountManager.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val spotify = remember { SpotifyClient() }

    var displayName by remember { mutableStateOf(account.user?.displayName ?: "") }
    var codeInput by remember { mutableStateOf("") }
    var searchQ by remember { mutableStateOf("") }
    var searchResults by remember { mutableStateOf<List<TrackResult>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }

    Column(
        modifier
            .background(SpotyColors.Background)
            .fillMaxSize()
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Header
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            IconButton(onClick = onClose) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Retour", tint = SpotyColors.TextPrimary)
            }
            Spacer(Modifier.width(6.dp))
            Text(
                "Jam en direct",
                color = SpotyColors.TextPrimary,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            if (jam.code != null) {
                TextButton(onClick = { JamManager.leaveRoom() }) {
                    Text("Quitter", color = Color(0xFFFF6B6B), fontWeight = FontWeight.SemiBold)
                }
            }
        }

        jam.error?.let { err ->
            Text(err, color = Color(0xFFFF6B6B), fontSize = 13.sp)
        }

        if (jam.code == null) {
            // --- LOBBY : CRÉER OU REJOINDRE PAR CODE À 6 CHIFFRES ---
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(SpotyColors.Surface, RoundedCornerShape(14.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Écoute synchronisée", color = SpotyColors.TextPrimary, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                Text(
                    "Crée un Jam pour obtenir un code à 6 chiffres et partage-le à tes amis (Android ou Web).",
                    color = SpotyColors.TextSecondary,
                    fontSize = 13.sp,
                )
                OutlinedTextField(
                    value = displayName,
                    onValueChange = { displayName = it },
                    label = { Text("Ton pseudo") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = {
                        scope.launch {
                            val res = JamManager.createRoom(displayName.ifBlank { "Hôte" })
                            res.onFailure { Toast.makeText(context, it.message ?: "Erreur", Toast.LENGTH_SHORT).show() }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = SpotyColors.SpotifyGreen, contentColor = Color.Black),
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                ) {
                    Icon(Icons.Rounded.Podcasts, null)
                    Spacer(Modifier.width(8.dp))
                    Text("Démarrer un Jam", fontWeight = FontWeight.Bold)
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(SpotyColors.Surface, RoundedCornerShape(14.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Rejoindre avec un code", color = SpotyColors.TextPrimary, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                OutlinedTextField(
                    value = codeInput,
                    onValueChange = { codeInput = it.filter(Char::isDigit).take(6) },
                    label = { Text("Code à 6 chiffres") },
                    placeholder = { Text("482917") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = { JamManager.joinRoom(codeInput, displayName.ifBlank { "Invité" }) },
                    enabled = codeInput.length == 6,
                    colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black),
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                ) {
                    Text("Rejoindre", fontWeight = FontWeight.Bold)
                }
            }
        } else {
            // --- SALON JAM ACTIF ---
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(SpotyColors.Surface, RoundedCornerShape(14.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                    Column {
                        Text(
                            if (jam.connected) "CODE JAM EN DIRECT" else "CONNEXION…",
                            color = SpotyColors.SpotifyGreen,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            jam.code.orEmpty().chunked(3).joinToString(" "),
                            color = SpotyColors.TextPrimary,
                            fontSize = 32.sp,
                            fontWeight = FontWeight.ExtraBold,
                            letterSpacing = 4.sp,
                        )
                    }
                    FilledTonalButton(onClick = {
                        val intent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, "Rejoins mon Jam Spotywoop ! Code : ${jam.code}\nhttps://spotiwoop.molo.dpdns.org/jam/${jam.code}")
                        }
                        context.startActivity(Intent.createChooser(intent, "Partager le code Jam"))
                    }) {
                        Icon(Icons.Rounded.Share, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Partager")
                    }
                }

                // Membres
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    jam.members.forEach { m ->
                        Surface(color = Color.White.copy(alpha = 0.08f), shape = RoundedCornerShape(50)) {
                            Text(
                                text = if (m.isHost) "★ ${m.name}" else m.name,
                                color = SpotyColors.TextPrimary,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                        }
                    }
                }

                if (jam.isHost) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        Text("Contrôle réservé à l'hôte", color = SpotyColors.TextSecondary, fontSize = 13.sp)
                        Switch(checked = jam.hostOnly, onCheckedChange = { JamManager.toggleHostOnly() })
                    }
                }

                // Réactions live
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    listOf("🔥", "❤️", "👏", "🎶", "⚡").forEach { emoji ->
                        Surface(
                            color = Color.White.copy(alpha = 0.08f),
                            shape = CircleShape,
                            modifier = Modifier.clickable { JamManager.sendReaction(emoji) },
                        ) {
                            Text(emoji, fontSize = 18.sp, modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp))
                        }
                    }
                }
                jam.lastReaction?.let { r ->
                    Text("${r.emoji} ${r.from}", color = SpotyColors.SpotifyGreen, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }

            // Lecture en cours dans le Jam
            jam.track?.let { t ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(SpotyColors.Surface, RoundedCornerShape(14.dp))
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    AsyncImage(
                        model = t.cover,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.size(52.dp).clip(RoundedCornerShape(8.dp)),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(t.name, color = SpotyColors.TextPrimary, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(t.artists, color = SpotyColors.TextSecondary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    IconButton(onClick = { if (jam.isPlaying) JamManager.pause() else JamManager.play() }) {
                        Icon(if (jam.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, null, tint = SpotyColors.SpotifyGreen)
                    }
                    IconButton(onClick = { JamManager.nextTrack() }) {
                        Icon(Icons.Rounded.SkipNext, null, tint = SpotyColors.TextPrimary)
                    }
                }
            }

            // Ajouter un titre au Jam
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(SpotyColors.Surface, RoundedCornerShape(14.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("Ajouter un titre au Jam", color = SpotyColors.TextPrimary, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = searchQ,
                        onValueChange = { searchQ = it },
                        placeholder = { Text("Chercher un titre…") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        onClick = {
                            if (searchQ.isBlank()) return@Button
                            scope.launch {
                                searching = true
                                searchResults = runCatching { spotify.search(searchQ.trim(), limit = 8).tracks }.getOrDefault(emptyList())
                                searching = false
                            }
                        },
                        enabled = !searching && searchQ.isNotBlank(),
                    ) {
                        Text(if (searching) "…" else "OK")
                    }
                }
                searchResults.forEach { tr ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(tr.name, color = SpotyColors.TextPrimary, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(tr.artists, color = SpotyColors.TextSecondary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        TextButton(onClick = { JamManager.setTrack(tr); searchResults = emptyList(); searchQ = "" }) {
                            Text("Lire", color = SpotyColors.SpotifyGreen)
                        }
                        TextButton(onClick = { JamManager.queueAdd(tr); Toast.makeText(context, "Ajouté à la file", Toast.LENGTH_SHORT).show() }) {
                            Text("+ File", color = SpotyColors.TextPrimary)
                        }
                    }
                }
            }

            // File collaborative
            if (jam.queue.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(SpotyColors.Surface, RoundedCornerShape(14.dp))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("File collaborative (${jam.queue.size})", color = SpotyColors.TextPrimary, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    jam.queue.forEachIndexed { idx, tr ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            Text("${idx + 1}.", color = SpotyColors.TextMuted, modifier = Modifier.width(24.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(tr.name, color = SpotyColors.TextPrimary, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(tr.artists, color = SpotyColors.TextSecondary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            IconButton(onClick = { JamManager.queueRemove(idx) }) {
                                Icon(Icons.Rounded.Close, null, tint = SpotyColors.TextMuted, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}
