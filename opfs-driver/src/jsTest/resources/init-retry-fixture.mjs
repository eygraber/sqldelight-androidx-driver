// Run the production worker with a controllable SQLite module. All retry, queue, pause and
// election behavior comes from the compiled worker; the fixture replaces only SQLite itself.
export function createInitRetryFixture(source, mode, options = {}) {
  const moduleSource = options.sqlite3Url ? `
    import initialize from ${JSON.stringify(options.sqlite3Url)};
    self.fixture.imports++;
    export default function (options) {
      self.fixture.factories++;
      return initialize(options);
    }
  ` : `
    const state = self.fixture;
    state.imports++;
    self.postMessage({fixtureEvent: 'import', url: import.meta.url});
    if (state.holdImport) await new Promise(resolve => { state.releaseImport = resolve; });
    if (state.imports <= state.importFailures) throw new Error('fixture import failed');
    export default function () {
      state.factories++;
      self.postMessage({fixtureEvent: 'factory'});
      if (state.factories <= state.factoryThrowFailures) throw new Error('fixture factory threw');
      if (state.factories <= state.factoryFailures) return Promise.reject(new Error('fixture wasm failed'));
      const install = () => {
        state.pools++;
        self.postMessage({fixtureEvent: 'pool'});
        if (state.pools <= state.poolFailures) {
          const error = new Error('fixture pool failed');
          error.name = state.poolErrorName || 'Error';
          return Promise.reject(error);
        }
        const util = {
          OpfsSAHPoolDb: class {
            close() {}
            prepare(sql) {
              return {
                columnCount: 0, reset() {}, clearBindings() {}, bind() {}, finalize() {},
                step() {
                  if (sql === 'INSERT INTO fixture VALUES (1)') {
                    state.writes++;
                    self.postMessage({fixtureEvent: 'write'});
                  }
                  return false;
                }
              };
            }
          },
          pauseVfs() { self.postMessage({fixtureEvent: 'pause-vfs'}); },
          unpauseVfs() { return Promise.resolve(); }
        };
        if (state.holdPool) return new Promise(resolve => { state.releasePool = () => resolve(util); });
        return Promise.resolve(util);
      };
      const factory = { installOpfsSAHPoolVfs: install, capi: { sqlite3_get_autocommit: () => 1, sqlite3_bind_parameter_count: () => 0 } };
      if (state.holdFactory) return new Promise((resolve, reject) => {
        state.releaseFactory = () => state.rejectHeldFactory ? reject(new Error('fixture wasm failed')) : resolve(factory);
      });
      return Promise.resolve(factory);
    }
  `;
  const moduleUrl = URL.createObjectURL(new Blob([moduleSource], {type: 'text/javascript'}));
  const prelude = `
    self.fixture = ${JSON.stringify({importFailures: 0, factoryFailures: 0, poolFailures: 0,
      timerCapMs: 25, timerFloorMs: 0, imports: 0, factories: 0, pools: 0, wasmFetches: 0, writes: 0, ...options})};
    const nativeSetTimeout = self.setTimeout.bind(self);
    self.setTimeout = (callback, delay) => {
      self.postMessage({fixtureEvent: 'retry', delay});
      return nativeSetTimeout(callback, Math.max(self.fixture.timerFloorMs, Math.min(delay, self.fixture.timerCapMs)));
    };
    const nativeRequestLock = self.navigator.locks.request.bind(self.navigator.locks);
    self.navigator.locks.request = (name, ...args) => {
      const callback = args.pop();
      return nativeRequestLock(name, ...args, lock => {
        if (name === 'sqldelight-androidx-opfs-leader' && lock) {
          self.postMessage({fixtureEvent: 'leader-lock'});
        }
        return callback(lock);
      });
    };
    const NativeBroadcastChannel = self.BroadcastChannel;
    self.fixture.heldResponses = [];
    self.fixture.releaseResponses = () => {
      self.fixture.holdSharedResponses = false;
      self.fixture.heldResponses.splice(0).forEach(send => send());
    };
    self.BroadcastChannel = class extends NativeBroadcastChannel {
      postMessage(data) {
        if (self.fixture.holdSharedResponses && data.kind === 'response') {
          self.fixture.heldResponses.push(() => super.postMessage(data));
          self.postMessage({fixtureEvent: 'response-held'});
        } else super.postMessage(data);
      }
      addEventListener(type, listener) {
        super.addEventListener(type, event => {
          if (event.data.kind === 'fixture-barrier') {
            self.postMessage({fixtureEvent: 'broadcast-barrier'});
          } else if (self.fixture.holdSharedRequests && event.data.kind === 'request') {
            self.postMessage({fixtureEvent: 'forwarded'});
          } else listener(event);
        });
      }
    };
    const nativeFetch = self.fetch.bind(self);
    self.fetch = (url, options) => {
      if (String(url) === self.fixture.wasmUrl) {
        self.fixture.wasmFetches++;
        if (self.fixture.wasmFetches <= self.fixture.wasmFetchFailures) {
          return Promise.reject(new TypeError('fixture wasm fetch failed'));
        }
      }
      return nativeFetch(url, options);
    };
    // Emscripten falls back from streaming fetch to fetch, then to synchronous XHR.
    const NativeXHR = self.XMLHttpRequest;
    self.XMLHttpRequest = class extends NativeXHR {
      open(method, url, ...args) {
        this.fixtureUrl = String(url);
        return super.open(method, url, ...args);
      }
      send(...args) {
        if (this.fixtureUrl === self.fixture.wasmUrl && self.fixture.wasmXhrFailures > 0) {
          self.fixture.wasmXhrFailures--;
          throw new TypeError('fixture wasm XHR failed');
        }
        return super.send(...args);
      }
    };
  `;
  const epilogue = `
    const handler = self.onmessage;
    self.onmessage = event => {
      const data = event.data;
      if (data.fixtureConfig) {
        Object.assign(self.fixture, data.fixtureConfig);
        self.postMessage({fixtureEvent: 'configured'});
      } else if (data.fixtureReleaseImport) {
        self.fixture.releaseImport();
      } else if (data.fixtureReleaseResponses) {
        self.fixture.releaseResponses();
      } else if (data.fixtureReleaseFactory) {
        self.fixture.releaseFactory();
      } else if (data.fixtureReleasePool) {
        self.fixture.releasePool();
      } else if (data.fixtureStats) {
        self.postMessage({fixtureEvent: 'stats', imports: self.fixture.imports,
          factories: self.fixture.factories, pools: self.fixture.pools, wasmFetches: self.fixture.wasmFetches, writes: self.fixture.writes});
      } else handler(event);
    };
  `;
  const workerUrl = URL.createObjectURL(new Blob([prelude, source, epilogue], {type: 'text/javascript'}));
  const worker = new Worker(workerUrl, {type: 'module'});
  URL.revokeObjectURL(workerUrl);
  const queued = [];
  const waiting = [];
  const accept = data => {
    const index = waiting.findIndex(w => w.matches(data));
    if (index >= 0) waiting.splice(index, 1)[0].resolve(data);
    else queued.push(data);
  };
  worker.onmessage = event => accept(event.data);
  const channel = new MessageChannel();
  channel.port1.onmessage = event => accept(event.data);
  worker.postMessage({__opfsControlPort: channel.port2}, [channel.port2]);
  worker.postMessage({__opfsInit: {mode, sqlite3Url: moduleUrl + '#original', wasmUrl: options.wasmUrl || 'unused'}});
  const next = matches => {
    const index = queued.findIndex(matches);
    if (index >= 0) return Promise.resolve(queued.splice(index, 1)[0]);
    return new Promise(resolve => waiting.push({matches, resolve}));
  };
  let id = 0;
  const request = data => {
    const requestId = ++id;
    worker.postMessage({id: requestId, data});
    return next(data => data.id === requestId);
  };
  return {
    event: name => next(data => data.fixtureEvent === name),
    control: name => next(data => data[name] !== undefined),
    open() { return request({cmd: 'open', fileName: 'fixture.db'}); },
    async prepareWrite() {
      const opened = await request({cmd: 'open', fileName: 'fixture.db'});
      const prepared = await request({cmd: 'prepare', databaseId: opened.data.databaseId,
        sql: 'INSERT INTO fixture VALUES (1)'});
      return prepared.data.statementId;
    },
    write(statementId) { return request({cmd: 'step', statementId, bindings: []}); },
    async staleFailure() {
      const channel = new BroadcastChannel('sqldelight-androidx-opfs');
      channel.postMessage({kind: 'leader-init-failed', leaderId: 'stale-candidate', error: 'stale failure'});
      // BroadcastChannel preserves this sender's order, so this proves the failure was delivered.
      channel.postMessage({kind: 'fixture-barrier'});
      await next(data => data.fixtureEvent === 'broadcast-barrier');
      channel.close();
    },
    pause() { worker.postMessage({__opfsPause: true}); },
    resume() { worker.postMessage({__opfsResume: true}); },
    close() { worker.postMessage({__opfsClose: true}); },
    releaseImport() { worker.postMessage({fixtureReleaseImport: true}); },
    releaseResponses() { worker.postMessage({fixtureReleaseResponses: true}); },
    releaseFactory() { worker.postMessage({fixtureReleaseFactory: true}); },
    releasePool() { worker.postMessage({fixtureReleasePool: true}); },
    async configure(config) {
      worker.postMessage({fixtureConfig: config});
      await next(data => data.fixtureEvent === 'configured');
    },
    async stats() {
      worker.postMessage({fixtureStats: true});
      return next(data => data.fixtureEvent === 'stats');
    },
    dispose() {
      worker.terminate();
      channel.port1.close();
      URL.revokeObjectURL(moduleUrl);
    }
  };
}
