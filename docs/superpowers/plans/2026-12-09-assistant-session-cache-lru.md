# Assistant 会话缓存 v3（恢复竞态修复 + LRU 上限）Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 修复助手 tab 恢复会话时 `changeSessionId` 未就绪的竞态（改为轮询等待），并给 localStorage 会话缓存加上「每 profile 最近 N 个文档」的 LRU 上限（默认 20，`PENPOT_X_FRONT_SESSION_CACHE_MAX_FILES` 可配）。

**Architecture:** 决策逻辑全部沉到协议层 `app.util.embed.assistant`（纯函数 + 可注入 IO，node 可单测）；组件层 `sidebar/assistant.cljs` 只做薄接线；配置经既有 x-front 链路（env → nginx-entrypoint.sh → config.js → app.config）。

**Tech Stack:** ClojureScript（shadow-cljs + cljs.test，容器内编译运行）、bash（entrypoint）、YAML 注释（compose）。

**Spec:** `docs/superpowers/specs/2026-12-09-assistant-session-cache-lru-design.md`

**分支/工作区:** 当前分支 `develop_20261209`（v3 已有工作已 cherry-pick 至此；用户约定主工作树、不用 worktree）。

**测试运行方式（全程容器内）:** frontend CLJS 测试必须在 devenv 容器内跑（宿主工具链会坏，见 `.serena/memories/frontend/testing.md`）。容器名 `penpot-devenv-ws0-main`，仓库挂载在 `/home/penpot/penpot`。每个 TDD 循环：

```bash
docker exec penpot-devenv-ws0-main bash -lc 'cd /home/penpot/penpot/frontend && pnpm run build:test && node target/tests/test.js --focus frontend-tests.util-embed-assistant-test 2>&1 | tee /tmp/assistant-test.log'
```

判读：不要 pipe tail/head；看 tee 出的 `/tmp/assistant-test.log` 里 `Ran N tests containing M assertions. X failures, Y errors` 汇总行；`grep -vE "^  ▸ |^$"` 隔离真实失败。单测变量级 focus：`--focus frontend-tests.util-embed-assistant-test/<var-kebab-name>`。若 `build:test` 因网络问题失败且此前已成功构建过，可先 `node target/tests/test.js` 直跑旧构建（但改码后必须重编译才算数）。

**括号安全:** 对 `.cljs` 的任何 Edit 若破坏分隔符，先跑 `bb tools/paren-repair.bb <file>`（或容器内等价物）再 lint——分隔符错误会让 lint/编译输出极具误导性。

**提交纪律:** 每个任务一个 commit；subject `:emoji: Imperative ≤70 chars` 无句号；`git commit -s`；trailer `AI-assisted-by: GLM-5.3-Flash` 与 `Co-Authored-By: Claude Code <noreply@anthropic.com>`；绝不 push。

## 文件结构

| 文件 | 动作 | 职责 |
|---|---|---|
| `frontend/src/app/util/embed/assistant.cljs` | 修改 | 存储格式（JSON `{sid,ts}`）、LRU 淘汰、`start-restore-wait!`、纯函数（全部可单测） |
| `frontend/test/frontend_tests/util_embed_assistant_test.cljs` | 修改 | 新增/更新单测（fake storage 升级 + 新 deftest） |
| `frontend/src/app/config.cljs` | 修改 | `x-front-session-cache-max-files` def |
| `frontend/resources/config.js` | 修改 | 注释块（可覆盖默认值的说明） |
| `frontend/src/app/main/ui/workspace/sidebar/assistant.cljs` | 修改 | restore 轮询接线、save/touch 调用点、cleanup、docstring |
| `docker/images/files/nginx-entrypoint.sh` | 修改 | 追加数字型赋值（正整数校验） |
| `docker/images/docker-compose.yaml` | 修改 | 注释示例 |
| `docker/images/files/config.js` | 修改 | 运维侧 config.js 注释块 + 默认行 20（Task 5 审查补充） |
| `docs/UI/agent-intergration-v2-postMessage-event.md` | 修改 | env 清单行（Task 7） |

不改 runner（新变量加在既有 ns）；不加 UI/i18n；不动 SDK 协议。

---

### Task 1: `parse-stored-entry` + `sanitize-max-files` + `default-max-files`（纯函数）

**Files:**
- Modify: `frontend/src/app/util/embed/assistant.cljs`（插在 `resolve-session-storage` 之后、`load-saved-session-id` 之前——helpers 必须先于调用者）
- Test: `frontend/test/frontend_tests/util_embed_assistant_test.cljs`（在 `saved-session-id-throwing-storage-is-contained` deftest 之后、`(t/deftest parse-sdk-timestamp-units` 之前插入）

- [ ] **Step 1: 写失败测试**

在测试文件中，以 `(t/deftest parse-sdk-timestamp-units` 行为锚点，在其前插入：

```clojure
;; --- parse-stored-entry / sanitize-max-files ------------------------------

(t/deftest parse-stored-entry-reads-the-json-format
  (t/is (= {:sid "s1" :ts 1765000000000}
           (assistant/parse-stored-entry "{\"sid\":\"s1\",\"ts\":1765000000000}"))))

(t/deftest parse-stored-entry-reads-legacy-plain-strings
  (t/is (= {:sid "legacy-session" :ts 0}
           (assistant/parse-stored-entry "legacy-session"))))

(t/deftest parse-stored-entry-sorts-values-into-v3-corrupt-and-legacy
  (t/is (nil? (assistant/parse-stored-entry nil)))
  (t/is (nil? (assistant/parse-stored-entry "")))
  (t/is (nil? (assistant/parse-stored-entry "   ")))
  ;; JSON that parses but carries no usable sid/ts is corrupt
  (t/is (nil? (assistant/parse-stored-entry "{\"other\":1}")))
  (t/is (nil? (assistant/parse-stored-entry "{\"sid\":\"s1\"}")))
  (t/is (nil? (assistant/parse-stored-entry "{\"sid\":\"s1\",\"ts\":0}")))
  (t/is (nil? (assistant/parse-stored-entry "{\"sid\":\"\",\"ts\":5}")))
  (t/is (nil? (assistant/parse-stored-entry "{\"sid\":\" \",\"ts\":5}")))
  (t/is (nil? (assistant/parse-stored-entry 42)))
  (t/is (nil? (assistant/parse-stored-entry "{\"sid\":\"s1\",\"ts\":\"5\"}")))
  (t/is (nil? (assistant/parse-stored-entry "{\"sid\":123,\"ts\":5}")))
  ;; every other non-blank string is a ts-0 legacy entry: v2 plain
  ;; strings restore once, junk/truncated JSON evicts first and
  ;; self-clears on a failed restore
  (t/is (= {:sid "[1,2]" :ts 0} (assistant/parse-stored-entry "[1,2]")))
  (t/is (= {:sid "123" :ts 0} (assistant/parse-stored-entry "123")))
  (t/is (= {:sid "null" :ts 0} (assistant/parse-stored-entry "null")))
  (t/is (= {:sid "true" :ts 0} (assistant/parse-stored-entry "true")))
  (t/is (= {:sid "{\"sid\":\"s1\",\"ts\":12" :ts 0}
           (assistant/parse-stored-entry "{\"sid\":\"s1\",\"ts\":12"))))

(t/deftest sanitize-max-files-falls-back-to-the-default
  (t/is (= 20 (assistant/sanitize-max-files nil)))
  (t/is (= 20 (assistant/sanitize-max-files 0)))
  (t/is (= 20 (assistant/sanitize-max-files -3)))
  (t/is (= 20 (assistant/sanitize-max-files "20")))
  (t/is (= 20 (assistant/sanitize-max-files 2.5)))
  (t/is (= 1 (assistant/sanitize-max-files 1)))
  (t/is (= 30 (assistant/sanitize-max-files 30))))

```

- [ ] **Step 2: 跑测试确认失败**

Run: 上面「测试运行方式」命令。
Expected: FAIL/ERROR——`parse-stored-entry`、`sanitize-max-files` 为未知 var（shadow 编译 warning + 运行时 `Cannot read properties of undefined` 类错误），汇总行非 `0 failures, 0 errors`。

- [ ] **Step 3: 最小实现**

在 `app/util/embed/assistant.cljs` 中，插在 `load-saved-session-id` 定义**之前**（helpers 必须先于调用者，否则 clj-kondo 报前向引用——即紧随 `resolve-session-storage` 之后）：

```
(defn load-saved-session-id
  "Returns the remembered session id for the (profile, file) pair, or
```

