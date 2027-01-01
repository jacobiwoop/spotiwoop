package com.spotywoop.kt.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.spotywoop.kt.data.SearchResults
import com.spotywoop.kt.data.SearchSuggestionsClient
import com.spotywoop.kt.data.SpotifyClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class SearchTab(val label: String) { All("Tout"), Tracks("Titres"), Albums("Albums"), Artists("Artistes"), Playlists("Playlists") }

data class SearchUiState(
    val query: String = "",
    val loading: Boolean = false,
    val error: String? = null,
    val results: SearchResults? = null,
    /** Requête des résultats affichés (« Résultats pour … »). */
    val searchedQuery: String = "",
    val tab: SearchTab = SearchTab.All,
    val suggestions: List<String> = emptyList(),
    val showSuggestions: Boolean = false,
)

@OptIn(FlowPreview::class)
class SearchViewModel(private val spotify: SpotifyClient = SpotifyClient()) : ViewModel() {
    private val _state = MutableStateFlow(SearchUiState())
    val state: StateFlow<SearchUiState> = _state.asStateFlow()
    private var searchJob: Job? = null

    init {
        viewModelScope.launch {
            _state
                .map { it.query }
                .distinctUntilChanged()
                .debounce(250)
                .collectLatest { q ->
                    val trimmed = q.trim()
                    if (trimmed.length >= 2 && _state.value.showSuggestions) {
                        val list = withContext(Dispatchers.IO) {
                            SearchSuggestionsClient.getSuggestions(trimmed)
                        }
                        if (_state.value.showSuggestions) {
                            _state.update { it.copy(suggestions = list) }
                        }
                    } else if (trimmed.length < 2) {
                        _state.update { it.copy(suggestions = emptyList()) }
                    }
                }
        }
    }

    fun onQueryChange(query: String) = _state.update {
        it.copy(
            query = query,
            showSuggestions = query.isNotBlank(),
            suggestions = if (query.isBlank()) emptyList() else it.suggestions,
        )
    }

    fun onTabSelected(tab: SearchTab) = _state.update { it.copy(tab = tab) }

    fun selectSuggestion(suggestion: String) {
        _state.update {
            it.copy(
                query = suggestion,
                suggestions = emptyList(),
                showSuggestions = false,
            )
        }
        search()
    }

    fun dismissSuggestions() {
        _state.update { it.copy(showSuggestions = false) }
    }

    fun search() {
        val query = _state.value.query.trim()
        if (query.isEmpty()) return
        android.util.Log.i("Search", "Recherche : « $query »")
        com.spotywoop.kt.data.LocalLibraryStore.pushSearch(query)
        _state.update { it.copy(showSuggestions = false, suggestions = emptyList(), tab = SearchTab.All) }
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null) }
            try {
                val results = spotify.search(query)
                android.util.Log.i("Search", "Résultats pour « $query » : ${results.tracks.size} titres")
                _state.update { it.copy(loading = false, results = results, searchedQuery = query) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("Search", "Recherche « $query » échouée", e)
                _state.update { it.copy(loading = false, error = e.message ?: e.javaClass.simpleName) }
            }
        }
    }

    /** Résout un lien Spotify (open.spotify.com, spotify:, spotify.link, spoti.fi). */
    fun resolveSpotifyLink(
        rawUrl: String,
        onAlbum: (String) -> Unit,
        onPlaylist: (String) -> Unit,
        onArtist: (String) -> Unit,
        onTrack: (com.spotywoop.kt.data.TrackResult) -> Unit,
        onError: (String) -> Unit,
    ) {
        viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null, showSuggestions = false) }
            try {
                val link = spotify.resolveLink(rawUrl)
                if (link == null) {
                    _state.update { it.copy(loading = false) }
                    onError("Lien Spotify non reconnu.")
                    return@launch
                }
                when (link.kind) {
                    "album" -> {
                        _state.update { it.copy(loading = false) }
                        onAlbum("sp:${link.id}")
                    }
                    "playlist" -> {
                        _state.update { it.copy(loading = false) }
                        onPlaylist("sp:${link.id}")
                    }
                    "artist" -> {
                        _state.update { it.copy(loading = false) }
                        onArtist("sp:${link.id}")
                    }
                    "track" -> {
                        val tr = spotify.track(link.id)
                        _state.update { it.copy(loading = false) }
                        onTrack(tr)
                    }
                    else -> {
                        _state.update { it.copy(loading = false) }
                        onError("Type de lien non pris en charge.")
                    }
                }
            } catch (e: Exception) {
                _state.update { it.copy(loading = false) }
                onError(e.message ?: "Impossible d'ouvrir ce lien Spotify.")
            }
        }
    }

    /** Charge une playlist Spotify par l'API du site puis rend ses titres pour la lecture. */
    fun playPlaylist(id: String, onTracks: (List<com.spotywoop.kt.data.TrackResult>) -> Unit, onError: () -> Unit) {
        viewModelScope.launch {
            val tracks = runCatching { com.spotywoop.kt.data.SpotiwoopApi.collectionTracks("playlist", "sp:$id") }.getOrNull()
            if (tracks.isNullOrEmpty()) onError() else onTracks(tracks)
        }
    }
}
