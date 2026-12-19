package com.aharou.core.storage

import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.aharou.feature.agent.data.local.database.AgentDatabase
import com.aharou.feature.agent.data.local.database.AgentDatabase_Impl
import kotlinx.coroutines.Dispatchers

/**
 * 桌面端建库入口。
 *
 * 用生成的 `AgentDatabase_Impl` 直接构造：Room 只在类上标了 `@ConstructedBy` 时才生成
 * `RoomDatabaseConstructor`，而手机端走的是基于 Context 的 builder，没有这个需求。
 *
 * 只注册桌面端确有的旧库迁移；新库仍由 Room 按当前 schema 创建。
 */
private val MIGRATION_86_87 = object : Migration(86, 87) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE agent_messages ADD COLUMN privateStateOrigin TEXT")
    }
}

fun openAgentDatabase(path: String): AgentDatabase =
    Room.databaseBuilder(path) { AgentDatabase_Impl() }
        .addMigrations(MIGRATION_86_87)
        .setDriver(BundledSQLiteDriver())
        .setQueryCoroutineContext(Dispatchers.IO)
        .build()
