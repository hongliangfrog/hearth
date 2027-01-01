package com.hearth.core.data.security

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import dagger.hilt.android.qualifiers.ApplicationContext
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SQLiteDatabaseHook
import net.zetetic.database.sqlcipher.SQLiteOpenHelper
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/*
 * 本机库加密（ODA M7-1）：会话库、知识库、记录库全部走 SQLCipher。
 *
 * 密钥：首次启动随机生成 32 字节（十六进制 64 字符），用 Keystore 里不可导出的 AES 密钥（TokenCipher）包裹后
 * 存在 noBackupFilesDir/db.key。卸载即清除；设备被 root 或 Keystore 被清也解不开，这是预期的。
 * 迁移：旧的明文库（hearth-local.db、hearth-chat.db）在新加密库第一次创建时整表拷入，成功后旧文件改名为 .migrated 并删除。
 */
@Singleton
class SecureDbFactory @Inject constructor(
    @ApplicationContext private val context: Context,
    private val cipher: TokenCipher,
) {
    init {
        System.loadLibrary("sqlcipher")
    }

    private val dbs = ConcurrentHashMap<String, SQLiteDatabase>()

    private val passphrase: String by lazy { loadOrCreateKey() }

    /** 加密库是否已启用（设置页「本机数据已加密」用）。 */
    val encrypted: Boolean get() = runCatching { passphrase.length == 64 }.getOrDefault(false)

    fun openDb(
        name: String,
        version: Int,
        plainOldName: String?,
        onCreate: (SQLiteDatabase) -> Unit,
        onUpgrade: (SQLiteDatabase, Int, Int) -> Unit,
    ): SQLiteDatabase = dbs.getOrPut(name) {
        var created = false
        val hook: SQLiteDatabaseHook? = null
        val helper = object : SQLiteOpenHelper(context, name, passphrase, null as SQLiteDatabase.CursorFactory?, version, 0, null as net.zetetic.database.DatabaseErrorHandler?, hook, false) {
            override fun onCreate(db: SQLiteDatabase) {
                created = true
                onCreate(db)
            }

            override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = onUpgrade(db, oldVersion, newVersion)
        }
        val db = helper.writableDatabase
        if (created && plainOldName != null) {
            val old = context.getDatabasePath(plainOldName)
            if (old.isFile) runCatching { migrate(old, db) }
        }
        db
    }

    private fun migrate(oldFile: File, db: SQLiteDatabase) {
        val old = android.database.sqlite.SQLiteDatabase.openDatabase(oldFile.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY)
        try {
            val tables = mutableListOf<String>()
            old.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' AND name NOT LIKE 'android_%'", null).use { c ->
                while (c.moveToNext()) tables += c.getString(0)
            }
            db.beginTransaction()
            try {
                for (t in tables) {
                    val has = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", arrayOf(t)).use { it.moveToFirst() }
                    if (!has) continue
                    old.rawQuery("SELECT * FROM $t", null).use { c ->
                        while (c.moveToNext()) {
                            val cv = ContentValues()
                            for (i in 0 until c.columnCount) {
                                val n = c.getColumnName(i)
                                when (c.getType(i)) {
                                    Cursor.FIELD_TYPE_NULL -> cv.putNull(n)
                                    Cursor.FIELD_TYPE_INTEGER -> cv.put(n, c.getLong(i))
                                    Cursor.FIELD_TYPE_FLOAT -> cv.put(n, c.getDouble(i))
                                    Cursor.FIELD_TYPE_BLOB -> cv.put(n, c.getBlob(i))
                                    else -> cv.put(n, c.getString(i))
                                }
                            }
                            db.insertWithOnConflict(t, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                        }
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } finally {
            old.close()
        }
        // 明文库里有私密内容：迁移成功后不留
        listOf("", "-wal", "-shm", "-journal").forEach { File(oldFile.path + it).delete() }
    }

    private fun loadOrCreateKey(): String {
        val f = File(context.noBackupFilesDir, "db.key")
        if (f.isFile) {
            cipher.decrypt(f.readText())?.takeIf { it.length == 64 }?.let { return it }
            // Keystore 密钥丢了：旧加密库已不可读，只能重建（数据丢失，如实留痕）
            context.databaseList().filter { it.endsWith("2.db") || it.startsWith("hearth-k2") || it.startsWith("hearth-r2") }.forEach { context.deleteDatabase(it) }
            f.delete()
        }
        val raw = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val hex = raw.joinToString("") { "%02x".format(it) }
        f.writeText(cipher.encrypt(hex))
        return hex
    }
}

/** 让调用方写法和系统的 SQLiteOpenHelper 一样：重写 onCreate / onUpgrade，用 readableDatabase / writableDatabase。 */
abstract class SecureOpenHelper(
    private val factory: SecureDbFactory,
    private val name: String,
    private val version: Int,
    private val plainOldName: String? = null,
) {
    abstract fun onCreate(db: SQLiteDatabase)
    open fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    val writableDatabase: SQLiteDatabase by lazy {
        factory.openDb(name, version, plainOldName, { onCreate(it) }, { d, o, n -> onUpgrade(d, o, n) })
    }
    val readableDatabase: SQLiteDatabase get() = writableDatabase
}
