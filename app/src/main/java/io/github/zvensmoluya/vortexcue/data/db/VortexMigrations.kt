package io.github.zvensmoluya.vortexcue.data.db

import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

internal val MIGRATION_8_9 =
    object : Migration(8, 9) {
        override suspend fun migrate(connection: SQLiteConnection) {
            connection.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `playlist` (
                    `playlist_id` TEXT NOT NULL,
                    `name` TEXT NOT NULL,
                    `sort_position` INTEGER NOT NULL,
                    `created_at_ms` INTEGER NOT NULL,
                    `updated_at_ms` INTEGER NOT NULL,
                    `last_played_at_ms` INTEGER,
                    PRIMARY KEY(`playlist_id`)
                )
                """.trimIndent(),
            )
            connection.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_playlist_name` ON `playlist` (`name`)",
            )
            connection.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `playlist_item` (
                    `playlist_id` TEXT NOT NULL,
                    `content_id` TEXT NOT NULL,
                    `sort_position` INTEGER NOT NULL,
                    `added_at_ms` INTEGER NOT NULL,
                    PRIMARY KEY(`playlist_id`, `content_id`),
                    FOREIGN KEY(`playlist_id`) REFERENCES `playlist`(`playlist_id`) ON UPDATE CASCADE ON DELETE CASCADE,
                    FOREIGN KEY(`content_id`) REFERENCES `content`(`content_id`) ON UPDATE CASCADE ON DELETE CASCADE
                )
                """.trimIndent(),
            )
            connection.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_playlist_item_content_id` ON `playlist_item` (`content_id`)",
            )
            connection.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_playlist_item_playlist_id_sort_position` " +
                    "ON `playlist_item` (`playlist_id`, `sort_position`)",
            )
            connection.execSQL(
                """
                INSERT INTO `playlist` (
                    `playlist_id`, `name`, `sort_position`, `created_at_ms`, `updated_at_ms`, `last_played_at_ms`
                )
                SELECT f.`folder_id`, f.`name`,
                    (
                        SELECT COUNT(*) FROM `content_folder` before_f
                        WHERE before_f.`name` COLLATE NOCASE < f.`name` COLLATE NOCASE
                           OR (before_f.`name` COLLATE NOCASE = f.`name` COLLATE NOCASE
                               AND before_f.`folder_id` < f.`folder_id`)
                    ),
                    f.`created_at_ms`, f.`updated_at_ms`, NULL
                FROM `content_folder` f
                """.trimIndent(),
            )
            connection.execSQL(
                """
                INSERT INTO `playlist_item` (`playlist_id`, `content_id`, `sort_position`, `added_at_ms`)
                SELECT m.`folder_id`, m.`content_id`,
                    (
                        SELECT COUNT(*) FROM `content_folder_membership` before_m
                        WHERE before_m.`folder_id` = m.`folder_id`
                          AND (before_m.`moved_at_ms` < m.`moved_at_ms`
                               OR (before_m.`moved_at_ms` = m.`moved_at_ms`
                                   AND before_m.`content_id` < m.`content_id`))
                    ),
                    m.`moved_at_ms`
                FROM `content_folder_membership` m
                """.trimIndent(),
            )
            connection.execSQL("DROP TABLE `content_folder_membership`")
            connection.execSQL("DROP TABLE `content_folder`")
        }
    }

