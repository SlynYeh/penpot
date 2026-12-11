;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns app.main.ui.workspace.sidebar.assistant
  "AI assistant panel for the workspace right sidebar.

  One session per tab activation: on mount (and again on every retry)
  the init values are resolved locally — appName/agentId/skillName and
  the optional platform env from the environment configuration
  (app.config x-front-* defs) and the
  idToken polled from the host page's sessionStorage EBEE_USER_KEY
  (10 checks x 500ms, then an error state) — then the host provided SDK
  script is injected and initialized against the
  `penpot-assistant-mount` div. A one-way postMessage connection
  (`app.util.embed.assistant`) forwards the SDK events to the host
  page; there is no handshake and no inbound message, so the host must
  have its listener ready before the tab is opened.
  Leaving the tab (or hitting retry) destroys the SDK, removes the
  script node, clears `window.X_Assistant` and closes the connection.
  Since v2 the last session of the (profile, file) pair is remembered
  in localStorage: re-entering the tab restores it through
  changeSessionId instead of always starting a new one. A successful
  `ai:connectX` is the SDK's init-finished signal (getTools() is not
  usable before it): its FIRST success decides the tab action — a
  prompt/attachments on the embed credentials handshake
  (app.util.embed) opens the chat through openChat; otherwise, when a
  session was saved, changeSessionId restores it (a poll, at most
  10 x 500ms, waits for the tool; the cache is kept when it never shows
  up and cleared only when a real changeSessionId call fails). A
  docTitle-only handshake does not suppress the restore: the title is
  attached afterwards through the newSession:false openChat. When the
  prompted chat is chosen the openChat tool is polled every 1s, at most
  20 checks, and a tool that never shows up falls back to the restore.
  The memory is bounded to the x-front session cache max files
  (default 20) most recently used files per profile, refreshing the
  timestamp on every save and on a successful restore. The
  `initialized` event and the UI's ready state wait until the chosen
  action settles.
  Since v3 the panel also injects the canvas selection: the before-send
  hook appends, to every text message, the diff between the current
  selection and what the conversation already received (an incremental
  cache keyed per file AND conversation, committed only when the SDK
  acknowledges the send; app.util.embed.assistant owns the pure
  protocol side); the mount shows the same selection as a chip whose
  markup the host SDK renders and whose visibility/title this component
  syncs through a selection effect plus a MutationObserver; and when
  the configured SDK is the dev-host mock, a `window.__penpotAssistantTest`
  hook exposes the page shapes and the selection for manual testing."
  (:require-macros [app.main.style :as stl])
  (:require
   [app.common.data :as d]
   [app.common.logging :as log]
   [app.common.uuid :as uuid]
   [app.config :as cf]
   [app.main.data.helpers :as dsh]
   [app.main.data.workspace :as udw]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.foundations.assets.icon :as i :refer [icon*]]
   [app.main.ui.hooks :as hooks]
   [app.util.dom :as dom]
   [app.util.embed :as embed]
   [app.util.embed.assistant :as assistant]
   [app.util.globals :as ug]
   [app.util.i18n :as i18n :refer [tr]]
   [app.util.object :as obj]
   [app.util.storage :as storage]
   [cuerdas.core :as str]
   [promesa.core :as p]
   [rumext.v2 :as mf]))

(def ^:private sdk-global-name "X_Assistant")
(def ^:private sdk-script-selector "[data-penpot-assistant-sdk]")
(def ^:private sdk-script-attribute "data-penpot-assistant-sdk")
(def ^:private mount-dom-id "penpot-assistant-mount")

;; Persisted (app.util.storage/global, i.e. localStorage) once the SDK
;; reports its first finished message; hides the NEW badge of the
;; assistant tab label (see sidebar/options.cljs) for good.
(def new-badge-dismissed-key ::assistant-new-badge-dismissed)

;; v2.1: i18n key of each history age bucket, in the display order of
;; assistant/history-group-order.
(def ^:private history-group->i18n-key
  {:today         "workspace.options.assistant.history.group.today"
   :last-7-days   "workspace.options.assistant.history.group.last-7-days"
   :last-30-days  "workspace.options.assistant.history.group.last-30-days"})

(def ^:private error->i18n-key
  {:missing-config "workspace.options.assistant.error.params"
   :token-missing  "workspace.options.assistant.error.params"
   :sdk-load       "workspace.options.assistant.error.sdk"
   :sdk-global     "workspace.options.assistant.error.sdk"
   :sdk-init       "workspace.options.assistant.error.sdk"})

(defn- now-ts
  []
  (.now js/Date))