在该定义前插入：

```clojure
(def default-max-files
  "The session cache keeps at most this many distinct files' last
  sessions per profile when no other bound is configured. Contract
  anchor: unit tested."
  20)

(defn sanitize-max-files
  "Normalizes a configured cache bound into a usable positive integer:
  nil, non integers and non positive values fall back to
  `default-max-files`, everything else passes through. Public so the
  fallback contract stays unit-testable; every save consumer runs its
  configured bound through this."
  [value]
  (if (pos-int? value)
    value
    default-max-files))

(defn parse-stored-entry
  "Parses a raw session-storage value into `{:sid string :ts positive
  number}` or nil when unusable. The v3 format is a JSON object with
  the fixed keys `sid` and `ts`; a value that parses as a JSON object
  but does not carry a non-blank string sid and a positive ts is
  corrupt and yields nil (the next save overwrites it). Anything that
  does not parse as a JSON object — the v2 plain session-id strings —
  is read as the legacy `{:sid raw :ts 0}` shape so an upgrade keeps
  restoring, and the zero timestamp makes legacy entries evicted
  first. Public so the exact contracts stay unit-testable."
  [raw]
  (when (and (string? raw) (not (str/blank? raw)))
    (let [parsed (try (js/JSON.parse raw) (catch :default _ nil))]
      (if (object? parsed)
        (let [sid (obj/get parsed "sid")
              ts  (obj/get parsed "ts")]
          (if (and (string? sid)
                   (not (str/blank? sid))
                   (number? ts)
                   (pos? ts))
            {:sid sid :ts ts}
            ;; a JSON object without a usable sid/ts is corrupt, not
            ;; legacy: the next save overwrites it
            nil))
        ;; anything else — the v2 plain session-id strings, junk like
        ;; arrays, scalars or truncated JSON — restores as a ts-0
        ;; legacy entry, evicted first and self-clearing on restore
        {:sid raw :ts 0}))))

```

（依赖的 `str`（cuerdas）、`obj` 均已在 ns require 中，无需新增 require。）

- [ ] **Step 4: 跑测试确认通过**

Run: 同 Step 2。
Expected: PASS——汇总行 `0 failures, 0 errors`（本 ns 其余既有测试同样全绿）。

- [ ] **Step 5: 提交**

```bash
git add frontend/src/app/util/embed/assistant.cljs frontend/test/frontend_tests/util_embed_assistant_test.cljs
git commit -s -m ":sparkles: Add session storage entry parsing and bound sanitizing

Pure helpers for the v3 assistant session cache: parse-stored-entry
reads the JSON {sid, ts} format, falls back to the v2 plain-string
values as ts-0 legacy entries, and rejects corrupt ones; the cache
bound is sanitized against the default-max-files contract anchor.

AI-assisted-by: GLM-5.3-Flash
Co-Authored-By: Claude Code <noreply@anthropic.com>"
```

---

### Task 2: 存储格式升级——save/load JSON 化 + `touch-session-id!` + fake storage 升级

> 注：本任务最终还包括三个审查 follow-up 补充测试与 docstring 扩充（legacy 原地转
> JSON / touch 不增删键 / throwing 容错 + 真触达断言，commit `9cf1064f52` +
> `e1928ca81b8`），不在下方 Step 清单内。下方样例未逐字跟踪 follow-up 演进
> （如 touch 的最终 docstring 与 throwing-reached 断言），**以 HEAD 代码为准**。

**Files:**
- Modify: `frontend/src/app/util/embed/assistant.cljs`（替换 `load-saved-session-id` 与 `save-session-id!`，在 `clear-saved-session-id!` 后新增 `touch-session-id!`；本任务 `save` 尚不淘汰，`:max-files` 下个任务加）
- Test: `frontend/test/frontend_tests/util_embed_assistant_test.cljs`（升级 `fake-local-storage`；三处既有 save 调用改 opts 形式；新增 5 个 deftest）

- [ ] **Step 1: 升级 fake storage + 更新既有测试 + 写失败测试**

**1a.** 用下面整段替换现有 `fake-local-storage`（原实现是 atom 包装对象，`Object.keys` 枚举不到存储键；新实现是普通 JS 对象、方法非枚举——与真 localStorage 的枚举合同一致，Task 3 的键枚举靠它）：

```clojure
(defn- fake-local-storage
  "The localStorage surface the session memory needs, backed by a
  plain JS object: stored keys are enumerable own properties (the
  Object.keys contract the eviction scan relies on, same as the real
  localStorage) while the methods are defined non-enumerable; also
  able to throw on every method for the containment tests."
  [& {:keys [throwing]}]
  (let [store  #js {}
        method (fn [name f]
                 (js/Object.defineProperty store name
                                           #js {:value f :enumerable false
                                                :writable true :configurable true}))]
    (method "setItem" (fn [k v]
                        (when throwing (throw (js/Error. "boom")))
                        (unchecked-set store k v)))
    (method "getItem" (fn [k]
                        (when throwing (throw (js/Error. "boom")))
                        (unchecked-get store k)))
    (method "removeItem" (fn [k]
                           (when throwing (throw (js/Error. "boom")))
                           (js-delete store k)))
    store))
```

**1b.** 三处既有调用改 opts 形式（v2 的第 4 位置参数 storage → opts map）：

在 `saved-session-id-roundtrip` 中：
```clojure
;; 旧: (assistant/save-session-id! "p1" "f1" "s1" storage)
;; 新:
(assistant/save-session-id! "p1" "f1" "s1" {:storage storage})
```
在 `saved-session-id-nil-storage-is-a-no-op` 中：
```clojure
;; 旧: (t/is (nil? (assistant/save-session-id! "p" "f" "s" nil)))
;; 新:
(t/is (nil? (assistant/save-session-id! "p" "f" "s" {:storage nil})))
```
在 `saved-session-id-throwing-storage-is-contained` 中：
```clojure
;; 旧: (t/is (nil? (assistant/save-session-id! "p" "f" "s" storage)))
;; 新:
(t/is (nil? (assistant/save-session-id! "p" "f" "s" {:storage storage})))
```

（`load-saved-session-id` / `clear-saved-session-id!` 的位置 storage 3 元 arity 保持不变，这些测试不动。）

**1c.** 在 `saved-session-id-throwing-storage-is-contained` 之后（Task 1 插入的块之前或之后均可，建议紧随其后）新增：

```clojure
(t/deftest save-session-id-writes-the-json-format
  (let [storage (fake-local-storage)
        before  (.now js/Date)]
    (assistant/save-session-id! "p1" "f1" "s1" {:storage storage})
    (let [entry (assistant/parse-stored-entry
                 (.getItem storage "penpot-assistant-session:p1:f1"))]
      (t/is (= {:sid "s1"} (select-keys entry [:sid])))
      (t/is (>= (:ts entry) before) "the entry carries a fresh timestamp"))))

(t/deftest save-session-id-ignores-blank-session-ids
  (let [storage (fake-local-storage)]
    (assistant/save-session-id! "p1" "f1" "" {:storage storage})
    (assistant/save-session-id! "p1" "f1" nil {:storage storage})
    (t/is (nil? (.getItem storage "penpot-assistant-session:p1:f1"))
          "nothing was written")))

(t/deftest load-saved-session-id-reads-legacy-values
  (let [storage (fake-local-storage)]
    (.setItem storage "penpot-assistant-session:p1:f1" "legacy-sid")
    (t/is (= "legacy-sid" (assistant/load-saved-session-id "p1" "f1" storage)))))

(t/deftest touch-session-id-refreshes-an-existing-entry
  (let [storage (fake-local-storage)]
    (.setItem storage "penpot-assistant-session:p1:f1"
              (js/JSON.stringify #js {"sid" "s1" "ts" 1}))
    (let [after (+ (.now js/Date) 5000)]
      (assistant/touch-session-id! "p1" "f1" {:storage storage})
      (let [entry (assistant/parse-stored-entry
                   (.getItem storage "penpot-assistant-session:p1:f1"))]
        (t/is (= "s1" (:sid entry)) "the sid is kept")
        (t/is (>= (:ts entry) after) "the ts jumped to now")))))

(t/deftest touch-session-id-is-a-no-op-without-an-entry
  (let [storage (fake-local-storage)]
    (assistant/touch-session-id! "p1" "f1" {:storage storage})
    (t/is (nil? (.getItem storage "penpot-assistant-session:p1:f1"))
          "no key was created")))

```

**1d.** 顺带修两处 Task 1 质量审查遗留（同文件、同 commit）：

