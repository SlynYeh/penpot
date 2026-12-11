;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns app.util.embed.assistant
  "postMessage channel between the embedded workspace and the hosting
  page, dedicated to the AI assistant tab.

  The parent cannot reach into this document, so the assistant session
  emits events to it over postMessage: a one-way stream of forwarded
  assistant SDK events (`initialized`, the init callback forwards and
  the `ai:*` SDK events). The channel is emit-only — no handshake, no
  request/response, no inbound listener. The init values the SDK needs
  are resolved locally (appName/agentId/skillName and the optional
  prompts and welcome render from the environment
  configuration, the idToken from the host page's sessionStorage
  EBEE_USER_KEY), and postMessage does not queue messages, so the host
  page must install its message listener before the user opens the
  assistant tab.

  One connection is created on every tab activation that passes the
  environment config check, and destroyed on unmount (`close!`); there
  is deliberately no defonce state in this namespace.

  IMPORTANT: this namespace must not have any top level side effect.
  All the IO (window/parent access and origin resolution) is resolved
  lazily inside `create-conn`, so the namespace stays inert until a
  connection is explicitly created and unit tests can inject fakes."
  (:require
   [app.common.logging :as log]
   [app.common.time :as ct]
   [app.common.transit :as transit]
   [app.util.embed :as embed]
   [app.util.globals :as ug]
   [app.util.object :as obj]
   [cuerdas.core :as str]
   [promesa.core :as p]))

(def ^:private scope-value "penpot/assistant")
(def ^:private type-event "AI_ASSISTANT_EVENT")

(def sdk-forward-events
  "The SDK events the component layer subscribes with `on` and
  forwards under their SDK names to the host page over the assistant
  postMessage channel, one-way (no reqId, no resend, no timeout).
  Contract anchor: unit tested, and the host page can rely on these
  names."
  ["ai:connectX" "ai:tokenError" "ai:changeSession" "ai:createNewSession"])

(def id-token-poll-ms
  "Delay between two idToken availability checks while waiting for the
  host page to write EBEE_USER_KEY. Contract anchor: unit tested."
  500)

(def id-token-max-attempts
  "Total number of idToken CHECKS (the first one immediate), not
  retries: 10 checks / 9 intervals / ~4.5s before the tab gives up and
  enters the :token-missing error state. Contract anchor: unit
  tested."
  10)

(defn- id-token-from
  "Extracts the trimmed non-blank idToken from a parsed EBEE_USER_KEY
  object, nil when there is nothing usable."
  [^js user-key]
  (let [value (when (some? user-key)
                (obj/get user-key "idToken"))]
    (when (string? value)
      (let [value (str/trim value)]
        (when-not (str/blank? value)
          value)))))

(defn load-id-token
  "Reads the assistant `idToken` from the host page's sessionStorage
  user object (`embed/read-user-key` on the shared EBEE_USER_KEY
  contract): present, a string and non-blank after trimming returns the
  trimmed value; anything else returns nil. The one arity injects the
  storage for tests; the zero arity reads through `embed/read-user-key`'s
  own default resolution (fresh window lookup on every call)."
  ([] (id-token-from (embed/read-user-key)))
  ([storage] (id-token-from (embed/read-user-key storage))))

(defn missing-config-keys
  "Returns the keyword vector of assistant init config keys that are
  nil among their environment configured values — [:app-name :agent-id
  :skill-name] in that fixed order, [] when all are set. Pure helper:
  the component's fail-fast logs exactly which env var is absent."
  [app-name agent-id skill-name]
  (into []
        (keep (fn [[key value]]
                (when (nil? value) key)))
        [[:app-name app-name]
         [:agent-id agent-id]
         [:skill-name skill-name]]))