internal val MIGRATION_9_10 =
    object : Migration(9, 10) {
        override suspend fun migrate(connection: SQLiteConnection) {
            connection.execSQL("ALTER TABLE `playlist` ADD COLUMN `system_role` TEXT")
            connection.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_playlist_system_role` ON `playlist` (`system_role`)",
            )
            connection.execSQL(
                "UPDATE `playlist` SET `system_role` = 'DefaultFavorite' " +
                    "WHERE `playlist_id` = (SELECT `playlist_id` FROM `playlist` " +
                    "WHERE `name` = '默认收藏' COLLATE NOCASE LIMIT 1)",
            )
            connection.execSQL(
                """
                INSERT INTO `playlist` (
                    `playlist_id`, `name`, `sort_position`, `created_at_ms`, `updated_at_ms`,
                    `last_played_at_ms`, `system_role`
                )
                SELECT 'playlist:default-favorite', '默认收藏', -1, 0, 0, NULL, 'DefaultFavorite'
                WHERE NOT EXISTS (SELECT 1 FROM `playlist` WHERE `system_role` = 'DefaultFavorite')
                """.trimIndent(),
            )
            connection.execSQL(
                """
                INSERT OR IGNORE INTO `playlist_item` (`playlist_id`, `content_id`, `sort_position`, `added_at_ms`)
                SELECT p.`playlist_id`, d.`content_id`,
                    (
                        SELECT COUNT(*) FROM `content_disposition` before_d
                        WHERE before_d.`is_collected` = 1
                          AND NOT EXISTS (
                              SELECT 1 FROM `playlist_item` before_i
                              WHERE before_i.`content_id` = before_d.`content_id`
                          )
                          AND (
                              before_d.`decided_at_ms` > d.`decided_at_ms`
                              OR (before_d.`decided_at_ms` = d.`decided_at_ms`
                                  AND before_d.`content_id` < d.`content_id`)
                          )
                    ),
                    d.`decided_at_ms`
                FROM `content_disposition` d
                CROSS JOIN `playlist` p
                WHERE p.`system_role` = 'DefaultFavorite'
                  AND d.`is_collected` = 1
                  AND NOT EXISTS (
                      SELECT 1 FROM `playlist_item` i WHERE i.`content_id` = d.`content_id`
                  )
                """.trimIndent(),
            )
            connection.removeUnusedScannedVideos(orphanedOnly = false)
            connection.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `import_source_preference` (
                    `source_key` TEXT NOT NULL,
                    `last_imported_at_ms` INTEGER NOT NULL,
                    PRIMARY KEY(`source_key`)
                )
                """.trimIndent(),
            )
            connection.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `import_source_target` (
                    `source_key` TEXT NOT NULL,
                    `playlist_id` TEXT NOT NULL,
                    PRIMARY KEY(`source_key`, `playlist_id`),
                    FOREIGN KEY(`source_key`) REFERENCES `import_source_preference`(`source_key`)
                        ON UPDATE CASCADE ON DELETE CASCADE,
                    FOREIGN KEY(`playlist_id`) REFERENCES `playlist`(`playlist_id`)
                        ON UPDATE CASCADE ON DELETE CASCADE
                )
                """.trimIndent(),
            )
            connection.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_import_source_target_playlist_id` " +
                    "ON `import_source_target` (`playlist_id`)",
            )
        }
    }