- `assistant.cljs` 的 `parse-stored-entry` raw 守卫由 `(pos? (count (str/trim raw)))` 改为 `(not (str/blank? raw))`（与 sid 检查同用 blank 语义，奇异空白统一拒绝）；
- `parse-stored-entry-sorts-values-into-v3-corrupt-and-legacy` 追加两条类型钉死断言：

```clojure
  (t/is (nil? (assistant/parse-stored-entry "{\"sid\":\"s1\",\"ts\":\"5\"}")))
  (t/is (nil? (assistant/parse-stored-entry "{\"sid\":123,\"ts\":5}")))
```

- [ ] **Step 2: 跑测试确认失败**

Run: 测试命令。
Expected: FAIL——`save-session-id-writes-the-json-format` 失败（旧 save 写纯字符串，ts 为 0 小于 before）；两个 `touch-session-id-*` ERROR（未知 var）；既有 roundtrip 因 opts 改动先红（save 的 4 元位置参数把 opts map 当 storage 用，写不进去）。汇总非 0 failures。

- [ ] **Step 3: 实现**

**3a.** 整体替换 `load-saved-session-id`（旧实现 3 元读字符串）：

```clojure
(defn load-saved-session-id
  "Returns the remembered session id for the (profile, file) pair, or
  nil when nothing (or nothing usable) is stored. Reads both the v3
  JSON format and the v2 plain string format (parse-stored-entry).
  `storage` is injectable for tests and defaults to the window
  localStorage."
  ([profile-id file-id]
   (load-saved-session-id profile-id file-id (resolve-session-storage)))
  ([profile-id file-id storage]
   (when (some? storage)
     (try (:sid (parse-stored-entry
                 (.getItem storage (session-storage-key profile-id file-id))))
          (catch :default _ nil)))))
```

**3b.** 整体替换 `save-session-id!`（在其上方紧邻处加私有 `encode-stored-entry`）：

```clojure
(defn- encode-stored-entry
  "Encodes `{:sid :ts}` into the v3 JSON storage value."
  [{:keys [sid ts]}]
  (js/JSON.stringify #js {"sid" sid "ts" ts}))

(defn save-session-id!
  "Remembers `session-id` as the current session of the (profile, file)
  pair, as a JSON entry carrying a fresh timestamp. Blank and non
  string ids are ignored. Never throws: a quota or privacy failure
  only loses the memory, the live session is unaffected. The optional
  opts map carries `:storage` (defaults to the window localStorage);
  it grows a `:max-files` bound in the next step."
  ([profile-id file-id session-id]
   (save-session-id! profile-id file-id session-id {}))
  ([profile-id file-id session-id {:keys [storage]
                                   :or {storage (resolve-session-storage)}}]
   (when (and (some? storage)
              (string? session-id)
              (not (str/blank? session-id)))
     (try (.setItem storage
                    (session-storage-key profile-id file-id)
                    (encode-stored-entry {:sid session-id :ts (js/Date.now)}))
          (catch :default _ nil)))))
```

**3c.** 在 `clear-saved-session-id!` 之后新增：

```clojure
(defn touch-session-id!
  "Refreshes the timestamp of the remembered session of the (profile,
  file) pair, keeping the stored sid; a no-op when nothing is stored.
  Touching never adds a key, so no eviction ever runs because of it.
  Never throws. The optional opts map carries `:storage`."
  ([profile-id file-id]
   (touch-session-id! profile-id file-id {}))
  ([profile-id file-id {:keys [storage] :or {storage (resolve-session-storage)}}]
   (when (some? storage)
     (try
       (let [key   (session-storage-key profile-id file-id)
             entry (parse-stored-entry (.getItem storage key))]
         (when-let [{:keys [sid]} entry]
           (.setItem storage key (encode-stored-entry {:sid sid :ts (js/Date.now)}))))
       (catch :default _ nil)))))
```

**3d.** 在 ns 顶部 session memory 区块注释（`;; v2: session memory (localStorage) and history list formatting.` 所在注释块）末段补一句合同说明，把：

```clojure
;; unit-testable; the localStorage IO is nil-safe and injectable.
```

改为：

```clojure
;; unit-testable; the localStorage IO is nil-safe and injectable (an
;; injected storage must expose getItem/setItem/removeItem and support
;; Object.keys key enumeration, like the window localStorage).
```

- [ ] **Step 4: 跑测试确认通过**

Run: 测试命令。
Expected: PASS——`0 failures, 0 errors`。

- [ ] **Step 5: 提交**

```bash
git add frontend/src/app/util/embed/assistant.cljs frontend/test/frontend_tests/util_embed_assistant_test.cljs
git commit -s -m ":sparkles: Store assistant sessions as timestamped JSON entries

save-session-id! writes {sid, ts} JSON and takes an opts map
(:storage; :max-files arrives with the eviction), load reads both the
JSON and the v2 plain-string formats, and touch-session-id! refreshes
the timestamp of an existing entry without adding one. The test fake
storage becomes a plain JS object with non-enumerable methods so the
Object.keys enumeration contract matches real localStorage.

AI-assisted-by: GLM-5.3-Flash
Co-Authored-By: Claude Code <noreply@anthropic.com>"
```

---

### Task 3: LRU 淘汰——`select-evict-keys` + `collect-entries` + save 后淘汰

**Files:**
- Modify: `frontend/src/app/util/embed/assistant.cljs`（新增两个公开纯函数 + 私有 `evict-overflow!`；`save-session-id!` 的 opts 增加 `:max-files` 并在写入后淘汰）
- Test: `frontend/test/frontend_tests/util_embed_assistant_test.cljs`（新增 9 个 deftest：6 个淘汰 + Task 2 复审遗留的 touch 写失败钉死 + 2 个后续审查的边界/容错钉死）

- [ ] **Step 1: 写失败测试**

在 Task 2 新增块之后追加：