(defn- event-payload
  "Builds the payload of an event forwarded to the host page: the
  current timestamp with the data received from the SDK callback
  spread over it."
  [data]
  (if (object? data)
    (obj/merge #js {"timestamp" (now-ts)} data)
    #js {"timestamp" (now-ts)}))

(defn- adopt-sdk-result
  "Adopts the return value of a host SDK method. The SDK is implemented
  by an external team and may run init/render asynchronously, so a
  thenable return value is taken over (a rejection must reach the
  session state machine instead of dying as an unhandled rejection);
  anything else resolves right away."
  [^js value]
  (if (and (some? value) (fn? (unchecked-get value "then")))
    (p/create
     (fn [resolve reject]
       (try
         (.then value #(resolve %) #(reject %))
         (catch :default cause
           (reject cause)))))
    (p/resolved nil)))

(defn- fresh-sdk-tools
  "Re-extracts the v2 tools surface from the CURRENT SDK global at
  call time. Every SDK invocation goes through this instead of the
  ready-time snapshot in `sdk-tools*`: the SDK script may be
  re-injected and `window.X_Assistant` replaced while the session
  stays ready, and methods bound to a previous script generation must
  not keep being called. Nil when the global is gone (a torn-down
  session) or lacks the surface; callers degrade exactly as they did
  for a nil snapshot member."
  []
  (assistant/extract-sdk-tools (unchecked-get ug/global sdk-global-name)))

;; v3: incremental selection-context cache, keyed per file AND
;; conversation: {[file-id session-id] {shape-id -> stripped-shape}}.
;; The before-send hook computes the diff against the conversation's
;; entry and only the acknowledged send (afterSendMessage) commits the
;; next cache, so a failed send / a retry never advances it (the retry
;; recomputes against the committed cache and carries the data again —
;; duplicates are acceptable, missing context is not; an SDK that never
;; acknowledges degrades to resending the full selection, the safe
;; direction). Deliberately module-level, not per instance: it must
;; survive the tab leave/re-enter, where the whole component remounts.
;; It lives in THIS namespace on purpose — the util namespace must stay
;; free of top-level state — and it is never written to localStorage:
;; across a refresh the first message resends the full selection.
(defonce ^:private selection-context-cache*
  (atom {}))
;; {[file-id session-id] {shape-id -> stripped-shape}}

(defn- clear-unsaved-cache!
  "Drops the file's `[file-id unsaved]` cache entry. Every path that
  enters a NEW conversation calls it: a conversation must never reuse
  context it has not seen, so the not-yet-named slot is invalidated
  instead of carried over."
  [file-id]
  (swap! selection-context-cache*
         dissoc
         (assistant/selection-context-key file-id nil)))

(defn- migrate-unsaved-cache!
  "Moves the file's `[file-id unsaved]` cache entry to
  `[file-id session-id]` (the moved entry replaces the destination,
  the source slot is dropped). Called when the SDK names the
  conversation the component was tracking as unsaved
  (`ai:createNewSession`, or an `ai:changeSession` that names a
  previously untracked conversation): the data belongs to the
  conversation it was computed for. A no-op when there is nothing
  under the unsaved key."
  [file-id session-id]
  (swap! selection-context-cache*
         assistant/migrate-selection-context
         (assistant/selection-context-key file-id assistant/unsaved)
         (assistant/selection-context-key file-id session-id)))

(defn- sync-selection-chip!
  "Applies the chip state (`visible?`, `title`) to EVERY
  `.penpot-selection` under `root`: the host SDK owns the markup (it
  may insert `quick-operation-render-html` again at any re-render),
  this layer only drives visibility and the title text (plus the
  `title` attribute, so hovering the truncated label shows the full
  text). Every assignment compares against the current value first, so
  the MutationObserver on the mount never sees our own writes and
  cannot re-trigger itself; a chip without a title element (SDK markup
  drift) is skipped instead of throwing. No hooks: called from effects
  and observer callbacks. Known, accepted limitation: renaming the
  single selected layer does not refresh the chip until the selection
  changes (the selection ref is the only live trigger)."
  [^js root visible? title]
  (when (some? root)
    (doseq [^js chip (vec (dom/query-all root ".penpot-selection"))]
      (let [display (if visible? "inline-flex" "none")]
        (when (not= (.-display (.-style chip)) display)
          (set! (.-display (.-style chip)) display)))
      (when-let [^js title-el (dom/query chip ".penpot-selection-title")]
        (when (not= (.-textContent title-el) title)
          (set! (.-textContent title-el) title))
        ;; The css truncates the label with an ellipsis; the native
        ;; tooltip is the only way to read the full text.
        (when (not= (.-title title-el) title)
          (set! (.-title title-el) title))))))

(mf/defc assistant-tab*
  [{:keys [file-id page-id]}]
  (let [state*   (mf/use-state :waiting-token)
        state    (deref state*)
        attempt* (mf/use-state 0)
        attempt  (deref attempt*)

        ;; v2: id of the session currently shown in the chat area (nil =
        ;; a fresh session whose first message has not produced an id
        ;; yet). Mirrors the localStorage memory of this (profile,
        ;; file) pair. A ref-backed var, NOT use-state: v3 derefs the
        ;; CURRENT id from the long-lived SDK callbacks (the before-send
        ;; hook keys the cache with it), and use-state hands every
        ;; closure a per-render snapshot object, so a callback created
        ;; in an earlier render would read a stale or initial nil
        ;; forever. Nothing reads it in the render body or in any
        ;; effect deps (verified), so losing the re-render that reset!
        ;; used to cause has no visible effect.
        session-id* (mf/use-var nil)

        ;; v2: liveness flag only — set when the session goes ready and
        ;; cleared when the setup effect restarts. SDK methods are NOT
        ;; taken from here: every call re-extracts them from the
        ;; current global (fresh-sdk-tools).
        sdk-tools* (mf/use-state nil)

        profile    (mf/deref refs/profile)
        profile-id (some-> profile :id str)

        profile-id-ref (hooks/use-update-ref profile-id)

        ;; The SDK callbacks are created once per session; they read the
        ;; ids through these refs so every message carries the page and
        ;; file that are current when it is sent.
        page-id-ref (hooks/use-update-ref page-id)
        file-id-ref (hooks/use-update-ref file-id)

        ;; v2: which of the two mutually exclusive views the tab content
        ;; shows — :chat (SDK mount + action bar) or :history.
        view* (mf/use-state :chat)
        view  (deref view*)

        ;; v2: history list fetch state — nil (never fetched), :loading,
        ;; :error or [:ok sessions-js-array]. history-attempt bumps on
        ;; retry; the fetch effect reruns on it.
        history*         (mf/use-state nil)
        history-attempt* (mf/use-state 0)

        ;; v3: the selection chip state. refs/selected-shapes is the
        ;; SAME processed selection the before-send hook reads from the
        ;; store, so the chip and the model payload can never disagree.
        ;; The title is resolved with i18n during render (so a locale
        ;; change updates it); the DOM sync effect below applies it to
        ;; the SDK's markup. A plain store read is enough for the
        ;; single-layer name lookup.
        selected-shapes (mf/deref refs/selected-shapes)
        chip-count      (count selected-shapes)
        chip-visible?   (pos? chip-count)
        chip-title      (if (zero? chip-count)
                          (tr "workspace.options.assistant.selection.title" "")
                          (if (= 1 chip-count)
                            (let [objects (dsh/lookup-page-objects @st/state)
                                  shape   (get objects (first selected-shapes))]
                              (tr "workspace.options.assistant.selection.title"
                                  (str (:name shape))))
                            (tr "workspace.options.assistant.selection.title"
                                (tr "workspace.options.assistant.selection.multiple"))))

        on-retry
        (mf/use-fn
         (fn []
           (swap! attempt* inc)))

        on-back-to-chat!
        (mf/use-fn (fn [] (reset! view* :chat)))

        on-history-head-keydown!
        (mf/use-fn
         (fn [event]
           (when (or (= (.-key event) "Enter") (= (.-key event) " "))
             (dom/prevent-default event)
             (on-back-to-chat!))))

        on-open-history!
        (mf/use-fn (fn [] (reset! view* :history)))

        on-history-retry!
        (mf/use-fn (fn [] (swap! history-attempt* inc)))

        on-new-session!
        (mf/use-fn
         (fn []
           (if-let [change! (:change-session-id! (fresh-sdk-tools))]
             (-> (try (adopt-sdk-result (change! ""))
                      (catch :default cause (p/rejected cause)))
                 (p/then (fn [_]
                           (assistant/clear-saved-session-id!
                            (mf/ref-val profile-id-ref) (mf/ref-val file-id-ref))
                           ;; v3: a brand new conversation must not
                           ;; reuse the not-yet-named slot's data.
                           (clear-unsaved-cache! (mf/ref-val file-id-ref))
                           (reset! session-id* nil)))
                 (p/catch (fn [cause]
                            (log/wrn :hint "assistant: failed to start a new session"
                                     :cause cause))))
             (log/wrn :hint "assistant: no SDK changeSessionId available for a new session"))))

        on-select-session!
        (mf/use-fn
         (fn [session-id]
           (if-let [change! (:change-session-id! (fresh-sdk-tools))]
             (do
               ;; v3: the unsaved entry is cleared BEFORE calling
               ;; change!: we are deliberately leaving the not-yet-named
               ;; conversation for a DIFFERENT, existing one; without
               ;; this, the ai:changeSession the SDK emits for the
               ;; switch (an empty→named id) would migrate the stale
               ;; unsaved data into the selected history session, which
               ;; never saw it. If change! fails the cost is one
               ;; redundant full resend — safe.
               (clear-unsaved-cache! (mf/ref-val file-id-ref))
               (-> (try (adopt-sdk-result (change! session-id))
                        (catch :default cause (p/rejected cause)))
                   (p/then (fn [_]
                             (assistant/save-session-id!
                              (mf/ref-val profile-id-ref) (mf/ref-val file-id-ref) session-id
                              {:max-files cf/x-front-session-cache-max-files})
                             (reset! session-id* session-id)
                             (reset! view* :chat)))
                   (p/catch (fn [cause]
                              (log/wrn :hint "assistant: failed to switch session"
                                       :cause cause)))))
             (log/wrn :hint "assistant: no SDK changeSessionId available to switch session"))))]

    (mf/use-effect
     (mf/deps attempt)
     (fn []
       (let [cancelled? (volatile! false)
             ;; Cancel fns of the restore wait, of the idToken wait
             ;; started in the body below and of the prompt/attachments
             ;; poll started from ai:connectX, all invoked by the unmount
             ;; cleanup.
             restore-cancel   (volatile! nil)
             token-cancel     (volatile! nil)
             auto-open-cancel (volatile! nil)
             ;; A successful ai:connectX is the SDK's "init finished"
             ;; signal: its FIRST success decides the action of this tab
             ;; session (handshake chat or session restore), later
             ;; expert switches must not re-run it.
             decided*         (volatile! false)
             ;; finish! can be reached from several settle paths (the
             ;; openChat dispatch or any restore outcome); the host must
             ;; see exactly one initialized and the UI one :ready.
             finished*        (volatile! false)
             ;; v3: the selection context of the send that is not
             ;; acknowledged yet ({:key [file-id session-id]
             ;; :cache next-cache}): enrich-message stashes it,
             ;; afterSendMessage commits it under the STASHED key —
             ;; not a recomputed one, because the user may have
             ;; switched conversations in between and the data belongs
             ;; to the conversation it was computed for.
             pending-send*    (volatile! nil)
             ;; The connection is created lazily, AFTER the config
             ;; fail-fast: a session whose environment is not configured
             ;; must not even open the outlet. Both wrappers are no-ops
             ;; while there is no connection.
             conn*       (volatile! nil)
             post-event! (fn [event-name payload]
                           (when-let [conn @conn*]
                             ((:post-event! conn) event-name payload)))
             close!      (fn []
                           (when-let [conn @conn*]
                             (vreset! conn* nil)
                             ((:close! conn))))

             advance!
             (fn [new-state]
               (when-not @cancelled?
                 (reset! state* new-state)))

             fail!
             (fn fail!
               ([reason] (fail! reason nil))
               ([reason data]
                (log/wrn :hint "assistant: session setup failed"
                         :reason reason :data data)
                (advance! [:error reason])))

             finish!
             (fn []
               (when (and (not @cancelled?)
                          (not @finished*))
                 (vreset! finished* true)
                 ;; Only now — after the ai:connectX success and the
                 ;; action it chose (openChat dispatch or the restore
                 ;; outcome) — is the assistant really up.
                 (post-event! "initialized" #js {"timestamp" (now-ts)})
                 (advance! :ready)))

             ;; v3: variadic on purpose. The documented before-send
             ;; signature has two arguments, but the real host SDK calls
             ;; the hook with THREE, and a fixed arity made that third
             ;; argument throw "Invalid arity: 3" at send time. The
             ;; session id is taken from whichever argument carries it
             ;; (see assistant/session-id-from-args); the rest is
             ;; ignored.
             enrich-message
             (fn enrich-message
               [message & args]
               (try
                 (when (object? message)
                   (obj/set! message "envs"
                             (assistant/build-message-envs
                              (mf/ref-val page-id-ref)
                              (mf/ref-val file-id-ref)
                              (embed/doc-content)
                              (embed/doc-title)
                              (obj/get message "envs")))
                   ;; v3: append the CURRENT selection context, only to
                   ;; contents-bearing text messages (a {questionId,
                   ;; answers} message has no contents array). The key
                   ;; resolution prefers what the SDK hands over, then
                   ;; the tracked id, then unsaved; the cache and the
                   ;; store are read live at send time. The store read
                   ;; is exactly [:workspace-local :selected] through
                   ;; dsh/process-selected — the same processed
                   ;; selection the chip renders.
                   (when (array? (obj/get message "contents"))
                     (let [state    @st/state
                           objects  (dsh/lookup-page-objects state)
                           selected (dsh/lookup-selected state)
                           key      (assistant/selection-context-key
                                     (mf/ref-val file-id-ref)
                                     (or (assistant/session-id-from-args args message)
                                         (deref session-id*)))
                           {:keys [text next-cache]}
                           (assistant/selection-context
                            {:cache    (get @selection-context-cache* key)
                             :objects  objects
                             :selected selected})]
                       ;; ONE text entry at the END of contents. The
                       ;; text is the fixed, never localized Chinese
                       ;; protocol and may carry user design data —
                       ;; never log it.
                       (.push (obj/get message "contents")
                              #js {"type" "text" "value" text})
                       ;; Only stashed here: the commit happens in
                       ;; afterSendMessage (see forward!).
                       (vreset! pending-send* {:key key :cache next-cache}))))
                 (catch :default cause
                   ;; A frozen/sealed SDK message object cannot be
                   ;; enriched and a context computation failure must
                   ;; not throw into the SDK's own callback: hand the
                   ;; message back untouched. A failed send never
                   ;; advances the cache; the retry recomputes and
                   ;; carries the data again.
                   (log/wrn :hint "assistant: unable to enrich the SDK message" :cause cause)))
               message)

             forward!
             (fn [event-name]
               (fn [data]
                 (when (= event-name "onMessageFinish")
                   (swap! storage/global assoc new-badge-dismissed-key true))
                 ;; v3: the commit point of the incremental cache, with
                 ;; the stash's OWN key. The SDK may never call this —
                 ;; then the cache never advances and every message
                 ;; resends the full selection (the safe direction).
                 (when (= event-name "afterSendMessage")
                   (when-let [{:keys [key cache]} @pending-send*]
                     (vreset! pending-send* nil)
                     (swap! selection-context-cache* assoc key cache)))
                 (post-event! event-name (event-payload data))))

             ;; v3: ai:changeSession is out of the generic forwarding —
             ;; it must also sync the locally tracked session id and the
             ;; cache (change-session-handler below). ai:connectX is out
             ;; too: it also gates the handshake chat auto-open
             ;; (connect-handler below). The other events keep flowing
             ;; exactly as before.
             sdk-forward-handlers
             (into {}
                   (comp (remove #(or (= "ai:createNewSession" %)
                                      (= "ai:changeSession" %)
                                      (= "ai:connectX" %)))
                         (map (fn [event-name] [event-name (forward! event-name)])))
                   assistant/sdk-forward-events)

             ;; v3: the SDK just delivered the real id of the
             ;; conversation the component was tracking as unsaved:
             ;; move the file's unsaved cache entry to the real key and
             ;; re-key an unacknowledged send computed under the unsaved
             ;; key — the SDK may announce the id BEFORE it acknowledges
             ;; the first send, and the commit must land on the real
             ;; conversation.
             name-unsaved-conversation!
             (fn [session-id]
               (let [file-id     (mf/ref-val file-id-ref)
                     unsaved-key (assistant/selection-context-key file-id assistant/unsaved)]
                 (migrate-unsaved-cache! file-id session-id)
                 (when (= (:key @pending-send*) unsaved-key)
                   (vreset! pending-send*
                            (assoc @pending-send*
                                   :key (assistant/selection-context-key
                                         file-id session-id))))))

             create-session-handler
             (fn [data]
               (when-not @cancelled?
                 (let [session-id (when (object? data) (obj/get data "sessionId"))]
                   (when (and (string? session-id) (pos? (count session-id)))
                     (name-unsaved-conversation! session-id)
                     (assistant/save-session-id!
                      (mf/ref-val profile-id-ref) (mf/ref-val file-id-ref) session-id
                      {:max-files cf/x-front-session-cache-max-files})
                     (reset! session-id* session-id)))
                 ;; one-way host notification, after the local
                 ;; persistence, whether or not the event carried a
                 ;; usable session id
                 (post-event! "ai:createNewSession" (event-payload data))))

             ;; v3: ai:changeSession syncs the locally tracked session id
             ;; (previously only forwarded to the host): without it the
             ;; SDK switching conversations internally would key the
             ;; incremental cache on a stale id. The localStorage session
             ;; memory is deliberately NOT touched here. The host page
             ;; contract is unchanged: the event is still forwarded
             ;; exactly as before, always.
             change-session-handler
             (fn [data]
               (when-not @cancelled?
                 (let [session-id (assistant/sdk-session-id data nil)]
                   (if (some? session-id)
                     (do
                       ;; A non-empty id: when nothing was tracked, the
                       ;; SDK just named the unsaved conversation we
                       ;; were in; when something was, this is a plain
                       ;; switch and the id wins either way.
                       (when (nil? (deref session-id*))
                         (name-unsaved-conversation! session-id))
                       (reset! session-id* session-id))
                     (do
                       ;; An empty id: the SDK moved to a conversation
                       ;; without an id yet (a new one).
                       (reset! session-id* nil)
                       (clear-unsaved-cache! (mf/ref-val file-id-ref)))))
                 (post-event! "ai:changeSession" (event-payload data))))

             start-auto-open!
             (fn start-auto-open!
               ([] (start-auto-open! {}))
               ([{:keys [on-opened! on-exhausted!]
                  :or {on-opened! finish!
                       on-exhausted! finish!}}]
                ;; Only the FIRST successful ai:connectX of this tab
                ;; session auto-opens the handshake chat: a later expert
                ;; switch must not reopen it. The live cancel fn doubles
                ;; as the "already started" marker (cleanup nils it, but
                ;; cancelled? then guards any late handler).
                (when (nil? @auto-open-cancel)
                  (let [resolved-open-chat! (volatile! nil)]
                    (vreset! auto-open-cancel
                             (assistant/start-auto-open!
                              {:values! (fn []
                                          [(embed/prompt)
                                           (embed/attachments)
                                           (embed/doc-title)])
                               :open-chat-ready? (fn []
                                                   (let [open-chat! (:open-chat! (fresh-sdk-tools))]
                                                     (vreset! resolved-open-chat! open-chat!)
                                                     (some? open-chat!)))
                               :open-chat! (fn [prompt options]
                                             ;; Never log the values
                                             ;; themselves: the prompt may be
                                             ;; sensitive host content.
                                             (when-let [open-chat! @resolved-open-chat!]
                                               (vreset! resolved-open-chat! nil)
                                               (let [attachments (obj/get options "attachments")]
                                                 (log/inf :hint "assistant: dispatching SDK openChat"
                                                          :prompt-length (when (string? prompt) (count prompt))
                                                          :trigger-answer (obj/get options "triggerAnswer")
                                                          :new-session (obj/get options "newSession")
                                                          :attachments-count (if (array? attachments)
                                                                               (alength attachments)
                                                                               0)))
                                               (try
                                                 (let [result (open-chat! prompt options)
                                                       thenable? (and (some? result)
                                                                      (fn? (obj/get result "then")))]
                                                   (log/inf :hint "assistant: SDK openChat dispatched"
                                                            :async thenable?)
                                                   (when thenable?
                                                     (-> (adopt-sdk-result result)
                                                         (p/then
                                                          (fn [_]
                                                            (log/inf :hint "assistant: SDK openChat resolved")))
                                                         (p/catch
                                                          (fn [cause]
                                                            (log/wrn :hint "assistant: SDK openChat rejected"
                                                                     :cause cause))))))
                                                 (catch :default cause
                                                   (log/wrn :hint "assistant: auto open chat failed"
                                                            :cause cause)))))
                               :on-opened! on-opened!
                               :on-exhausted! on-exhausted!
                               :schedule! js/setTimeout
                               :cancel!  js/clearTimeout}))))))

             ;; Runs only after a successful ai:connectX (the SDK tools
             ;; are unusable before init finishes). It either restores
             ;; the last session via changeSessionId or, when no session
             ;; was saved, does nothing — but it always settles the UI
             ;; through continue!, which also performs the doc-title-only
             ;; attach (that branch keeps the current session, so it
             ;; complements a restore instead of replacing it).
             restore!
             (fn []
               (let [saved-id (assistant/load-saved-session-id
                               (mf/ref-val profile-id-ref)
                               (mf/ref-val file-id-ref))

                     continue!
                     (fn []
                       (if (and (nil? @auto-open-cancel)
                                (assistant/open-chat-doc-title-request?
                                 (embed/doc-title)))
                         (start-auto-open!)
                         (finish!)))

                     ;; The restore outcome handlers, kept out of the
                     ;; opts map below so each path stays readable.
                     on-restored!
                     (fn [_]
                       (when-not @cancelled?
                         (assistant/touch-session-id!
                          (mf/ref-val profile-id-ref)
                          (mf/ref-val file-id-ref))
                         (reset! session-id* saved-id)
                         (continue!)))

                     on-failed!
                     (fn [cause]
                       (log/wrn :hint
                                "assistant: could not restore the last session, starting a new one"
                                :cause cause)
                       ;; every side effect sits behind the cancelled?
                       ;; guard: after teardown the SDK global may
                       ;; already belong to the next tab instance, so a
                       ;; fallback would clobber its restored session
                       ;; and a clear would drop a live entry; a bad id
                       ;; left behind self-heals on the next entry
                       (when-not @cancelled?
                         (assistant/clear-saved-session-id!
                          (mf/ref-val profile-id-ref)
                          (mf/ref-val file-id-ref))
                         (reset! session-id* nil)
                         (if-let [fallback! (:change-session-id! (fresh-sdk-tools))]
                           (try (fallback! "")
                                (catch :default cause
                                  (log/wrn :hint
                                           "assistant: could not arm a new session after a failed restore"
                                           :cause cause)))
                           (log/wrn :hint
                                    "assistant: no SDK changeSessionId available after a failed restore"))
                         (continue!)))

                     on-exhausted!
                     (fn []
                       (log/wrn :hint
                                "assistant: the changeSessionId tool never showed up, keeping the cache and starting a fresh session"
                                :attempts assistant/restore-max-attempts)
                       (when-not @cancelled?
                         (reset! session-id* nil)
                         (continue!)))]
                 (if (nil? saved-id)
                   (continue!)
                   (vreset! restore-cancel
                            (assistant/start-restore-wait!
                             {:tools!     (fn [] (:change-session-id! (fresh-sdk-tools)))
                              :schedule!  js/setTimeout
                              :cancel!    js/clearTimeout
                              ;; :ready! below is the UTIL callback
                              ;; "tool found", not the component's
                              ;; finish!
                              :ready!     (fn [change!]
                                            ;; settle-restore! owns the
                                            ;; outcome discrimination
                                            ;; (success sentinel vs
                                            ;; rejection reason); it is
                                            ;; util-level and unit tested
                                            (assistant/settle-restore!
                                             {:change!      change!
                                              :saved-id     saved-id
                                              :adopt!       adopt-sdk-result
                                              :on-restored! on-restored!
                                              :on-failed!   on-failed!}))
                              :exhausted! on-exhausted!})))))

             ;; ai:connectX is both forwarded to the host page (the contract is
             ;; unchanged) and the SDK's "init finished" signal: the FIRST
             ;; success decides what this tab session does — the handshake
             ;; chat when the embed carried a prompt/attachments, the
             ;; previous-session restore otherwise. getTools() is only
             ;; valid once init finished, so nothing may call it before
             ;; this event; the snapshot is taken here.
             connect-handler
             (fn [data]
               (when (and (not @cancelled?)
                          (not @decided*)
                          (assistant/connect-success? data))
                 (vreset! decided* true)
                 (reset! sdk-tools* (fresh-sdk-tools))
                 (if (assistant/open-chat-request? (embed/prompt) (embed/attachments))
                   ;; Prompt/attachments: only openChat, never
                   ;; changeSessionId. If the SDK never exposes the
                   ;; openChat tool within the poll window, restore the
                   ;; last session instead so the tab still ends usable.
                   (do
                     (log/inf :hint "assistant: SDK connected, opening the handshake chat")
                     (start-auto-open! {:on-exhausted! restore!}))
                   (do
                     (log/inf :hint "assistant: SDK connected, restoring the previous session")
                     (restore!))))
               (post-event! "ai:connectX" (event-payload data)))

             arm-ready!
             (fn [^js sdk]
               (when-not @cancelled?
                 (log/inf :hint "assistant: SDK init/render done, waiting for ai:connectX")
                 (when-let [on (when (object? sdk) (obj/get sdk "on"))]
                   (when (fn? on)
                     (doseq [[event-name handler] sdk-forward-handlers]
                       (try
                         (on event-name handler)
                         (catch :default cause
                           (log/wrn :hint "assistant: could not subscribe to the SDK event"
                                    :event event-name :cause cause))))
                     (try
                       (on "ai:createNewSession" create-session-handler)
                       (on "ai:changeSession" change-session-handler)
                       (on "ai:connectX" connect-handler)
                       (catch :default cause
                         (log/wrn :hint "assistant: could not subscribe to the SDK session events"
                                  :cause cause)))))
                 ;; initialized and :ready are NOT sent here anymore: the
                 ;; connectX handler above triggers the action, and
                 ;; finish! runs once that action settles.
                 nil))

             init-and-render!
             (fn [^js sdk id-token]
               (try
                 (let [config (assistant/build-init-config
                               {:id-token       id-token
                                :app-name       cf/x-front-app-name
                                :agent-id       cf/x-front-agent-id
                                :skill-name     cf/x-front-skill-name
                                :platform-env   cf/x-front-platform-env
                                :prompts        (assistant/parse-prompts
                                                 cf/x-front-prompts)
                                :welcome-render cf/x-front-welcome-render}
                               {:enrich-message enrich-message
                                :forward!       forward!})]
                   (-> (adopt-sdk-result (.init sdk config))
                       (p/then (fn [_]
                                 (adopt-sdk-result (.render sdk mount-dom-id))))
                       (p/then (fn [_]
                                 (when-not @cancelled?
                                   (arm-ready! sdk))))
                       (p/catch
                        (fn [cause]
                          (log/err :hint "assistant: SDK initialization failed" :cause cause)
                          (fail! :sdk-init)))))
                 (catch :default cause
                   (log/err :hint "assistant: SDK initialization failed" :cause cause)
                   (fail! :sdk-init))))

             check-sdk!
             (fn [id-token]
               (advance! :initializing)
               (let [^js sdk (unchecked-get ug/global sdk-global-name)]
                 (if (and (object? sdk)
                          (fn? (obj/get sdk "init"))
                          (fn? (obj/get sdk "render")))
                   (init-and-render! sdk id-token)
                   (fail! :sdk-global))))

             load-sdk!
             (fn [id-token]
               (advance! :loading-sdk)
               ;; Drop any stale node left over from an older session
               ;; before injecting this one.
               (dom/remove! (dom/query sdk-script-selector))
               (let [script (dom/create-element "script")
                     loaded (p/create
                             (fn [resolve]
                               (set! (.-onload script) (fn [] (resolve :loaded)))
                               (set! (.-onerror script) (fn [_event] (resolve :failed)))))]
                 (dom/set-attribute! script "src" cf/x-front-sdk)
                 (dom/set-attribute! script sdk-script-attribute "")
                 (dom/append-child! (.-head ug/document) script)
                 (p/then loaded
                         (fn [status]
                           (when-not @cancelled?
                             (if (= status :failed)
                               (fail! :sdk-load)
                               (check-sdk! id-token)))))))]

         (reset! sdk-tools* nil)
         (reset! session-id* nil)
         ;; v3: a new tab session starts a conversation from scratch
         ;; unless a saved one is restored (and a restored session has
         ;; its own cache key), so the file's not-yet-named entry is
         ;; dropped before anything else. Also covers the
         ;; restore-failure fallback (a fresh unsaved conversation) and
         ;; the tool-never-showed-up path (same, kept in the cache-less
         ;; state).
         (clear-unsaved-cache! (mf/ref-val file-id-ref))
         (advance! :waiting-token)
         (if-let [missing (seq (assistant/missing-config-keys
                                cf/x-front-app-name
                                cf/x-front-agent-id
                                cf/x-front-skill-name))]
           ;; Environment not configured: fail immediately, without
           ;; opening a connection or polling for a session that cannot
           ;; start. The log names the missing keys.
           (fail! :missing-config {:missing (vec missing)})
           (do
             (vreset! conn* (assistant/create-conn {}))
             (vreset! token-cancel
                      (assistant/start-token-wait!
                       {:read!      assistant/load-id-token
                        :ready!     (fn [id-token]
                                      (when-not @cancelled?
                                        (try (load-sdk! id-token)
                                             (catch :default cause
                                               (log/err :hint "assistant: unexpected error during session setup"
                                                        :cause cause)
                                               (fail! :sdk-init)))))
                        :exhausted! (fn []
                                      (fail! :token-missing
                                             {:attempts assistant/id-token-max-attempts}))
                        :schedule!  js/setTimeout
                        :cancel!    js/clearTimeout}))))

         (fn []
           (vreset! cancelled? true)
           ;; Fixed order: stop the polls first (their late ticks must not
           ;; revive the session), then the SDK, so its callbacks cannot
           ;; reach an already closed connection; then the script node,
           ;; then the global, then the connection itself. Every step is
           ;; nil guarded and the whole cleanup is idempotent.
           (when-let [cancel! @restore-cancel]
             (vreset! restore-cancel nil)
             (cancel!))
           (when-let [cancel! @token-cancel]
             (vreset! token-cancel nil)
             (cancel!))
           (when-let [cancel! @auto-open-cancel]
             (vreset! auto-open-cancel nil)
             (cancel!))
           (let [sdk (unchecked-get ug/global sdk-global-name)]
             (when (object? sdk)
               (let [off (obj/get sdk "off")]
                 (when (fn? off)
                   (try
                     (doseq [[event-name handler] sdk-forward-handlers]
                       (off event-name handler))
                     (off "ai:createNewSession" create-session-handler)
                     (off "ai:changeSession" change-session-handler)
                     (off "ai:connectX" connect-handler)
                     (catch :default _ nil))))
               (try
                 (let [destroy (obj/get sdk "destroy")]
                   (when (fn? destroy)
                     (destroy)))
                 (catch :default cause
                   (log/wrn :hint "assistant: SDK destroy failed" :cause cause)))))
           (dom/remove! (dom/query sdk-script-selector))
           (unchecked-set ug/global sdk-global-name nil)
           (close!)))))

    ;; v2: every entry into the history view fetches the list fresh
    ;; (spec: no caching); retry re-fetches bump history-attempt.
    (mf/use-effect
     (mf/deps view attempt (deref history-attempt*))
     (fn []
       (when (= :history view)
         (let [cancelled? (volatile! false)]
           (reset! history* :loading)
           (let [get-session-list! (:get-session-list! (fresh-sdk-tools))]
             (if (nil? get-session-list!)
               (do (log/wrn :hint "assistant: no SDK getSessionList available")
                   (reset! history* :error))
               (-> (try (adopt-sdk-result (get-session-list!))
                        (catch :default cause (p/rejected cause)))
                   (p/then (fn [^js result]
                             (when-not @cancelled?
                               (let [sessions (when (object? result)
                                                (obj/get result "sessions"))]
                                 (reset! history* [:ok (when (array? sessions) sessions)])))))
                   (p/catch (fn [cause]
                              (when-not @cancelled?
                                (log/wrn :hint "assistant: failed to load the session history"
                                         :cause cause)
                                (reset! history* :error)))))))
           (fn []
             (vreset! cancelled? true))))))

    ;; v3: the chip DOM sync. Trigger source 1: this effect reruns only
    ;; when the chip state really changes (named deps), applying it
    ;; immediately. Trigger source 2: the MutationObserver on the mount
    ;; subtree — childList + subtree + characterData, exactly these
    ;; three and NOT attributes — catches the SDK re-inserting the
    ;; quick-operation markup or rewriting the title itself; the
    ;; callback re-applies the same state (compare-before-assign in
    ;; sync-selection-chip! keeps the observer from looping on its own
    ;; writes). The mount div is always rendered by this component, but
    ;; the lookups stay nil-safe. An effect here must return a fn or
    ;; nil.
    (mf/use-effect
     (mf/deps chip-visible? chip-title)
     (fn []
       (let [mount  (dom/get-element mount-dom-id)
             apply! (fn [] (sync-selection-chip! mount chip-visible? chip-title))]
         (apply!)
         (when (some? mount)
           (let [observer (js/MutationObserver.
                           (fn [_mutations _observer]
                             (apply!)))]
             (.observe observer mount #js {"childList" true "subtree" true "characterData" true})
             (fn []
               (.disconnect observer)))))))

    ;; v3: dev-host test hook, mounted ONLY when the configured SDK is
    ;; the mock script: exposes the current page shapes and the
    ;; selection so the dev-host page can drive real selection events
    ;; (selectShapes emits the real ::select-shapes, running the whole
    ;; store → ref → chip chain; everything reads the store lazily at
    ;; call time). Lifecycle is the tab's: on cleanup the global is
    ;; removed ONLY when it still holds the very object this instance
    ;; installed — a newer tab instance may have installed its own hook
    ;; in the meantime.
    (mf/use-effect
     (fn []
       (when (and (string? cf/x-front-sdk)
                  (str/ends-with? cf/x-front-sdk "mock-assistant-sdk.js"))
         (let [list-shapes!
               (fn []
                 (let [objects (dsh/lookup-page-objects @st/state)]
                   (into-array
                    (->> objects
                         keys
                         (remove #(= uuid/zero %))
                         (map #(get objects %))
                         (sort-by (juxt #(str (:name %)) #(str (:id %))))
                         (take 200)
                         (map (fn [shape]
                                #js {"id"       (str (:id shape))
                                     "name"     (str (:name shape))
                                     "type"     (name (:type shape))
                                     "parentId" (str (:parent-id shape))
                                     "hidden"   (boolean (:hidden shape))}))))))

               hook #js {"listShapes"     list-shapes!
                         "selectShapes"   (fn [ids]
                                            (st/emit! (udw/select-shapes
                                                       (into (d/ordered-set)
                                                             (keep uuid/parse* ids)))))
                         "clearSelection" (fn []
                                            (st/emit! (udw/deselect-all)))
                         "getSelection"   (fn []
                                            (into-array
                                             (map str (dsh/lookup-selected @st/state))))}]
           ;; The same global the SDK itself lives on; the name is
           ;; owned by the dev-host page (see the spec).
           (unchecked-set ug/global "__penpotAssistantTest" hook)
           (fn []
             (when (identical? (unchecked-get ug/global "__penpotAssistantTest") hook)
               (unchecked-set ug/global "__penpotAssistantTest" nil)))))))

    (let [[_ reason :as error] (when (vector? state) state)
          history  (deref history*)
          sessions (when (vector? history) (second history))
          ;; v2.1: sessions grouped into the today / last 7 days / last
          ;; 30 days buckets; older ones are already dropped here, so
          ;; an all-old list renders the empty state.
          groups    (assistant/group-sessions-by-age sessions)]
      [:div {:class (stl/css :assistant-tab)}
       (if (= :history view)
         ;; history header row replaces the action bar entirely. The
         ;; back arrow is a hand-rolled svg because the spec asks for a
         ;; 19px glyph and icon* only renders the fixed s/m/l sizes.
         [:div {:class (stl/css :history-head)
                :role "button"
                :tab-index "0"
                :on-click on-back-to-chat!
                :on-key-down on-history-head-keydown!}
          [:svg {:class (stl/css :history-back-icon)
                 :width 19
                 :height 19
                 :aria-hidden true}
           [:use {:href "#icon-arrow-left"
                  :width 19
                  :height 19}]]
          [:span {:class (stl/css :history-head-label)}
           (tr "workspace.options.assistant.history")]]
         (when (and (= :ready state) (some? (deref sdk-tools*)))
           [:div {:class (stl/css :action-bar)}
            [:button {:type "button"
                      :class (stl/css :action-btn)
                      :on-click on-new-session!}
             [:> icon* {:icon-id i/session-new :size "m"}]
             (tr "workspace.options.assistant.new-session")]
            [:button {:type "button"
                      :class (stl/css :action-btn)
                      :on-click on-open-history!}
             [:> icon* {:icon-id i/session-history :size "m"}]
             (tr "workspace.options.assistant.history")]]))

       ;; The SDK mount div is NEVER conditionally rendered: the host
       ;; SDK owns its DOM and a React remount would destroy it. It is
       ;; only hidden while the history view is on. The hide is an
       ;; inline display:none instead of a css-module class so it cannot
       ;; be defeated by a stale or desynchronized css bundle — it
       ;; travels with the JS itself (verified broken in the real
       ;; environment as a class: the js carried the class while the
       ;; served css predated the rule).
       [:div {:id mount-dom-id
              :class (stl/css :mount)
              :style {:display (when (= :history view) "none")}}]

       (when (= :history view)
         (cond
           (or (nil? history) (= :loading history))
           [:div {:class (stl/css :history-state)}
            [:span {:class (stl/css :spinner)}]]

           (= :error history)
           [:div {:class (stl/css :history-state)}
            [:div {:class (stl/css :status-text)}
             (tr "workspace.options.assistant.history.error")]
            [:> button* {:variant "secondary"
                         :on-click on-history-retry!}
             (tr "labels.retry")]]

           (or (nil? sessions) (zero? (alength sessions)) (empty? groups))
           [:div {:class (stl/css :history-state)}
            [:div {:class (stl/css :status-text)}
             (tr "workspace.options.assistant.history.empty")]]

           :else
           [:div {:class (stl/css :history-list)}
            (for [{:keys [key sessions]} groups]
              [:div {:key (name key)
                     :class (stl/css :history-group)}
               [:div {:class (stl/css :history-group-title)}
                (tr (get history-group->i18n-key key))]
               (for [^js session sessions
                     :when (string? (obj/get session "uid"))]
                 (let [uid   (obj/get session "uid")
                       title (obj/get session "title")]
                   [:div {:key uid
                          :class (stl/css :history-item)
                          :on-click #(on-select-session! uid)}
                    [:span {:class (stl/css :history-item-title)}
                     (if (and (string? title) (pos? (count title)))
                       title
                       (tr "workspace.options.assistant.new-session"))]]))])]))

       (if error
         [:div {:class (stl/css :status)}
          [:div {:class (stl/css :status-text)}
           (tr (get error->i18n-key reason "workspace.options.assistant.error.sdk"))]
          [:> button* {:variant "secondary"
                       :on-click on-retry}
           (tr "labels.retry")]]

         (when (not= :ready state)
           [:div {:class (stl/css :status)}
            [:span {:class (stl/css :spinner)}]
            [:div {:class (stl/css :status-text)}
             (tr "workspace.options.assistant.loading")]]))])))