(defn build-message-envs
  "Builds the `envs` object injected into each assistant SDK message:
  current page/file ids plus the optional `docContent` / `docTitle`
  received on the embed credentials handshake. Existing environment
  values are preserved and Penpot-owned keys are updated in place. Each
  optional field is omitted when it is not a string so a host that never
  sends it does not get an empty env key. Public so the shape can be
  unit-tested."
  ([page-id file-id doc-content doc-title]
   (build-message-envs page-id file-id doc-content doc-title nil))
  ([page-id file-id doc-content doc-title existing-envs]
   (let [envs (if (object? existing-envs) existing-envs #js {})]
     (obj/set! envs "PAGE_ID" (str page-id))
     (obj/set! envs "FILE_ID" (str file-id))
     (when (string? doc-content)
       (obj/set! envs "DOC_CONTENT" doc-content))
     (when (string? doc-title)
       (obj/set! envs "DOC_TITLE" doc-title))
     envs)))

(defn prompt-key
  "Builds the stable `key` of a recommended prompt from its content:
  \"prompt-\" plus the unsigned 32 bit decimal of the CLJS string hash
  (same unsigned conversion as the wasm color serializer). Content
  derived so the host SDK can reference a prompt without Penpot
  assigning global ids. Public so the exact format stays unit-testable."
  [description]
  (str "prompt-" (unsigned-bit-shift-right (hash description) 0)))

(defn parse-prompts
  "Parses the raw `penpotXFrontPrompts` configuration string into the
  recommended prompt records of the init config: the string is split
  on the half-width `|` (the only separator — full-width `｜` and
  newlines are ordinary content), each piece trimmed, empty pieces
  dropped and repeats deduplicated keeping the first occurrence in
  order. Every prompt becomes `{:key ... :trigger-chat false
  :description ...}` where `key` comes from `prompt-key` and
  `trigger-chat` is always false. nil, non strings and blank strings
  yield []. Public so the parsing contract stays unit-testable."
  [source]
  (if (string? source)
    (let [pieces  (str/split source #"\|")
          trimmed (map str/trim pieces)
          usable  (remove str/blank? trimmed)
          unique  (distinct usable)]
      (mapv (fn [description]
              {:key         (prompt-key description)
               :trigger-chat false
               :description description})
            unique))
    []))

(def quick-operation-render-html
  "The static markup `quickOperationRender` hands to the host SDK: the
  selection chip, always rendered hidden with an empty title. This is
  the reset state, not a display decision — visibility and the title
  text are owned by the component's DOM sync layer, which rewrites
  every `.penpot-selection` inside the assistant mount whenever the
  selection changes (the SDK may insert this markup again at any
  re-render).
  `fill=\"none\" stroke=\"currentColor\"` must be inline because the
  CSS module `.icon` class has a hashed name a static string cannot
  reference; without it the icon renders as a solid black shape.
  Contract anchor: unit tested character for character."
  "<div class=\"penpot-selection\" style=\"display:none\"><div class=\"penpot-selection-icon\"><svg width=\"1em\" height=\"1em\" class=\"icon-move\" fill=\"none\" stroke=\"currentColor\"><use href=\"#icon-move\"></use></svg></div><div class=\"penpot-selection-title\">选中的图层：</div></div>")

(defn build-init-config
  "Builds the config object handed to the host SDK `init` method from
  the locally resolved init values — the environment configured
  app/agent/skill names, the optional platform env, the recommended
  prompts (see `parse-prompts`, always sent, an empty JS array when
  none are configured), the optional welcome render and the idToken
  polled from the host page's sessionStorage — overlaid with the local
  wiring: the callback hooks, the getIdToken/defaultSkillName
  derivatives and the domMount layout. `xPlatformEnv` is optional: when
  no platform env is configured the key is left out, so the SDK reads
  `undefined`. `welcomeRender` is optional the same way: when no
  welcome render is configured the key is left out (the SDK reads
  `undefined`), and the value is handed over untouched — a string as
  configured, a fn as the same object — the SDK decides when to call
  it; Penpot never evaluates the configuration as code.
  `showWelcomeName` is not configurable and always false. `getIdToken`
  re-reads the sessionStorage on every call (the host may refresh the
  token; it must write it back to EBEE_USER_KEY, Penpot never pulls it).
  `quickOperationRender` is not optional and not configurable either:
  it is always provided as a zero-arg fn returning a promise that
  resolves to `quick-operation-render-html` — the selection chip,
  statically hidden with an empty title; the SDK inserts it as markup
  and the component's DOM sync layer owns visibility and the title
  text.
  Nothing else is passed through: additional SDK config keys are added
  by adding an environment variable, not by a generic channel.
  `load-id-token!` is injectable (defaults to `load-id-token`) so the
  re-reading behavior stays unit-testable."
  [{:keys [id-token app-name agent-id skill-name platform-env prompts
           welcome-render]}
   {:keys [enrich-message forward! load-id-token!]
    :or {load-id-token! load-id-token}}]
  (let [prompts-array (into-array
                       (map (fn [{:keys [key trigger-chat description]}]
                              #js {"key" key
                                   "triggerChat" (boolean trigger-chat)
                                   "description" description})
                            prompts))
        config #js {"idToken" id-token
                    "appName" app-name
                    "agentId" agent-id
                    "skillName" skill-name
                    "prompts" prompts-array
                    ;; Fixed by contract: the welcome title is never shown.
                    "showWelcomeName" false
                    "getIdToken" (fn [] (p/resolved (load-id-token!)))
                    "defaultSkillName" skill-name
                    ;; Always provided by contract: the SDK inserts this
                    ;; markup hidden with an empty title; visibility and
                    ;; the title text are the DOM sync layer's job.
                    "quickOperationRender"
                    (fn [] (p/resolved quick-operation-render-html))
                    "layoutType" "domMount"
                    "beforeSendMessage" enrich-message
                    "afterSendMessage" (forward! "afterSendMessage")
                    "onMessageFinish" (forward! "onMessageFinish")
                    "satisfactionRating"
                    #js {"enabled" true
                         "onComplete" (forward! "onSatisfactionRatingComplete")}}]
    ;; Optional by contract: an unset platform env must read as
    ;; `undefined` on the SDK side, so the key is left out entirely
    ;; rather than set to nil or an empty string.
    (when (some? platform-env)
      (obj/set! config "xPlatformEnv" platform-env))
    ;; Optional by contract, same as the platform env: an unset welcome
    ;; render leaves the key out so the SDK keeps its own welcome. The
    ;; value is handed over untouched (a string as configured, a fn as
    ;; the same object): the SDK decides when to call it.
    (when (some? welcome-render)
      (obj/set! config "welcomeRender" welcome-render))
    config))