```clojure
;; --- LRU eviction ---------------------------------------------------------

(t/deftest select-evict-keys-drops-the-oldest-beyond-the-limit
  (let [entries [{:key "a" :ts 300}
                 {:key "b" :ts 100}
                 {:key "c" :ts 200}]]
    (t/is (= [] (assistant/select-evict-keys entries 3)))
    (t/is (= [] (assistant/select-evict-keys entries 4)))
    (t/is (= ["b"] (assistant/select-evict-keys entries 2)))
    (t/is (= ["b" "c"] (assistant/select-evict-keys entries 1)))))

(t/deftest select-evict-keys-keeps-order-on-ties
  (let [entries [{:key "first" :ts 100}
                 {:key "second" :ts 100}
                 {:key "third" :ts 100}]]
    (t/is (= ["first"] (assistant/select-evict-keys entries 2))
          "equal timestamps evict in input order")))

(t/deftest collect-entries-parses-prefixed-keys-only
  (let [storage (fake-local-storage)]
    (.setItem storage "penpot-assistant-session:p1:f1"
              (js/JSON.stringify #js {"sid" "s1" "ts" 100}))
    (.setItem storage "penpot-assistant-session:p2:f1"
              (js/JSON.stringify #js {"sid" "s2" "ts" 200}))
    (.setItem storage "penpot-assistant-session:p1:f2" "legacy")
    (.setItem storage "some-unrelated-key" "x")
    (t/is (= [{:key "penpot-assistant-session:p1:f1" :sid "s1" :ts 100}
              {:key "penpot-assistant-session:p1:f2" :sid "legacy" :ts 0}]
             (assistant/collect-entries storage "penpot-assistant-session:p1:"))
          "only the profile prefix, legacy read as ts 0")))

(t/deftest save-session-id-evicts-the-oldest-beyond-max-files
  (let [storage (fake-local-storage)]
    (.setItem storage "penpot-assistant-session:p1:old"
              (js/JSON.stringify #js {"sid" "s-old" "ts" 100}))
    (.setItem storage "penpot-assistant-session:p1:mid"
              (js/JSON.stringify #js {"sid" "s-mid" "ts" 200}))
    (assistant/save-session-id! "p1" "new" "s-new" {:max-files 2 :storage storage})
    (t/is (nil? (.getItem storage "penpot-assistant-session:p1:old"))
          "the oldest entry was evicted")
    (t/is (= "s-mid" (assistant/load-saved-session-id "p1" "mid" storage)))
    (t/is (= "s-new" (assistant/load-saved-session-id "p1" "new" storage)))))

(t/deftest save-session-id-evicts-legacy-zero-ts-first
  (let [storage (fake-local-storage)]
    (.setItem storage "penpot-assistant-session:p1:legacy" "legacy-sid")
    (.setItem storage "penpot-assistant-session:p1:newer"
              (js/JSON.stringify #js {"sid" "s-newer" "ts" 100}))
    (assistant/save-session-id! "p1" "newest" "s-newest"
                                {:max-files 2 :storage storage})
    (t/is (nil? (.getItem storage "penpot-assistant-session:p1:legacy"))
          "the ts-0 legacy entry is evicted before any new-format entry")))

(t/deftest eviction-respects-the-profile-prefix
  (let [storage (fake-local-storage)]
    (.setItem storage "penpot-assistant-session:p2:keep"
              (js/JSON.stringify #js {"sid" "s-p2" "ts" 1}))
    (.setItem storage "penpot-assistant-session:p1:old"
              (js/JSON.stringify #js {"sid" "s-p1" "ts" 100}))
    (assistant/save-session-id! "p1" "new" "s-new" {:max-files 1 :storage storage})
    (t/is (nil? (.getItem storage "penpot-assistant-session:p1:old")))
    (t/is (= "s-new" (assistant/load-saved-session-id "p1" "new" storage)))
    (t/is (= "s-p2" (assistant/load-saved-session-id "p2" "keep" storage))
          "another profile's entry is never evicted")))

(t/deftest save-session-id-never-evicts-on-an-unusable-bound
  (let [storage (fake-local-storage)]
    (.setItem storage "penpot-assistant-session:p1:a" (js/JSON.stringify #js {"sid" "s-a" "ts" 100}))
    (.setItem storage "penpot-assistant-session:p1:b" (js/JSON.stringify #js {"sid" "s-b" "ts" 200}))
    (assistant/save-session-id! "p1" "new" "s-new" {:max-files 0 :storage storage})
    (t/is (= "s-a" (assistant/load-saved-session-id "p1" "a" storage)))
    (t/is (= "s-b" (assistant/load-saved-session-id "p1" "b" storage)))
    (t/is (= "s-new" (assistant/load-saved-session-id "p1" "new" storage)))))

(t/deftest save-session-id-survives-a-failing-eviction
  (let [removed (atom 0)
        storage (fake-local-storage)]
    (unchecked-set storage "removeItem"
                   (fn [_] (swap! removed inc) (throw (js/Error. "boom"))))
    (.setItem storage "penpot-assistant-session:p1:a" (js/JSON.stringify #js {"sid" "s-a" "ts" 100}))
    (.setItem storage "penpot-assistant-session:p1:b" (js/JSON.stringify #js {"sid" "s-b" "ts" 200}))
    (t/is (nil? (assistant/save-session-id! "p1" "new" "s-new" {:max-files 1 :storage storage})))
    (t/is (= 1 @removed) "the eviction was entered and failed on its first key")
    (t/is (= "s-new" (assistant/load-saved-session-id "p1" "new" storage)))
    (t/is (= "s-b" (assistant/load-saved-session-id "p1" "b" storage))
          "the failing pass abandoned the rest until the next save")))

;; Task 2 review follow-up: a touch whose WRITE fails (quota-like)
;; must stay contained. The other containment tests throw at getItem
;; and never reach setItem; this one is green from the start — a
;; contract pin, not RED-driven.
(t/deftest touch-session-id-contains-a-failing-write
  (let [calls   (atom 0)
        storage #js {"getItem"    (fn [_] (js/JSON.stringify #js {"sid" "s1" "ts" 1}))
                     "setItem"    (fn [_ _] (swap! calls inc) (throw (js/Error. "boom")))
                     "removeItem" (fn [_] nil)}]
    (t/is (nil? (assistant/touch-session-id! "p" "f" {:storage storage})))
    (t/is (= 1 @calls) "the write was attempted and its failure contained")))

```

- [ ] **Step 2: 跑测试确认失败**

Run: 测试命令。
Expected: FAIL/ERROR——`select-evict-keys`、`collect-entries` 未知 var；`save-session-id-evicts-*` 失败（旧 save 忽略 `:max-files`，不淘汰，键仍在）。

- [ ] **Step 3: 实现**

**3a.** 在 `encode-stored-entry` / `save-session-id!` 定义**之前**插入（`evict-overflow!` 被 save 调用，必须先于调用者，同 clj-kondo 前向引用规则；Task 2 审查修订后的最终位置）：

```clojure
(defn select-evict-keys
  "Given a vector of `{:key k :ts t}` entries, returns the keys to
  delete so at most `max-files` survive: the NEWEST entries (highest
  ts) are kept and the oldest overflow beyond them goes. Equal
  timestamps keep their input order (the index travels along as an
  explicit tiebreak, so the result never depends on the sort
  stability of the engine). `max-files` is assumed sanitized.
  Public so the selection contract stays unit-testable."
  [entries max-files]
  (let [sorted (->> entries
                    (map-indexed (fn [i entry] (assoc entry :ord i)))
                    (sort-by (juxt :ts :ord)))
        overflow (- (count sorted) max-files)]
    (if (pos? overflow)
      (mapv :key (take overflow sorted))
      [])))

(defn collect-entries
  "Enumerates the storage keys starting with `prefix` and parses each
  value into a `{:key k :sid s :ts t}` map. Keys the prefix does not
  match are skipped BEFORE any read (this also keeps foreign keys out
  of the parse), and values that parse into nothing usable are
  skipped. Public so the enumeration contract stays unit-testable.
  `storage` must be non-nil (the private caller guarantees it)."
  [storage prefix]
  (into []
        (comp (filter (fn [k] (and (string? k) (str/starts-with? k prefix))))
              (keep (fn [k]
                      (when-let [entry (try (parse-stored-entry (.getItem storage k))
                                            (catch :default _ nil))]
                        {:key k :sid (:sid entry) :ts (:ts entry)}))))
        (js/Object.keys storage)))

(defn- evict-overflow!
  "Drops the oldest session entries of `profile-id` so that at most
  the sanitized `max-files` READABLE entries remain — unreadable
  corrupt values are skipped by the scan and stay until their own
  file saves again. Silent on any storage failure: a failure
  mid-pass abandons the rest of the eviction until the next save."
  [profile-id max-files storage]
  (try
    (doseq [k (-> (collect-entries storage
                                   (str session-storage-prefix
                                        ":" (str profile-id) ":"))
                  (select-evict-keys (sanitize-max-files max-files)))]
      (.removeItem storage k))
    (catch :default _ nil)))
```

**3b.** 替换 `save-session-id!` 的 4 元分支与 docstring（2 元分支不动）：

```clojure
(defn save-session-id!
  "Remembers `session-id` as the current session of the (profile, file)
  pair, as a JSON entry carrying a fresh timestamp, then evicts the
  oldest entries of the same profile beyond `:max-files` (sanitized;
  assuming a monotonic clock, the just written entry has the
  freshest timestamp and survives).
  Blank and non string ids are ignored. Never throws: a quota or
  privacy failure only loses the memory, the live session is
  unaffected. The optional opts map carries `:max-files` and
  `:storage`."
  ([profile-id file-id session-id]
   (save-session-id! profile-id file-id session-id {}))
  ([profile-id file-id session-id {:keys [max-files storage]
                                   :or {max-files default-max-files
                                        storage (resolve-session-storage)}}]
   (when (and (some? storage)
              (string? session-id)
              (not (str/blank? session-id)))
     (try (.setItem storage
                    (session-storage-key profile-id file-id)
                    (encode-stored-entry {:sid session-id :ts (js/Date.now)}))
          (evict-overflow! profile-id max-files storage)
          (catch :default _ nil)))))
```

- [ ] **Step 4: 跑测试确认通过**

Run: 测试命令。
Expected: PASS——`0 failures, 0 errors`。

- [ ] **Step 5: 提交**

```bash
git add frontend/src/app/util/embed/assistant.cljs frontend/test/frontend_tests/util_embed_assistant_test.cljs
git commit -s -m ":sparkles: Evict the oldest assistant sessions beyond a per-profile cap

save-session-id! now takes a sanitized :max-files bound and drops the
oldest entries of the same profile prefix on overflow; legacy ts-0
entries go first and entries of other profiles are never touched.
Selection and enumeration are public pure helpers, unit tested.

AI-assisted-by: GLM-5.3-Flash
Co-Authored-By: Claude Code <noreply@anthropic.com>"
```

---

### Task 4: `start-restore-wait!` + 恢复轮询合同锚点

