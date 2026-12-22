use crate::host::{HostCapabilities, NoCapabilities};
use crate::pool::EngineLease;
use rquickjs::{Context, Ctx, Function, Promise, Runtime};
use serde_json::{json, Value};
use std::cell::RefCell;
use std::rc::Rc;
use std::time::{Duration, Instant};
use thiserror::Error;
use tokio_util::sync::CancellationToken;

const RUNTIME_JS: &str = include_str!("../../../plugins/runtime/aurora_runtime.js");
const INSPECT_MEM_LIMIT: usize = 96 * 1024 * 1024;
const ACTIVE_MEM_LIMIT: usize = 384 * 1024 * 1024;
const MAX_STACK_SIZE: usize = 2 * 1024 * 1024;

#[derive(Debug, Clone, Error)]
pub enum RuntimeError {
    #[error("CANCELLED")]
    Cancelled,
    #[error("TIMEOUT")]
    Timeout,
    #[error("BLOCKED")]
    Blocked,
    #[error("CONFIG")]
    Config,
    #[error("UNSUPPORTED")]
    Unsupported,
    #[error("NETWORK")]
    Network,
    #[error("CLOUDFLARE")]
    Cloudflare(String),
    #[error("PARSE")]
    Script(String),
    #[error("INTERNAL")]
    Internal,
}

#[derive(Clone)]
pub struct InvocationBudget {
    cancel: CancellationToken,
    deadline: Instant,
}

impl InvocationBudget {
    pub fn new(timeout: Duration) -> Self {
        Self {
            cancel: CancellationToken::new(),
            deadline: Instant::now() + timeout,
        }
    }

    pub fn child(timeout: Duration, parent: &CancellationToken) -> Self {
        Self {
            cancel: parent.child_token(),
            deadline: Instant::now() + timeout,
        }
    }

    pub fn cancel_token(&self) -> &CancellationToken {
        &self.cancel
    }

    pub fn cancel(&self) {
        self.cancel.cancel();
    }

    pub fn check(&self) -> Result<(), RuntimeError> {
        if self.cancel.is_cancelled() {
            Err(RuntimeError::Cancelled)
        } else if Instant::now() >= self.deadline {
            Err(RuntimeError::Timeout)
        } else {
            Ok(())
        }
    }

    pub fn remaining(&self) -> Duration {
        self.deadline.saturating_duration_since(Instant::now())
    }
}

pub struct SourceRuntime {
    _lease: EngineLease,
    runtime: Runtime,
    context: Context,
    active_budget: Rc<RefCell<InvocationBudget>>,
    manifest: Value,
}

impl SourceRuntime {
    /// Offline zero-network manifest inspection inside a 96 MiB QuickJS sandbox.
    pub fn inspect_script(
        expected_key: Option<&str>,
        script: &str,
        budget: InvocationBudget,
    ) -> Result<Value, RuntimeError> {
        let rt = Self::create_inner(
            expected_key,
            script,
            &json!({}),
            Rc::new(NoCapabilities),
            budget,
            false,
        )?;
        Ok(rt.manifest.clone())
    }

    /// Opens an initialized plugin instance inside a 384 MiB QuickJS sandbox.
    pub fn open(
        key: &str,
        script: &str,
        settings: &Value,
        caps: Rc<dyn HostCapabilities>,
        budget: InvocationBudget,
    ) -> Result<Self, RuntimeError> {
        Self::create_inner(Some(key), script, settings, caps, budget, true)
    }

    pub fn manifest(&self) -> &Value {
        &self.manifest
    }

