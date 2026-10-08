@file:Suppress("UnusedParameter", "TrimMultilineRawString")

package com.eygraber.sqldelight.androidx.driver.opfs.worker

import kotlin.js.Promise

external val self: DedicatedWorkerGlobalScopeLike

external interface DedicatedWorkerGlobalScopeLike {
  var onmessage: ((MessageEventLike) -> Unit)?
  fun postMessage(message: dynamic)
  fun postMessage(message: dynamic, transfer: Array<dynamic>)
}

external interface MessageEventLike {
  val data: dynamic
}

external interface MessagePortLike {
  var onmessage: ((MessageEventLike) -> Unit)?
  fun postMessage(message: dynamic)
}

external interface BroadcastChannelLike {
  fun postMessage(message: dynamic)
  fun addEventListener(type: String, listener: (MessageEventLike) -> Unit)
  fun close()
}

external interface LockHandle {
  fun release()
  fun abort()
}

internal fun newBroadcastChannel(name: String): BroadcastChannelLike = js(
  """new BroadcastChannel(name)""",
)

// We need the BROWSER's native `import()` here, not webpack's. If webpack's static analyzer sees
// `import(url)` in our source it rewrites it into a registry lookup that throws "Cannot find
// module" because the URL is dynamic. The Kotlin compiler also strips JS magic comments from
// `js("...")` literals so `import(/* webpackIgnore: true */ url)` doesn't survive either. Hide
// the call behind a `Function` constructor so webpack can't see it at all — at runtime we get a
// real native dynamic import that resolves the already-fully-qualified URL passed via __opfsInit.
internal fun dynamicImport(url: String): Promise<dynamic> = js(
  """(new Function('u', 'return import(u)'))(url)""",
)

internal fun thenAccept(
  promise: Promise<*>,
  onFulfilled: (dynamic) -> Unit,
  onRejected: (dynamic) -> Unit,
) {
  js("promise.then(onFulfilled, onRejected)")
}

internal fun setTimeout(ms: Int, callback: () -> Unit): Int = js("setTimeout(callback, ms)")

internal fun clearTimeout(timer: Int) {
  js("clearTimeout(timer)")
}

internal fun newTabId(): String = js(
  """(self.crypto && self.crypto.randomUUID) ? self.crypto.randomUUID() : ('t-' + Math.random().toString(36).slice(2))""",
)

internal fun consoleError(message: String) {
  js("console.error(message)")
}

internal fun consoleErrorWith(message: String, error: dynamic) {
  js("console.error(message, error)")
}

internal fun requestLock(
  name: String,
  onAcquired: () -> Unit,
  onFailure: (dynamic) -> Unit,
): LockHandle = js(
  """(function() {
    var controller = new AbortController();
    var resolveHeld;
    var held = new Promise(function(r) { resolveHeld = r; });
    navigator.locks.request(name, { mode: 'exclusive', signal: controller.signal }, function() {
      onAcquired();
      return held;
    }).catch(function(err) { onFailure(err); });
    return { release: function() { resolveHeld(); }, abort: function() { controller.abort(); } };
  })()""",
)

internal fun watchLockRelease(name: String, onReleased: () -> Unit): dynamic = js(
  """(function() {
    var controller = new AbortController();
    navigator.locks.request(name, { mode: 'exclusive', signal: controller.signal }, () => { onReleased(); })
      .catch(() => {});
    return controller;
  })()""",
)

internal fun abortLockWatch(controller: dynamic) {
  js("controller.abort()")
}

// sqlite-wasm caches a rejected install, so without forceReinitIfPreviouslyFailed every retry rethrows the first error.
internal fun installSqliteOpfsSAHPoolVfs(sqlite3: dynamic): Promise<dynamic> =
  failingStrandedAccessHandles(accessHandleAttempts) { installSqliteOpfsSAHPoolVfsUntracked(sqlite3) }

private fun installSqliteOpfsSAHPoolVfsUntracked(sqlite3: dynamic): Promise<dynamic> = js(
  """sqlite3.installOpfsSAHPoolVfs({ clearOnInit: false, forceReinitIfPreviouslyFailed: true })""",
)

// sqlite-wasm 3.53 leaks access handles that resolve after a sibling createSyncAccessHandle fails (#297).
private val accessHandleAttempts: dynamic by lazy { trackAccessHandleAttempts() }

private fun trackAccessHandleAttempts(): dynamic = js(
  """(function () {
    var attempts = [];
    var proto = FileSystemFileHandle.prototype;
    var original = proto.createSyncAccessHandle;
    proto.createSyncAccessHandle = function () {
      var acquisition = original.apply(this, arguments);
      if (!attempts.length) return acquisition;
      var owners = attempts.slice();
      return acquisition.then(
        function (handle) {
          if (owners.some(function (owner) { return owner.failed; })) {
            handle.close();
            throw new Error('Another access handle in the same acquisition failed.');
          }
          return handle;
        },
        function (err) {
          owners.forEach(function (owner) { owner.failed = true; });
          throw err;
        }
      );
    };
    return attempts;
  })()""",
)