;; -------------------------------------------------------------------------
;; Auto-open: right after the SDK finished initializing, the prompt,
;; attachments and doc-title received on the embed credentials handshake
;; (app.util.embed) open a chat automatically. The shape/decision
;; helpers are pure, and the polling driver keeps every side effect
;; injectable, so the whole contract stays unit-testable.
;; -------------------------------------------------------------------------

(def auto-open-max-attempts 20)
(def auto-open-poll-ms 1000)
(def auto-open-default-prompt "生成原型")

(defn open-chat-request?
  "Whether the handshake values justify auto-opening a chat: a
  non-blank prompt or a non-empty attachments vector."
  [prompt attachments]
  (boolean
   (or (and (string? prompt) (not (str/blank? prompt)))
       (and (vector? attachments) (seq attachments)))))

(defn open-chat-doc-title-request?
  "Whether a doc-title alone justifies the attachment-simulating
  auto-open: a non-blank string."
  [doc-title]
  (boolean
   (and (string? doc-title) (not (str/blank? doc-title)))))

(defn connect-success?
  "Whether an `ai:connectX` payload reports a successful connection:
  the truthy `success` field of the SDK event object. A missing,
  non-object or flagless payload is a failure. Contract anchor: the
  auto-open chat is gated on this."
  [data]
  (boolean
   (and (object? data) (obj/get data "success"))))

(defn open-chat-prompt
  "The prompt handed to `openChat`: the host supplied non-blank prompt,
  or the default when it was not provided."
  [prompt]
  (if (and (string? prompt) (not (str/blank? prompt)))
    prompt
    auto-open-default-prompt))

(defn build-open-chat-options
  "Builds the options object of the `openChat` auto-open call:
  `triggerAnswer` and `newSession` are always true; `attachments` is
  included only when a non-empty vector arrived on the handshake (a
  vector of `{:name :url}` maps, converted to a plain JS array)."
  [attachments]
  (let [options #js {"triggerAnswer" true
                     "newSession" true}]
    (when (and (vector? attachments) (seq attachments))
      (obj/set! options "attachments" (clj->js attachments)))
    options))

