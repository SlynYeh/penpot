# X_Assistant 会话缓存 v3（恢复竞态修复 + LRU 上限 + 环境可配）— 设计

日期：2026-12-09
状态：已确认（三项问答已确认：范围 = 修恢复竞态 + 补 LRU/可配；「最近」= 保存与恢复成功都算；
LRU 存储 = 方案 A 值加时间戳。设计六节整体通过，可直接进入实现）
开发分支：`develop_20261209`（2026-12-10 起后续工作转到此分支；v3 已有 commit 已 cherry-pick 过来，
原 `feat/assistant-init-env-config` 上的对应 8 个 commit 保留为历史）

## 背景与目标

assistant tab 的 v2 会话记忆（本分支已实现）：

- `app.util.embed.assistant` 以 localStorage 键
  `penpot-assistant-session:<profile-id>:<file-id>`（值为纯 sid 字符串）记住每个
  (profile, file) 的当前会话；
- 写入时机：SDK `ai:createNewSession` 事件（含「新会话」按钮触发的创建）与历史列表
  切换（`on-select-session!`）；
- 组件挂载时 `restore-and-ready!` 读缓存并调 `changeSessionId(saved-id)`，失败则清缓存
  回退新会话；「新会话」按钮先清缓存。

本次要解决的两个问题：

1. **恢复竞态 bug（#1）**：`restore-and-ready!` 在 `.render` 一返回就取
   `fresh-sdk-tools`，此时宿主 SDK 的工具面尚未挂全，`changeSessionId` 为
   undefined → 走「无恢复」分支直接 ready。用户断点实证：恢复时工具为 undefined，
   而历史列表点击（发生在用户交互时，SDK 已就绪）切换正常。这与
   `start-auto-open!` 处理过的 `openChat` 未就绪是同类竞态，那边用轮询解决了，
   restore 还没有。
2. **缓存无上限（#2）**：每碰过一个 file 永久留一个键，无淘汰、不可配。目标：
   每 profile 只保留最近 N 个文档（默认 20），N 可经 docker-compose.yaml 配置。

## 已确认的设计决策（用户问答）

| 问题 | 决策 |
|---|---|
| 本次范围 | #1 有 bug 要修（恢复时 `changeSessionId` undefined）+ 补 #2（LRU 上限 + 可配）；v2 的键格式语义（按 (profile, file) 隔离、同 file 覆盖）保留 |
| 「最近 20 个文档」的「最近」 | 保存（新会话创建 / 历史列表切换）与恢复成功都刷新时间戳；仅打开面板未成功恢复不刷 |
| LRU 存储结构 | 方案 A：值升级为 JSON `{"sid":...,"ts":...}`，淘汰时扫描同 profile 前缀键按 ts 删最旧；旧纯字符串值按 `{sid: 值, ts: 0}` 兼容读（优先淘汰，sid 仍可恢复一次）。否决了索引键方案（双键非原子）与单键大 JSON 方案（现有缓存作废 + 并发覆盖） |

## 改动清单

### 1. 恢复竞态修复（协议层 + 组件层）

协议层 `app.util.embed.assistant` 新增合同锚点常量与薄封装（复用
`start-token-wait!` 这一通用「轮询 read! 直到非 nil」驱动，不造新轮询机器）：

```clojure
(def restore-poll-ms 500)        ;; 合同锚点：单测断言
(def restore-max-attempts 10)    ;; 合同锚点：首查立即，共 10 次检查 / ~4.5s

(defn start-restore-wait!
  "轮询 `tools!`（返回 changeSessionId 工具或 nil）直到非 nil 调 `ready!`，
  max-attempts 次检查仍为 nil 调 `exhausted!`。委托 start-token-wait!，
  默认 restore-poll-ms / restore-max-attempts；schedule!/cancel! 可注入。"
  [{:keys [tools! ready! exhausted! schedule! cancel! max-attempts poll-ms]}])
```