internal val MIGRATION_10_11 =
    object : Migration(10, 11) {
        override suspend fun migrate(connection: SQLiteConnection) {
            connection.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `work` (
                    `work_id` TEXT NOT NULL,
                    `source_key` TEXT NOT NULL,
                    `release_code` TEXT NOT NULL,
                    `title` TEXT NOT NULL,
                    `manifest_fingerprint` TEXT NOT NULL,
                    `profile_label` TEXT NOT NULL,
                    `created_at_ms` INTEGER NOT NULL,
                    `updated_at_ms` INTEGER NOT NULL,
                    `last_played_at_ms` INTEGER,
                    PRIMARY KEY(`work_id`)
                )
                """.trimIndent(),
            )
            connection.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_work_source_key` ON `work` (`source_key`)")
            connection.execSQL("CREATE INDEX IF NOT EXISTS `index_work_last_played_at_ms` ON `work` (`last_played_at_ms`)")
            connection.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `work_part` (
                    `work_id` TEXT NOT NULL,
                    `content_id` TEXT NOT NULL,
                    `section_name` TEXT NOT NULL,
                    `variant_key` TEXT NOT NULL,
                    `sort_position` INTEGER NOT NULL,
                    `is_included` INTEGER NOT NULL,
                    PRIMARY KEY(`work_id`, `content_id`),
                    FOREIGN KEY(`work_id`) REFERENCES `work`(`work_id`) ON UPDATE CASCADE ON DELETE CASCADE,
                    FOREIGN KEY(`content_id`) REFERENCES `content`(`content_id`) ON UPDATE CASCADE ON DELETE CASCADE
                )
                """.trimIndent(),
            )
            connection.execSQL("CREATE INDEX IF NOT EXISTS `index_work_part_content_id` ON `work_part` (`content_id`)")
            connection.execSQL("CREATE INDEX IF NOT EXISTS `index_work_part_work_id_sort_position` ON `work_part` (`work_id`, `sort_position`)")
            connection.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `work_progress` (
                    `work_id` TEXT NOT NULL,
                    `content_id` TEXT,
                    `position_ms` INTEGER NOT NULL,
                    `updated_at_ms` INTEGER NOT NULL,
                    PRIMARY KEY(`work_id`),
                    FOREIGN KEY(`work_id`) REFERENCES `work`(`work_id`) ON UPDATE CASCADE ON DELETE CASCADE,
                    FOREIGN KEY(`content_id`) REFERENCES `content`(`content_id`) ON UPDATE CASCADE ON DELETE SET NULL
                )
                """.trimIndent(),
            )
            connection.execSQL("CREATE INDEX IF NOT EXISTS `index_work_progress_content_id` ON `work_progress` (`content_id`)")
            connection.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `playlist_entry` (
                    `entry_id` TEXT NOT NULL,
                    `playlist_id` TEXT NOT NULL,
                    `content_id` TEXT,
                    `work_id` TEXT,
                    `sort_position` INTEGER NOT NULL,
                    `added_at_ms` INTEGER NOT NULL,
                    PRIMARY KEY(`entry_id`),
                    FOREIGN KEY(`playlist_id`) REFERENCES `playlist`(`playlist_id`) ON UPDATE CASCADE ON DELETE CASCADE,
                    FOREIGN KEY(`content_id`) REFERENCES `content`(`content_id`) ON UPDATE CASCADE ON DELETE CASCADE,
                    FOREIGN KEY(`work_id`) REFERENCES `work`(`work_id`) ON UPDATE CASCADE ON DELETE CASCADE
                )
                """.trimIndent(),
            )
            connection.execSQL("CREATE INDEX IF NOT EXISTS `index_playlist_entry_content_id` ON `playlist_entry` (`content_id`)")
            connection.execSQL("CREATE INDEX IF NOT EXISTS `index_playlist_entry_work_id` ON `playlist_entry` (`work_id`)")
            connection.execSQL("CREATE INDEX IF NOT EXISTS `index_playlist_entry_playlist_id_sort_position` ON `playlist_entry` (`playlist_id`, `sort_position`)")
            connection.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_playlist_entry_playlist_id_content_id` ON `playlist_entry` (`playlist_id`, `content_id`)")
            connection.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_playlist_entry_playlist_id_work_id` ON `playlist_entry` (`playlist_id`, `work_id`)")
            connection.execSQL(
                """
                INSERT INTO `playlist_entry` (`entry_id`, `playlist_id`, `content_id`, `work_id`, `sort_position`, `added_at_ms`)
                SELECT 'content:' || `playlist_id` || ':' || `content_id`, `playlist_id`, `content_id`, NULL,
                    `sort_position`, `added_at_ms`
                FROM `playlist_item`
                """.trimIndent(),
            )
            connection.execSQL("DROP TABLE `playlist_item`")
            connection.execSQL("ALTER TABLE `current_queue_entry` ADD COLUMN `origin_work_id` TEXT")
            connection.execSQL("ALTER TABLE `current_queue_entry` ADD COLUMN `origin_playlist_entry_id` TEXT")
        }
    }

internal val MIGRATION_11_12 =
    object : Migration(11, 12) {
        override suspend fun migrate(connection: SQLiteConnection) {
            connection.execSQL(
                "ALTER TABLE `sync_text_scheme` ADD COLUMN `translation_reasoning_level` TEXT NOT NULL DEFAULT 'Off'",
            )
            connection.execSQL(
                "ALTER TABLE `generation_attempt` ADD COLUMN `translation_reasoning_level` TEXT NOT NULL DEFAULT 'Off'",
            )
        }
    }