(defn build-doc-title-open-chat-options
  "Builds the options object of the `openChat` doc-title fallback
  call: `triggerAnswer` is false so the model is not asked anything,
  `newSession` is false so the current session is kept, and the doc
  title rides along as a single name-only attachment
  (`{name: doc-title, url: \"\"}`) to simulate a pre-attached file
  without triggering a chat turn."
  [doc-title]
  #js {"triggerAnswer" false
       "newSession" false
       "attachments" #js [#js {"name" doc-title "url" ""}]})

(defn start-auto-open!
  "Polls `values!` — a fn returning `[prompt attachments doc-title]` —
  and calls `open-chat!` as soon as the values and the SDK tool are
  ready. A non-blank prompt or non-empty attachments
  (`open-chat-request?`) opens with `triggerAnswer` true; otherwise a
  non-blank doc-title (`open-chat-doc-title-request?`) opens an
  empty-prompt chat that carries the title as a name-only attachment
  with `triggerAnswer` false. Until both the values and
  `open-chat-ready?` hold it re-checks through `schedule!` every
  `poll-ms`, at most `max-attempts` checks in total (the first one
  runs immediately). `on-opened!` fires once right after `open-chat!`
  is invoked; `on-exhausted!` fires once when the polling gives up
  (either the tool or the values never showed up). Both are optional
  and mutually exclusive — whichever settle path happens first wins,
  the cancel fn settles neither. Returns a cancel fn that clears any
  pending schedule through `cancel!`."
  [{:keys [values! open-chat! open-chat-ready? on-opened! on-exhausted!
           schedule! cancel! max-attempts poll-ms]
    :or {max-attempts auto-open-max-attempts
         poll-ms auto-open-poll-ms
         open-chat-ready? (constantly true)
         on-opened! (constantly nil)
         on-exhausted! (constantly nil)
         cancel! (constantly nil)}}]
  (let [cancelled? (volatile! false)
        settled?   (volatile! false)
        timer      (volatile! nil)
        settle!    (fn [callback]
                     (when-not @settled?
                       (vreset! settled? true)
                       (callback)))
        tick!      (fn tick! [attempt]
                     (when-not @cancelled?
                       (let [[prompt attachments doc-title] (values!)
                             tool-ready?       (boolean (open-chat-ready?))
                             prompt-ready?     (and (string? prompt)
                                                    (not (str/blank? prompt)))
                             attachments-count (if (vector? attachments)
                                                 (count attachments)
                                                 0)
                             doc-title-ready?   (open-chat-doc-title-request? doc-title)]
                         (log/inf :hint "assistant: auto-open check"
                                  :attempt attempt
                                  :max-attempts max-attempts
                                  :open-chat-ready tool-ready?
                                  :prompt-ready prompt-ready?
                                  :prompt-length (when (string? prompt) (count prompt))
                                  :attachments-count attachments-count
                                  :doc-title-ready doc-title-ready?
                                  :doc-title-length (when (string? doc-title) (count doc-title)))
                         (cond
                           (not tool-ready?)
                           (if (< attempt max-attempts)
                             (vreset! timer
                                      (schedule! #(tick! (inc attempt)) poll-ms))
                             (do
                               (log/wrn :hint "assistant: auto-open polling exhausted"
                                        :reason :open-chat-not-ready
                                        :attempts attempt)
                               (settle! on-exhausted!)))

                           (open-chat-request? prompt attachments)
                           (do
                             (log/inf :hint "assistant: auto-open conditions matched"
                                      :branch :prompt-or-attachments
                                      :attempt attempt
                                      :prompt-ready prompt-ready?
                                      :attachments-count attachments-count)
                             (open-chat! (open-chat-prompt prompt)
                                         (build-open-chat-options attachments))
                             (settle! on-opened!))

                           doc-title-ready?
                           (do
                             (log/inf :hint "assistant: auto-open conditions matched"
                                      :branch :doc-title-placeholder
                                      :attempt attempt
                                      :doc-title-length (count doc-title))
                             (open-chat! "" (build-doc-title-open-chat-options doc-title))
                             (settle! on-opened!))

                           :else
                           (if (< attempt max-attempts)
                             (vreset! timer
                                      (schedule! #(tick! (inc attempt)) poll-ms))
                             (do
                               (log/wrn :hint "assistant: auto-open polling exhausted"
                                        :reason :values-not-ready
                                        :attempts attempt)
                               (settle! on-exhausted!)))))))]
    (log/inf :hint "assistant: auto-open polling started"
             :poll-ms poll-ms
             :max-attempts max-attempts)
    (tick! 1)
    (fn []
      (vreset! cancelled? true)
      (when-let [scheduled @timer]
        (vreset! timer nil)
        (cancel! scheduled)))))

(defn start-token-wait!
  "Polls `read!` (expected to return the idToken string or nil) and
  calls `ready!` with the first non-nil value; when the
  `max-attempts`-th CHECK still yields nothing, calls `exhausted!`
  without scheduling again. max-attempts counts checks (first one
  immediate), not retries — the defaults give 10 checks / 9 intervals /
  ~4.5s. Returns a cancel fn that stops any pending schedule
  (idempotent). All of `read!`, `ready!`, `exhausted!`, `schedule!`
  and `cancel!` are injectable so the whole contract stays
  unit-testable; `schedule!` must be provided. This is also the
  shared poll driver behind `start-restore-wait!`."
  [{:keys [read! ready! exhausted! schedule! cancel!
           max-attempts poll-ms]
    :or {max-attempts id-token-max-attempts
         poll-ms      id-token-poll-ms
         cancel!      (constantly nil)}}]
  (let [cancelled? (volatile! false)
        timer      (volatile! nil)
        tick!      (fn tick! [attempt]
                     (when-not @cancelled?
                       (if-let [token (read!)]
                         (ready! token)
                         (if (< attempt max-attempts)
                           (vreset! timer
                                    (schedule! #(tick! (inc attempt)) poll-ms))
                           (exhausted!)))))]
    (tick! 1)
    (fn []
      (vreset! cancelled? true)
      (when-let [scheduled @timer]
        (vreset! timer nil)
        (cancel! scheduled)))))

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
   {:read!        tools!
    :ready!       ready!
    :exhausted!   exhausted!
    :schedule!    schedule!
    :cancel!      cancel!
    :max-attempts max-attempts
    :poll-ms      poll-ms}))

(defn settle-restore!
  "Settles one restore attempt: calls `change!` with `saved-id` under
  `adopt!` (the adopt-sdk-result wrapper), tags success with the
  ::restored sentinel, and dispatches exactly one of `on-restored!`
  (nil argument) or `on-failed!` (the rejection reason). The sentinel
  matters: promesa's p/handle passes the rejection reason through
  unnormalized, so a falsy reason (reject() with no argument) must
  not be discriminated by error truthiness. An error thrown by
  `on-restored!` rejects the promise this returns instead of being
  routed to `on-failed!`. Everything is injectable for tests."
  [{:keys [change! saved-id adopt! on-restored! on-failed!]}]
  (p/handle
   (-> (try (adopt! (change! saved-id))
            (catch :default cause (p/rejected cause)))
       (p/then (constantly ::restored)))
   (fn [value error]
     (if (= value ::restored)
       (on-restored! nil)
       (on-failed! error)))))

;; -------------------------------------------------------------------------
;; v2/v3: session memory (localStorage) and history list formatting.
;; Pure key building / parsing lives here so the exact contracts stay
;; unit-testable; the localStorage IO is nil-safe and injectable (an
;; injected storage must expose getItem/setItem/removeItem and support
;; Object.keys key enumeration, like the window localStorage).
;; -------------------------------------------------------------------------

(def ^:private session-storage-prefix "penpot-assistant-session")

(defn session-storage-key
  "Builds the localStorage key under which the assistant tab remembers
  the last session of a (profile, file) pair: the file dimension keeps
  the conversations of different designs apart, the profile dimension
  keeps different Penpot accounts apart on a shared browser. Public so
  the exact key format can be unit-tested."
  [profile-id file-id]
  (str session-storage-prefix ":" (str profile-id) ":" (str file-id)))

(defn- resolve-session-storage
  "The localStorage of the current window, or nil when unavailable
  (node tests, privacy modes, storage that throws on access)."
  []
  (try (unchecked-get ug/window "localStorage")
       (catch :default _ nil)))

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
        ;; "[1,2]" or truncated JSON — restores as a ts-0 legacy entry,
        ;; evicted first and self-clearing on a failed restore
        {:sid raw :ts 0}))))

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
  file saves again. Silent on any storage failure: a failure mid-pass
  abandons the rest of the eviction until the next save."
  [profile-id max-files storage]
  (try
    (doseq [k (-> (collect-entries storage
                                   (str session-storage-prefix
                                        ":" (str profile-id) ":"))
                  (select-evict-keys (sanitize-max-files max-files)))]
      (.removeItem storage k))
    (catch :default _ nil)))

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

