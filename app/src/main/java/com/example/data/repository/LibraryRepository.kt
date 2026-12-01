package com.example.data.repository

import android.content.Context
import com.example.R
import com.example.data.model.FavoriteTrackDoc
import com.example.data.model.HistoryTrackDoc
import com.example.data.model.PlaylistDoc
import com.example.data.model.PlaylistTrackDoc
import com.example.data.model.Track
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await

class LibraryRepository(
    private val db: FirebaseFirestore,
    private val auth: FirebaseAuth = Firebase.auth
) {
    constructor(context: Context) : this(
        FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id)
        )
    )

    private fun requireUserId(): String {
        return auth.currentUser?.uid?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Debes iniciar sesión con Google para guardar en tu biblioteca.")
    }

    private fun sanitizeDocId(raw: String): String {
        return raw.replace(Regex("[^a-zA-Z0-9_\\-]"), "_").take(128).ifBlank { "track" }
    }

    fun observePlaylists(userId: String): Flow<List<PlaylistDoc>> = flow {
        val uid = requireUserId()
        check(uid == userId) { "Usuario autenticado distinto al solicitado." }
        val path = "users/$uid/playlists"
        emitAll(
            db.collection("users").document(uid).collection("playlists")
                .orderBy("updatedAt", Query.Direction.DESCENDING)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        PlaylistDoc::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val ex = firestoreError ?: (error as? Exception)
                    if (ex != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(ex, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    fun observePlaylistTracks(userId: String, playlistId: String): Flow<List<PlaylistTrackDoc>> = flow {
        val uid = requireUserId()
        check(uid == userId) { "Usuario autenticado distinto al solicitado." }
        val safePlId = sanitizeDocId(playlistId)
        val path = "users/$uid/playlists/$safePlId/tracks"
        emitAll(
            db.collection("users").document(uid)
                .collection("playlists").document(safePlId)
                .collection("tracks")
                .orderBy("createdAt", Query.Direction.DESCENDING)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        PlaylistTrackDoc::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val ex = firestoreError ?: (error as? Exception)
                    if (ex != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(ex, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    fun observeFavorites(userId: String): Flow<List<FavoriteTrackDoc>> = flow {
        val uid = requireUserId()
        check(uid == userId) { "Usuario autenticado distinto al solicitado." }
        val path = "users/$uid/favorites"
        emitAll(
            db.collection("users").document(uid).collection("favorites")
                .orderBy("createdAt", Query.Direction.DESCENDING)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        FavoriteTrackDoc::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val ex = firestoreError ?: (error as? Exception)
                    if (ex != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(ex, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    fun observeHistory(userId: String): Flow<List<HistoryTrackDoc>> = flow {
        val uid = requireUserId()
        check(uid == userId) { "Usuario autenticado distinto al solicitado." }
        val path = "users/$uid/history"
        emitAll(
            db.collection("users").document(uid).collection("history")
                .orderBy("updatedAt", Query.Direction.DESCENDING)
                .limit(30)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        HistoryTrackDoc::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val ex = firestoreError ?: (error as? Exception)
                    if (ex != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(ex, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    suspend fun createPlaylist(name: String, description: String = ""): Result<String> {
        var docPath = "users/${auth.currentUser?.uid ?: "unauth"}/playlists"
        return try {
            val uid = requireUserId()
            val cleanName = name.trim().take(80)
            require(cleanName.isNotBlank()) { "El nombre de la lista no puede estar vacío." }
            val cleanDesc = description.trim().take(240)
            val docRef = db.collection("users").document(uid).collection("playlists").document()
            docPath = docRef.path

            val payload = buildMap<String, Any> {
                put("userId", uid)
                put("name", cleanName)
                if (cleanDesc.isNotEmpty()) put("description", cleanDesc)
                put("trackCount", 0L)
                put("createdAt", FieldValue.serverTimestamp())
                put("updatedAt", FieldValue.serverTimestamp())
            }
            docRef.set(payload).await()
            Result.success(docRef.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun renamePlaylist(playlistId: String, name: String, description: String): Result<Unit> {
        var docPath = "users/${auth.currentUser?.uid ?: "unauth"}/playlists/$playlistId"
        return try {
            val uid = requireUserId()
            val safeId = sanitizeDocId(playlistId)
            val cleanName = name.trim().take(80)
            require(cleanName.isNotBlank()) { "El nombre no puede estar vacío." }
            val cleanDesc = description.trim().take(240)
            val docRef = db.collection("users").document(uid).collection("playlists").document(safeId)
            docPath = docRef.path
            docRef.update(
                mapOf(
                    "name" to cleanName,
                    "description" to cleanDesc,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deletePlaylist(playlistId: String): Result<Unit> {
        var docPath = "users/${auth.currentUser?.uid ?: "unauth"}/playlists/$playlistId"
        return try {
            val uid = requireUserId()
            val safeId = sanitizeDocId(playlistId)
            val playlistRef = db.collection("users").document(uid).collection("playlists").document(safeId)
            docPath = playlistRef.path

            val trackSnapshots = playlistRef.collection("tracks").get().await()
            val batch = db.batch()
            trackSnapshots.documents.forEach { batch.delete(it.reference) }
            batch.delete(playlistRef)
            batch.commit().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    suspend fun addTrackToPlaylist(playlistId: String, track: Track): Result<Unit> {
        var docPath = "users/${auth.currentUser?.uid ?: "unauth"}/playlists/$playlistId/tracks"
        return try {
            val uid = requireUserId()
            val safePlId = sanitizeDocId(playlistId)
            val safeTrackId = sanitizeDocId(track.videoId)
            val playlistRef = db.collection("users").document(uid).collection("playlists").document(safePlId)
            val trackRef = playlistRef.collection("tracks").document(safeTrackId)
            docPath = trackRef.path

            val existingTrack = trackRef.get().await()
            if (existingTrack.exists()) {
                return Result.success(Unit)
            }

            val playlistSnap = playlistRef.get().await()
            val currentCover = playlistSnap.getString("coverUrl").orEmpty()
            val thumb = track.bestThumbnailUrl.take(500)

            val trackPayload = buildMap<String, Any> {
                put("userId", uid)
                put("videoId", track.videoId.take(64).ifBlank { safeTrackId })
                put("title", track.title.trim().take(200).ifBlank { "Sin título" })
                put("artist", track.artist.trim().take(120).ifBlank { "Artista" })
                if (thumb.isNotBlank()) put("thumbnailUrl", thumb)
                put("durationSeconds", track.durationSeconds.coerceIn(0L, 86400L))
                put("createdAt", FieldValue.serverTimestamp())
                put("updatedAt", FieldValue.serverTimestamp())
            }

            val playlistUpdates = buildMap<String, Any> {
                put("trackCount", FieldValue.increment(1L))
                put("updatedAt", FieldValue.serverTimestamp())
                if (currentCover.isBlank() && thumb.isNotBlank()) {
                    put("coverUrl", thumb)
                }
            }

            db.batch()
                .set(trackRef, trackPayload)
                .update(playlistRef, playlistUpdates)
                .commit()
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun removeTrackFromPlaylist(playlistId: String, videoId: String): Result<Unit> {
        var docPath = "users/${auth.currentUser?.uid ?: "unauth"}/playlists/$playlistId/tracks/$videoId"
        return try {
            val uid = requireUserId()
            val safePlId = sanitizeDocId(playlistId)
            val safeTrackId = sanitizeDocId(videoId)
            val playlistRef = db.collection("users").document(uid).collection("playlists").document(safePlId)
            val trackRef = playlistRef.collection("tracks").document(safeTrackId)
            docPath = trackRef.path

            val playlistSnap = playlistRef.get().await()
            val currentCount = playlistSnap.getLong("trackCount") ?: 0L
            val newCount = (currentCount - 1L).coerceAtLeast(0L)

            db.batch()
                .delete(trackRef)
                .update(
                    playlistRef,
                    mapOf(
                        "trackCount" to newCount,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                )
                .commit()
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    suspend fun toggleFavorite(track: Track, isCurrentlyFavorite: Boolean): Result<Boolean> {
        var docPath = "users/${auth.currentUser?.uid ?: "unauth"}/favorites/${track.videoId}"
        return try {
            val uid = requireUserId()
            val safeTrackId = sanitizeDocId(track.videoId)
            val favRef = db.collection("users").document(uid).collection("favorites").document(safeTrackId)
            docPath = favRef.path

            if (isCurrentlyFavorite) {
                favRef.delete().await()
                Result.success(false)
            } else {
                val thumb = track.bestThumbnailUrl.take(500)
                val payload = buildMap<String, Any> {
                    put("userId", uid)
                    put("videoId", track.videoId.take(64).ifBlank { safeTrackId })
                    put("title", track.title.trim().take(200).ifBlank { "Sin título" })
                    put("artist", track.artist.trim().take(120).ifBlank { "Artista" })
                    if (thumb.isNotBlank()) put("thumbnailUrl", thumb)
                    put("durationSeconds", track.durationSeconds.coerceIn(0L, 86400L))
                    put("createdAt", FieldValue.serverTimestamp())
                    put("updatedAt", FieldValue.serverTimestamp())
                }
                favRef.set(payload).await()
                Result.success(true)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            Result.failure(e)
        }
    }

    suspend fun recordPlay(track: Track): Result<Unit> {
        var docPath = "users/${auth.currentUser?.uid ?: "unauth"}/history/${track.videoId}"
        return try {
            val uid = requireUserId()
            val safeTrackId = sanitizeDocId(track.videoId)
            val histRef = db.collection("users").document(uid).collection("history").document(safeTrackId)
            docPath = histRef.path

            val existing = histRef.get().await()
            val thumb = track.bestThumbnailUrl.take(500)
            val cleanTitle = track.title.trim().take(200).ifBlank { "Sin título" }
            val cleanArtist = track.artist.trim().take(120).ifBlank { "Artista" }
            val safeDuration = track.durationSeconds.coerceIn(0L, 86400L)

            if (existing.exists()) {
                val updates = buildMap<String, Any> {
                    put("title", cleanTitle)
                    put("artist", cleanArtist)
                    if (thumb.isNotBlank()) put("thumbnailUrl", thumb)
                    put("durationSeconds", safeDuration)
                    put("playCount", FieldValue.increment(1L))
                    put("updatedAt", FieldValue.serverTimestamp())
                }
                histRef.update(updates).await()
            } else {
                val payload = buildMap<String, Any> {
                    put("userId", uid)
                    put("videoId", track.videoId.take(64).ifBlank { safeTrackId })
                    put("title", cleanTitle)
                    put("artist", cleanArtist)
                    if (thumb.isNotBlank()) put("thumbnailUrl", thumb)
                    put("durationSeconds", safeDuration)
                    put("playCount", 1L)
                    put("createdAt", FieldValue.serverTimestamp())
                    put("updatedAt", FieldValue.serverTimestamp())
                }
                histRef.set(payload).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, docPath)
            Result.failure(e)
        }
    }
}