internal val MIGRATION_12_13 =
    object : Migration(12, 13) {
        override suspend fun migrate(connection: SQLiteConnection) {
            connection.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `generation_runtime_status` (
                    `runtime_id` TEXT NOT NULL,
                    `task_id` TEXT NOT NULL,
                    `work_unit_kind` TEXT,
                    `work_unit_id` TEXT,
                    `phase` TEXT NOT NULL,
                    `observed_item_count` INTEGER,
                    `expected_item_count` INTEGER,
                    `operation_ordinal` INTEGER,
                    `retry_ordinal` INTEGER,
                    `phase_started_at_ms` INTEGER NOT NULL,
                    `updated_at_ms` INTEGER NOT NULL,
                    PRIMARY KEY(`runtime_id`),
                    FOREIGN KEY(`task_id`) REFERENCES `generation_task`(`task_id`) ON UPDATE CASCADE ON DELETE CASCADE
                )
                """.trimIndent(),
            )
            connection.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_generation_runtime_status_task_id` ON `generation_runtime_status` (`task_id`)",
            )
            connection.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_generation_runtime_status_work_unit_id` ON `generation_runtime_status` (`work_unit_id`)",
            )
        }
    }

internal val MIGRATION_13_14 =
    object : Migration(13, 14) {
        override suspend fun migrate(connection: SQLiteConnection) {
            connection.execSQL("ALTER TABLE `generation_task_snapshot` ADD COLUMN `media_locator_id` TEXT")
            connection.execSQL(
                "ALTER TABLE `generation_task_snapshot` ADD COLUMN `input_source_revision_id` TEXT",
            )
            connection.execSQL(
                "ALTER TABLE `generation_task_snapshot` ADD COLUMN `input_source_revision_hash` TEXT",
            )
            connection.execSQL("ALTER TABLE `generation_task_snapshot` ADD COLUMN `activation_track_id` TEXT")
        }
    }

internal val MIGRATION_14_15 =
    object : Migration(14, 15) {
        override suspend fun migrate(connection: SQLiteConnection) {
            connection.execSQL(
                "ALTER TABLE `generation_attempt` ADD COLUMN `source_preparation_policy_version` " +
                    "INTEGER NOT NULL DEFAULT 1",
            )
            connection.execSQL(
                "ALTER TABLE `generation_attempt` ADD COLUMN `source_preparation_prompt_sha256` " +
                    "TEXT NOT NULL DEFAULT 'dcf4ee6bd866c35ea5c261fd33ba7b9f1ac353b8d64bea190ebb97ad0ce702e0'",
            )
            connection.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `source_preparation_checkpoint` (
                    `attempt_id` TEXT NOT NULL,
                    `input_source_sha256` TEXT NOT NULL,
                    `state` TEXT NOT NULL,
                    `output_artifact_id` TEXT,
                    `output_sha256` TEXT,
                    `policy_version` INTEGER NOT NULL,
                    `prompt_sha256` TEXT NOT NULL,
                    `model` TEXT,
                    `input_tokens` INTEGER,
                    `output_tokens` INTEGER,
                    `total_tokens` INTEGER,
                    `cost_usd` TEXT,
                    `error_message` TEXT,
                    `created_at_ms` INTEGER NOT NULL,
                    `updated_at_ms` INTEGER NOT NULL,
                    PRIMARY KEY(`attempt_id`),
                    FOREIGN KEY(`attempt_id`) REFERENCES `generation_attempt`(`attempt_id`) ON UPDATE CASCADE ON DELETE CASCADE,
                    FOREIGN KEY(`output_artifact_id`) REFERENCES `text_artifact`(`artifact_id`) ON UPDATE CASCADE ON DELETE NO ACTION
                )
                """.trimIndent(),
            )
            connection.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_source_preparation_checkpoint_output_artifact_id` " +
                    "ON `source_preparation_checkpoint` (`output_artifact_id`)",
            )
        }
    }

internal val MIGRATION_15_16 =
    object : Migration(15, 16) {
        override suspend fun migrate(connection: SQLiteConnection) {
            listOf("sync_text_scheme", "generation_attempt").forEach { table ->
                connection.execSQL(
                    "ALTER TABLE `$table` ADD COLUMN `translation_openrouter_routing_mode` " +
                        "TEXT NOT NULL DEFAULT 'Auto'",
                )
                connection.execSQL(
                    "ALTER TABLE `$table` ADD COLUMN `translation_openrouter_provider` TEXT",
                )
                connection.execSQL(
                    "ALTER TABLE `$table` ADD COLUMN `translation_openrouter_allow_fallbacks` " +
                        "INTEGER NOT NULL DEFAULT 1",
                )
            }
        }
    }

internal val MIGRATION_16_17 =
    object : Migration(16, 17) {
        override suspend fun migrate(connection: SQLiteConnection) {
            listOf("sync_text_scheme", "generation_attempt").forEach { table ->
                connection.execSQL(
                    "ALTER TABLE `$table` ADD COLUMN `asr_openrouter_routing_mode` TEXT NOT NULL DEFAULT 'Auto'",
                )
                connection.execSQL("ALTER TABLE `$table` ADD COLUMN `asr_openrouter_provider` TEXT")
                connection.execSQL(
                    "ALTER TABLE `$table` ADD COLUMN `asr_openrouter_allow_fallbacks` INTEGER NOT NULL DEFAULT 1",
                )
            }
            connection.execSQL("ALTER TABLE `sync_text_request_attempt` ADD COLUMN `provider_name` TEXT")
        }
    }

internal val MIGRATION_17_18 =
    object : Migration(17, 18) {
        override suspend fun migrate(connection: SQLiteConnection) {
            connection.execSQL(
                "ALTER TABLE `generation_attempt` ADD COLUMN `translation_request_count` INTEGER NOT NULL DEFAULT 0",
            )
            connection.execSQL(
                """
                UPDATE generation_attempt
                SET translation_request_count = (
                    SELECT COUNT(*) FROM sync_text_request_attempt AS request
                    WHERE request.attempt_id = generation_attempt.attempt_id AND request.stage = 'Translating'
                )
                """.trimIndent(),
            )
        }
    }

internal val MIGRATION_18_19 =
    object : Migration(18, 19) {
        override suspend fun migrate(connection: SQLiteConnection) {
            connection.removeUnusedScannedVideos(orphanedOnly = true)
        }
    }

internal val MIGRATION_19_20 =
    object : Migration(19, 20) {
        override suspend fun migrate(connection: SQLiteConnection) {
            connection.execSQL(
                """
                CREATE TABLE translation_connection (
                    credential_id TEXT NOT NULL PRIMARY KEY,
                    name TEXT NOT NULL,
                    protocol TEXT NOT NULL,
                    endpoint TEXT NOT NULL,
                    user_agent TEXT,
                    created_at_ms INTEGER NOT NULL,
                    FOREIGN KEY (credential_id) REFERENCES sync_text_credential (credential_id)
                        ON UPDATE CASCADE ON DELETE NO ACTION
                )
                """.trimIndent(),
            )
            connection.execSQL(
                """
                CREATE TABLE translation_model_preference (
                    credential_id TEXT NOT NULL,
                    model TEXT NOT NULL,
                    reasoning_level TEXT NOT NULL,
                    routing_mode TEXT NOT NULL,
                    provider TEXT,
                    allow_fallbacks INTEGER NOT NULL,
                    last_used_at_ms INTEGER NOT NULL,
                    selected_target_language TEXT,
                    PRIMARY KEY (credential_id, model),
                    FOREIGN KEY (credential_id) REFERENCES translation_connection (credential_id)
                        ON UPDATE CASCADE ON DELETE CASCADE
                )
                """.trimIndent(),
            )
            // A legacy credential can appear in several schemes. Bind it to one endpoint,
            // preferring the active scheme even if another scheme was edited more recently.
            val activeScheme = "SELECT scheme_id FROM sync_text_scheme ORDER BY is_default DESC, name, scheme_id LIMIT 1"
            connection.execSQL(
                """
                INSERT OR IGNORE INTO translation_connection
                    (credential_id, name, protocol, endpoint, user_agent, created_at_ms)
                SELECT c.credential_id, '', s.translation_protocol, s.translation_endpoint,
                    s.translation_user_agent, c.created_at_ms
                FROM sync_text_scheme s
                JOIN sync_text_credential c ON c.credential_id = s.translation_credential_id
                WHERE s.translation_endpoint LIKE 'https://_%'
                  AND TRIM(s.translation_model) <> ''
                ORDER BY s.scheme_id = ($activeScheme) DESC, s.updated_at_ms DESC, s.scheme_id
                """.trimIndent(),
            )
            connection.execSQL(
                """
                INSERT OR IGNORE INTO translation_model_preference (
                    credential_id, model, reasoning_level, routing_mode, provider, allow_fallbacks,
                    last_used_at_ms, selected_target_language
                )
                SELECT c.credential_id, s.translation_model, s.translation_reasoning_level,
                    s.translation_openrouter_routing_mode, s.translation_openrouter_provider,
                    s.translation_openrouter_allow_fallbacks, s.updated_at_ms,
                    CASE WHEN s.scheme_id = ($activeScheme) THEN s.default_target_language END AS selected_target_language
                FROM sync_text_scheme s
                JOIN translation_connection c ON c.credential_id = s.translation_credential_id
                    AND c.protocol = s.translation_protocol AND c.endpoint = s.translation_endpoint
                WHERE TRIM(s.translation_model) <> ''
                ORDER BY selected_target_language IS NOT NULL DESC, s.updated_at_ms DESC, s.scheme_id
                """.trimIndent(),
            )
        }
    }

// Room enables foreign keys in onOpen, after migration. Freeze the IDs before deleting
// locators and explicitly remove children first, even on connections without cascades.
private fun SQLiteConnection.removeUnusedScannedVideos(orphanedOnly: Boolean) {
    val candidates =
        if (orphanedOnly) {
            // Repair only indexes left behind by the original v9 -> v10 migration.
            """
            SELECT content_id FROM media_locator
            EXCEPT SELECT content_id FROM content
            EXCEPT SELECT content_id FROM playlist_entry
            EXCEPT SELECT content_id FROM work_part
            EXCEPT SELECT content_id FROM work_progress
            EXCEPT SELECT l.content_id FROM media_locator l
                JOIN generation_task_snapshot s ON s.media_locator_id = l.locator_id
            """
        } else {
            """
            SELECT c.content_id FROM content c
            JOIN active_media_locator a ON a.content_id = c.content_id
            JOIN media_locator l ON l.content_id = a.content_id AND l.locator_id = a.locator_id
            WHERE c.subtitle_offset_ms = 0
            EXCEPT SELECT content_id FROM playlist_item
            """
        }
    execSQL(
        """
        CREATE TEMP TABLE unused_scanned_video AS
        $candidates
        EXCEPT SELECT content_id FROM media_locator
            WHERE kind <> 'Video' OR origin NOT IN ('MediaStore', 'DocumentTree')
        EXCEPT SELECT alias_content_id FROM content_redirect
        EXCEPT SELECT canonical_content_id FROM content_redirect
        EXCEPT SELECT content_id FROM content_disposition
        EXCEPT SELECT content_id FROM current_queue_entry
        EXCEPT SELECT current_content_id FROM current_playback_session
        EXCEPT SELECT content_id FROM current_draft
        EXCEPT SELECT content_id FROM recent_entry
        EXCEPT SELECT content_id FROM timed_text_track
        EXCEPT SELECT content_id FROM text_selection
        EXCEPT SELECT content_id FROM discovered_text_candidate
        EXCEPT SELECT content_id FROM text_import_operation
        EXCEPT SELECT content_id FROM timeline_revision
        EXCEPT SELECT content_id FROM generation_task
        EXCEPT SELECT content_id FROM generated_text_slot
        EXCEPT SELECT content_id FROM generated_text_result
        """.trimIndent(),
    )
    val match = "content_id IN (SELECT content_id FROM unused_scanned_video)"
    execSQL("DELETE FROM active_media_locator WHERE $match")
    execSQL("DELETE FROM media_locator WHERE $match")
    execSQL("DELETE FROM content_identity WHERE $match")
    if (!orphanedOnly) execSQL("DELETE FROM content WHERE $match")
    execSQL("DROP TABLE unused_scanned_video")
}