(defn- encode-stored-entry
  "Encodes `{:sid :ts}` into the v3 JSON storage value."
  [{:keys [sid ts]}]
  (js/JSON.stringify #js {"sid" sid "ts" ts}))

(defn save-session-id!
  "Remembers `session-id` as the current session of the (profile, file)
  pair, as a JSON entry carrying a fresh timestamp, then evicts the
  oldest entries of the same profile beyond `:max-files` (sanitized;
  assuming a monotonic clock, the just written entry has the freshest
  timestamp and survives).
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

(defn clear-saved-session-id!
  "Forgets the remembered session of the (profile, file) pair."
  ([profile-id file-id]
   (clear-saved-session-id! profile-id file-id (resolve-session-storage)))
  ([profile-id file-id storage]
   (when (some? storage)
     (try (.removeItem storage (session-storage-key profile-id file-id))
          (catch :default _ nil)))))

(defn touch-session-id!
  "Refreshes the timestamp of the remembered session of the (profile,
  file) pair, keeping the stored sid; a no-op when nothing (or nothing
  usable — a corrupt entry) is stored, and a legacy plain-string entry
  is rewritten as JSON in place.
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

;; -------------------------------------------------------------------------
;; v3: selection context injection — the model-side protocol text and
;; the incremental cache the component persists per conversation. The
;; cache itself lives in the component layer: everything here is pure,
;; takes the current state as arguments and returns the next state, so
;; the whole contract stays unit-testable.
;; -------------------------------------------------------------------------

(def unsaved
  "The session-id sentinel for conversations the host has not named
  yet: it is the session part of the selection-context cache key the
  component uses for a brand new conversation, until
  `ai:createNewSession` delivers the real id and
  `migrate-selection-context` moves the entry over. Normalization
  anchor: `selection-context-key` sends every nil / blank / non-string
  session id here. Public so the component can refer to it as
  `assistant/unsaved`."
  ::unsaved)

(defn sdk-session-id
  "Resolves which conversation an outgoing message belongs to, from
  the values the host SDK hands over to the before-send hook. `arg` is
  the hook's SECOND javascript argument (the SDK may pass a plain
  string, an object carrying a `sessionId` field, or nothing) and
  `message` is the message object itself (`{contents: [...],
  sessionId}`). The first non-blank string wins — `arg` as a string,
  then `arg`'s `sessionId`, then the message's `sessionId` — with
  surrounding whitespace trimmed; nil, blank / whitespace-only and
  non-string values are unusable and resolve through to the next
  source, and when neither side provides one the result is nil (the
  caller falls back to the session id it tracks and finally to
  `unsaved` — that chain lives in the component, not here). Nil-safe
  on ordinary values (nil arg, nil message, non-object message).
  Exists so the selection-context cache key lands on the right
  conversation: a wrong key would make the model miss context it was
  never sent. Public so the resolution order stays unit-testable."
  [arg message]
  (letfn [(usable [value]
            (when (string? value)
              (let [value (str/trim value)]
                (when-not (str/blank? value)
                  value))))]
    (or (usable arg)
        (usable (when (object? arg)
                  (obj/get arg "sessionId")))
        (usable (when (object? message)
                  (obj/get message "sessionId"))))))

(defn session-id-from-args
  "Resolves the conversation id from every value the host SDK hands to
  the before-send hook. The documented signature has two arguments,
  but the real SDK calls the hook with three (`invalid arity: 3` if the
  callback has a fixed arity), and which argument carries the id is not
  part of the contract. So each argument is checked in order with
  `sdk-session-id` (a plain string or an object carrying `sessionId`),
  then the message's own `sessionId`; nil when nothing usable is found.
  Nil-safe on any argument values. Public so the resolution order stays
  unit-testable."
  [args message]
  (or (some (fn [arg] (sdk-session-id arg nil)) args)
      (sdk-session-id nil message)))

(defn selection-context-key
  "Builds the key the component stores the selection-context cache
  under: `[file-id session-id]`, the file dimension keeping the
  conversations of different designs apart. The file part is always
  stringified; a non-blank string session id passes through as is and
  every nil / blank / non-string id — a conversation the host has not
  named yet — normalizes to `unsaved`. Public so the exact key shape
  stays unit-testable."
  [file-id session-id]
  [(str file-id)
   (if (and (string? session-id)
            (not (str/blank? session-id)))
     session-id
     unsaved)])

(defn- strip-shape
  "The transit payload of one selected layer: the shape without the
  subtree (`:shapes`) and the text-layout derived cache
  (`:position-data`). `into {}` re-roots the map so the custom
  `~#shape` transit tag never fires. Private: exercised through
  `selection-context`."
  [shape]
  (into {} (dissoc shape :shapes :position-data)))

(defn selection-context
  "Builds the model-side selection context: the fixed, never localized
  Chinese protocol text appended to each assistant message plus the
  next incremental cache the component must persist once the send is
  confirmed (it decides when). Input opts:

   :cache    {shape-id -> stripped-shape-map} — what was already sent
             in this conversation (nil / {} = nothing sent yet)
   :objects  {shape-id -> shape} — the CURRENT page objects map (nil
             behaves as {})
   :selected coll of processed ids (uuids or strings), any order
   :encode   optional (fn [stripped-shape] -> string), defaults to
             app.common.transit/encode-str

  A stripped shape drops the subtree and the text-layout derived
  cache (`strip-shape`): any difference in what remains resends the
  whole layer (no field-level patches). Ids without an entry in
  :objects are ignored, duplicates collapse and the kept ids are
  sorted by their string form so the output is stable. Cache ids no
  longer selected are invalidated and tagged 取消选中 (still on the
  current page) or 已删除 (gone); they are dropped from :next-cache,
  which holds exactly the current selection. When the context is
  exactly what was sent before (non-empty cache, nothing changed,
  nothing invalidated) the text collapses to the header + id line
  with the 数据未变化 suffix; otherwise the paragraphs come in the
  fixed order new/updated, unchanged, invalidated, empty ones
  omitted. Lines are joined with \\n — no trailing newline. Errors
  from :encode propagate: the caller wraps the whole call in a
  try/catch and logs. Public so the protocol text stays an anchor:
  unit tested character for character."
  [{:keys [cache objects selected encode]
    :or {encode transit/encode-str}}]
  (let [objects     (or objects {})
        cache       (or cache {})
        selected    (->> selected
                         (filter #(contains? objects %))
                         (distinct)
                         (sort-by str))
        stripped    (into {} (map (fn [id] [id (strip-shape (get objects id))]))
                          selected)
        changed     (filterv #(not= (get stripped %) (get cache %))
                             selected)
        unchanged   (filterv #(= (get stripped %) (get cache %))
                             selected)
        invalidated (->> (keys cache)
                         (remove (set selected))
                         (sort-by str)
                         (mapv (fn [id]
                                 (str id
                                      (if (contains? objects id)
                                        "（取消选中）"
                                        "（已删除）")))))
        settled?    (and (seq cache)
                         (empty? changed)
                         (empty? invalidated))
        id-line     (str "当前选中的图层ID："
                         (if (seq selected)
                           (str/join ", " (map str selected))
                           "无")
                         (when settled?
                           "（数据未变化，沿用前文）"))
        changed-lines (mapcat (fn [id]
                                (let [shape (get objects id)]
                                  [(str "- 图层ID：" id)
                                   (str "  父节点ID：" (:parent-id shape))
                                   (str "  Transit："
                                        (encode (get stripped id)))]))
                              changed)
        lines       (vec
                     (concat ["[当前选区]" id-line]
                             (when (seq changed)
                               (into ["本轮新增/更新的图层数据："]
                                     changed-lines))
                             (when (and (not settled?) (seq unchanged))
                               [(str "数据未变化、沿用前文的图层："
                                     (str/join ", " (map str unchanged)))])
                             (when (seq invalidated)
                               [(str "已失效的选区数据（请忽略之前提供的这些图层数据）："
                                     (str/join ", " invalidated))])))]
    {:text       (str/join "\n" lines)
     :next-cache stripped}))

(defn migrate-selection-context
  "Moves the selection-context cache entry of `from-key` to `to-key`
  over the whole cache map the component keeps
  (`{[file-id session-id] {shape-id -> stripped-shape}}`): the moved
  entry REPLACES any existing `to-key` entry (the unsaved conversation
  is the most recent one, it wins) and the `from-key` slot is dropped.
  A cache without the `from-key` entry, a nil cache and a self-move
  (`from-key` = `to-key`) return `cache` unchanged — the identical
  object — and every other key is untouched. Pure: the component calls
  it when `ai:createNewSession` or a session change delivers the real
  session id for a conversation tracked under `unsaved`. Public so the
  migration contract stays unit-testable."
  [cache from-key to-key]
  (if (and (some? cache)
           (not= from-key to-key)
           (contains? cache from-key))
    (-> cache
        (assoc to-key (get cache from-key))
        (dissoc from-key))
    cache))

;; -------------------------------------------------------------------------
;; v2: host SDK tools surface extraction. Lives here (not in the UI
;; component) so the extraction contract stays unit-testable in node;
;; the component re-runs it against the current SDK global at every
;; call site instead of keeping a ready-time snapshot.
;; -------------------------------------------------------------------------

(defn extract-sdk-tools
  "Extracts the v2 session management surface from the host SDK object
  (`getTools() -> {jsSdk: {getSessionList}, changeSessionId, openChat}`),
  every member nil checked and bound to its owner object so `this`
  survives the extraction. `getTools` may be a function or, per the
  host SDK docs, an object carrying the members directly. An SDK
  without the v2 surface yields a map of nils — the v2 UI and the
  auto-open chat degrade to hidden instead of throwing."
  [^js sdk]
  (when (object? sdk)
    (let [get-tools (obj/get sdk "getTools")
          tools     (cond
                      (fn? get-tools)
                      (try
                        (.getTools sdk)
                        (catch :default cause
                          (log/wrn :hint "assistant: SDK getTools failed during tool extraction"
                                   :cause cause)
                          nil))

                      (object? get-tools)
                      get-tools

                      :else nil)
          bind      (fn [owner name]
                      (let [method (when (object? owner) (obj/get owner name))]
                        (when (fn? method) (.bind method owner))))]
      (when (object? tools)
        (let [js-sdk (obj/get tools "jsSdk")]
          {:change-session-id! (bind tools "changeSessionId")
           :get-session-list!  (bind js-sdk "getSessionList")
           :open-chat!         (bind tools "openChat")})))))

(defn- valid-date?
  [date]
  (and (some? date) (not (js/isNaN (.getTime ^js date)))))

(defn parse-sdk-timestamp
  "Parses an SDK `updatedAt`/`createdAt` string into a js/Date, or nil.
  The host docs call the field a timestamp without naming the unit, so
  numeric strings are read as epoch seconds when their magnitude fits
  the 10 digit era and as epoch millis otherwise; non numeric strings
  go through the Date constructor. Public so the heuristic can be
  unit-tested."
  [value]
  (when (and (string? value) (pos? (count value)))
    (let [number (js/Number value)]
      (if (js/isFinite number)
        (let [millis (if (and (pos? number) (< number 100000000000))
                       (* number 1000)
                       number)
              date  (js/Date. millis)]
          (when (valid-date? date) date))
        (let [date (try (js/Date. value) (catch :default _ nil))]
          (when (valid-date? date) date))))))

(defn format-session-time
  "Formats an SDK timestamp string with the fixed, never localized
  `yyyy-MM-dd HH:mm` shape. Public so the shape can be unit-tested."
  [value]
  (when-let [date (parse-sdk-timestamp value)]
    (try (ct/format-inst date "yyyy-MM-dd HH:mm")
         (catch :default _ nil))))

;; -------------------------------------------------------------------------
;; v2.1: age grouped history list (today / last 7 days / last 30 days).
;; Pure bucketing lives here so the day edges stay unit-testable.
;; -------------------------------------------------------------------------

(def history-group-order
  "The history age buckets in display order."
  [:today :last-7-days :last-30-days])

(def ^:private day-ms 86400000)

(defn- start-of-day
  [^js date]
  (js/Date. (.getFullYear date) (.getMonth date) (.getDate date)))

(defn- calendar-days-ago
  "Whole calendar days between `date` and `now` (0 = the same local
  day). Rounded so a one hour DST shift cannot move a bucket edge."
  [^js date ^js now]
  (js/Math.round (/ (- (.getTime (start-of-day now))
                       (.getTime (start-of-day date)))
                    day-ms)))

(defn session-age-group
  "Maps an age in whole calendar days (0 = today) to its history
  bucket: :today, :last-7-days (1-7 days ago) or :last-30-days (8-30
  days ago). Older ages yield nil (spec: not displayed); negative ages
  (an SDK clock running ahead) count as today. Public so the bucket
  edges can be unit-tested."
  [days-ago]
  (cond
    (<= days-ago 0) :today
    (<= days-ago 7) :last-7-days
    (<= days-ago 30) :last-30-days
    :else nil))

(defn- entry-time-ms
  "The millis of the date (index 1) of a `[group date session]` entry,
  nil for an undated session."
  [entry]
  (let [^js date (nth entry 1)]
    (when (some? date) (.getTime date))))

(defn- by-time-desc
  "Comparator over `[group date session]` entries: newest first, the
  undated ones last, equal keys keep their input order (the platform
  sort is stable)."
  [a b]
  (let [ta (entry-time-ms a)
        tb (entry-time-ms b)]
    (cond
      (nil? ta) (if (nil? tb) 0 1)
      (nil? tb) -1
      :else     (compare tb ta))))

(defn group-sessions-by-age
  "Groups the SDK `sessions` array into the history buckets relative to
  `now` (a js/Date, injectable for tests): a vector of
  `{:key :today|:last-7-days|:last-30-days :sessions [...]}` in display
  order, newest session first inside a bucket, empty buckets omitted
  and sessions older than 30 days dropped (spec: not displayed). A
  session whose updatedAt cannot be parsed stays in the most inclusive
  bucket instead of silently disappearing. Non-object entries are
  skipped and a non-array input yields nil."
  ([sessions]
   (group-sessions-by-age sessions (js/Date.)))
  ([sessions now]
   (when (array? sessions)
     (let [entries   (keep
                      (fn [session]
                        (when (object? session)
                          (let [date  (parse-sdk-timestamp (obj/get session "updatedAt"))
                                group (if (nil? date)
                                        :last-30-days
                                        (session-age-group (calendar-days-ago date now)))]
                            (when (some? group)
                              [group date session]))))
                      sessions)
           by-group  (group-by first entries)]
       (into []
             (keep (fn [group]
                     (when-let [entries (get by-group group)]
                       {:key group
                        :sessions (mapv #(nth % 2) (sort by-time-desc entries))})))
             history-group-order)))))

(defn- build-message
  "The outbound envelope of the assistant channel. Every message is a
  one-way event; the envelope carries no request id."
  [event-name payload]
  (let [payload (cond
                  (nil? payload) nil
                  (coll? payload) (clj->js payload)
                  :else payload)]
    #js {"scope" scope-value
         "type" type-event
         "eventName" (name event-name)
         "payload" payload}))

(defn create-conn
  "Creates the one-way postMessage outlet to the embedding parent
  window for the assistant channel. One connection == one assistant
  tab session: create it on every tab activation that passes the
  environment config check, call `close!` on unmount.
  Returns:

   {:post-event! (fn [event-name payload])   ; one way notification
    :close!      (fn [])}                    ; idempotent teardown

  The channel is emit-only: no handshake, no request/response, no
  inbound listener. The init values the SDK needs are resolved locally
  (environment configuration + the host page's sessionStorage), and
  postMessage does not queue messages — the host page must install its
  message listener BEFORE the user opens the assistant tab, and a
  misconfigured PENPOT_EMBED_PARENT_ORIGIN is silent (nothing probes
  the parent any more).

  Every IO touchpoint is injectable for tests: `post-message!`,
  `target-origin` (string or nil-arity fn) and `parent`. The defaults
  resolve lazily through `app.util.globals` and share the
  `penpotEmbedParentOrigin` configuration with the credentials
  handshake in `app.util.embed`."
  [opts]
  (let [{:keys [post-message! target-origin parent]} opts

        parent
        (or parent (unchecked-get ug/window "parent"))

        post-message!
        (or post-message!
            (fn [message origin]
              (when (some? parent)
                (.postMessage parent message origin))))

        resolve-target-origin
        (cond
          (string? target-origin)
          (let [origin target-origin]
            (constantly [origin]))

          (some? target-origin)
          (let [resolve target-origin]
            (fn []
              (let [resolved (resolve)]
                (if (vector? resolved) resolved [resolved]))))

          :else
          (let [warned? (volatile! false)]
            (fn []
              (let [parsed  (embed/origin-config)
                    targets (embed/target-origins parsed)]
                (when (and (some #(= "*" %) targets) (not (deref warned?)))
                  (vreset! warned? true)
                  (cond
                    (= :none parsed)
                    (log/inf :hint "assistant: parent origin validation disabled by config (none), posting with a wildcard target origin")

                    ;; wildcard pattern configured: "*" is by design,
                    ;; not a misconfiguration — info, not wrn
                    (vector? parsed)
                    (log/inf :hint "assistant: posting with a wildcard target origin (wildcard pattern configured)")

                    :else
                    (log/wrn :hint "assistant: no usable parent origin configured, posting with a wildcard target origin")))
                targets))))

        closed?
        (volatile! false)

        post-failed?
        (volatile! false)

        post!
        (fn [message]
          ;; postMessage throws synchronously on payloads that cannot
          ;; be structurally cloned (third party SDK data flows through
          ;; here) and on illegal target origins. Contain it, log it
          ;; once; an exception escaping into a host SDK callback would
          ;; be far harder to trace. A throw aborts the remaining target
          ;; origins of the loop below; there is no resend.
          (try
            (doseq [origin (resolve-target-origin)]
              (post-message! message origin))
            (catch :default cause
              (when-not @post-failed?
                (vreset! post-failed? true)
                (log/err :hint "assistant: failed to post a message to the parent window"
                         :cause cause))
              nil)))

        post-event!
        (fn [event-name payload]
          (when-not @closed?
            (post! (build-message event-name payload))))

        close!
        (fn []
          ;; idempotent: a plain set, nothing else to release
          (vreset! closed? true))]

    {:post-event! post-event!
     :close! close!}))
