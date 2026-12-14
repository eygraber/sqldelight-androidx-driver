package com.eygraber.sqldelight.androidx.driver.opfs.worker

private const val MAX_INIT_RETRIES = 5
private const val INIT_INTERRUPTED = "SQLite initialization interrupted."

private var localSqliteInitInFlight = false
private val localSqliteInitWaiters = mutableListOf<Pair<() -> Unit, (dynamic) -> Unit>>()
private var localSqliteRetryTimer: Int? = null

// Preparation has no SAH handles. Keep its underlying promise single-flight even when a
// pause detaches its waiters; a later resume can join it instead of creating another instance.
private var preparationInFlight = false

private var sqlite3Module: dynamic = null
private var nextImportId = 0

// Single-flight: concurrent callers join the same import/install chain, so only one WASM
// instance and one SAH pool are installed. Keep a successfully imported module across failures.
internal fun ensureLocalSqlite(onDone: () -> Unit, onError: (dynamic) -> Unit) {
  if(poolUtil != null) {
    onDone()
    return
  }
  localSqliteInitWaiters.add(onDone to onError)
  if(localSqliteInitInFlight) return
  localSqliteInitInFlight = true
  if(preparationInFlight) return
  when {
    sqlite3 != null -> installPool(0)
    sqlite3Module != null -> installFactory(0)
    else -> importSqlite3(0)
  }
}

// Import/WASM preparation cannot claim pool handles, so pause/close can detach immediately.
// Their eventual callbacks only cache the result, unless a new resume has joined the promise.
// An active pool installation must still settle before acknowledging: it can claim SAH handles.
internal fun cancelLocalSqliteInit() {
  val timer = localSqliteRetryTimer
  if(timer != null) {
    clearTimeout(timer)
    localSqliteRetryTimer = null
  }
  if(localSqliteInitInFlight && (timer != null || preparationInFlight)) {
    finishLocalSqliteInitFailure(INIT_INTERRUPTED)
  }
}

private fun initInterrupted(): Boolean = pendingPause || closeRequested

private fun importSqlite3(attempt: Int) {
  if(initInterrupted()) {
    finishLocalSqliteInitFailure(INIT_INTERRUPTED)
    return
  }
  val url = initData.sqlite3Url.unsafeCast<String>()
  val importId = nextImportId++
  // Failed dynamic imports can remain in the browser's module map. Fragments give retries
  // fresh module identities while preserving HTTP caching; IDs also stay unique after resume.
  val importUrl = if(importId == 0) url else "$url${if('#' in url) '-' else '#'}retry$importId"
  preparationInFlight = true
  thenAccept(
    dynamicImport(importUrl),
    { mod ->
      preparationInFlight = false
      sqlite3Module = mod
      if(localSqliteInitInFlight) installFactory(0)
    },
    { err ->
      preparationInFlight = false
      if(localSqliteInitInFlight) retryInit(attempt, err) { importSqlite3(attempt + 1) }
    },
  )
}

private fun installFactory(attempt: Int) {
  if(initInterrupted()) {
    finishLocalSqliteInitFailure(INIT_INTERRUPTED)
    return
  }
  preparationInFlight = true
  thenAccept(
    installSqlite3(sqlite3Module, initData.wasmUrl.unsafeCast<String>()),
    { factory ->
      preparationInFlight = false
      sqlite3 = factory
      if(localSqliteInitInFlight) installPool(0)
    },
    { err ->
      preparationInFlight = false
      if(localSqliteInitInFlight) retryInit(attempt, err) { installFactory(attempt + 1) }
    },
  )
}

private fun retryInit(attempt: Int, err: dynamic, retry: () -> Unit) {
  if(attempt >= MAX_INIT_RETRIES || initInterrupted()) {
    finishLocalSqliteInitFailure(err)
  }
  else {
    scheduleLocalSqliteRetry(minOf(250 * (1 shl attempt), 4_000), retry)
  }
}

private fun scheduleLocalSqliteRetry(delayMs: Int, retry: () -> Unit) {
  localSqliteRetryTimer = setTimeout(delayMs) {
    localSqliteRetryTimer = null
    retry()
  }
}

internal fun whenLocalSqliteInitSettled(onSettled: () -> Unit) {
  if(!localSqliteInitInFlight) {
    onSettled()
    return
  }
  localSqliteInitWaiters.add(onSettled to { _ -> onSettled() })
}

private fun finishLocalSqliteInitSuccess() {
  localSqliteInitInFlight = false
  val waiters = localSqliteInitWaiters.toList()
  localSqliteInitWaiters.clear()
  waiters.forEach { (onDone, _) -> onDone() }
}

private fun finishLocalSqliteInitFailure(err: dynamic) {
  localSqliteInitInFlight = false
  val waiters = localSqliteInitWaiters.toList()
  localSqliteInitWaiters.clear()
  waiters.forEach { (_, onError) -> onError(err) }
}

private fun installPool(attempt: Int) {
  if(initInterrupted()) {
    finishLocalSqliteInitFailure(INIT_INTERRUPTED)
    return
  }
  thenAccept(
    installSqliteOpfsSAHPoolVfs(sqlite3),
    { util ->
      poolUtil = util
      finishLocalSqliteInitSuccess()
    },
    { err ->
      if(attempt >= 11 || initInterrupted()) {
        finishLocalSqliteInitFailure(err)
      }
      else {
        scheduleLocalSqliteRetry(100 + attempt * 50) { installPool(attempt + 1) }
      }
    },
  )
}