组件层 `restore-and-ready!` 重写为三分支（结果分派最终提取为 util 层
`settle-restore!`——`p/handle` + `::restored` 成功哨兵判别，五个 async 契约测试
覆盖 resolve/真实 reject/falsy reason/同步 throw/成功 handler 抛错，
commit `138034878c`；组件侧三个 outcome handler 的全部副作用置于
`cancelled?` 防护内）：

| 情形 | 行为 |
|---|---|
| 无缓存 sid | 直接 `ready!`（现状不变） |
| 轮询到工具 → `change! saved-id` 成功 | `touch-session-id!`（刷 ts，见 §3）→ `session-id*` = saved-id → `ready!` |
| `change!` reject | 清缓存 → fallback `change! ""` 起新会话（保留现状）→ `ready!` |
| 轮询耗尽工具始终未出现 | **保留缓存**（工具状态未知 ≠ 已知坏 id），`session-id*` = nil，直接 `ready!`，下次进 tab 重试（接受折衷：无 v2 工具面的 SDK 在有缓存的文档上每次进 tab 需等满 ~4.5s 轮询才就绪） |

> 2026-12-10 审查注记：reject 路径现一律清缓存（瞬时故障如离线/5xx 也清，下次自愈）；
> 且全部副作用置于 `cancelled?` 防护内（teardown 后不再触碰可能已易主的 SDK 全局）。
> 将来若 SDK 的 reject 原因能区分「会话不存在」与传输错误，值得只对后者保缓存。

语义变化（有意为之）：

- `session-id*` 仅在恢复成功时置值（v2 是调用前就置；该字段纯簿记，无渲染依赖）；
- 恢复 reject 与轮询耗尽是两类失败：前者 id 已知坏（清缓存），后者未知（保留）；
- `initialized` postMessage 语义不变（restore 落定后才算就绪），最坏情况晚 ~4.5s，
  实际工具挂全通常 <1s；auto-open 轮询依旧在 `ready!` 内启动，先后次序不变。

清理：卸载清理加入 `restore-cancel`（volatile），与 token/auto-open 两个轮询并列
置于最前，维持「先停轮询」的既有注释语义。工具对象与 v2 相同：restore 开始时
`extract-sdk-tools` 一次并透传给 `ready!`，`change!` 调用本身每次经
`fresh-sdk-tools` 现取。

### 2. 存储格式升级（协议层）

键名不变：`penpot-assistant-session:<profile-id>:<file-id>`。值升级为
`{"sid":"<sid>","ts":<epoch-ms>}`（固定小写键名 `sid` / `ts`，仅本地可见）。

新纯函数（可单测）：

```clojure
(defn parse-stored-entry
  "原始存储字符串 → {:sid string :ts 正整数} 或 nil。
   - raw 非 string 或 blank → nil
   - JSON.parse 成功且为 object、sid 为非空 string、ts 为正数 → {:sid :ts}
   - JSON.parse 成功但形态不合（无有效 sid/ts）→ nil（损坏，下次保存覆盖）
   - JSON.parse 失败或解析为非 object → 旧格式 {:sid raw :ts 0}"
  [raw])
```

既有函数行为升级、签名调整：

- `load-saved-session-id`：对外签名与返回类型不变（sid 字符串或 nil）；内部改为
  读原始值 → `parse-stored-entry` → 取 `:sid`。
- `save-session-id!`：3 元 arity 不变（`max-files` 取 `default-max-files`、storage
  走 `resolve-session-storage`）；4 元 arity 的第 4 参由位置参数 `storage` 改为
  opts map `{:max-files n :storage storage}`（现有单测的 4 元位置调用同步更新）。
  行为：sid 为非空 string 才写；写 `{sid, ts: (js/Date.now)}`；随后淘汰（§3）。
- `touch-session-id!`（新增）：`([profile-id file-id]) ([profile-id file-id opts])`。
  条目存在才以新 ts 重写（sid 不变）；不存在 no-op。**不触发淘汰**（键数不变）。
- `clear-saved-session-id!`：不变。
- 全部 IO 沿用 nil-safe 静默吞（try-catch）风格，与 v2 一致。

### 3. LRU 淘汰与时间戳语义