**Files:**
- Modify: `frontend/src/app/util/embed/assistant.cljs`（在 `start-token-wait!` 之后、`;; ------… v2: session memory` 分隔注释之前插入）
- Test: `frontend/test/frontend_tests/util_embed_assistant_test.cljs`（在 `token-wait-defaults-match-the-contract-anchors` deftest 之后、`(defn- recording-hooks` 之前插入）

- [ ] **Step 1: 写失败测试**

以 `(defn- recording-hooks` 行为锚点，在其前插入：

```clojure
;; --- start-restore-wait! --------------------------------------------------

(t/deftest restore-wait-contract-anchors
  (t/is (= 500 assistant/restore-poll-ms))
  (t/is (= 10 assistant/restore-max-attempts)))

(t/deftest restore-wait-fires-immediately-when-the-tool-is-there
  (let [io      (fake-polling)
        got     (atom nil)
        cancel! (assistant/start-restore-wait!
                 {:tools!     (fn [] :tool)
                  :ready!     (fn [tool] (reset! got tool))
                  :exhausted! (fn [] (throw (js/Error. "must not exhaust")))
                  :schedule!  (:schedule! io)
                  :cancel!    (:cancel! io)})]
    (t/is (= :tool @got))
    (t/is (empty? @(:scheduled io)) "no poll is scheduled after a hit")
    (cancel!)))

(t/deftest restore-wait-polls-until-the-tool-appears
  (let [io      (fake-polling)
        reads   (atom [nil :tool])
        got     (atom nil)
        cancel! (assistant/start-restore-wait!
                 {:tools!     (fn [] (let [v (first @reads)] (swap! reads rest) v))
                  :ready!     (fn [tool] (reset! got tool))
                  :exhausted! (fn [] (throw (js/Error. "must not exhaust")))
                  :schedule!  (:schedule! io)
                  :cancel!    (:cancel! io)})]
    (t/is (nil? @got))
    (t/is (= 1 (count @(:scheduled io))) "the first miss schedules a retry")
    (let [[tick-2 ms] (first @(:scheduled io))]
      (t/is (= assistant/restore-poll-ms ms) "the retry polls at the contract interval")
      (tick-2)
      (t/is (= :tool @got))
      (t/is (= 1 (count @(:scheduled io))) "no further poll after a hit"))
    (cancel!)))

(t/deftest restore-wait-exhausts-without-calling-ready
  (let [io       (fake-polling)
        checks   (atom 0)
        worn-out (atom 0)
        opened   (atom false)
        _        (assistant/start-restore-wait!
                  {:tools!      (fn [] (swap! checks inc) nil)
                   :ready!      (fn [_] (reset! opened true))
                   :exhausted!  (fn [] (swap! worn-out inc))
                   :schedule!   (:schedule! io)
                   :cancel!     (:cancel! io)
                   :max-attempts 3})]
    (loop []
      (when (seq @(:scheduled io))
        (let [[tick _] (last @(:scheduled io))]
          (swap! (:scheduled io) pop)
          (tick))
        (recur)))
    (t/is (= 1 @worn-out) "exhausted! fires exactly once")
    (t/is (false? @opened) "exhaustion never fires ready!")
    (t/is (= 3 @checks) "exactly max-attempts checks, the last one only exhausts")))

(t/deftest restore-wait-default-budget-matches-the-contract-anchor
  (let [io       (fake-polling)
        checks   (atom 0)
        worn-out (atom 0)
        _        (assistant/start-restore-wait!
                  {:tools!     (fn [] (swap! checks inc) nil)
                   :ready!     (fn [_] nil)
                   :exhausted! (fn [] (swap! worn-out inc))
                   :schedule!  (:schedule! io)
                   :cancel!    (:cancel! io)})]
    (loop []
      (when (seq @(:scheduled io))
        (let [[tick _] (last @(:scheduled io))]
          (swap! (:scheduled io) pop)
          (tick))
        (recur)))
    (t/is (= assistant/restore-max-attempts @checks))
    (t/is (= 1 @worn-out) "exhausted! fires exactly once")))

(t/deftest restore-wait-cancel-clears-the-pending-poll
  (let [io      (fake-polling)
        late    (atom false)
        opened  (atom 0)
        cancel! (assistant/start-restore-wait!
                 {:tools!     (fn [] (when @late :tool))
                  :ready!     (fn [_] (swap! opened inc))
                  :exhausted! (fn [] nil)
                  :schedule!  (:schedule! io)
                  :cancel!    (:cancel! io)})]
    (cancel!)
    (cancel!)
    (t/is (= 1 @(:cancelled io)) "the pending timer was cleared once")
    (reset! late true)
    (let [[tick _] (first @(:scheduled io))]
      (tick))
    (t/is (= 0 @opened) "a late hit after cancel never fires ready!")
    (t/is (= 1 (count @(:scheduled io))) "a late tick cannot reschedule")))

```

- [ ] **Step 2: 跑测试确认失败**

Run: 测试命令。
Expected: FAIL/ERROR——`restore-poll-ms`、`restore-max-attempts`、`start-restore-wait!` 未知 var。

- [ ] **Step 3: 实现**

在 `start-token-wait!` 函数体结束、`;; ------… v2: session memory` 注释块之前插入：

```clojure
(def restore-poll-ms
  "Delay between two changeSessionId tool availability checks while
  waiting for the host SDK to expose its tools after render. Contract
  anchor: unit tested."
  500)

(def restore-max-attempts
  "Total number of tool availability CHECKS (the first one immediate),
  not retries: 10 checks / 9 intervals / ~4.5s before the restore
  gives up (the cache is kept, the tab starts a fresh session and the
  next tab entry retries). Contract anchor: unit tested."
  10)

(defn start-restore-wait!
  "Polls `tools!` — expected to return the SDK changeSessionId tool or
  nil — and calls `ready!` with the first non-nil value; when the
  max-attempts-th CHECK still yields nothing, calls `exhausted!`
  without scheduling again. The same poll driver as
  start-token-wait!, with the restore cadence defaults
  (restore-poll-ms / restore-max-attempts). `schedule!` must be
  provided; everything else is injectable. Returns a cancel fn
  (idempotent)."
  [{:keys [tools! ready! exhausted! schedule! cancel! max-attempts poll-ms]
    :or {max-attempts restore-max-attempts
         poll-ms      restore-poll-ms
         cancel!      (constantly nil)}}]
  (start-token-wait!
   {:read!       tools!
    :ready!      ready!
    :exhausted!  exhausted!
    :schedule!   schedule!
    :cancel!     cancel!
    :max-attempts max-attempts
    :poll-ms      poll-ms}))
```

- [ ] **Step 4: 跑测试确认通过**

Run: 测试命令。
Expected: PASS——`0 failures, 0 errors`。

- [ ] **Step 5: 提交**

```bash
git add frontend/src/app/util/embed/assistant.cljs frontend/test/frontend_tests/util_embed_assistant_test.cljs
git commit -s -m ":sparkles: Add a restore wait polling the SDK changeSessionId tool

start-restore-wait! reuses the token wait poll driver with its own
contract cadence (10 checks x 500ms): the restore must not read the
SDK tool surface once right after render, where changeSessionId can
still be undefined while the SDK finishes its own setup.

AI-assisted-by: GLM-5.3-Flash
Co-Authored-By: Claude Code <noreply@anthropic.com>"
```

---

### Task 5: 配置管道——`app.config` def + `config.js` 注释

**Files:**
- Modify: `frontend/src/app/config.cljs`（在 `x-front-welcome-render` def 之后、`(defn parse-beginner-guide-videos` 之前插入）
- Modify: `frontend/resources/config.js`（x-front init IIFE 块内、`penpotXFrontWelcomeRender` 赋值之后）

无单测（config def 在加载期求值）；验证 = `lint:clj` + （若 watch 在跑）tmux pane 无编译错误。

- [ ] **Step 1: `config.cljs` 新 def**

以 `(defn parse-beginner-guide-videos` 为锚点，在其前插入：

```clojure
(def x-front-session-cache-max-files
  "Upper bound on how many distinct files' last assistant sessions the
   tab remembers per profile: an LRU cap, the oldest file's entry is
   evicted on overflow. Configured via
   `penpotXFrontSessionCacheMaxFiles` in resources/config.js (docker:
   `PENPOT_X_FRONT_SESSION_CACHE_MAX_FILES`). Unparseable or non
   positive values fall back to the default of 20; consumers sanitize
   the bound again downstream. Only meaningful together with
   `penpotXFrontSdk`."
  (let [parsed (d/parse-integer (obj/get global "penpotXFrontSessionCacheMaxFiles") 20)]
    (if (pos-int? parsed)
      parsed
      20)))

```

