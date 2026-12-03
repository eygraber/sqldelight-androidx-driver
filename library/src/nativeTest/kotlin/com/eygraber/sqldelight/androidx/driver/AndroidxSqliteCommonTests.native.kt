package com.eygraber.sqldelight.androidx.driver

import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import app.cash.sqldelight.SuspendingTransacter
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import okio.FileSystem
import okio.Path.Companion.toPath
import kotlin.concurrent.AtomicInt
import kotlin.concurrent.AtomicReference
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.Worker
import kotlin.test.assertFailsWith

actual class CommonCallbackTest : AndroidxSqliteCallbackTest()
actual class CommonConcurrencyTest : AndroidxSqliteConcurrencyTest()
actual class CommonCreationTest : AndroidxSqliteCreationTest()
actual class CommonDriverTest : AndroidxSqliteDriverTest()
actual class CommonDeleteDatabaseTest : AndroidxSqliteDeleteDatabaseTest()
actual class CommonDriverOpenFlagsTest : AndroidxSqliteDriverOpenFlagsTest()
actual class CommonEphemeralTest : AndroidxSqliteEphemeralTest()
actual class CommonMigrationTest : AndroidxSqliteMigrationTest()
actual class CommonQueryTest : AndroidxSqliteQueryTest()
actual class CommonTransacterTest : AndroidxSqliteTransacterTest()
actual class CommonTransacterThreadingTest : AndroidxSqliteTransacterThreadingTest()

actual fun androidxSqliteTestDriver(): SQLiteDriver = BundledSQLiteDriver()

@Suppress("InjectDispatcher")
actual val IoDispatcher: CoroutineDispatcher get() = Dispatchers.IO

actual val isWebTarget: Boolean = false

actual suspend fun deleteFile(name: String) {
  FileSystem.SYSTEM.delete(name.toPath())
}

actual fun fileExists(path: String): Boolean = FileSystem.SYSTEM.exists(path.toPath())

@OptIn(ObsoleteWorkersApi::class)
actual suspend inline fun <T> assertChecksThreadConfinement(
  transacter: SuspendingTransacter,
  crossinline scope: suspend SuspendingTransacter.(T.() -> Unit) -> Unit,
  crossinline block: T.() -> Unit,
) {
  val resultRef = AtomicReference<Result<Unit>?>(null)
  val semaphore = AtomicInt(0)

  transacter.scope {
    val worker = Worker.start()
    worker.executeAfter(0L) {
      resultRef.value = runCatching {
        this@scope.block()
      }
      semaphore.value = 1
    }
    val _ = worker.requestTermination()
  }

  while(semaphore.value == 0) {
    Worker.current.processQueue()
  }

  assertFailsWith<IllegalStateException> {
    resultRef.value!!.getOrThrow()
  }
}
