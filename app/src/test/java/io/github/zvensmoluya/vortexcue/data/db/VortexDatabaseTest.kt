package io.github.zvensmoluya.vortexcue.data.db

import androidx.paging.PagingSource
import androidx.room3.Room
import androidx.room3.withWriteTransaction
import androidx.room3.testing.MigrationTestHelper
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import io.github.zvensmoluya.vortexcue.synctext.GenerationRuntimePhase
import io.github.zvensmoluya.vortexcue.synctext.GenerationRuntimeStatusWriter
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VortexDatabaseTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var database: VortexDatabase
    private lateinit var contentDao: ContentDao
    private lateinit var playbackDao: PlaybackDao

    @Before
    fun setUp() {
        database =
            Room.inMemoryDatabaseBuilder<VortexDatabase> { VortexDatabase_Impl() }
                .setDriver(BundledSQLiteDriver())
                .setQueryCoroutineContext(Dispatchers.IO)
                .build()
        contentDao = database.contentDao()
        playbackDao = database.playbackDao()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun activeLocatorMustBelongToItsContent() = runBlocking {
        insertContent("first", "content://media/first")
        insertContent("second", "content://media/second")

        val failure =
            runCatching {
                contentDao.upsertActiveLocator(
                    ActiveMediaLocatorEntity(contentId = "first", locatorId = "locator-second"),
                )
            }

        assertTrue(failure.isFailure)
        assertEquals("locator-first", contentDao.activeLocator("first")?.locatorId)
    }

    @Test
    fun textSelectionTrackMustBelongToItsContent() = runBlocking {
        insertContent("first", "content://media/first")
        insertContent("second", "content://media/second")
        contentDao.upsertTextTrack(textTrack("track-second", "second"))

        val failure =
            runCatching {
                contentDao.upsertTextSelection(
                    TextSelectionEntity("first", "Primary", "track-second", "Manual"),
                )
            }

        assertTrue(failure.isFailure)
        assertTrue(contentDao.textSelections("first").isEmpty())
    }

    @Test
    fun currentQueueKeepsOneEntryPerContent() = runBlocking {
        insertContent("first", "content://media/first")
        val now = 10L
        playbackDao.upsertQueueEntries(
            listOf(CurrentQueueEntryEntity("first", 0, now)),
        )
        playbackDao.upsertQueueEntries(
            listOf(CurrentQueueEntryEntity("first", 0, now + 1)),
        )

        assertEquals(1, playbackDao.queueEntries().size)
    }

    @Test
    fun dispositionIsMutuallyExclusive() = runBlocking {
        insertContent("first", "content://media/first")
        contentDao.upsertDisposition(ContentDispositionEntity("first", false, 1L))
        contentDao.upsertDisposition(ContentDispositionEntity("first", true, 2L))

        assertEquals(true, contentDao.disposition("first")?.isCollected)
    }

    @Test
    fun translationConnectionOwnsPreferencesButOnlyReferencesItsCredential() = runBlocking {
        val credentials = database.syncTextDao()
        val connections = database.translationConnectionDao()
        credentials.upsertCredential(CredentialMetadataEntity("key", "Test", "Shared", "***", 1, 1))
        connections.upsertConnection(TranslationConnectionEntity("key", "", "Responses", "https://example.test", null, 1))
        val model = TranslationModelPreferenceEntity("key", "chat", "Low", "Auto", null, true, 2, selectedTargetLanguage = "ja")
        connections.upsertPreference(model)
        connections.upsertPreference(model.copy(model = "other", lastUsedAtMs = 3, selectedTargetLanguage = null))
        assertEquals(1, credentials.credentialReferenceCount("key"))
        assertEquals(3L, connections.latestUsedAtMs())
        assertEquals("ja", connections.selectedTargetLanguage())
        connections.clearSelection()
        assertNull(connections.selectedTargetLanguage())
        val models = connections.preferences("key")
        assertEquals(listOf("other", "chat"), models.map { it.model })
        assertTrue(models.all { it.selectedTargetLanguage == null })

        assertEquals(1, connections.deleteConnection("key"))
        assertTrue(connections.preferences("key").isEmpty())
        assertEquals(0, credentials.credentialReferenceCount("key"))
        assertNotNull(credentials.credential("key"))
    }

    @Test
    fun streamActivitySurvivesWriterRecreationAndOnlyPublishesRealDeltas() = runBlocking {
        insertContent("stream", "content://media/stream")
        val syncTextDao = database.syncTextDao()
        syncTextDao.upsertCredential(
            CredentialMetadataEntity("credential", "Credential", "Shared", "••••", 1L, 1L),
        )
        syncTextDao.upsertScheme(
            SyncTextSchemeEntity(
                schemeId = "scheme",
                name = "Scheme",
                asrProfile = "OpenRouter",
                asrCredentialId = "credential",
                translationProtocol = "OpenAIChatCompletions",
                translationEndpoint = null,
                translationModel = "model",
                translationCredentialId = "credential",
                defaultTargetLanguage = "zh-CN",
                defaultPresentationMode = "Primary",
                isDefault = true,
                createdAtMs = 1L,
                updatedAtMs = 1L,
            ),
        )
        syncTextDao.upsertTask(
            GenerationTaskEntity(
                taskId = "task",
                contentId = "stream",
                schemeId = "scheme",
                kind = "TranslationDerivation",
                activeDedupeKey = "stream-translation",
                state = "Running",
                stage = "Translating",
                queuePosition = 0,
                progress = 0f,
                targetLanguage = "zh-CN",
                waitingForNetwork = false,
                paused = false,
                needsAttention = false,
                schemeBlocked = false,
                currentAttemptId = "attempt",
                createdAtMs = 1L,
                updatedAtMs = 1L,
            ),
        )

        var now = 1_000L
        val firstWriter = GenerationRuntimeStatusWriter(syncTextDao) { now }
        firstWriter.updateTask("task", GenerationRuntimePhase.PreparingTranslation)
        firstWriter.recordTaskStreamActivity("task", "abcd")
        now += 100L
        firstWriter.recordTaskStreamActivity("task", "界")

        assertEquals(4, syncTextDao.runtimeStatus("task:task")?.observedItemCount)
        firstWriter.flushTaskStreamActivity("task")
        assertEquals(8, syncTextDao.runtimeStatus("task:task")?.observedItemCount)

        now += 250L
        val restoredWriter = GenerationRuntimeStatusWriter(syncTextDao) { now }
        restoredWriter.recordTaskStreamActivity("task", "xy")

        val restored = syncTextDao.runtimeStatus("task:task")
        assertEquals(10, restored?.observedItemCount)
        assertEquals(GenerationRuntimePhase.PreparingTranslation.name, restored?.phase)
    }

    @Test
    fun failedScanKeepsGenerationAndSuccessfulScanInvalidatesOlderLocators() = runBlocking {
        val source = SourceEntity("source", "Folder", "content://tree", "Folder", createdAtMs = 1L)
        contentDao.upsertSource(source.copy(generation = 1L, lastIndexedAtMs = 1L))
        insertContent("first", "content://media/first", sourceId = "source", generation = 1L)

        contentDao.upsertSource(
            source.copy(generation = 1L, lastIndexedAtMs = 1L, lastError = "failed"),
        )
        assertEquals(1L, contentDao.source("source")?.generation)
        assertEquals("Available", contentDao.locator("locator-first")?.availability)

        database.withWriteTransaction {
            contentDao.upsertSource(source.copy(generation = 2L, lastIndexedAtMs = 2L))
            contentDao.markOlderSourceLocatorsUnavailable("source", 2L, 2L)
        }
        assertEquals("Unavailable", contentDao.locator("locator-first")?.availability)
    }

    @Test
    fun durableUserRelationsAreGarbageCollectionRoots() = runBlocking {
        insertContent("collected", "content://media/collected", availability = "Unavailable")
        insertContent("ignored", "content://media/ignored", availability = "Unavailable")
        insertContent("recent", "content://media/recent", availability = "Unavailable")
        insertContent("folder", "content://media/folder", availability = "Unavailable")
        insertContent("queued", "content://media/queued", availability = "Unavailable")
        insertContent("draft", "content://media/draft", availability = "Unavailable")
        insertContent("manual-track", "content://media/manual-track", availability = "Unavailable")
        insertContent("manual-selection", "content://media/manual-selection", availability = "Unavailable")
        insertContent("orphan", "content://media/orphan", availability = "Unavailable")
        contentDao.upsertDisposition(ContentDispositionEntity("collected", true, 1L))
        contentDao.upsertDisposition(ContentDispositionEntity("ignored", false, 1L))
        contentDao.upsertRecent(RecentEntryEntity("recent", 1L))
        contentDao.upsertPlaylist(PlaylistEntity("playlist-root", "Root", 0L, 1L, 1L))
        contentDao.upsertPlaylistItem(PlaylistItemEntity("playlist-root", "folder", 0L, 1L))
        playbackDao.upsertQueueEntries(listOf(CurrentQueueEntryEntity("queued", 0, 1L)))
        contentDao.upsertDraft(CurrentDraftEntity(contentId = "draft", updatedAtMs = 1L))
        contentDao.upsertTextTrack(textTrack("track-manual", "manual-track"))
        contentDao.upsertTextTrack(
            textTrack("track-selected", "manual-selection").copy(matchBasis = "ExactStem"),
        )
        contentDao.upsertTextSelection(
            TextSelectionEntity("manual-selection", "Primary", "track-selected", "Manual"),
        )

        val candidates = contentDao.garbageCollectableContentIds().toSet()

        assertEquals(setOf("orphan"), candidates)
    }

    @Test
    fun pagingReadsActiveLocatorMetadataWithoutContentCopy() = runBlocking {
        contentDao.upsertPlaylist(PlaylistEntity("library", "Library", 0L, 1L, 1L))
        repeat(55) { index ->
            val id = "content-$index"
            insertContent(id, "content://media/$index", dateAdded = index.toLong())
            contentDao.upsertDisposition(ContentDispositionEntity(id, true, index.toLong()))
            contentDao.upsertPlaylistItem(PlaylistItemEntity("library", id, index.toLong(), index.toLong()))
        }

        val result =
            contentDao.pagedCollected().load(
                PagingSource.LoadParams.Refresh(key = null, loadSize = 50, placeholdersEnabled = false),
            )
        val page = result as PagingSource.LoadResult.Page

        assertEquals(50, page.data.size)
        assertEquals("content-54", page.data.first().contentId)
        assertEquals("Title 54", page.data.first().title)
    }

    @Test
    fun recentHistoryIsTrimmedToFiftyEntries() = runBlocking {
        repeat(55) { index ->
            val id = "recent-$index"
            insertContent(id, "content://media/recent/$index")
            contentDao.upsertRecent(RecentEntryEntity(id, index.toLong()))
        }

        contentDao.trimRecent(50)
        val result =
            contentDao.pagedRecent().load(
                PagingSource.LoadParams.Refresh(key = null, loadSize = 60, placeholdersEnabled = false),
            ) as PagingSource.LoadResult.Page

        assertEquals(50, result.data.size)
        assertEquals("recent-54", result.data.first().contentId)
        assertEquals("recent-5", result.data.last().contentId)
    }

    @Test
    fun sourceSummaryCountsOnlyActiveLocators() = runBlocking {
        contentDao.upsertSource(
            SourceEntity("source", "Folder", "content://tree", "Folder", createdAtMs = 1L),
        )
        insertContent("first", "content://media/first", sourceId = "source")
        insertContent("second", "content://media/second", sourceId = "source")
        contentDao.upsertLocator(
            requireNotNull(contentDao.locator("locator-first")).copy(
                locatorId = "locator-first-old",
                uriValue = "content://media/first-old",
                identityKey = "identity-first-old",
            ),
        )

        val summary = contentDao.observeSourceSummaries().first().single()

        assertEquals(2, summary.itemCount)
    }

    @Test
    fun staleProgressCannotUpdateRevisedOrClearedQueue() = runBlocking {
        insertContent("first", "content://media/first")
        playbackDao.upsertQueueEntries(listOf(CurrentQueueEntryEntity("first", 0, 1L)))
        playbackDao.upsertSession(
            CurrentPlaybackSessionEntity(
                currentContentId = "first",
                queueRevision = 3L,
                updatedAtMs = 1L,
            ),
        )

        assertEquals(
            0,
            playbackDao.updateProgress("first", 100L, 1_000L, 1f, expectedRevision = 2L, updatedAtMs = 2L),
        )
        assertEquals(
            1,
            playbackDao.updateProgress("first", 100L, 1_000L, 1f, expectedRevision = 3L, updatedAtMs = 2L),
        )
        playbackDao.clearQueueEntries()
        playbackDao.upsertSession(
            requireNotNull(playbackDao.session()).copy(
                currentContentId = null,
                queueRevision = 4L,
                updatedAtMs = 3L,
            ),
        )
        assertEquals(
            0,
            playbackDao.updateProgress("first", 200L, 1_000L, 1f, expectedRevision = 3L, updatedAtMs = 4L),
        )
        assertTrue(playbackDao.queueEntries().isEmpty())
        assertFalse(playbackDao.session()?.currentContentId == "first")
    }

    @Test
    fun incompatiblePreReleaseSchemaIsDestructivelyReset() = runBlocking {
        val path = temporaryFolder.root.resolve("incompatible.db").absolutePath
        val driver = BundledSQLiteDriver()
        driver.open(path).use { connection ->
            connection.prepare("CREATE TABLE legacy_domain (id INTEGER PRIMARY KEY)").use { it.step() }
            connection.prepare("INSERT INTO legacy_domain (id) VALUES (1)").use { it.step() }
            connection.prepare("PRAGMA user_version = 99").use { it.step() }
        }

        val reset =
            Room.databaseBuilder<VortexDatabase>(path) { VortexDatabase_Impl() }
                .setDriver(driver)
                .setQueryCoroutineContext(Dispatchers.IO)
                .fallbackToDestructiveMigration(dropAllTables = true)
                .build()
        reset.contentDao().content("missing")
        reset.close()

        driver.open(path).use { connection ->
            connection.prepare(
                "SELECT name FROM sqlite_master WHERE type = 'table' " +
                    "AND name IN ('content', 'legacy_domain', 'playlist', 'playlist_entry', 'home_shortcut') ORDER BY name",
            ).use { statement ->
                val tables = buildList {
                    while (statement.step()) add(statement.getText(0))
                }
                assertEquals(listOf("content", "playlist", "playlist_entry"), tables)
            }
            connection.prepare("PRAGMA table_info(current_playback_session)").use { statement ->
                val columns = buildList {
                    while (statement.step()) add(statement.getText(1))
                }
                assertFalse("last_surface" in columns)
            }
        }
    }

    @Test
    fun versionFourMigrationPreservesCompletedGeneratedResults() = runBlocking {
        val helper =
            MigrationTestHelper(
                databasePath = temporaryFolder.root.resolve("migration-v4-v5.db").toPath(),
                schemaDirectoryPath = File("schemas").toPath(),
                driver = BundledSQLiteDriver(),
                databaseClass = VortexDatabase::class,
                databaseFactory = { VortexDatabase_Impl() },
                autoMigrationSpecs = emptyList(),
            )
        helper.createDatabase(4).use { connection ->
            connection.prepare(
                "INSERT INTO content (content_id, created_at_ms, subtitle_offset_ms) VALUES ('content', 1, 0)",
            ).use { it.step() }
            connection.prepare(
                "INSERT INTO generated_text_slot " +
                    "(slot_id, content_id, target_key, target_language, presentation_mode, current_result_id, created_at_ms, updated_at_ms) " +
                    "VALUES ('slot', 'content', '__source__', NULL, 'TargetOnly', 'result', 1, 1)",
            ).use { it.step() }
            connection.prepare(
                "INSERT INTO generated_text_result " +
                    "(result_id, slot_id, content_id, task_id, attempt_id, source_language, target_language, " +
                    "presentation_mode, source_asset_file_name, target_asset_file_name, source_sha256, target_sha256, " +
                    "cue_count, scheme_id, model, policy_id, policy_version, policy_revision, system_prompt_sha256, " +
                    "style_prompt_sha256, input_tokens, output_tokens, total_tokens, cost_usd, created_at_ms) " +
                    "VALUES ('result', 'slot', 'content', NULL, NULL, 'en', NULL, 'TargetOnly', 'result.vtt', NULL, " +
                    "'hash', NULL, 1, 'scheme', NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, 1)",
            ).use { it.step() }
        }

        helper.runMigrationsAndValidate(5).use { connection ->
            connection.prepare(
                "SELECT completeness, cue_count FROM generated_text_result WHERE result_id = 'result'",
            ).use { statement ->
                assertTrue(statement.step())
                assertEquals("Final", statement.getText(0))
                assertEquals(1L, statement.getLong(1))
            }
        }
    }

    @Test
    fun versionSevenMigrationPreservesDataInVersionNine() = runBlocking {
        val helper =
            MigrationTestHelper(
                databasePath = temporaryFolder.root.resolve("migration-v7-v8.db").toPath(),
                schemaDirectoryPath = File("schemas").toPath(),
                driver = BundledSQLiteDriver(),
                databaseClass = VortexDatabase::class,
                databaseFactory = { VortexDatabase_Impl() },
                autoMigrationSpecs = emptyList(),
            )
        helper.createDatabase(7).use { connection ->
            connection.prepare(
                "INSERT INTO content (content_id, created_at_ms, subtitle_offset_ms) VALUES ('preserved-content', 1, 0)",
            ).use { it.step() }
        }

        helper.runMigrationsAndValidate(9, listOf(MIGRATION_8_9)).use { connection ->
            connection.prepare("SELECT content_id FROM content WHERE content_id = 'preserved-content'").use { statement ->
                assertTrue(statement.step())
                assertEquals("preserved-content", statement.getText(0))
            }
            connection.prepare("SELECT COUNT(*) FROM sync_text_diagnostic_event").use { statement ->
                assertTrue(statement.step())
                assertEquals(0L, statement.getLong(0))
            }
        }
    }

    @Test
    fun versionEightMigrationPreservesFoldersAsPlaylistsWithoutInventingRecency() = runBlocking {
        val helper =
            MigrationTestHelper(
                databasePath = temporaryFolder.root.resolve("migration-v8-v9.db").toPath(),
                schemaDirectoryPath = File("schemas").toPath(),
                driver = BundledSQLiteDriver(),
                databaseClass = VortexDatabase::class,
                databaseFactory = { VortexDatabase_Impl() },
                autoMigrationSpecs = emptyList(),
            )
        helper.createDatabase(8).use { connection ->
            connection.prepare(
                "INSERT INTO content (content_id, created_at_ms, subtitle_offset_ms) VALUES ('preserved-content', 1, 0)",
            ).use { it.step() }
            connection.prepare(
                "INSERT INTO content_folder (folder_id, name, created_at_ms, updated_at_ms) VALUES ('folder:test', '睡前', 2, 3)",
            ).use { it.step() }
            connection.prepare(
                "INSERT INTO content_folder_membership (content_id, folder_id, moved_at_ms) VALUES ('preserved-content', 'folder:test', 4)",
            ).use { it.step() }
        }

        helper.runMigrationsAndValidate(9, listOf(MIGRATION_8_9)).use { connection ->
            connection.prepare(
                "SELECT name, sort_position, last_played_at_ms FROM playlist WHERE playlist_id = 'folder:test'",
            ).use { statement ->
                assertTrue(statement.step())
                assertEquals("睡前", statement.getText(0))
                assertEquals(0L, statement.getLong(1))
                assertTrue(statement.isNull(2))
            }
            connection.prepare(
                "SELECT content_id, sort_position, added_at_ms FROM playlist_item WHERE playlist_id = 'folder:test'",
            ).use { statement ->
                assertTrue(statement.step())
                assertEquals("preserved-content", statement.getText(0))
                assertEquals(0L, statement.getLong(1))
                assertEquals(4L, statement.getLong(2))
            }
            connection.prepare("SELECT content_id FROM content WHERE content_id = 'preserved-content'").use { statement ->
                assertTrue(statement.step())
            }
        }
    }

    @Test
    fun versionNineMigrationCreatesDefaultMembershipAndPreservesDurableData() = runBlocking {
        val helper = migrationHelper("migration-v9-v10.db")
        helper.createDatabase(9).use { connection ->
            connection.prepare(
                "INSERT INTO playlist (playlist_id, name, sort_position, created_at_ms, updated_at_ms, last_played_at_ms) " +
                    "VALUES ('existing-default', '默认收藏', 0, 1, 1, NULL), " +
                    "('alpha', 'Alpha', 1, 2, 2, 99), ('beta', 'Beta', 2, 3, 3, NULL)",
            ).use { it.step() }
            val media =
                listOf(
                    Triple("orphan-audio", "Audio", true),
                    Triple("shared-audio", "Audio", true),
                    Triple("orphan-audio-older", "Audio", true),
                    Triple("ignored-video", "Video", false),
                    Triple("undecided-video", "Video", null),
                    Triple("collected-video", "Video", true),
                    Triple("calibrated-video", "Video", null),
                    Triple("queued-video", "Video", null),
                )
            media.forEachIndexed { index, (contentId, kind, disposition) ->
                connection.insertIndexedMedia(contentId, kind, "MediaStore", index + 10)
                disposition?.let { collected ->
                    connection.prepare(
                        "INSERT INTO content_disposition (content_id, is_collected, decided_at_ms) " +
                            "VALUES ('$contentId', ${if (collected) 1 else 0}, ${100 - index})",
                    ).use { it.step() }
                }
            }
            connection.execSQL("UPDATE content SET subtitle_offset_ms = -250 WHERE content_id = 'calibrated-video'")
            connection.execSQL("INSERT INTO current_queue_entry VALUES ('queued-video', 0, 1)")
            connection.prepare(
                "INSERT INTO playlist_item (playlist_id, content_id, sort_position, added_at_ms) VALUES " +
                    "('alpha', 'shared-audio', 0, 20), ('beta', 'shared-audio', 0, 21), " +
                    "('alpha', 'collected-video', 1, 22)",
            ).use { it.step() }
            connection.prepare(
                "INSERT INTO timed_text_track (track_id, content_id, origin, locator_identity, revision_id, " +
                    "embedded_track_id, display_name, mime_type, format, language, label, match_basis, readiness, " +
                    "failure_message, is_rejected, generated_slot_id) VALUES " +
                    "('track-shared', 'shared-audio', 'Sidecar', 'sidecar:shared', NULL, NULL, 'shared.srt', " +
                    "'application/x-subrip', 'srt', NULL, NULL, 'ExactStem', 'Ready', NULL, 0, NULL)",
            ).use { it.step() }
        }

        helper.runMigrationsAndValidate(10, listOf(MIGRATION_9_10)).use { connection ->
            connection.prepare("SELECT playlist_id FROM playlist WHERE system_role = 'DefaultFavorite'").use { statement ->
                assertTrue(statement.step())
                assertEquals("existing-default", statement.getText(0))
            }
            connection.prepare(
                "SELECT content_id FROM playlist_item WHERE playlist_id = 'existing-default' ORDER BY sort_position",
            ).use { statement ->
                assertTrue(statement.step())
                assertEquals("orphan-audio", statement.getText(0))
                assertTrue(statement.step())
                assertEquals("orphan-audio-older", statement.getText(0))
                assertFalse(statement.step())
            }
            connection.prepare(
                "SELECT playlist_id FROM playlist_item WHERE content_id = 'shared-audio' ORDER BY playlist_id",
            ).use { statement ->
                assertTrue(statement.step())
                assertEquals("alpha", statement.getText(0))
                assertTrue(statement.step())
                assertEquals("beta", statement.getText(0))
                assertFalse(statement.step())
            }
            connection.prepare("SELECT last_played_at_ms FROM playlist WHERE playlist_id = 'alpha'").use { statement ->
                assertTrue(statement.step())
                assertEquals(99L, statement.getLong(0))
            }
            connection.prepare("SELECT track_id FROM timed_text_track WHERE content_id = 'shared-audio'").use { statement ->
                assertTrue(statement.step())
                assertEquals("track-shared", statement.getText(0))
            }
            connection.prepare(
                "SELECT content_id FROM content WHERE content_id IN " +
                    "('ignored-video', 'undecided-video', 'collected-video') ORDER BY content_id",
            ).use { statement ->
                assertTrue(statement.step())
                assertEquals("collected-video", statement.getText(0))
                assertTrue(statement.step())
                assertEquals("ignored-video", statement.getText(0))
                assertFalse(statement.step())
            }
            connection.prepare("SELECT is_collected FROM content_disposition WHERE content_id = 'ignored-video'").use { statement ->
                assertTrue(statement.step())
                assertEquals(0L, statement.getLong(0))
            }
            connection.assertMediaIndexes(
                "orphan-audio", "shared-audio", "orphan-audio-older", "ignored-video", "collected-video",
                "calibrated-video", "queued-video",
            )
            connection.assertForeignKeyViolations(0)
        }
    }

    @Test
    fun versionTenMigrationCreatesWorkModelAndPreservesPlaylistEntriesAndQueue() = runBlocking {
        val helper =
            MigrationTestHelper(
                databasePath = temporaryFolder.root.resolve("migration-v10-v11.db").toPath(),
                schemaDirectoryPath = File("schemas").toPath(),
                driver = BundledSQLiteDriver(),
                databaseClass = VortexDatabase::class,
                databaseFactory = { VortexDatabase_Impl() },
                autoMigrationSpecs = emptyList(),
            )
        helper.createDatabase(10).use { connection ->
            connection.prepare(
                "INSERT INTO content (content_id, created_at_ms, subtitle_offset_ms) VALUES ('part', 1, 0)",
            ).use { it.step() }
            connection.prepare(
                "INSERT INTO playlist (playlist_id, name, sort_position, created_at_ms, updated_at_ms, last_played_at_ms, system_role) " +
                    "VALUES ('playlist', '测试', 0, 1, 1, NULL, NULL)",
            ).use { it.step() }
            connection.prepare(
                "INSERT INTO playlist_item (playlist_id, content_id, sort_position, added_at_ms) " +
                    "VALUES ('playlist', 'part', 3, 4)",
            ).use { it.step() }
            connection.prepare(
                "INSERT INTO current_queue_entry (content_id, position, added_at_ms) VALUES ('part', 0, 5)",
            ).use { it.step() }
        }

        helper.runMigrationsAndValidate(11, listOf(MIGRATION_10_11)).use { connection ->
            connection.prepare(
                "SELECT entry_id, playlist_id, content_id, work_id, sort_position FROM playlist_entry",
            ).use { statement ->
                assertTrue(statement.step())
                assertEquals("content:playlist:part", statement.getText(0))
                assertEquals("playlist", statement.getText(1))
                assertEquals("part", statement.getText(2))
                assertTrue(statement.isNull(3))
                assertEquals(3L, statement.getLong(4))
            }
            connection.prepare("PRAGMA table_info(current_queue_entry)").use { statement ->
                val columns = buildList {
                    while (statement.step()) add(statement.getText(1))
                }
                assertTrue("origin_work_id" in columns)
                assertTrue("origin_playlist_entry_id" in columns)
            }
            connection.prepare("SELECT COUNT(*) FROM work").use { statement ->
                assertTrue(statement.step())
                assertEquals(0L, statement.getLong(0))
            }
        }
    }

    @Test
    fun versionElevenAddsOffReasoningDefaultsToConfigAndAttemptSnapshots() = runBlocking {
        val path = temporaryFolder.root.resolve("migration-v11-v12.db").toPath()
        val helper =
            MigrationTestHelper(
                databasePath = path,
                schemaDirectoryPath = File("schemas").toPath(),
                driver = BundledSQLiteDriver(),
                databaseClass = VortexDatabase::class,
                databaseFactory = { VortexDatabase_Impl() },
                autoMigrationSpecs = emptyList(),
            )
        helper.createDatabase(11).close()

        helper.runMigrationsAndValidate(12, listOf(MIGRATION_11_12)).use { connection ->
            listOf("sync_text_scheme", "generation_attempt").forEach { table ->
                connection.prepare("PRAGMA table_info(`$table`)").use { statement ->
                    var found = false
                    while (statement.step()) {
                        if (statement.getText(1) == "translation_reasoning_level") {
                            found = true
                            assertEquals("'Off'", statement.getText(4))
                        }
                    }
                    assertTrue(found)
                }
            }
        }
    }

    @Test
    fun versionTwelveAddsDurableGenerationRuntimeFacts() = runBlocking {
        val path = temporaryFolder.root.resolve("migration-v12-v13.db").toPath()
        val helper =
            MigrationTestHelper(
                databasePath = path,
                schemaDirectoryPath = File("schemas").toPath(),
                driver = BundledSQLiteDriver(),
                databaseClass = VortexDatabase::class,
                databaseFactory = { VortexDatabase_Impl() },
                autoMigrationSpecs = emptyList(),
            )
        helper.createDatabase(12).close()

        helper.runMigrationsAndValidate(13, listOf(MIGRATION_12_13)).use { connection ->
            connection.prepare("PRAGMA table_info(generation_runtime_status)").use { statement ->
                val columns = buildSet {
                    while (statement.step()) add(statement.getText(1))
                }
                assertTrue("runtime_id" in columns)
                assertTrue("task_id" in columns)
                assertTrue("phase" in columns)
                assertTrue("observed_item_count" in columns)
                assertTrue("expected_item_count" in columns)
                assertTrue("phase_started_at_ms" in columns)
            }
        }
    }

    @Test
    fun versionThirteenAddsFrozenGenerationInputs() = runBlocking {
        val path = temporaryFolder.root.resolve("migration-v13-v14.db").toPath()
        val helper =
            MigrationTestHelper(
                databasePath = path,
                schemaDirectoryPath = File("schemas").toPath(),
                driver = BundledSQLiteDriver(),
                databaseClass = VortexDatabase::class,
                databaseFactory = { VortexDatabase_Impl() },
                autoMigrationSpecs = emptyList(),
            )
        helper.createDatabase(13).close()

        helper.runMigrationsAndValidate(14, listOf(MIGRATION_13_14)).use { connection ->
            connection.prepare("PRAGMA table_info(generation_task_snapshot)").use { statement ->
                val columns = buildSet {
                    while (statement.step()) add(statement.getText(1))
                }
                assertTrue("media_locator_id" in columns)
                assertTrue("input_source_revision_id" in columns)
                assertTrue("input_source_revision_hash" in columns)
                assertTrue("activation_track_id" in columns)
            }
        }
    }

    @Test
    fun versionFourteenAddsFrozenSourcePreparationCheckpoint() = runBlocking {
        val path = temporaryFolder.root.resolve("migration-v14-v15.db").toPath()
        val helper =
            MigrationTestHelper(
                databasePath = path,
                schemaDirectoryPath = File("schemas").toPath(),
                driver = BundledSQLiteDriver(),
                databaseClass = VortexDatabase::class,
                databaseFactory = { VortexDatabase_Impl() },
                autoMigrationSpecs = emptyList(),
            )
        helper.createDatabase(14).close()

        helper.runMigrationsAndValidate(15, listOf(MIGRATION_14_15)).use { connection ->
            connection.prepare("PRAGMA table_info(generation_attempt)").use { statement ->
                val columns = buildSet {
                    while (statement.step()) add(statement.getText(1))
                }
                assertTrue("source_preparation_policy_version" in columns)
                assertTrue("source_preparation_prompt_sha256" in columns)
            }
            connection.prepare("PRAGMA table_info(source_preparation_checkpoint)").use { statement ->
                val columns = buildSet {
                    while (statement.step()) add(statement.getText(1))
                }
                assertTrue("attempt_id" in columns)
                assertTrue("input_source_sha256" in columns)
                assertTrue("output_artifact_id" in columns)
                assertTrue("policy_version" in columns)
                assertTrue("prompt_sha256" in columns)
            }
        }
    }

    @Test
    fun versionFifteenAddsFrozenOpenRouterRouting() = runBlocking {
        val path = temporaryFolder.root.resolve("migration-v15-v16.db").toPath()
        val helper =
            MigrationTestHelper(
                databasePath = path,
                schemaDirectoryPath = File("schemas").toPath(),
                driver = BundledSQLiteDriver(),
                databaseClass = VortexDatabase::class,
                databaseFactory = { VortexDatabase_Impl() },
                autoMigrationSpecs = emptyList(),
            )
        helper.createDatabase(15).close()

        helper.runMigrationsAndValidate(16, listOf(MIGRATION_15_16)).use { connection ->
            listOf("sync_text_scheme", "generation_attempt").forEach { table ->
                connection.prepare("PRAGMA table_info($table)").use { statement ->
                    val columns = buildSet {
                        while (statement.step()) add(statement.getText(1))
                    }
                    assertTrue("translation_openrouter_routing_mode" in columns)
                    assertTrue("translation_openrouter_provider" in columns)
                    assertTrue("translation_openrouter_allow_fallbacks" in columns)
                }
            }
        }
    }

    @Test
    fun versionSixteenDefaultsAsrToAutomaticWithoutChangingTranslationOrRequestHistory() = runBlocking {
        val helper =
            MigrationTestHelper(
                databasePath = temporaryFolder.root.resolve("migration-v16-v17.db").toPath(),
                schemaDirectoryPath = File("schemas").toPath(),
                driver = BundledSQLiteDriver(),
                databaseClass = VortexDatabase::class,
                databaseFactory = { VortexDatabase_Impl() },
                autoMigrationSpecs = emptyList(),
            )
        helper.createDatabase(16).use { connection ->
            insertPausedTask(connection)
            insertAttempt(connection, "attempt", 0)
            connection.execSQL(
                """
                INSERT INTO sync_text_request_attempt (
                    request_attempt_id, attempt_id, sequence, stage, provider, started_at_ms
                ) VALUES ('request', 'attempt', 0, 'RecognizingSpeech', 'OpenRouterWhisperV1', 1)
                """.trimIndent(),
            )
        }
        helper.runMigrationsAndValidate(17, listOf(MIGRATION_16_17)).use { connection ->
            listOf("sync_text_scheme", "generation_attempt").forEach { table ->
                connection.prepare(
                    """
                    SELECT asr_openrouter_routing_mode, asr_openrouter_provider, asr_openrouter_allow_fallbacks,
                        translation_openrouter_routing_mode, translation_openrouter_provider,
                        translation_openrouter_allow_fallbacks FROM $table
                    """.trimIndent(),
                ).use { statement ->
                    assertTrue(statement.step())
                    assertEquals("Auto", statement.getText(0))
                    assertTrue(statement.isNull(1))
                    assertEquals(1L, statement.getLong(2))
                    assertEquals("Provider", statement.getText(3))
                    assertEquals("translator", statement.getText(4))
                    assertEquals(0L, statement.getLong(5))
                }
            }
            connection.prepare("SELECT provider, provider_name FROM sync_text_request_attempt").use { statement ->
                assertTrue(statement.step())
                assertEquals("OpenRouterWhisperV1", statement.getText(0))
                assertTrue(statement.isNull(1))
            }
        }
    }

    @Test
    fun versionSeventeenCountsRetainedTranslationRequestsPerAttemptIncludingUnknownOutcomes() = runBlocking {
        val helper =
            MigrationTestHelper(
                databasePath = temporaryFolder.root.resolve("migration-v17-v18.db").toPath(),
                schemaDirectoryPath = File("schemas").toPath(),
                driver = BundledSQLiteDriver(),
                databaseClass = VortexDatabase::class,
                databaseFactory = { VortexDatabase_Impl() },
                autoMigrationSpecs = emptyList(),
            )
        helper.createDatabase(17).use { connection ->
            insertPausedTask(connection)
            insertAttempt(connection, "attempt", 0)
            insertAttempt(connection, "other", 1)
            insertAttempt(connection, "asr-only", 2)
            connection.execSQL(
                """
                INSERT INTO sync_text_request_attempt (
                    request_attempt_id, attempt_id, sequence, stage, provider, started_at_ms, finished_at_ms, http_status
                ) VALUES
                    ('prepare', 'attempt', 1, 'PreparingSource', 'Responses', 1, 2, 200),
                    ('complete', 'attempt', 2, 'Translating', 'Responses', 3, 4, 200),
                    ('unknown', 'attempt', 3, 'Translating', 'Responses', 5, NULL, NULL),
                    ('failed', 'other', 1, 'Translating', 'ChatCompletions', 6, 7, 503),
                    ('asr', 'asr-only', 1, 'RecognizingSpeech', 'OpenRouterWhisperV1', 8, 9, 200)
                """.trimIndent(),
            )
        }
        helper.runMigrationsAndValidate(18, listOf(MIGRATION_17_18)).use { connection ->
            insertAttempt(connection, "new", 3)
            connection.prepare(
                "SELECT attempt_id, translation_request_count FROM generation_attempt ORDER BY ordinal",
            ).use { statement ->
                val expected = listOf("attempt" to 2L, "other" to 1L, "asr-only" to 0L, "new" to 0L)
                for ((id, count) in expected) {
                    assertTrue(statement.step())
                    assertEquals(id, statement.getText(0))
                    assertEquals(count, statement.getLong(1))
                }
                assertFalse(statement.step())
            }
            connection.prepare("SELECT COUNT(*), COUNT(finished_at_ms) FROM sync_text_request_attempt").use { statement ->
                assertTrue(statement.step())
                assertEquals(5L, statement.getLong(0))
                assertEquals(4L, statement.getLong(1))
            }
        }
    }

    @Test
    fun directUpgradeFromNineRunsBothVideoCleanupsAndKeepsMixedLocators() = runBlocking {
        val helper = migrationHelper("migration-v9-v19.db")
        helper.createDatabase(9).use { connection ->
            connection.insertIndexedMedia("stale", "Video", "MediaStore")
            connection.insertIndexedMedia("mixed", "Video", "MediaStore")
            connection.insertLocator("picked", "mixed", "Video", "OpenDocument", 11)
        }

        val migrations = listOf(
            MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14,
            MIGRATION_14_15, MIGRATION_15_16, MIGRATION_16_17, MIGRATION_17_18, MIGRATION_18_19,
        )
        helper.runMigrationsAndValidate(19, migrations).use { connection ->
            connection.prepare("SELECT locator_id FROM media_locator ORDER BY locator_id").use { statement ->
                val ids = buildList { while (statement.step()) add(statement.getText(0)) }
                assertEquals(listOf("locator-mixed", "locator-picked"), ids)
            }
            connection.assertForeignKeyViolations(0)
        }
    }

    @Test
    fun versionEighteenRemovesOnlyStaleScannedVideoIndexes() = runBlocking {
        val helper = migrationHelper("migration-v18-v19.db")
        helper.createDatabase(18).use { connection ->
            connection.insertIndexedMedia("old-system", "Video", "MediaStore")
            connection.insertIndexedMedia("old-folder", "Video", "DocumentTree")
            connection.insertIndexedMedia("system", "Video", "MediaStore")
            connection.insertIndexedMedia("folder", "Video", "DocumentTree")
            connection.insertIndexedMedia("picked", "Video", "OpenDocument")
            connection.insertIndexedMedia("audio", "Audio", "MediaStore")
            // Recreate the pre-fix v9 migration, which deleted parents before cascades were enabled.
            connection.execSQL("PRAGMA foreign_keys = OFF")
            connection.execSQL("DELETE FROM content WHERE content_id IN ('old-system', 'old-folder')")
            connection.assertForeignKeyViolations(4)
        }

        helper.runMigrationsAndValidate(19, listOf(MIGRATION_18_19)).use { connection ->
            connection.assertMediaIndexes("system", "folder", "picked", "audio")
            connection.assertForeignKeyViolations(0)
        }
    }

    @Test
    fun versionEighteenPreservesOrphanedIndexesOutsideTheLegacyCleanup() = runBlocking {
        val helper = migrationHelper("migration-v18-v19-protected.db")
        helper.createDatabase(18).use { connection ->
            insertPausedTask(connection)
            connection.insertIndexedMedia("picked", "Video", "OpenDocument")
            connection.insertIndexedMedia("audio", "Audio", "MediaStore")
            connection.insertIndexedMedia("alias", "Video", "MediaStore")
            connection.insertIndexedMedia("frozen", "Video", "DocumentTree")
            connection.insertIndexedMedia("stale", "Video", "MediaStore")
            connection.execSQL("INSERT INTO content_redirect VALUES ('alias', 'content', 1)")
            connection.execSQL(
                """
                INSERT INTO generation_task_snapshot (
                    task_id, input_kind, presentation_mode, allow_metered_network, submitted_at_ms, media_locator_id
                ) VALUES ('task', 'Audio', 'TargetOnly', 0, 1, 'locator-frozen')
                """.trimIndent(),
            )
            connection.execSQL("PRAGMA foreign_keys = OFF")
            connection.execSQL("DELETE FROM content WHERE content_id <> 'content'")
        }

        helper.runMigrationsAndValidate(19, listOf(MIGRATION_18_19)).use { connection ->
            connection.assertMediaIndexes("picked", "audio", "alias", "frozen")
        }
    }

    @Test
    fun versionNineteenBindsEachCredentialToOneConnectionAndPreservesTheActiveModel() = runBlocking {
        val helper = migrationHelper("migration-v19-v20.db")
        helper.createDatabase(19).use { connection ->
            insertPausedTask(connection)
            insertAttempt(connection, "attempt", 0)
            connection.execSQL(
                """
                UPDATE sync_text_scheme SET translation_credential_id = 'key', translation_model = 'chat',
                    translation_endpoint = 'https://openrouter.ai/api/v1', translation_user_agent = 'Player',
                    translation_reasoning_level = 'Low', default_target_language = 'zh-TW'
                """.trimIndent(),
            )
            connection.execSQL(
                "UPDATE generation_attempt SET translation_credential_id = 'key', translation_model = 'frozen'",
            )
            connection.execSQL("INSERT INTO sync_text_credential VALUES ('other', 'Other', 'Translation', '***', 2, 2)")
            connection.execSQL(
                """
                INSERT INTO sync_text_scheme (
                    scheme_id, name, asr_profile, asr_credential_id, asr_endpoint, translation_protocol,
                    translation_credential_id, translation_endpoint, translation_model, default_target_language,
                    default_presentation_mode, is_default, created_at_ms, updated_at_ms
                ) VALUES
                    ('old', 'A', 'OpenRouterWhisperV1', 'key', 'https://openrouter.ai/api/v1', 'Responses',
                        'key', 'https://old.example/v1', 'old-model', 'zh-CN', 'TargetOnly', 0, 2, 100),
                    ('same', 'B', 'OpenRouterWhisperV1', 'key', 'https://openrouter.ai/api/v1', 'ChatCompletions',
                        'key', 'https://openrouter.ai/api/v1', 'chat', 'zh-CN', 'TargetOnly', 0, 2, 50),
                    ('second', 'C', 'OpenRouterWhisperV1', 'key', 'https://openrouter.ai/api/v1', 'Responses',
                        'other', 'https://other.example/v1', 'chat', 'zh-CN', 'TargetOnly', 0, 2, 3)
                """.trimIndent(),
            )
        }

        helper.runMigrationsAndValidate(20, listOf(MIGRATION_19_20)).use { connection ->
            connection.prepare(
                """
                SELECT credential_id, protocol, endpoint, user_agent, model, reasoning_level,
                    routing_mode, provider, allow_fallbacks, selected_target_language
                FROM translation_connection JOIN translation_model_preference USING (credential_id)
                ORDER BY credential_id, model
                """.trimIndent(),
            ).use { rows ->
                assertTrue(rows.step())
                assertEquals("key", rows.getText(0))
                assertEquals("ChatCompletions", rows.getText(1))
                assertEquals("https://openrouter.ai/api/v1", rows.getText(2))
                assertEquals("Player", rows.getText(3))
                assertEquals("chat", rows.getText(4))
                assertEquals("Low", rows.getText(5))
                assertEquals("Provider", rows.getText(6))
                assertEquals("translator", rows.getText(7))
                assertEquals(0L, rows.getLong(8))
                assertEquals("zh-TW", rows.getText(9))
                assertTrue(rows.step())
                assertEquals("other", rows.getText(0))
                assertEquals("Responses", rows.getText(1))
                assertEquals("chat", rows.getText(4))
                assertTrue(rows.isNull(9))
                assertFalse(rows.step())
            }
            connection.prepare(
                "SELECT asr_credential_id, translation_credential_id, translation_model FROM generation_attempt",
            ).use { row ->
                assertTrue(row.step())
                assertEquals("key", row.getText(0))
                assertEquals("key", row.getText(1))
                assertEquals("frozen", row.getText(2))
            }
            connection.assertForeignKeyViolations(0)
        }
    }

    @Test
    fun versionNineteenDoesNotTurnAsrCredentialsIntoTranslationConnections() = runBlocking {
        val helper = migrationHelper("migration-v19-asr.db")
        helper.createDatabase(19).use { connection -> insertPausedTask(connection) }
        helper.runMigrationsAndValidate(20, listOf(MIGRATION_19_20)).use { connection ->
            connection.prepare("SELECT * FROM translation_connection").use { assertFalse(it.step()) }
            connection.prepare("SELECT * FROM translation_model_preference").use { assertFalse(it.step()) }
            connection.assertForeignKeyViolations(0)
        }
    }

    @Test
    fun versionSixIsDestructivelyRebuiltAsVersionNine() = runBlocking {
        val path = temporaryFolder.root.resolve("migration-v6-v9.db").toPath()
        val helper =
            MigrationTestHelper(
                databasePath = path,
                schemaDirectoryPath = File("schemas").toPath(),
                driver = BundledSQLiteDriver(),
                databaseClass = VortexDatabase::class,
                databaseFactory = { VortexDatabase_Impl() },
                autoMigrationSpecs = emptyList(),
            )
        helper.createDatabase(6).use { connection ->
            connection.prepare(
                "INSERT INTO content (content_id, created_at_ms, subtitle_offset_ms) VALUES ('old-content', 1, 0)",
            ).use { it.step() }
        }

        val rebuilt =
            Room.databaseBuilder<VortexDatabase>(path.toString()) { VortexDatabase_Impl() }
                .setDriver(BundledSQLiteDriver())
                .setQueryCoroutineContext(Dispatchers.IO)
                .fallbackToDestructiveMigration(dropAllTables = true)
                .build()
        assertNull(rebuilt.contentDao().content("old-content"))
        assertTrue(rebuilt.textStorageDao().artifacts().isEmpty())
        rebuilt.close()
    }

    private fun migrationHelper(fileName: String) =
        MigrationTestHelper(
            databasePath = temporaryFolder.root.resolve(fileName).toPath(),
            schemaDirectoryPath = File("schemas").toPath(),
            driver = BundledSQLiteDriver(),
            databaseClass = VortexDatabase::class,
            databaseFactory = { VortexDatabase_Impl() },
            autoMigrationSpecs = emptyList(),
        )

    private fun SQLiteConnection.insertIndexedMedia(id: String, kind: String, origin: String, added: Int = 10) {
        execSQL("INSERT INTO content (content_id, created_at_ms, subtitle_offset_ms) VALUES ('$id', $added, 0)")
        insertLocator(id, id, kind, origin, added)
        execSQL("INSERT INTO active_media_locator (content_id, locator_id) VALUES ('$id', 'locator-$id')")
    }

    private fun SQLiteConnection.insertLocator(id: String, contentId: String, kind: String, origin: String, added: Int) {
        execSQL("INSERT INTO content_identity (identity_key, content_id) VALUES ('identity-$id', '$contentId')")
        execSQL(
            """
            INSERT INTO media_locator (
                locator_id, content_id, identity_key, uri_value, display_name, title, duration_ms,
                folder, date_added_seconds, origin, kind, size_bytes, video_width, video_height,
                availability, seen_generation, updated_at_ms
            ) VALUES (
                'locator-$id', '$contentId', 'identity-$id', 'content://media/$id', '$id', '$id', 1000,
                'Music', $added, '$origin', '$kind', 10, 0, 0, 'Available', 1, 10
            )
            """.trimIndent(),
        )
    }

    private fun SQLiteConnection.assertMediaIndexes(vararg expected: String) {
        for (table in listOf("content_identity", "media_locator", "active_media_locator")) {
            prepare("SELECT content_id FROM $table ORDER BY content_id").use { statement ->
                val ids = buildList { while (statement.step()) add(statement.getText(0)) }
                assertEquals(table, expected.sorted(), ids)
            }
        }
    }

    private fun SQLiteConnection.assertForeignKeyViolations(expected: Int) {
        prepare("PRAGMA foreign_key_check").use { statement ->
            var count = 0
            while (statement.step()) count++
            assertEquals(expected, count)
        }
    }

    private fun insertPausedTask(connection: SQLiteConnection) {
        connection.execSQL("INSERT INTO content VALUES ('content', 1, 0)")
        connection.execSQL("INSERT INTO sync_text_credential VALUES ('key', 'ASR', 'Shared', '***', 1, 1)")
        connection.execSQL(
            """
            INSERT INTO sync_text_scheme (
                scheme_id, name, asr_profile, asr_credential_id, asr_endpoint, translation_protocol,
                translation_openrouter_routing_mode, translation_openrouter_provider,
                translation_openrouter_allow_fallbacks, default_target_language, default_presentation_mode,
                is_default, created_at_ms, updated_at_ms
            ) VALUES ('scheme', 'Default', 'OpenRouterWhisperV1', 'key', 'https://openrouter.ai/api/v1',
                'ChatCompletions', 'Provider', 'translator', 0, 'zh-CN', 'TargetOnly', 1, 1, 1)
            """.trimIndent(),
        )
        connection.execSQL(
            """
            INSERT INTO generation_task (
                task_id, content_id, scheme_id, state, stage, queue_position, progress, waiting_for_network,
                paused, needs_attention, scheme_blocked, current_attempt_id, created_at_ms, updated_at_ms
            ) VALUES ('task', 'content', 'scheme', 'Paused', 'RecognizingSpeech', 0, 0, 0, 1, 0, 0, 'attempt', 1, 1)
            """.trimIndent(),
        )
    }

    private fun insertAttempt(connection: SQLiteConnection, id: String, ordinal: Long) {
        connection.prepare(
            """
            INSERT INTO generation_attempt (
                attempt_id, task_id, ordinal, scheme_id, asr_profile, asr_credential_id, asr_endpoint,
                translation_protocol, translation_openrouter_routing_mode, translation_openrouter_provider,
                translation_openrouter_allow_fallbacks, policy_id, policy_version, policy_revision,
                system_prompt_sha256, request_schema_version, asr_window_ms, asr_overlap_ms,
                asr_max_encoded_bytes, state, created_at_ms
            ) SELECT ?, 'task', ?, scheme_id, asr_profile, asr_credential_id, asr_endpoint,
                translation_protocol, translation_openrouter_routing_mode, translation_openrouter_provider,
                translation_openrouter_allow_fallbacks, 'none', 1, 'v1', '', 1, 300000, 3000,
                25000000, 'Paused', 1 FROM sync_text_scheme
            """.trimIndent(),
        ).use { statement ->
            statement.bindText(1, id)
            statement.bindLong(2, ordinal)
            statement.step()
        }
    }

    private suspend fun insertContent(
        contentId: String,
        uri: String,
        sourceId: String? = null,
        generation: Long = 0L,
        availability: String = "Available",
        dateAdded: Long = 0L,
    ) {
        contentDao.upsertContent(ContentEntity(contentId, 1L))
        contentDao.upsertIdentity(ContentIdentityEntity("identity-$contentId", contentId))
        val locatorId = "locator-${contentId.removePrefix("content-")}"
        contentDao.upsertLocator(
            MediaLocatorEntity(
                locatorId = locatorId,
                contentId = contentId,
                identityKey = "identity-$contentId",
                sourceId = sourceId,
                uriValue = uri,
                displayName = "$contentId.mp3",
                mimeType = "audio/mpeg",
                title = "Title ${contentId.removePrefix("content-")}",
                artist = null,
                album = null,
                durationMs = 1_000L,
                folder = null,
                dateAddedSeconds = dateAdded,
                origin = "OpenDocument",
                kind = "Audio",
                sizeBytes = 10L,
                videoWidth = 0,
                videoHeight = 0,
                availability = availability,
                seenGeneration = generation,
                updatedAtMs = 1L,
            ),
        )
        contentDao.upsertActiveLocator(ActiveMediaLocatorEntity(contentId, locatorId))
        assertNotNull(contentDao.summary(contentId))
    }

    private fun textTrack(trackId: String, contentId: String) =
        TimedTextTrackEntity(
            trackId = trackId,
            contentId = contentId,
            origin = "Sidecar",
            locatorIdentity = "revision:$trackId",
            revisionId = null,
            embeddedTrackId = null,
            generatedSlotId = null,
            displayName = "$trackId.srt",
            mimeType = "application/x-subrip",
            format = "srt",
            language = null,
            label = null,
            matchBasis = "UserSelected",
            readiness = "Ready",
            failureMessage = null,
        )
}
