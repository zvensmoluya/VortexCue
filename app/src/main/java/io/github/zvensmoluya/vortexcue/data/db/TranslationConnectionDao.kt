package io.github.zvensmoluya.vortexcue.data.db

import androidx.room3.ColumnInfo
import androidx.room3.Dao
import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.PrimaryKey
import androidx.room3.Query
import androidx.room3.Upsert
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "translation_connection",
    foreignKeys = [
        ForeignKey(
            entity = CredentialMetadataEntity::class,
            parentColumns = ["credential_id"],
            childColumns = ["credential_id"],
            onUpdate = ForeignKey.CASCADE,
        ),
    ],
)
data class TranslationConnectionEntity(
    @PrimaryKey
    @ColumnInfo(name = "credential_id")
    val credentialId: String,
    val name: String,
    val protocol: String,
    val endpoint: String,
    @ColumnInfo(name = "user_agent")
    val userAgent: String?,
    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,
)

@Entity(
    tableName = "translation_model_preference",
    primaryKeys = ["credential_id", "model"],
    foreignKeys = [
        ForeignKey(
            entity = TranslationConnectionEntity::class,
            parentColumns = ["credential_id"],
            childColumns = ["credential_id"],
            onDelete = ForeignKey.CASCADE,
            onUpdate = ForeignKey.CASCADE,
        ),
    ],
)
data class TranslationModelPreferenceEntity(
    @ColumnInfo(name = "credential_id")
    val credentialId: String,
    val model: String,
    @ColumnInfo(name = "reasoning_level")
    val reasoningLevel: String,
    @ColumnInfo(name = "routing_mode")
    val routingMode: String,
    val provider: String?,
    @ColumnInfo(name = "allow_fallbacks")
    val allowFallbacks: Boolean,
    @ColumnInfo(name = "last_used_at_ms")
    val lastUsedAtMs: Long,
    // Only the active model carries the shared language, including before ASR is configured.
    @ColumnInfo(name = "selected_target_language")
    val selectedTargetLanguage: String? = null,
)

@Dao
interface TranslationConnectionDao {
    @Query("SELECT * FROM translation_connection ORDER BY created_at_ms, credential_id")
    fun observeConnections(): Flow<List<TranslationConnectionEntity>>

    @Query("SELECT * FROM translation_model_preference ORDER BY last_used_at_ms DESC, model, credential_id")
    fun observePreferences(): Flow<List<TranslationModelPreferenceEntity>>

    @Query("SELECT * FROM translation_connection WHERE credential_id = :credentialId")
    suspend fun connection(credentialId: String): TranslationConnectionEntity?

    @Query("SELECT * FROM translation_model_preference WHERE credential_id = :credentialId ORDER BY last_used_at_ms DESC, model")
    suspend fun preferences(credentialId: String): List<TranslationModelPreferenceEntity>

    @Query("SELECT MAX(last_used_at_ms) FROM translation_model_preference")
    suspend fun latestUsedAtMs(): Long?

    @Query("SELECT selected_target_language FROM translation_model_preference WHERE selected_target_language IS NOT NULL LIMIT 1")
    suspend fun selectedTargetLanguage(): String?

    @Upsert
    suspend fun upsertConnection(entity: TranslationConnectionEntity)

    @Upsert
    suspend fun upsertPreference(entity: TranslationModelPreferenceEntity)

    @Query("UPDATE translation_model_preference SET selected_target_language = NULL WHERE selected_target_language IS NOT NULL")
    suspend fun clearSelection()

    @Query("DELETE FROM translation_connection WHERE credential_id = :credentialId")
    suspend fun deleteConnection(credentialId: String): Int
}