private fun failingStrandedAccessHandles(
  attempts: dynamic,
  attempt: () -> Promise<dynamic>,
): Promise<dynamic> = js(
  """(function () {
    var owner = { failed: false };
    attempts.push(owner);
    var stopTracking = function () {
      attempts.splice(attempts.indexOf(owner), 1);
    };
    return new Promise(function (resolve) { resolve(attempt()); }).then(
      function (value) {
        stopTracking();
        return value;
      },
      function (err) {
        stopTracking();
        throw err;
      }
    );
  })()""",
)

internal fun newOpfsSAHPoolDb(poolUtil: dynamic, fileName: String): dynamic = js(
  """new poolUtil.OpfsSAHPoolDb(fileName)""",
)

internal fun installSqlite3(mod: dynamic, wasmUrl: String): Promise<dynamic> = js(
  """Promise.resolve().then(() => mod.default({ locateFile: (path) => path === 'sqlite3.wasm' ? wasmUrl : path }))""",
)

internal fun bindParameterCount(sqlite3: dynamic, stmt: dynamic): Int = js(
  """sqlite3.capi.sqlite3_bind_parameter_count(stmt)""",
)

internal fun columnName(sqlite3: dynamic, stmt: dynamic, index: Int): String = js(
  """sqlite3.capi.sqlite3_column_name(stmt, index)""",
)

internal fun columnType(sqlite3: dynamic, stmt: dynamic, index: Int): Int = js(
  """sqlite3.capi.sqlite3_column_type(stmt, index)""",
)

internal fun replyOk(id: dynamic, data: dynamic) {
  js("self.postMessage({ id: id, data: data })")
}

internal fun replyError(id: dynamic, error: String) {
  js("self.postMessage({ id: id, error: error })")
}

internal fun controlPortAck(controlPort: MessagePortLike) {
  js("controlPort.postMessage({ __opfsPausedAck: true })")
}

internal fun controlPortResumedAck(controlPort: MessagePortLike) {
  js("controlPort.postMessage({ __opfsResumedAck: true })")
}

internal fun controlPortResumeFailed(controlPort: MessagePortLike, message: String) {
  js("controlPort.postMessage({ __opfsResumeFailed: message })")
}

internal fun controlPortClosedAck(controlPort: MessagePortLike) {
  js("controlPort.postMessage({ __opfsClosedAck: true })")
}

internal fun controlPortFollowerCount(controlPort: MessagePortLike, count: Int) {
  js("controlPort.postMessage({ __opfsFollowerCount: count })")
}

internal fun isObject(value: dynamic): Boolean = js(
  """value !== null && value !== undefined""",
)

internal fun unpauseVfs(util: dynamic): Promise<dynamic> =
  failingStrandedAccessHandles(accessHandleAttempts) { unpauseVfsUntracked(util) }

private fun unpauseVfsUntracked(util: dynamic): Promise<dynamic> = js(
  """Promise.resolve(util.unpauseVfs())""",
)

internal fun newJsMap(): dynamic = js("new Map()")

internal fun jsMapGet(map: dynamic, key: dynamic): dynamic = js("map.get(key)")

internal fun jsMapSet(map: dynamic, key: dynamic, value: dynamic) {
  js("map.set(key, value)")
}

internal fun jsMapDelete(map: dynamic, key: dynamic) {
  js("map.delete(key)")
}

internal fun jsMapSize(map: dynamic): Int = js("map.size")

internal fun jsMapValues(map: dynamic): dynamic = js("Array.from(map.values())")

internal fun jsArray(): dynamic = js("[]")

internal fun jsArrayPush(array: dynamic, value: dynamic) {
  js("array.push(value)")
}

internal fun jsArrayLength(array: dynamic): Int = js("array.length")

internal fun jsArrayGet(array: dynamic, index: Int): dynamic = js("array[index]")

// ---- Object construction helpers (mirrors the JS literals exactly so wire format stays stable). ----

internal fun newDbEntry(fileName: dynamic, instance: dynamic): dynamic = js(
  """({ fileName: fileName, instance: instance })""",
)

internal fun newStmtEntry(databaseId: dynamic, sql: dynamic, instance: dynamic): dynamic = js(
  """({ databaseId: databaseId, sql: sql, instance: instance })""",
)

internal fun newOpenReplyData(databaseId: Int): dynamic = js(
  """({ databaseId: databaseId })""",
)

internal fun newPrepareReplyData(statementId: Int, parameterCount: Int, columnNames: dynamic): dynamic = js(
  """({ statementId: statementId, parameterCount: parameterCount, columnNames: columnNames })""",
)