    fn create_inner(
        expected_key: Option<&str>,
        script: &str,
        settings: &Value,
        caps: Rc<dyn HostCapabilities>,
        budget: InvocationBudget,
        run_setup: bool,
    ) -> Result<Self, RuntimeError> {
        if let Some(k) = expected_key {
            if !aurora_domain::is_valid_plugin_key(k) {
                return Err(RuntimeError::Config);
            }
        }
        let lease = EngineLease::acquire(&budget)?;
        let runtime = Runtime::new().map_err(|_| RuntimeError::Internal)?;
        runtime.set_memory_limit(if run_setup {
            ACTIVE_MEM_LIMIT
        } else {
            INSPECT_MEM_LIMIT
        });
        runtime.set_max_stack_size(MAX_STACK_SIZE);

        let active_budget = Rc::new(RefCell::new(budget));
        let int_budget = active_budget.clone();
        runtime.set_interrupt_handler(Some(Box::new(move || int_budget.borrow().check().is_err())));

        let context = Context::full(&runtime).map_err(|_| RuntimeError::Internal)?;
        let host_budget = active_budget.clone();
        let manifest_json: String = context
            .with(|ctx| -> rquickjs::Result<String> {
                let global = ctx.globals();
                let bridge = move |op: String, args_raw: String| -> String {
                    let b = host_budget.borrow().clone();
                    if let Err(err) = b.check() {
                        return json!({"ok": false, "code": err.to_string(), "message": err.to_string()}).to_string();
                    }
                    let parsed_args: Value = match serde_json::from_str(&args_raw) {
                        Ok(v) => v,
                        Err(_) => {
                            return json!({"ok": false, "code": "CONFIG", "message": "Invalid JSON args"}).to_string();
                        }
                    };
                    match caps.call(&op, &parsed_args, &b) {
                        Ok(val) => json!({"ok": true, "value": val}).to_string(),
                        Err(RuntimeError::Cloudflare(url)) => {
                            json!({"ok": false, "code": "CLOUDFLARE", "message": "需要完成站点安全验证", "url": url}).to_string()
                        }
                        Err(err) => {
                            json!({"ok": false, "code": err.to_string(), "message": err.to_string()}).to_string()
                        }
                    }
                };
                global.set("auroraHostCall", Function::new(ctx.clone(), bridge)?)?;
                ctx.eval::<(), _>(RUNTIME_JS)?;
                ctx.eval::<(), _>(script)?;

                let key_arg = expected_key.unwrap_or("").to_owned();
                if run_setup {
                    let setup_fn: Function = ctx.eval(
                        "(key, settingsJson) => Aurora.setup(key, JSON.stringify({settings: JSON.parse(settingsJson)})).then(m => JSON.stringify(m))",
                    )?;
                    let promise: Promise = setup_fn.call((key_arg, settings.to_string()))?;
                    settle_promise(&ctx, promise, &active_budget.borrow())
                } else {
                    let manifest_fn: Function = ctx.eval(
                        "(key) => JSON.stringify(Aurora.manifest(key || undefined))",
                    )?;
                    manifest_fn.call((key_arg,))
                }
            })
            .map_err(|e| {
                if active_budget.borrow().check().is_err() {
                    active_budget.borrow().check().unwrap_err()
                } else {
                    RuntimeError::Script(e.to_string())
                }
            })?;

        let manifest: Value = serde_json::from_str(&manifest_json)
            .map_err(|e| RuntimeError::Script(e.to_string()))?;
        Ok(Self {
            _lease: lease,
            runtime,
            context,
            active_budget,
            manifest,
        })
    }

    pub fn invoke(
        &self,
        method: &str,
        args: &[Value],
        budget: InvocationBudget,
    ) -> Result<Value, RuntimeError> {
        *self.active_budget.borrow_mut() = budget.clone();
        let args_json = serde_json::to_string(args).map_err(|_| RuntimeError::Config)?;
        let raw: String = self
            .context
            .with(|ctx| -> rquickjs::Result<String> {
                let fn_call: Function =
                    ctx.eval("(method, argsJson) => Aurora.invoke(method, argsJson)")?;
                let promise: Promise = fn_call.call((method.to_owned(), args_json))?;
                settle_promise(&ctx, promise, &budget)
            })
            .map_err(|e| {
                budget
                    .check()
                    .err()
                    .unwrap_or_else(|| RuntimeError::Script(e.to_string()))
            })?;
        serde_json::from_str(&raw).map_err(|e| RuntimeError::Script(e.to_string()))
    }
}

fn settle_promise<'js>(
    ctx: &Ctx<'js>,
    promise: Promise<'js>,
    budget: &InvocationBudget,
) -> rquickjs::Result<String> {
    loop {
        if budget.check().is_err() {
            return Err(rquickjs::Error::WouldBlock);
        }
        if ctx.execute_pending_job() {
            continue;
        }
        if let Some(res) = promise.result() {
            return res;
        }
        std::thread::sleep(Duration::from_millis(2));
    }
}