- 淘汰触发：仅在 `save-session-id!` 写入后执行（键数只会在此增长；touch 不触发）。
- 算法：枚举 `Object.keys(storage)` 中带前缀 `penpot-assistant-session:<profile-id>:`
  的键，逐个 `parse-stored-entry`，按 `:ts` 升序（同 ts 保持枚举序，稳定）保留
  `max-files` 个，其余逐键 `removeItem`。刚写入的键 ts 最新，天然不会被淘汰。
- 可测性拆分：纯函数 `select-evict-keys (entries, max-files)`（输入
  `[{:key k :ts t}]`，输出待删 key 向量）与 IO 侧 `collect-entries (storage, prefix)`
  分开单测；组合函数私有。
- 时间戳语义（已确认）：保存（`ai:createNewSession` / 历史列表切换）与恢复成功
  （touch）都刷新；仅打开未恢复不刷；恢复 reject 走 clear（键移除，不参与淘汰）。
- 单调钟假设：时间戳取 `js/Date.now`，依赖时钟单调（NTP 回拨最坏丢一条缓存记录，
  可接受）。淘汰扫描跳过不可读的损坏值（该键留存至该文档下次保存覆盖）；淘汰中途
  存储失败则放弃当轮，下次保存重试。
- 前缀安全：profile-id / file-id 均为 uuid 形态，不含 `:`。
- `max-files` 消费点守卫 `sanitize-max-files`（纯函数）：nil / 非正整数 →
  `default-max-files`（20），否则原值。配置层无论如何给出坏值，消费点都安全。

### 4. 配置管道

复用既有 x-front 链路（env → nginx-entrypoint.sh 追加 config.js → app.config def →
组件透传）：

| 层 | 改动 |
|---|---|
| `docker/images/docker-compose.yaml` | x-front 注释块加 `# PENPOT_X_FRONT_SESSION_CACHE_MAX_FILES: "20"` 及一行说明 |
| `docker/images/files/nginx-entrypoint.sh` | 单独处理（与字符串变量不同，数字不带引号）：env 值须匹配 `^[1-9][0-9]{0,5}$`（至多六位——超长数字串会被 JS 浮点化，22 位值会塌缩成 cap=1），通过则追加 `globalThis.penpotXFrontSessionCacheMaxFiles = <n>;`；不通过 stderr 告警（`%q` 显示原值）并跳过（保 config.js / app.config 默认 20） |
| `docker/images/files/config.js` | 运维侧注释块 + 显式默认行 20（按该文件惯例；2026-12-10 Task 5 审查补充——此前三轮 knob 均双 config.js 同步，此文件不可漏。注：直接编辑该文件时小数会被 parseInt 截断取整，仅非正/无法解析回退 20） |
| `frontend/resources/config.js` | 只加注释说明（取消注释可覆盖，docker 部署由 entrypoint 追加）；不写默认行——默认 20 在 app.config |
| `frontend/src/app/config.cljs` | 新 def `x-front-session-cache-max-files`：`(d/parse-integer (obj/get global "penpotXFrontSessionCacheMaxFiles") 20)`，再夹一层正整数守卫（非正 → 20），docstring 说明语义（每 profile 上限、默认 20、非法回退） |
| 组件层 | `cf/x-front-session-cache-max-files` 透传给 2 个 save 调用点（touch 不触发淘汰，无需 max-files，组件以默认 storage 调用） |

### 5. 组件层接线（汇总）

`sidebar/assistant.cljs`：

- `restore-and-ready!` 按 §1 重写；新增 `restore-cancel` volatile 参与卸载清理；
- `on-select-session!` / `create-session-handler` 两个 save 调用点加
  `{:max-files cf/x-front-session-cache-max-files}`（`on-new-session!` 只清缓存，
  不 save，不涉及该参数）；
- 恢复成功分支新增 `touch-session-id!` 调用；
- 其余（新会话先清缓存、历史列表逻辑、auto-open、postMessage 转发）一律不动；
- ns docstring 的 v2 段落更新为 v3 语义（有界缓存 + 恢复轮询）。