- [ ] **Step 2: `config.js` 注释**

在 `globalThis.penpotXFrontWelcomeRender = ...` 行之后、该 IIFE 的 `})();` 之前插入：

```js
  // 可选的助手会话缓存上限: 每个 profile 记忆最近 N 个文档的最后会话(LRU,
  // 超限淘汰最旧)。默认 20, 非正整数/无法解析的值回退 20。对应 docker env
  // PENPOT_X_FRONT_SESSION_CACHE_MAX_FILES(由 nginx-entrypoint.sh 校验后追加
  // 赋值, 优先级更高)。本地联调需要时取消下一行注释:
  // globalThis.penpotXFrontSessionCacheMaxFiles = 20;
```

- [ ] **Step 3: 静态验证**

```bash
docker exec penpot-devenv-ws0-main bash -lc 'cd /home/penpot/penpot/frontend && pnpm run lint:clj 2>&1 | tee /tmp/assistant-lint-t5.log'
docker exec penpot-devenv-ws0-main tmux -u penpot capture-pane -t 0.0 -p 2>/dev/null | tail -20 || echo "watch 未在跑，以 lint 为准"
```

Expected: kondo 无新 error（`d/parse-integer`、`obj/get`、`global` 均为该 ns 既有用法）；watch pane（若在跑）无编译错误。

- [ ] **Step 4: 提交**

```bash
git add frontend/src/app/config.cljs frontend/resources/config.js
git commit -s -m ":sparkles: Add the session cache max files config knob

penpotXFrontSessionCacheMaxFiles (docker:
PENPOT_X_FRONT_SESSION_CACHE_MAX_FILES) bounds how many distinct
files' last assistant sessions are remembered per profile; unparseable
or non positive values fall back to 20.

AI-assisted-by: GLM-5.3-Flash
Co-Authored-By: Claude Code <noreply@anthropic.com>"
```

---

### Task 6: 组件层接线——restore 轮询三分支 + save/touch 调用点 + cleanup + docstring

**Files:**
- Modify: `frontend/src/app/main/ui/workspace/sidebar/assistant.cljs`

无组件单测（该 ns 无测试基建，决策逻辑已全部在协议层）；验证 = `lint:clj` + watch pane + Task 8 全量回归。

- [ ] **Step 1: 更新 ns docstring**

把 docstring 中这段：

```
  Since v2 the last session of the (profile, file) pair is remembered
  in localStorage: re-entering the tab restores it through
  changeSessionId instead of always starting a new one.
```

改为：

```
  Since v2 the last session of the (profile, file) pair is remembered
  in localStorage: re-entering the tab restores it through
  changeSessionId instead of always starting a new one. v3 waits for
  the SDK to expose changeSessionId (a poll, at most 10 x 500ms)
  before restoring — reading it once right after render raced the
  SDK's own tool setup — keeps the cache when the tool never shows up
  (unknown state, retried on the next entry) and only clears it when
  a real changeSessionId call fails; the memory is bounded to the
  x-front session cache max files (default 20) most recently used
  files per profile, refreshing the timestamp on every save and on a
  successful restore.
```

- [ ] **Step 2: 声明 `restore-cancel`**

把：

```clojure
             ;; Cancel fns of the idToken wait started in the body below
             ;; and of the prompt/attachments poll started in ready!,
             ;; both invoked by the unmount cleanup.
             token-cancel     (volatile! nil)
             auto-open-cancel (volatile! nil)
```

改为：

```clojure
             ;; Cancel fns of the restore wait, of the idToken wait
             ;; started in the body below and of the prompt/attachments
             ;; poll started in ready!, all invoked by the unmount
             ;; cleanup.
             restore-cancel   (volatile! nil)
             token-cancel     (volatile! nil)
             auto-open-cancel (volatile! nil)
```

- [ ] **Step 3: 重写 `restore-and-ready!`**

整体替换现有 `restore-and-ready!`（从 `restore-and-ready!` 定义行到其闭括号）。三个结果 handler 提升为 let 绑定（组件既有风格，括号浅、可读），opts map 只做接线；**必须显式传 `:schedule! js/setTimeout :cancel! js/clearTimeout`**（轮询驱动不自带默认，漏传会在真实环境首次 miss 即崩）：

```clojure
             restore-and-ready!
             (fn [^js sdk]
               (let [saved-id (assistant/load-saved-session-id
                               (mf/ref-val profile-id-ref)
                               (mf/ref-val file-id-ref))
                     tools    (assistant/extract-sdk-tools sdk)

                     ;; The restore outcome handlers, kept out of the
                     ;; opts map below so each path stays readable.
                     on-restored!
                     (fn [_]
                       (assistant/touch-session-id!
                        (mf/ref-val profile-id-ref)
                        (mf/ref-val file-id-ref))
                       (when-not @cancelled?
                         (reset! session-id* saved-id))
                       (ready! sdk tools))

                     on-failed!
                     (fn [cause]
                       (log/wrn :hint
                                "assistant: could not restore the last session, starting a new one"
                                :cause cause)
                       (assistant/clear-saved-session-id!
                        (mf/ref-val profile-id-ref)
                        (mf/ref-val file-id-ref))
                       (when-not @cancelled?
                         (reset! session-id* nil))
                       (if-let [fallback! (:change-session-id! (fresh-sdk-tools))]
                         (try (fallback! "")
                              (catch :default cause
                                (log/wrn :hint
                                         "assistant: could not arm a new session after a failed restore"
                                         :cause cause)))
                         (log/wrn :hint
                                  "assistant: no SDK changeSessionId available after a failed restore"))
                       ;; ready! arms the UI on both the restored and
                       ;; the fallback path, exactly once
                       (ready! sdk tools))

                     on-exhausted!
                     (fn []
                       (log/wrn :hint
                                "assistant: the changeSessionId tool never showed up, keeping the cache and starting a fresh session")
                       (when-not @cancelled?
                         (reset! session-id* nil))
                       (ready! sdk tools))]
                 (if (nil? saved-id)
                   (ready! sdk tools)
                   (vreset! restore-cancel
                            (assistant/start-restore-wait!
                             {:tools!     (fn [] (:change-session-id! (fresh-sdk-tools)))
                              :schedule!  js/setTimeout
                              :cancel!    js/clearTimeout
                              :ready!     (fn [change!]
                                            (-> (try (adopt-sdk-result (change! saved-id))
                                                     (catch :default cause (p/rejected cause)))
                                                (p/then on-restored!)
                                                (p/catch on-failed!)))
                              :exhausted! on-exhausted!})))))
```

语义（对照 spec §1）：无缓存直接 ready；工具出现且 `change!` 成功 → touch + 置 `session-id*` + ready；`change!` reject → 清缓存 + fallback `""` + ready；轮询耗尽 → **保留缓存** + `session-id*` 置 nil + ready。`session-id*` 仅在成功时指向 saved-id。

- [ ] **Step 4: cleanup 加入 restore cancel**

在卸载清理的 `(fn [] ...)` 中，把：

```clojure
           (when-let [cancel! @token-cancel]
             (vreset! token-cancel nil)
             (cancel!))
```

改为（restore 排在最前，维持「先停轮询」）：

```clojure
           (when-let [cancel! @restore-cancel]
             (vreset! restore-cancel nil)
             (cancel!))
           (when-let [cancel! @token-cancel]
             (vreset! token-cancel nil)
             (cancel!))
```

- [ ] **Step 5: 两个 save 调用点透传 `:max-files`**

`on-select-session!` 中，把：

```clojure
                           (assistant/save-session-id!
                            (mf/ref-val profile-id-ref) (mf/ref-val file-id-ref) session-id)
```

改为：

```clojure
                           (assistant/save-session-id!
                            (mf/ref-val profile-id-ref) (mf/ref-val file-id-ref) session-id
                            {:max-files cf/x-front-session-cache-max-files})
```

`create-session-handler` 中，把：

```clojure
                     (assistant/save-session-id!
                      (mf/ref-val profile-id-ref) (mf/ref-val file-id-ref) session-id)
```

改为：

```clojure
                     (assistant/save-session-id!
                      (mf/ref-val profile-id-ref) (mf/ref-val file-id-ref) session-id
                      {:max-files cf/x-front-session-cache-max-files})
```

（touch 在 Step 3 已带默认 storage，不需要 max-files；`on-new-session!` 只清缓存，不动；`cf` 该 ns 已 require。）