internal fun newPrepareReplyDataDyn(statementId: dynamic, parameterCount: dynamic, columnNames: dynamic): dynamic = js(
  """({ statementId: statementId, parameterCount: parameterCount, columnNames: columnNames })""",
)

internal fun newStepReplyData(rows: dynamic, columnTypes: dynamic): dynamic = js(
  """({ rows: rows, columnTypes: columnTypes })""",
)

internal fun newPendingForward(driverId: dynamic, requestData: dynamic, opaque: dynamic): dynamic = js(
  """({ driverId: driverId, requestData: requestData, opaque: opaque })""",
)

internal fun newFollowerState(): dynamic = js(
  """({ databases: new Map(), statements: new Map() })""",
)

// ---- BroadcastChannel envelopes. Each helper produces the exact JS literal the legacy worker
// posted so cross-version compatibility holds at the wire boundary. ----

internal fun bcRequest(followerId: String, reqId: Int, payload: dynamic): dynamic = js(
  """({ kind: 'request', followerId: followerId, reqId: reqId, payload: payload })""",
)

internal fun bcResponse(followerId: dynamic, reqId: dynamic, response: dynamic): dynamic = js(
  """({ kind: 'response', followerId: followerId, reqId: reqId, response: response })""",
)

internal fun bcLeaderChanged(leaderId: String): dynamic = js(
  """({ kind: 'leader-changed', leaderId: leaderId })""",
)

internal fun bcLeaderInitFailed(leaderId: String, error: String): dynamic = js(
  """({ kind: 'leader-init-failed', leaderId: leaderId, error: error })""",
)

internal fun bcWhoIsLeader(followerId: String): dynamic = js(
  """({ kind: 'who-is-leader', followerId: followerId })""",
)

internal fun enrichOpen(opaqueDatabaseId: dynamic, fileName: dynamic): dynamic = js(
  """({ cmd: 'open', opaqueDatabaseId: opaqueDatabaseId, fileName: fileName })""",
)

internal fun enrichPrepare(
  opaqueStatementId: dynamic,
  opaqueDatabaseId: dynamic,
  fileName: dynamic,
  sql: dynamic,
): dynamic = js(
  """({
    cmd: 'prepare',
    opaqueStatementId: opaqueStatementId,
    opaqueDatabaseId: opaqueDatabaseId,
    fileName: fileName,
    sql: sql
  })""",
)

internal fun enrichStep(
  opaqueStatementId: dynamic,
  opaqueDatabaseId: dynamic,
  fileName: dynamic,
  sql: dynamic,
  bindings: dynamic,
): dynamic = js(
  """({
    cmd: 'step',
    opaqueStatementId: opaqueStatementId,
    opaqueDatabaseId: opaqueDatabaseId,
    fileName: fileName,
    sql: sql,
    bindings: bindings
  })""",
)

internal fun enrichClose(
  opaqueStatementId: dynamic,
  opaqueDatabaseId: dynamic,
  fileName: dynamic,
  sql: dynamic,
  statementDatabaseId: dynamic,
): dynamic = js(
  """({
    cmd: 'close',
    opaqueStatementId: opaqueStatementId,
    opaqueDatabaseId: opaqueDatabaseId,
    fileName: fileName,
    sql: sql,
    statementDatabaseId: statementDatabaseId
  })""",
)

internal fun newLeaderResultData(data: dynamic): dynamic = js("({ data: data })")

internal fun newLeaderResultError(error: String): dynamic = js("({ error: error })")

internal fun stmtBind(stmt: dynamic, index: Int, value: dynamic) {
  js("stmt.bind(index, value)")
}

internal fun stmtStep(stmt: dynamic): Boolean = js("!!stmt.step()")

internal fun stmtReset(stmt: dynamic) {
  js("stmt.reset()")
}

internal fun stmtClearBindings(stmt: dynamic) {
  js("stmt.clearBindings()")
}

internal fun stmtFinalize(stmt: dynamic) {
  js("stmt.finalize()")
}

internal fun stmtPrepare(db: dynamic, sql: dynamic): dynamic = js("db.prepare(sql)")

internal fun stmtGetRow(stmt: dynamic): dynamic = js("stmt.get([])")

internal fun stmtColumnCount(stmt: dynamic): Int = js("stmt.columnCount")

internal fun dbClose(db: dynamic) {
  js("db.close()")
}

internal fun dbExec(db: dynamic, sql: String) {
  js("db.exec(sql)")
}

internal fun dbIsInTransaction(sqlite3: dynamic, db: dynamic): Boolean = js(
  """sqlite3.capi.sqlite3_get_autocommit(db.pointer) === 0""",
)

internal fun poolPauseVfs(util: dynamic) {
  js("util.pauseVfs()")
}