// Keep `runtime` referenced explicitly for clarity on drop order (context drops before runtime).
impl Drop for SourceRuntime {
    fn drop(&mut self) {
        let _ = &self.runtime;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const SAMPLE_PLUGIN: &str = r#"
    Aurora.register({
      key: 'sample_comic',
      name: 'Sample Comic',
      version: '1.0.0',
      minAppVersion: '2.19.0',
      type: 'comic',
      category: 'doujin',
      homepage: 'https://example.com',
      domains: ['example.com'],
      feeds: [{ key: 'latest', label: '最新' }],
      async feed(key, opts) {
        const doc = Aurora.html.parse('<div class="card"><a href="/g/42">Demo Title</a><span>1.2万</span></div>');
        const link = doc.querySelector('.card > a');
        return {
          items: [{ id: '42', title: Aurora.html.text(link), views: Aurora.utils.parseCount('1.2万') }],
          hasNext: false
        };
      }
    });
    "#;

    #[test]
    fn offline_inspect_extracts_manifest_and_blocks_network() {
        let manifest = SourceRuntime::inspect_script(
            Some("sample_comic"),
            SAMPLE_PLUGIN,
            InvocationBudget::new(Duration::from_secs(5)),
        )
        .unwrap();
        assert_eq!(manifest["key"], "sample_comic");
        assert_eq!(manifest["capabilities"]["feed"], true);
        assert_eq!(manifest["capabilities"]["videos"], false);

        let evil = r#"
        Aurora.register({
          key: 'evil_net', name: 'Evil', version: '1.0.0', minAppVersion: '2.19.0',
          type: 'comic', category: 'doujin', homepage: 'https://example.com',
          async init() { await this.http.text('https://example.com'); }
        });
        "#;
        let rt = SourceRuntime::open(
            "evil_net",
            evil,
            &json!({}),
            Rc::new(NoCapabilities),
            InvocationBudget::new(Duration::from_secs(5)),
        );
        assert!(rt.is_err());
    }

    #[test]
    fn runtime_executes_html_parser_and_crypto_bridge() {
        let rt = SourceRuntime::open(
            "sample_comic",
            SAMPLE_PLUGIN,
            &json!({}),
            Rc::new(NoCapabilities),
            InvocationBudget::new(Duration::from_secs(5)),
        )
        .unwrap();
        let res = rt
            .invoke(
                "feed",
                &[json!("latest"), json!({"page": 1})],
                InvocationBudget::new(Duration::from_secs(5)),
            )
            .unwrap();
        assert_eq!(res["ok"], true);
        assert_eq!(res["value"]["items"][0]["title"], "Demo Title");
        assert_eq!(res["value"]["items"][0]["views"], 12000);
    }

    #[test]
    fn interrupt_handler_stops_infinite_loop() {
        let loop_script = "while (true) {}";
        let res = SourceRuntime::inspect_script(
            Some("looper"),
            loop_script,
            InvocationBudget::new(Duration::from_millis(80)),
        );
        assert!(matches!(res, Err(RuntimeError::Timeout)));
    }

    #[test]
    fn inspects_all_bundled_plugins_and_polyfills_in_quickjs() {
        let base = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../plugins");
        let mut count = 0usize;
        let mut seen = std::collections::BTreeSet::new();
        for ch in ["sources", "metadata", "reverse-search"] {
            let dir = base.join(ch);
            let mut entries: Vec<_> = std::fs::read_dir(&dir)
                .unwrap_or_else(|e| panic!("missing {dir:?}: {e}"))
                .filter_map(|e| e.ok())
                .map(|e| e.path())
                .filter(|p| p.extension().and_then(|s| s.to_str()) == Some("js"))
                .collect();
            entries.sort();
            for path in entries {
                let script = std::fs::read_to_string(&path).unwrap();
                let manifest = SourceRuntime::inspect_script(
                    None,
                    &script,
                    InvocationBudget::new(Duration::from_secs(5)),
                )
                .unwrap_or_else(|e| panic!("QuickJS inspect failed for {path:?}: {e:?}"));
                let key = manifest["key"].as_str().expect("missing key").to_owned();
                assert!(seen.insert(key.clone()), "duplicate key {key}");
                count += 1;
            }
        }
        assert!(count >= 45, "expected full catalog of plugins, got {count}");

        // Verify URL + URLSearchParams + btoa/atob polyfills directly inside QuickJS
        let probe = r#"
        (function () {
          var u = new URL("/search/?q=1", "https://www.wnacg.com");
          u.searchParams.append("p", "2");
          if (u.href !== "https://www.wnacg.com/search/?q=1&p=2") throw new Error("bad href: " + u.href);
          var enc = btoa("aurora");
          if (atob(enc) !== "aurora") throw new Error("bad b64: " + enc);
          Aurora.register({
            key: "url_check", name: "URL Check", version: "1.0.0", minAppVersion: "2.19.0",
            type: "comic", category: "doujin", homepage: u.origin, domains: ["www.wnacg.com"],
            async feed() { return { items: [], hasNext: false }; }
          });
        })();
        "#;
        let m = SourceRuntime::inspect_script(
            Some("url_check"),
            probe,
            InvocationBudget::new(Duration::from_secs(5)),
        )
        .expect("URL/base64 polyfill test failed inside QuickJS");
        assert_eq!(m["homepage"].as_str(), Some("https://www.wnacg.com"));
    }

    #[test]
    fn nested_update_subscriptions_check_binds_active_instance() {
        let script = r#"
        (function () {
          var def = {
            key: 'sub_demo',
            name: 'Sub Demo',
            version: '1.0.0',
            minAppVersion: '2.20.0',
            type: 'comic',
            category: 'gallery',
            homepage: 'https://example.com',
            domains: ['example.com'],
            async search(opts) {
              return { items: [{ id: 'p1', title: 'Cat #' + opts.keyword }], hasNext: false };
            }
          };
          Aurora.enableUpdateSubscriptions(def, {
            dimensions: [{ key: 'search', label: '搜索', hint: '' }]
          });
          Aurora.register(def);
        })();
        "#;
        let rt = SourceRuntime::open(
            "sub_demo",
            script,
            &json!({}),
            Rc::new(NoCapabilities),
            InvocationBudget::new(Duration::from_secs(5)),
        )
        .unwrap();
        let res = rt
            .invoke(
                "updateSubscriptions.check",
                &[json!({ "dimension": "search", "target": "cat" }), json!({ "cursor": "" })],
                InvocationBudget::new(Duration::from_secs(5)),
            )
            .unwrap();
        assert_eq!(res["ok"], true, "unexpected error: {res}");
        assert_eq!(res["value"]["items"][0]["id"], "p1");
        assert_eq!(res["value"]["items"][0]["title"], "Cat #cat");
    }
}