### 6. 单测（RED→GREEN）

全部落在现有 `frontend_tests/util_embed_assistant_test.cljs`（新测试变量无需动
runner）。fake storage 为普通 JS 对象（支持 `getItem/setItem/removeItem` 与
`Object.keys` 枚举——此为注入 storage 的合同，补进 ns docstring）。

恢复竞态（先写失败测试再实现）：

- 工具立即在 → `ready!` 首查即收到；
- 工具延迟出现（fake schedule 手动 tick，前 N 次 `tools!` 返 nil）→ `ready!` 以
  工具被调；
- 耗尽 → `exhausted!` 恰一次、`ready!` 未被调；
- cancel 后不再 tick（幂等）。

LRU：

- `parse-stored-entry` 四态：新格式 / 旧纯字符串 / 损坏 JSON（object 但 sid 或 ts
  不合）→ nil / JSON.parse 失败 → 旧格式；
- save 写出 JSON 值（读回 parse 断言 sid 与新鲜 ts）；
- 超限淘汰：3 键 N=2 → ts 最旧被删；旧格式（ts=0）优先于任何新格式被删；
- touch：存在 → ts 变新、sid 不变；不存在 → no-op；touch 不增删键；
- profile 隔离：淘汰只作用于同 profile 前缀；
- N=1 极端；`sanitize-max-files`（0 / 负 / nil / 非整数 → 20）；
- `select-evict-keys` 纯函数（含同 ts 稳定性）；
- 现有 storage 测试的 4 元位置 storage 调用改为 opts 形式。

## 边界与并发

| 情形 | 行为 |
|---|---|
| localStorage 不可用 | 全部 no-op（现有 nil-safe 模式保留） |
| 损坏值（JSON object 但无有效 sid/ts） | 读为 nil；下次保存覆盖。其余非空白值（旧纯字符串、垃圾、截断 JSON）按 `{sid, ts:0}` legacy 恢复一次、最先淘汰、restore 失败自清 |
| 同文件重复保存 | 同键覆盖，ts 刷新，不增计数 |
| 双账号同浏览器 | 键前缀按 profile 隔离，各自独立计 N |
| 同 profile 双 tab 并发 | 单键写 last-writer-wins；淘汰扫描可能竞争，最坏多删/少删一条，可接受（注明，不做锁） |
| N=1 | 每次保存清掉同 profile 其它全部 |
| 恢复时 SDK 无 v2 工具面 | 轮询耗尽路径：保缓存、无恢复、直接 ready（同今日无工具面行为） |

## 非目标

- 不改 SDK 协议与 postMessage 契约（工具面、事件名、信封全不动）；
- 不缓存会话内容——只缓存 sessionId，会话数据在宿主 SDK / 服务端；
- 无 UI / i18n 变更（恢复失败与耗尽均静默降级，不新增提示文案）；
- 无 store / Potok 事件层改动（继续组件局部 state）；
- 不做显式迁移工具（旧格式读兼容即迁移）；不做跨浏览器同步。

## 测试与验证

- 单测：`cd frontend && pnpm run test:quiet -- --focus frontend-tests.util-embed-assistant-test`
  （网络受限时按既有惯例走 compile + node 增量路径，不 pipe tail/head）；
- 手验路径（devenv）：进入文档 A 助手 tab 会话 → 切会话 → 离开重进 tab 恢复
  （竞态修复）；第 21 个文档保存后 DevTools 检查 `penpot-assistant-session:*` 键数
  与最旧键被删；compose 配 30 生效；非法值（0 / abc）回退 20；
- lint/fmt：repo 根 `./scripts/lint`、frontend 侧 `pnpm run check-fmt:{clj,js}`。

## 工作流约束

- 功能开发在 `develop_20261209` 上进行（用户 2026-12-10 指定；如需独立分支
  先 `git checkout -b feat/…`）；
- 实现走 superpowers writing-plans → 执行流程，bug 修复先 RED 后 GREEN；
- 提交仅在用户要求时进行；绝不 push。
