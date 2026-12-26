package com.wmobile.agent.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import java.io.File

@Database(
    entities = [
        WorkspaceEntity::class,
        SessionEntity::class,
        MessageEntity::class,
        ProviderEntity::class,
        ModelEntity::class,
        WebSearchConfigEntity::class,
        WebFetchConfigEntity::class,
        SubagentPresetEntity::class,
    ],
    version = 13,
    exportSchema = true,
)
abstract class AgentDatabase : RoomDatabase() {
    abstract fun workspaceDao(): WorkspaceDao
    abstract fun sessionDao(): SessionDao
    abstract fun messageDao(): MessageDao
    abstract fun providerDao(): ProviderDao
    abstract fun modelDao(): ModelDao
    abstract fun webSearchConfigDao(): WebSearchConfigDao
    abstract fun webFetchConfigDao(): WebFetchConfigDao
    abstract fun subagentPresetDao(): SubagentPresetDao

    companion object {
        private const val DATABASE_NAME = "agent.db"

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE sessions ADD COLUMN reasoningLevel TEXT")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE sessions ADD COLUMN instructionHashesJson TEXT NOT NULL DEFAULT '{}'")
                db.execSQL("ALTER TABLE messages ADD COLUMN providerContentJson TEXT")
                db.execSQL("ALTER TABLE messages ADD COLUMN tokenUsageJson TEXT")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE workspaces ADD COLUMN treeUri TEXT")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `sessions_new` (
                        `id` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `workspaceId` TEXT NOT NULL,
                        `modelId` TEXT NOT NULL,
                        `reasoningLevel` TEXT,
                        `compressionThreshold` REAL NOT NULL,
                        `contextStartMessageId` INTEGER,
                        `instructionHashesJson` TEXT NOT NULL DEFAULT '{}',
                        `archived` INTEGER NOT NULL DEFAULT 0,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    INSERT INTO `sessions_new` (
                        `id`, `title`, `workspaceId`, `modelId`, `reasoningLevel`,
                        `compressionThreshold`, `contextStartMessageId`, `instructionHashesJson`,
                        `archived`, `createdAt`, `updatedAt`
                    )
                    SELECT
                        `id`, `title`, `workspaceId`, `modelId`, `reasoningLevel`,
                        `compressionThreshold`, `contextStartMessageId`, `instructionHashesJson`,
                        0, `createdAt`, `updatedAt`
                    FROM `sessions`
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `messages_backup` (
                        `id` INTEGER NOT NULL,
                        `sessionId` TEXT NOT NULL,
                        `role` TEXT NOT NULL,
                        `content` TEXT NOT NULL,
                        `reasoning` TEXT NOT NULL,
                        `providerContentJson` TEXT,
                        `tokenUsageJson` TEXT,
                        `attachmentsJson` TEXT NOT NULL,
                        `toolCallsJson` TEXT NOT NULL,
                        `toolCallId` TEXT,
                        `toolName` TEXT,
                        `toolArguments` TEXT,
                        `status` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    INSERT INTO `messages_backup` (
                        `id`, `sessionId`, `role`, `content`, `reasoning`,
                        `providerContentJson`, `tokenUsageJson`, `attachmentsJson`, `toolCallsJson`,
                        `toolCallId`, `toolName`, `toolArguments`, `status`, `createdAt`
                    )
                    SELECT
                        `id`, `sessionId`, `role`, `content`, `reasoning`,
                        `providerContentJson`, `tokenUsageJson`, `attachmentsJson`, `toolCallsJson`,
                        `toolCallId`, `toolName`, `toolArguments`, `status`, `createdAt`
                    FROM `messages`
                    """.trimIndent(),
                )
                // Drop the child table first while foreign keys are enabled: dropping
                // `sessions` with `messages` still referencing it would cascade-delete messages.
                db.execSQL("DROP TABLE `messages`")
                db.execSQL("DROP TABLE `sessions`")
                db.execSQL("ALTER TABLE `sessions_new` RENAME TO `sessions`")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_sessions_workspaceId` ON `sessions` (`workspaceId`)")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `messages` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `sessionId` TEXT NOT NULL,
                        `role` TEXT NOT NULL,
                        `content` TEXT NOT NULL,
                        `reasoning` TEXT NOT NULL,
                        `providerContentJson` TEXT,
                        `tokenUsageJson` TEXT,
                        `attachmentsJson` TEXT NOT NULL,
                        `toolCallsJson` TEXT NOT NULL,
                        `toolCallId` TEXT,
                        `toolName` TEXT,
                        `toolArguments` TEXT,
                        `status` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        FOREIGN KEY(`sessionId`) REFERENCES `sessions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    INSERT INTO `messages` (
                        `id`, `sessionId`, `role`, `content`, `reasoning`,
                        `providerContentJson`, `tokenUsageJson`, `attachmentsJson`, `toolCallsJson`,
                        `toolCallId`, `toolName`, `toolArguments`, `status`, `createdAt`
                    )
                    SELECT
                        `id`, `sessionId`, `role`, `content`, `reasoning`,
                        `providerContentJson`, `tokenUsageJson`, `attachmentsJson`, `toolCallsJson`,
                        `toolCallId`, `toolName`, `toolArguments`, `status`, `createdAt`
                    FROM `messages_backup`
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_messages_sessionId` ON `messages` (`sessionId`)")
                db.execSQL("DROP TABLE `messages_backup`")
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `web_search_configs` (
                        `id` TEXT NOT NULL,
                        `baseUrl` TEXT NOT NULL,
                        `encryptedApiKey` TEXT NOT NULL,
                        `enabled` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `web_fetch_configs` (
                        `id` TEXT NOT NULL,
                        `baseUrl` TEXT NOT NULL,
                        `encryptedApiKey` TEXT NOT NULL,
                        `enabled` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE sessions ADD COLUMN autoGenerateTitle INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE sessions ADD COLUMN titleCustomized INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE sessions ADD COLUMN titleLocked INTEGER NOT NULL DEFAULT 1")
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE sessions ADD COLUMN autoTitleUsed INTEGER NOT NULL DEFAULT 1")
            }
        }

        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN errorText TEXT")
            }
        }

        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE providers ADD COLUMN allowCleartext INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE providers ADD COLUMN e2eRelayEnabled INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE providers ADD COLUMN encryptedE2eRelayKey TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE providers ADD COLUMN e2eRelayDeviceId TEXT NOT NULL DEFAULT 'pc'")
            }
        }

        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `subagent_presets` (
                        `id` TEXT NOT NULL,
                        `name` TEXT NOT NULL,
                        `description` TEXT NOT NULL,
                        `modelId` TEXT,
                        `reasoningLevel` TEXT,
                        `systemPrompt` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                val now = System.currentTimeMillis()
                db.execSQL(
                    """
                    INSERT OR IGNORE INTO `subagent_presets` (
                        `id`, `name`, `description`, `modelId`, `reasoningLevel`,
                        `systemPrompt`, `createdAt`, `updatedAt`
                    )
                    VALUES ('default', 'Default', '', NULL, NULL, '', $now, $now)
                    """.trimIndent(),
                )
            }
        }

        @Volatile
        private var instance: AgentDatabase? = null

        fun getInstance(context: Context): AgentDatabase {
            return instance ?: synchronized(this) {
                instance ?: build(context.applicationContext).also { instance = it }
            }
        }

        private fun build(appContext: Context): AgentDatabase {
            val storage = StorageManager(appContext)
            val dbFile = File(storage.globalDir, DATABASE_NAME)
            dbFile.parentFile?.let { parent ->
                if (!parent.exists() && !parent.mkdirs()) {
                    throw IllegalStateException("无法创建数据库目录: ${parent.absolutePath}")
                }
            }
            return Room.databaseBuilder(appContext, AgentDatabase::class.java, dbFile.absolutePath)
                .addMigrations(
                    MIGRATION_1_2,
                    MIGRATION_2_3,
                    MIGRATION_3_4,
                    MIGRATION_4_5,
                    MIGRATION_5_6,
                    MIGRATION_6_7,
                    MIGRATION_7_8,
                    MIGRATION_8_9,
                    MIGRATION_9_10,
                    MIGRATION_10_11,
                    MIGRATION_11_12,
                    MIGRATION_12_13,
                )
                .build()
        }
    }
}