- [ ] **Step 5b: ride-along——config 默认值钉死测试（Task 5 审查补充）**

`app.config` 在测试图内可加载且测试不设 `penpotXFront*` 全局，def 是常量；字面量 20 现存三处（config.cljs ×2、util 的 default-max-files），用一个断言防漂移。在 `frontend_tests/util_embed_assistant_test.cljs` 的 ns form `:require` 里给 `[app.config :as cf]` 补个别名（保持字母序），并在文件末尾（或 LRU 段落末）加：

```clojure
;; The config knob's default must never drift from the util layer's
;; contract anchor: three literals (config.cljs x2, default-max-files)
;; are pinned by this one line.
(t/deftest config-default-matches-the-contract-anchor
  (t/is (= assistant/default-max-files cf/x-front-session-cache-max-files)))
```

- [ ] **Step 6: 静态验证 + 括号安全**

```bash
# 若担心分隔符被破坏，先修复再 lint：
docker exec penpot-devenv-ws0-main bash -lc 'cd /home/penpot/penpot && bb tools/paren-repair.bb frontend/src/app/main/ui/workspace/sidebar/assistant.cljs'
docker exec penpot-devenv-ws0-main bash -lc 'cd /home/penpot/penpot/frontend && pnpm run lint:clj 2>&1 | tee /tmp/assistant-lint-t6.log'
docker exec penpot-devenv-ws0-main tmux -u penpot capture-pane -t 0.0 -p 2>/dev/null | tail -30 || echo "watch 未在跑，以 lint 为准"
```

Expected: kondo 无新 error；watch pane（若在跑）无编译错误、热重载完成。

- [ ] **Step 7: 提交**

```bash
git add frontend/src/app/main/ui/workspace/sidebar/assistant.cljs
git commit -s -m ":sparkles: Restore the assistant session through a tool readiness poll

The restore now waits for the SDK changeSessionId tool (10 x 500ms)
instead of reading it once right after render; success touches the
cache timestamp, a rejected call still clears the cache and arms a
fresh session, and an exhausted poll keeps the cache for the next
entry. Both save call sites pass the configured per-profile cap.

AI-assisted-by: GLM-5.3-Flash
Co-Authored-By: Claude Code <noreply@anthropic.com>"
```

#### Task 6 修订（2026-12-10 质量审查，代码以本块为准）

v3 修复竞态后激活了 v2 的死路径——`on-failed!` 无防护的清缓存/fallback 会在
teardown 后落到**下一届** SDK 实例上。最终语义（已入 commit `:bug: Guard the
restore outcome handlers against teardown`）：

1. **三个 outcome handler 的全部副作用都在 `(when-not @cancelled? …)` 内**
   （log 除外，保持可诊断）；坏 id 不清也能下次自愈。
2. **`init-and-render!` 的 `(p/then (fn [_] (restore-and-ready! sdk)))` 加
   `(when-not @cancelled? …)`**——teardown 后不再起悬空轮询。
3. **`:ready!` 接线改用 `(p/handle …)` + 成功哨兵**（promesa 的 `p/handle` 在
   resolve/reject 时分别以 `[value nil]` / `[nil reason]` 回调且 reason **原样
   透传**——无参 `reject()` 的 falsy reason 在纯 `(if error …)` 判别下会被误判
   为成功，commit `145d038fcf` 修正）：链先 `(p/then (constantly ::restored))`
   给成功打标，再 `(if (= value ::restored) (on-restored! nil)
   (on-failed! error))`——任何 reject（含 falsy reason）都进 `on-failed!`，
   成功 handler 内抛错不会误清缓存/二次 arming。
4. 措辞：`on-failed!` 尾注释改「whether or not a fresh session could be
   armed」；exhausted 日志补 `:attempts assistant/restore-max-attempts`；
   轮询接线上方加一行注释区分 util 的 `:ready!`（工具找到）与组件 `ready!`
   （UI armed）；drift-pin 测试注释改述「evaluated default」。
5. 遗留（记录不实施）：restore 全程透传开始时 extract 的 `tools`/`sdk` 快照
   （spec §1 既定选择，当前 SDK 下假想）；组件 ：307-310 处预存 fmt 漂移由
   Task 8 的 fmt 统一处理。
6. **最终提取（终审 I-2，commit `138034878c`）**：`:ready!` 的判别链整体提取为
   util 层 `settle-restore!`（`p/handle` + `::restored` 哨兵），组件仅委托；五个
   `t/async` 测试钉死 resolve / 真实 reject（`identical?` 错误对象）/ falsy
   reason（哨兵回归钉）/ 同步 throw / 成功 handler 抛错不入 `on-failed!`。
   组件现无任何裸判别逻辑。

---

### Task 7: `nginx-entrypoint.sh` 数字变量 + `docker-compose.yaml` 注释示例

**Files:**
- Modify: `docker/images/files/nginx-entrypoint.sh`（`update_x_front_init_config` 函数之后加新函数；调用列表 `update_x_front_init_config …` 行之后加调用）
- Modify: `docker/images/files/config.js`（Task 5 审查补充：镜像内运维侧 config.js 的 x-front 注释块——此前三轮 knob 均双 config.js 同步，本文件不可漏；按本文件惯例带显式默认行 20）
- Modify: `docker/images/docker-compose.yaml`（x-front 注释块末尾、`PENPOT_X_FRONT_WELCOME_RENDER` 示例行之后）

- [ ] **Step 1: entrypoint 新函数**

在 `update_x_front_init_config() { ... }` 函数的结束 `}` 之后插入：

```bash
update_x_front_session_cache_max_files() {
  # Upper bound on how many distinct files' last assistant sessions the
  # tab remembers per profile (an LRU cap; the oldest file's entry is
  # evicted on overflow). The value is interpolated into an UNQUOTED JS
  # numeric literal, so it MUST be a plain positive integer — anything
  # else would corrupt js/config.js or silently change the cap, and is
  # rejected here with a warning, keeping the js/config.js / app.config
  # default (20).
  local raw="${PENPOT_X_FRONT_SESSION_CACHE_MAX_FILES:-}";
  if [ -z "$raw" ]; then
    return;
  fi
  local re='^[1-9][0-9]{0,5}$';
  if [[ ! "$raw" =~ $re ]]; then
    printf 'nginx-entrypoint: PENPOT_X_FRONT_SESSION_CACHE_MAX_FILES must be a positive integer (got %q); keeping the js/config.js default\n' "$raw" >&2;
    return;
  fi
  printf 'globalThis.penpotXFrontSessionCacheMaxFiles = %s;\n' "$raw" >> "$1";
}
```

- [ ] **Step 2: 加调用**

把：

```bash
update_x_front_sdk /var/www/app/js/config.js
update_x_front_init_config /var/www/app/js/config.js
```

改为：

```bash
update_x_front_sdk /var/www/app/js/config.js
update_x_front_init_config /var/www/app/js/config.js
update_x_front_session_cache_max_files /var/www/app/js/config.js
```

- [ ] **Step 2b: `docker/images/files/config.js` 运维侧注释块（Task 5 审查补充）**

在 `globalThis.penpotXFrontWelcomeRender = "";` 行（约 :207）之后、该 IIFE 的 `})();` 之前插入（本文件惯例带显式默认行；「小数截断」为 Task 5 审查裁决的措辞）：

```js
  // 可选的助手会话缓存上限: 每个 profile 记忆最近 N 个文档的最后会话(LRU,
  // 超限淘汰最旧; 时间按最近保存/恢复计, 假设时钟单调)。默认 20; 直接编辑
  // 本文件时小数会被截断取整, 非正整数/无法解析回退 20。Docker 部署: 可用
  // 环境变量 PENPOT_X_FRONT_SESSION_CACHE_MAX_FILES 配置(必须是正整数,
  // 由 nginx-entrypoint.sh 校验后追加赋值, 优先级更高; 非法值告警并保留
  // 此处默认)。
  globalThis.penpotXFrontSessionCacheMaxFiles = 20;
```

- [ ] **Step 3: docker-compose.yaml 注释示例**

在 `# PENPOT_X_FRONT_WELCOME_RENDER: "<div class=\"ai-welcome\">Hello</div>"` 行之后、environment 块结束之前插入：

```yaml
      # Optional (fork feature): how many distinct files' last assistant
      # sessions the tab remembers per profile — an LRU cap, the oldest
      # file's entry is evicted on overflow. Must be a plain positive
      # integer of at most six digits (anything else is rejected with a
      # warning, keeping the built-in default of 20).
      # PENPOT_X_FRONT_SESSION_CACHE_MAX_FILES: "20"
```

