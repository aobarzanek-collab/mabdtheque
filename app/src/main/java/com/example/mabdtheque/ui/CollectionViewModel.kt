package com.example.mabdtheque.ui

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.mabdtheque.data.Album
import com.example.mabdtheque.data.AlbumRepository
import com.example.mabdtheque.data.Category
import com.example.mabdtheque.lookup.IsbnLookup
import com.example.mabdtheque.lookup.LookupResult
import com.example.mabdtheque.sync.FirebaseSync
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalCoroutinesApi::class)
class CollectionViewModel(app: Application) : AndroidViewModel(app) {

    private val repository = AlbumRepository(app)
    private val appContext: Context = app.applicationContext

    private val query = MutableStateFlow("")

    val searchQuery: StateFlow<String> = query

    fun onSearchQueryChange(q: String) { query.value = q }

    private val currentCategory = MutableStateFlow(Category.BD)

    fun openCategory(category: Category) {
        currentCategory.value = category
        query.value = ""
    }

    val albums: StateFlow<List<Album>> = currentCategory
        .flatMapLatest { cat ->
            query.flatMapLatest { q -> repository.searchInCategory(cat, q) }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val totalCount: StateFlow<Int> = currentCategory
        .flatMapLatest { repository.countInCategory(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val homeCounts: StateFlow<Map<Category, Int>> = kotlinx.coroutines.flow.combine(
        repository.countInCategory(Category.BD),
        repository.countInCategory(Category.MANGA),
        repository.countInCategory(Category.JEUNESSE)
    ) { bd, manga, jeunesse ->
        mapOf(Category.BD to bd, Category.MANGA to manga, Category.JEUNESSE to jeunesse)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    // ---------- Synchronisation ----------

    /** Tire le cloud au démarrage si la synchro est configurée. */
    init {
        if (FirebaseSync.isConfigured(appContext)) {
            sync { }
        }
    }

    fun save(album: Album, onSaved: () -> Unit = {}) = viewModelScope.launch {
        // Attribue un identifiant de synchro au premier enregistrement
        val toSave = album.copy(
            syncId = album.syncId.ifBlank { FirebaseSync.newSyncId() },
            updatedAt = System.currentTimeMillis()
        )
        val id = repository.save(toSave)
        // Pousse dans le cloud (silencieusement)
        if (FirebaseSync.isConfigured(appContext)) {
            val pushed = repository.byId(id)
            if (pushed != null) {
                withContext(Dispatchers.IO) {
                    runCatching { FirebaseSync.pushAlbum(appContext, pushed) }
                }
            }
        }
        onSaved()
    }

    fun delete(album: Album) = viewModelScope.launch {
        repository.delete(album)
        if (FirebaseSync.isConfigured(appContext) && album.syncId.isNotBlank()) {
            withContext(Dispatchers.IO) {
                runCatching { FirebaseSync.pushTombstone(appContext, album.syncId) }
            }
        }
    }

    /**
     * Synchronisation complète bidirectionnelle :
     * 1. Attribue un identifiant de synchro à TOUS les albums locaux qui n'en ont pas
     *    (notamment ceux importés avant la mise en place de la synchro)
     * 2. Applique les suppressions distantes, intègre les albums distants (avec couverture)
     * 3. Pousse tous les albums locaux absents du cloud ou plus récents
     * 4. Marque comme supprimés dans le cloud les albums absents localement
     */
    fun sync(onDone: (String) -> Unit) = viewModelScope.launch {
        if (!FirebaseSync.isConfigured(appContext)) {
            onDone("Synchro non configurée.")
            return@launch
        }
        val message = withContext(Dispatchers.IO) {
            runCatching {
                val pull = FirebaseSync.pullAll(appContext)
                    ?: return@runCatching "Impossible de contacter la base. Vérifiez l'URL et les règles d'accès."

                // 1. Identifiants de synchro pour tous les albums locaux
                val now = System.currentTimeMillis()
                repository.allOnce().filter { it.syncId.isBlank() }
                    .forEach { album ->
                        repository.save(
                            album.copy(syncId = FirebaseSync.newSyncId(), updatedAt = now)
                        )
                    }
                val local = repository.allOnce()
                val localById = local.associateBy { it.syncId }.toMutableMap()

                // 2. Suppressions distantes
                pull.deletedSyncIds.forEach { deletedId ->
                    localById[deletedId]?.let {
                        repository.delete(it)
                        localById.remove(deletedId)
                    }
                }

                // 3. Intègre les albums distants (nouveaux ou plus récents que le local)
                var added = 0
                var updated = 0
                var covers = 0
                pull.albums.forEach { remote ->
                    val remoteAlbum = remote.album
                    if (remoteAlbum.syncId.isBlank()) return@forEach
                    val existing = localById[remoteAlbum.syncId]
                    if (existing == null) {
                        var toInsert = remoteAlbum.copy(id = 0)
                        if (remote.cover.isNotBlank()) {
                            FirebaseSync.saveCoverFromBase64(
                                appContext, remoteAlbum.syncId, remote.cover
                            )?.let { path ->
                                toInsert = toInsert.copy(coverPhotoPath = path)
                                covers++
                            }
                        }
                        repository.save(toInsert)
                        added++
                    } else if (remote.updatedAt > existing.updatedAt) {
                        var newCoverPath = existing.coverPhotoPath
                        if (remote.cover.isNotBlank() &&
                            (existing.coverPhotoPath.isNullOrBlank() ||
                                !java.io.File(existing.coverPhotoPath).exists())
                        ) {
                            FirebaseSync.saveCoverFromBase64(
                                appContext, remoteAlbum.syncId, remote.cover
                            )?.let { path ->
                                newCoverPath = path
                                covers++
                            }
                        }
                        repository.save(
                            remoteAlbum.copy(
                                id = existing.id,
                                coverPhotoPath = newCoverPath,
                                createdAt = existing.createdAt
                            )
                        )
                        updated++
                    }
                }

                // 4. Pousse les locaux absents du cloud ou plus récents
                var pushed = 0
                val remoteById = pull.albums.associateBy { it.album.syncId }
                val afterPull = repository.allOnce()
                afterPull.forEach { album ->
                    if (album.syncId.isBlank()) return@forEach
                    val remote = remoteById[album.syncId]
                    if (remote == null || album.updatedAt > remote.updatedAt) {
                        if (FirebaseSync.pushAlbum(appContext, album)) pushed++
                    }
                }

                // 5. Tombes pour les albums supprimés localement
                val localIds = afterPull.map { it.syncId }.toSet()
                pull.albums
                    .map { it.album }
                    .filter { it.syncId.isNotBlank() && it.syncId !in localIds }
                    .forEach { FirebaseSync.pushTombstone(appContext, it.syncId) }

                "Sync terminée : +$added ajoutés, ~$updated mis à jour, " +
                    "$pushed envoyés, $covers couvertures récupérées."
            }.getOrElse { "Erreur de synchronisation : ${it.message}" }
        }
        onDone(message)
    }

    suspend fun repositoryAll(): List<Album> = repository.allOnce()

    /**
     * Import d'albums depuis un fichier Excel/CSV.
     *
     * Si updateExisting est vrai, les albums déjà présents (même série + même tome)
     * sont MIS À JOUR avec les données du fichier : chaque champ non vide du fichier
     * remplace la valeur actuelle ; les champs absents du fichier (photo, dédicace
     * saisie sur le téléphone, notes) sont conservés tels quels.
     * Sinon, les albums existants sont ignorés (doublons).
     */
    fun importAlbums(
        rows: List<Album>,
        updateExisting: Boolean,
        onDone: (Int, Int, Int) -> Unit
    ) = viewModelScope.launch {
        var imported = 0
        var duplicates = 0
        var updated = 0
        val now = System.currentTimeMillis()
        val existing = repository.allOnce()
        val existingByKey = HashMap<ImportKey, Album>()
        existing.forEach {
            existingByKey[importKey(it)] = it
        }
        val pushed = ArrayList<Album>()
        for (row in rows) {
            val key = importKey(row)
            val found = existingByKey[key]
            if (found != null) {
                if (updateExisting) {
                    val merged = found.copy(
                        seriesTitle = row.seriesTitle.ifBlank { found.seriesTitle },
                        albumTitle = row.albumTitle.ifBlank { found.albumTitle },
                        volumeNumber = row.volumeNumber ?: found.volumeNumber,
                        volumeEnd = row.volumeEnd ?: found.volumeEnd,
                        volumeSuffix = row.volumeSuffix.ifBlank { found.volumeSuffix },
                        author = row.author.ifBlank { found.author },
                        artist = row.artist.ifBlank { found.artist },
                        colorist = row.colorist.ifBlank { found.colorist },
                        publisher = row.publisher.ifBlank { found.publisher },
                        publicationYear = row.publicationYear ?: found.publicationYear,
                        isbn = row.isbn.ifBlank { found.isbn },
                        isSigned = row.isSigned || found.isSigned,
                        owned = row.owned,
                        category = row.category,
                        notes = row.notes.ifBlank { found.notes },
                        updatedAt = found.updatedAt
                    )
                    if (merged != found) {
                        val stamped = merged.copy(updatedAt = now)
                        repository.save(stamped)
                        pushed.add(stamped)
                        updated++
                    } else {
                        duplicates++
                    }
                } else {
                    duplicates++
                }
                continue
            }
            val withSyncId = row.copy(
                id = 0,
                syncId = FirebaseSync.newSyncId(),
                updatedAt = now
            )
            repository.save(withSyncId)
            pushed.add(withSyncId)
            existingByKey[key] = withSyncId
            imported++
        }
        // Pousse les albums importés / mis à jour dans le cloud
        if (FirebaseSync.isConfigured(appContext)) {
            withContext(Dispatchers.IO) {
                pushed.forEach {
                    runCatching { FirebaseSync.pushAlbum(appContext, it) }
                }
            }
        }
        onDone(imported, duplicates, updated)
    }

    private data class ImportKey(
        val series: String,
        val volumeNumber: Int?,
        val volumeEnd: Int?,
        val suffix: String,
        val isbn: String
    )

    private fun importKey(album: Album) = ImportKey(
        series = album.seriesTitle.trim().lowercase(),
        volumeNumber = album.volumeNumber,
        volumeEnd = album.volumeEnd,
        suffix = album.volumeSuffix,
        isbn = album.isbn.trim()
    )

    fun lookupIsbn(isbn: String, onResult: (LookupResult?) -> Unit) =
        viewModelScope.launch {
            onResult(IsbnLookup.lookup(isbn))
        }
}
