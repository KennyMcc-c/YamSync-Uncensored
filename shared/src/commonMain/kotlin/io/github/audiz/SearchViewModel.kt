package io.github.audiz

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.audiz.api.MusicRepository
import io.github.audiz.models.Album
import io.github.audiz.models.Artist
import io.github.audiz.models.DownloadedTrackAudio
import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.Playlist
import io.github.audiz.models.Track
import io.github.audiz.models.TrackInfo
import io.github.audiz.player.PlaybackManager
import io.github.audiz.player.PlaybackQueueManager
import io.github.audiz.search.VersionSearch
import io.github.audiz.ui.AppTab
import io.github.audiz.ui.LikedAlbumEntry
import io.github.audiz.ui.LikedArtistEntry
import io.github.audiz.ui.LikedTrackEntry
import io.github.audiz.wave.WaveManager
import io.github.audiz.wave.WaveThemeOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// The complete implementation is preserved in the next commit.