- [ ] **Step 4: 验证**

```bash
docker exec penpot-devenv-ws0-main bash -lc 'bash -n /home/penpot/penpot/docker/images/files/nginx-entrypoint.sh && echo SYNTAX-OK'
docker exec penpot-devenv-ws0-main bash -c '
update_x_front_session_cache_max_files() {
  local raw="${PENPOT_X_FRONT_SESSION_CACHE_MAX_FILES:-}";
  if [ -z "$raw" ]; then return; fi
  local re="^[1-9][0-9]*\$";
  if [[ ! "$raw" =~ $re ]]; then
    echo "rejected: $raw" >&2; return;
  fi
  printf "globalThis.penpotXFrontSessionCacheMaxFiles = %s;\n" "$raw" >> "$1";
}
tmp=$(mktemp)
PENPOT_X_FRONT_SESSION_CACHE_MAX_FILES=30 update_x_front_session_cache_max_files "$tmp"
PENPOT_X_FRONT_SESSION_CACHE_MAX_FILES=abc update_x_front_session_cache_max_files "$tmp" 2>/dev/null
PENPOT_X_FRONT_SESSION_CACHE_MAX_FILES=0 update_x_front_session_cache_max_files "$tmp" 2>/dev/null
unset PENPOT_X_FRONT_SESSION_CACHE_MAX_FILES && update_x_front_session_cache_max_files "$tmp"
cat "$tmp"; rm -f "$tmp"'
```

Expected: `SYNTAX-OK`；smoke 输出恰好一行 `globalThis.penpotXFrontSessionCacheMaxFiles = 30;`（abc/0/未设三种都被拒绝，stderr 有 rejected 提示但 stdout 无额外行）。

- [ ] **Step 5: 提交**

```bash
git add docker/images/files/nginx-entrypoint.sh docker/images/docker-compose.yaml
git commit -s -m ":sparkles: Plumb the session cache max files through the entrypoint

PENPOT_X_FRONT_SESSION_CACHE_MAX_FILES appends an unquoted numeric
assignment to js/config.js after a plain positive integer check;
invalid values warn and keep the built-in default. The compose file
documents the knob.

AI-assisted-by: GLM-5.3-Flash
Co-Authored-By: Claude Code <noreply@anthropic.com>"
```

#### Task 7 修订（2026-12-10 质量审查）

- 实际提交为**四个文件**：entrypoint、`docker/images/files/config.js`（Task 5 审查
  补充）、compose、以及 `docs/UI/agent-intergration-v2-postMessage-event.md` 的 env
  清单行（标注「Penpot 内部，不传 SDK」；`agent-intergration.md` 无清单表格，按指示
  跳过）——重跑本任务时勿按原 `git add` 列表漏掉前两者。
- 质量审查折入——**实际随 `cad01e01af` 落地**（协调方文档提交与 implementer 的
  手术式暂存撞车，内容逐字正确、用户脏块未入，按不 amend 规则保留原主题）：
  告警措辞对齐兄弟函数（"keeping the js/config.js default"，不再硬编码 20）、
  `%q` 显示原值、注释改为 "silently change the cap"（前端从不禁用，只会回退）、
  dev 侧 `frontend/resources/config.js` 注释补截断说明。流程教训：implementer
  dispatch 期间协调方不得触碰 git index。
- 复审实测：93 个对抗值 × 4 运行时（含 Alpine musl 生产底座）+ 真实镜像全量
  entrypoint 运行，注入面气密；`30.5` 等小数被 strict 校验拒绝。
- 手验遗留：真实镜像 build + compose 配 30 的浏览器端验证待用户执行。

---

### Task 8: 全量回归 + lint/fmt

**Files:** 无新改动（除非 fmt/lint 要求修正）。

- [ ] **Step 1: 整个测试 ns 回归**

```bash
docker exec penpot-devenv-ws0-main bash -lc 'cd /home/penpot/penpot/frontend && node target/tests/test.js --focus frontend-tests.util-embed-assistant-test 2>&1 | tee /tmp/assistant-test-final.log'
```

Expected: `Ran N tests containing M assertions. 0 failures, 0 errors`。

- [ ] **Step 2: 前端全量单测回归**

```bash
docker exec penpot-devenv-ws0-main bash -lc 'cd /home/penpot/penpot/frontend && node target/tests/test.js 2>&1 | tee /tmp/assistant-test-all.log'
grep -vE "^  ▸ |^$" /tmp/assistant-test-all.log | tail -30
```

Expected: 汇总 `0 failures, 0 errors`（若出现**预存**失败（改动前就红的 ns），逐条核对确属预存并如实报告，不计入本计划阻塞）。

- [ ] **Step 3: lint + fmt**

```bash
docker exec penpot-devenv-ws0-main bash -lc 'cd /home/penpot/penpot && ./scripts/lint 2>&1 | tee /tmp/assistant-kondo.log'
docker exec penpot-devenv-ws0-main bash -lc 'cd /home/penpot/penpot/frontend && pnpm run check-fmt:clj 2>&1 | tee /tmp/assistant-fmt.log'
```

Expected: lint 无**新增** error（本 fork 基线为 `workspace.cljs` 的 3 个预存错误）；check-fmt 无 diff。若 fmt 报 diff：

```bash
docker exec penpot-devenv-ws0-main bash -lc 'cd /home/penpot/penpot/frontend && pnpm run fmt'
git add -A frontend/src/app/util/embed/assistant.cljs frontend/src/app/main/ui/workspace/sidebar/assistant.cljs frontend/src/app/config.cljs frontend/test/frontend_tests/util_embed_assistant_test.cljs
git commit -s -m ":art: Format the assistant session cache changes

AI-assisted-by: GLM-5.3-Flash
Co-Authored-By: Claude Code <noreply@anthropic.com>"
```

- [ ] **Step 4: 收尾报告**

向用户汇报：RED→GREEN 各任务结果、最终测试/lint/fmt 输出摘要、遗出手验项（进文档 A 切会话→重进恢复；第 21 个文档保存后 DevTools 查 `penpot-assistant-session:*` 键数与最旧被删；compose 配 30 生效、非法值回退 20）。**不 push**。

---

#### Task 8 收尾记录（2026-12-10 实测；数字为最终终审后状态）

- 聚焦 ns：**112/346** 全绿（含终审 I-2 的 5 个 settle-restore! async 测试）；
  全量 **609/2783**，失败恰为 3 个预存（keymap ×2 + wasm 缺失环境下的
  `initialized?` TypeError），无新增。
- kondo：恰 3 个预存 error（frontend 54 个警告）。**发现 `./scripts/lint` 预存
  怪癖**：`set -e` 下 common 的 2 个警告（kondo exit 2）令后续模块步骤断跑——
  需逐模块 lint（backend 0 err、exporter/library 干净）。
- fmt：check-fmt 列 17 个漂移文件，仅组件文件在任务范围内（预存
  `:open-chat-ready?` 对齐漂移）——按规则仅对范围内文件 `pnpm exec cljfmt fix`
  并单独提交（`68f5c464f4`，+3/-3）；16 个范围外预存漂移如实上报、未动。
- 终审两轮：首轮 "With fixes"（I-1 文档哨兵同步 + I-2 settle-restore! 提取为
  合并条件，另折入 M-3 六位数上限）；补齐后终审裁定 **Yes, ready to merge**。
- 分支状态：本地领先 `origin/develop_20261209` 35、落后 2（远端独有
  88cc880887 及其 merge，合并模拟干净）；`tools/detect-target-branch` →
  `develop_20261123`（fast-forwardable）。

## 手验清单（用户执行，agent 不主动开浏览器）

1. 恢复竞态修复：文档 A 打开助手 → 对话 → 离开 tab 重进 → 恢复上次会话（DevTools 断点确认 `changeSessionId` 此时有值；也可看 console 的 restore 日志）。
2. LRU：同一文档反复新会话不增键；第 21 个文档触发保存后，时间戳最旧的键被删。
3. 配置：compose 设 `PENPOT_X_FRONT_SESSION_CACHE_MAX_FILES: "30"` 生效；设 `0`/`abc` 容器日志出现 entrypoint 告警并回退 20。
4. 旧缓存兼容：升级前已有缓存的文档，升级后首次**成功恢复**时由 touch 原地转为 JSON（不等下次保存；恢复失败被清则自然丢弃）。
