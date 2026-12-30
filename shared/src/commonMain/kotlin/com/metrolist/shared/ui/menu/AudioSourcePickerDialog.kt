@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.metrolist.shared.ui.menu

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.metrolist.innertubex.utils.YouTubeUrlParser
import com.metrolist.shared.api.musicvideo.MusicVideoResolver
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.audio_source
import com.metrolist.shared.generated.resources.audio_source_automatic
import com.metrolist.shared.generated.resources.audio_source_automatic_desc
import com.metrolist.shared.generated.resources.audio_source_candidates
import com.metrolist.shared.generated.resources.audio_source_custom_label
import com.metrolist.shared.generated.resources.audio_source_desc
import com.metrolist.shared.generated.resources.audio_source_downloaded_notice
import com.metrolist.shared.generated.resources.audio_source_duration_warning
import com.metrolist.shared.generated.resources.audio_source_invalid_video
import com.metrolist.shared.generated.resources.audio_source_original
import com.metrolist.shared.generated.resources.audio_source_original_desc
import com.metrolist.shared.generated.resources.audio_source_pin_custom
import com.metrolist.shared.generated.resources.cancel
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.settings.AudioSourceOverrides
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.settings.canChooseAudioSource
import com.metrolist.shared.settings.displayNames
import com.metrolist.shared.state.GlobalYouTubeRepository
import com.metrolist.shared.ui.components.AlertDialog
import com.metrolist.shared.ui.components.LocalDownloadedSongIds
import com.metrolist.shared.ui.components.PlayerMenuAction
import com.metrolist.shared.ui.icons.MetrolistIcons
import com.metrolist.shared.utils.formatDuration
import com.metrolist.shared.utils.parseYouTubeUrl
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import org.koin.mp.KoinPlatform
import kotlin.math.abs

object AudioSourcePicker {
    var song by mutableStateOf<SongItem?>(null)
}

@Composable
fun audioSourceMenuAction(
    song: SongItem?,
    onDismiss: () -> Unit,
): PlayerMenuAction? {
    if (song == null || !song.canChooseAudioSource()) return null
    return PlayerMenuAction(
        icon = MetrolistIcons.Outlined.Tune,
        title = stringResource(Res.string.audio_source),
        description = stringResource(Res.string.audio_source_desc),
        onClick = {
            AudioSourcePicker.song = song
            onDismiss()
        },
    )
}

@Composable
fun AudioSourcePickerHost() {
    AudioSourcePicker.song?.let { target ->
        AudioSourcePickerDialog(
            song = target,
            onDismiss = { AudioSourcePicker.song = null },
        )
    }
}

@Composable
fun AudioSourcePickerDialog(
    song: SongItem,
    onDismiss: () -> Unit,
) {
    val overrides = Settings.shared.audioSourceOverrides
    val currentOverride = overrides[song.id]
    val isDownloaded = song.id in LocalDownloadedSongIds.current
    val customInput = remember(song.id) { TextFieldState(currentOverride?.takeIf { it.isNotEmpty() }.orEmpty()) }
    var candidates by remember(song.id) { mutableStateOf<List<SongItem>>(emptyList()) }
    var loadingCandidates by remember(song.id) { mutableStateOf(true) }
    var validatingCustom by remember(song.id) { mutableStateOf(false) }
    var customError by remember(song.id) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(song.id) {
        loadingCandidates = true
        candidates =
            try {
                KoinPlatform
                    .getKoinOrNull()
                    ?.getOrNull<MusicVideoResolver>()
                    ?.uncensoredCandidates(song)
                    .orEmpty()
            } catch (_: Exception) {
                emptyList()
            } finally {
                loadingCandidates = false
            }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.audio_source)) },
        text = {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (isDownloaded) {
                    Text(
                        text = stringResource(Res.string.audio_source_downloaded_notice),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                AudioSourceChoiceRow(
                    title = stringResource(Res.string.audio_source_automatic),
                    subtitle = stringResource(Res.string.audio_source_automatic_desc),
                    selected = currentOverride == null,
                    onClick = {
                        AudioSourceOverrides.clear(song.id)
                        onDismiss()
                    },
                )
                AudioSourceChoiceRow(
                    title = stringResource(Res.string.audio_source_original),
                    subtitle = stringResource(Res.string.audio_source_original_desc),
                    selected = currentOverride == AudioSourceOverrides.ALBUM,
                    onClick = {
                        AudioSourceOverrides.set(song.id, AudioSourceOverrides.ALBUM)
                        onDismiss()
                    },
                )

                HorizontalDivider()

                OutlinedTextField(
                    state = customInput,
                    label = { Text(stringResource(Res.string.audio_source_custom_label)) },
                    lineLimits = TextFieldLineLimits.SingleLine,
                    isError = customError,
                    supportingText =
                        if (customError) {
                            { Text(stringResource(Res.string.audio_source_invalid_video)) }
                        } else {
                            null
                        },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(
                        enabled = !validatingCustom && customInput.text.isNotBlank(),
                        onClick = {
                            val raw = customInput.text.toString().trim()
                            val parsedId =
                                (parseYouTubeUrl(raw) as? YouTubeUrlParser.ParsedUrl.Video)?.id
                                    ?: raw.takeIf(AudioSourceOverrides::isVideoId)
                            if (parsedId == null || parsedId == song.id) {
                                customError = true
                                return@TextButton
                            }
                            customError = false
                            validatingCustom = true
                            scope.launch {
                                val info =
                                    try {
                                        GlobalYouTubeRepository.instance.getSongPlayerInformation(parsedId)
                                    } catch (_: Exception) {
                                        null
                                    }
                                validatingCustom = false
                                if (info != null && !info.isLive && info.durationSeconds != null) {
                                    AudioSourceOverrides.set(song.id, parsedId)
                                    onDismiss()
                                } else {
                                    customError = true
                                }
                            }
                        },
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Text(stringResource(Res.string.audio_source_pin_custom))
                    }
                }

                HorizontalDivider()

                Text(
                    text = stringResource(Res.string.audio_source_candidates),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
                if (loadingCandidates) {
                    CircularProgressIndicator(modifier = Modifier.align(Alignment.CenterHorizontally).padding(8.dp))
                } else {
                    val trackDuration = song.duration?.takeIf { it > 0L }
                    val hasDurationDrift =
                        trackDuration != null &&
                            candidates.any { candidate ->
                                val d = candidate.duration?.takeIf { it > 0L }
                                d != null && abs(d - trackDuration) > 3L
                            }
                    if (hasDurationDrift) {
                        Text(
                            text = stringResource(Res.string.audio_source_duration_warning),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    candidates.forEach { candidate ->
                        val artistText = candidate.artists.displayNames()
                        val durationText =
                            candidate.duration?.takeIf { it > 0L }?.let { seconds ->
                                val formatted = formatDuration(seconds * 1000L)
                                val delta = trackDuration?.let { seconds - it }
                                if (delta != null && delta != 0L) {
                                    val sign = if (delta > 0L) "+" else ""
                                    "$formatted ($sign${delta}s)"
                                } else {
                                    formatted
                                }
                            }
                        val subtitle = listOfNotNull(artistText.takeIf { it.isNotBlank() }, durationText).joinToString(" • ")
                        AudioSourceChoiceRow(
                            title = candidate.title,
                            subtitle = subtitle,
                            selected = currentOverride == candidate.id,
                            onClick = {
                                AudioSourceOverrides.set(song.id, candidate.id)
                                onDismiss()
                            },
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(Res.string.cancel))
            }
        },
    )
}

@Composable
private fun AudioSourceChoiceRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle.isNotBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
