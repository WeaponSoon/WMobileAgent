package com.wmobile.agent.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import java.io.File

@Database(
    entities = [
        WorkspaceEntity::class,
        SessionEntity::class,
        MessageEntity::class,
        ProviderEntity::class,
        ModelEntity::class,
    ],
    version = 1,
    exportSchema = true,
)
abstract class AgentDatabase : RoomDatabase() {
    abstract fun workspaceDao(): WorkspaceDao
    abstract fun sessionDao(): SessionDao
    abstract fun messageDao(): MessageDao
    abstract fun providerDao(): ProviderDao
    abstract fun modelDao(): ModelDao

    companion object {
        private const val DATABASE_NAME = "agent.db"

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
                .build()
        }
    }
}
