;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns app.config
  (:require
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.flags :as flags]
   [app.common.logging :as log]
   [app.common.time :as ct]
   [app.common.uri :as u]
   [app.common.uuid :as uuid]
   [app.common.version :as v]
   [app.util.avatars :as avatars]
   [app.util.extends]
   [app.util.globals :refer [global location]]
   [app.util.navigator :as nav]
   [app.util.object :as obj]
   [app.util.storage :as sto]
   [app.util.timers :as ts]
   [cuerdas.core :as str]))

(set! *assert* js/goog.DEBUG)

;; --- Auxiliar Functions

(def valid-browsers
  #{:chrome :firefox :safari :safari-16 :safari-17 :safari-18 :safari-26 :edge :other})

(def valid-platforms
  #{:windows :linux :macos :other})

(defn- parse-browser
  []
  (let [user-agent (-> (nav/get-user-agent) str/lower)
        check-chrome? (fn [] (str/includes? user-agent "chrom"))
        check-firefox? (fn [] (str/includes? user-agent "firefox"))
        check-edge? (fn [] (str/includes? user-agent "edg"))
        check-safari? (fn [] (str/includes? user-agent "safari"))
        check-safari-16? (fn [] (and (check-safari?) (str/includes? user-agent "version/16")))
        check-safari-17? (fn [] (and (check-safari?) (str/includes? user-agent "version/17")))
        check-safari-18? (fn [] (and (check-safari?) (str/includes? user-agent "version/18")))
        check-safari-26? (fn [] (and (check-safari?) (str/includes? user-agent "version/26")))]
    (cond
      ^boolean (check-edge?)      :edge
      ^boolean (check-chrome?)    :chrome
      ^boolean (check-firefox?)   :firefox
      ^boolean (check-safari-16?) :safari-16
      ^boolean (check-safari-17?) :safari-17
      ^boolean (check-safari-18?) :safari-18
      ^boolean (check-safari-26?) :safari-26
      ^boolean (check-safari?)    :safari
      :else                       :unknown)))

(defn- parse-platform
  []
  (let [user-agent     (str/lower (nav/get-user-agent))
        check-windows? (fn [] (str/includes? user-agent "windows"))
        check-linux?   (fn [] (str/includes? user-agent "linux"))
        check-macos?   (fn [] (str/includes? user-agent "mac os"))]
    (cond
      ^boolean (check-windows?) :windows
      ^boolean (check-linux?)   :linux
      ^boolean (check-macos?)   :macos
      :else            :other)))

(defn- parse-target
  [global]
  (if (some? (obj/get global "document"))
    :browser
    :webworker))

(defn- parse-flags
  [global]
  (let [flags (obj/get global "penpotFlags" "")
        flags (sequence (map keyword) (str/words flags))]
    (flags/parse flags/default flags)))

(defn- parse-version
  [global]
  (-> (obj/get global "penpotVersion")
      (v/parse)))

(defn parse-build-date
  [global]
  (let [date (obj/get global "penpotBuildDate")]
    (if (= date "%buildDate%")
      "unknown"
      date)))

;; --- Compile-time version tag
;;
;; This value is baked into the compiled JS at build time via closure-defines,
;; so it travels with the JS bundle. In contrast, `version-tag` (below) is read
;; at runtime from globalThis.penpotVersionTag which is set by the always-fresh
;; index.html. Comparing the two lets us detect when the browser has loaded
;; stale cached JS files.

(goog-define compiled-version-tag "develop")

;; --- Global Config Vars

(def default-theme  "default")
(def default-language "en")

(def themes               (obj/get global "penpotThemes"))

(def build-date           (parse-build-date global))
(def flags                (parse-flags global))
(def target               (parse-target global))
(def browser              (parse-browser))
(def platform             (parse-platform))
(def session-id           (uuid/next))

(def version              (parse-version global))
(def version-tag          (obj/get global "penpotVersionTag"))


(defn stale-build?
  "Returns true when the compiled JS was built with a different version
  tag than the one present in the current index.html. This indicates
  the browser has cached JS from a previous deployment."
  ^boolean
  []
  (not= compiled-version-tag version-tag))

;; --- Throttled reload
;;
;; A generic reload mechanism with loop protection via sessionStorage.
;; Used by both the boot-time stale-build check and the runtime
;; stale-asset error handler.

(def ^:private reload-storage-key "penpot-last-reload-timestamp")
(def ^:private reload-cooldown-ms 30000)

(defn throttled-reload
  "Force a hard page reload unless one was already triggered within the
  last 30 seconds (tracked in sessionStorage). Returns true when a
  reload is initiated, false when suppressed."
  [& {:keys [reason]}]
  (let [now     (ct/now)
        prev-ts (-> (sto/get-item sto/session-storage reload-storage-key)
                    (d/parse-integer))]
    (if (and (some? prev-ts)
             (< (- now prev-ts) reload-cooldown-ms))
      (do
        (log/wrn :hint "reload suppressed (cooldown active)"
                 :reason reason)
        false)
      (do
        (log/wrn :hint "forcing page reload" :reason reason)
        (sto/set-item sto/session-storage reload-storage-key (str now))
        (ts/asap #(.reload ^js location true))
        true))))

(def saas?                (obj/get global "penpotIsSaas" false))
(def terms-of-service-uri (obj/get global "penpotTermsOfServiceURI"))
(def oidc-name            (obj/get global "penpotOIDCName"))
(def privacy-policy-uri   (obj/get global "penpotPrivacyPolicyURI"))
(def help-center-uri      (obj/get global "penpotHelpCenterURI"))
(def learning-center-uri  (obj/get global "penpotLearningCenterURI"))
(def faq-uri              (obj/get global "penpotFaqURI" "https://doc.cmbchina.com/f/v?id=_4bUPbq"))
(def penpot-hub-uri       (obj/get global "penpotHubURI"))
(def flex-help-uri        (obj/get global "penpotGridHelpURI"))
(def grid-help-uri        (obj/get global "penpotGridHelpURI"))
(def plugins-list-uri     (obj/get global "penpotPluginsListURI"))
(def plugins-whitelist    (into #{} (obj/get global "penpotPluginsWhitelist" [])))

;; Component ids (lowercase uuid strings) that enable the table
;; insert-row/insert-column context menu actions. Configured via
;; `penpotTableComponentIds` in resources/config.js.
(def table-component-ids
  (into #{} (map str) (obj/get global "penpotTableComponentIds" [])))
(def auto-unbind-library-ids
  "Set of library (file) ids whose component instances are auto-detached
  when instantiated by dragging from the assets sidebar."
  (into #{} (keep uuid/coerce) (obj/get global "penpotAutoUnbindLibraryIds" [])))

(def default-expanded-asset-groups
  "Library/group paths pre-expanded on the assets sidebar when a workspace
  is opened. Configured via `penpotDefaultExpandedAssetGroups` in
  resources/config.js. Each entry is `{:library-id <uuid> :groups [<path>]}`
  where `<path>` is a slash separated component `:path` prefix. Malformed
  entries are silently dropped."
  (->> (obj/get global "penpotDefaultExpandedAssetGroups" [])
       (into [] (keep (fn [entry]
                        (let [library-id (some-> (obj/get entry "libraryId") uuid/coerce)
                              groups     (->> (obj/get entry "groups" [])
                                              (into [] (keep (fn [path]
                                                               (when (and (string? path)
                                                                          (not (str/blank? path)))
                                                                 path)))))]
                          (when (and (some? library-id) (seq groups))
                            {:library-id library-id :groups groups})))))))

(def default-palette-library-id
  "Shared library (file) id pre-selected in the 调色盘 colour palette's
  library selector when a workspace is opened. Configured via
  `penpotDefaultPaletteLibrary` in resources/config.js as a single
  lowercase-uuid string. Returns nil when absent or malformed, so the
  palette falls back to 最近颜色."
  (some-> (obj/get global "penpotDefaultPaletteLibrary") uuid/coerce))

(defn parse-boolean
  "Coerces a `js/config.js` value into a boolean. Only real booleans and the
  strings \"true\"/\"false\" (case insensitive) are accepted; anything else,
  including a typo, falls back to `default` instead of being silently read as
  truthy. This mirrors how the nginx entrypoint rejects non-boolean values of
  the matching environment variable. Public so the fork knobs relying on it
  can be unit-tested."
  [value default]
  (cond
    (boolean? value) value
    (string? value)  (case (str/lower value)
                       "true"  true
                       "false" false
                       default)
    :else            default))

(def hide-tokens
  "When true the tokens (变量) UI is hidden: the workspace left sidebar
  Tokens tab, the colorpicker token block and the token-list button of the
  applied-token row in the right sidebar. Configured via `penpotHideTokens`
  in resources/config.js and defaults to true.

  Read once while this namespace loads, so flipping the global at runtime
  has no effect: the page must be reloaded."
  (parse-boolean (obj/get global "penpotHideTokens" nil) true))

(def embed-parent-origin
  "Origin of the third party system embedding this application in an
  iframe. Used both as the `postMessage` target origin and to validate
  the origin of the received credentials. Configured via
  `penpotEmbedParentOrigin` in resources/config.js. When absent or not a
  valid absolute url, the handshake falls back to a wildcard target
  origin and accepts credentials from any window."
  (obj/get global "penpotEmbedParentOrigin"))

(def embed-timeout-ms
  "How long the boot waits for the iframe credentials before starting up
  anyway. Configured via `penpotEmbedTimeoutMs` in resources/config.js."
  (d/parse-integer (obj/get global "penpotEmbedTimeoutMs") 5000))

(def embed-boot-deadline-ms
  "How long the embedded app keeps waiting for either the postMessage
   credentials or a working auth cookie before giving up and booting
   logged-out (degraded boot, same behavior as the old fixed timeout).
   Must be >= embed-timeout-ms to make sense. Configured via
   `penpotEmbedBootDeadlineMs` in resources/config.js."
  (d/parse-integer (obj/get global "penpotEmbedBootDeadlineMs") 30000))

(def x-front-sdk
  "URI of the host AI assistant JS SDK script. When set and the app is
   embedded in an iframe (`app.util.embed/embedded?`), the workspace shows
   the AI assistant tab and loads the SDK from this URI; nil (the default)
   keeps the tab hidden. Accepts an absolute http(s) URL or a root
   relative path. Blank strings are normalized to nil, so consumers can
   just check `some?`. Configured via `penpotXFrontSdk` in
   resources/config.js (docker: `PENPOT_X_FRONT_SDK`)."
  (let [value (obj/get global "penpotXFrontSdk")]
    (when (string? value)
      (let [value (str/trim value)]
        (when-not (str/blank? value)
          value)))))

(def x-front-app-name
  "Application name handed to the host AI assistant SDK init config.
   Configured via `penpotXFrontAppName` in resources/config.js (docker:
   `PENPOT_X_FRONT_APP_NAME`). Blank values are normalized to nil; the
   assistant tab fail-fasts with :missing-config when any of the three
   x-front init strings is nil. Only meaningful together with
   `penpotXFrontSdk`."
  (let [value (obj/get global "penpotXFrontAppName")]
    (when (string? value)
      (let [value (str/trim value)]
        (when-not (str/blank? value)
          value)))))

(def x-front-agent-id
  "Agent id handed to the host AI assistant SDK init config. Configured
   via `penpotXFrontAgentId` in resources/config.js (docker:
   `PENPOT_X_FRONT_AGENT_ID`). Blank values are normalized to nil."
  (let [value (obj/get global "penpotXFrontAgentId")]
    (when (string? value)
      (let [value (str/trim value)]
        (when-not (str/blank? value)
          value)))))

(def x-front-skill-name
  "Skill name handed to the host AI assistant SDK init config (also the
   `defaultSkillName` the SDK receives). Configured via
   `penpotXFrontSkillName` in resources/config.js (docker:
   `PENPOT_X_FRONT_SKILL_NAME`). Blank values are normalized to nil."
  (let [value (obj/get global "penpotXFrontSkillName")]
    (when (string? value)
      (let [value (str/trim value)]
        (when-not (str/blank? value)
          value)))))

(def x-front-platform-env
  "Optional platform environment handed to the host AI assistant SDK
   init config as `xPlatformEnv`. Configured via `penpotXFrontPlatformEnv`
   in resources/config.js (docker: `PENPOT_X_FRONT_PLATFORM_ENV`). Blank
   values are normalized to nil, and nil means the key is not sent to
   the SDK at all (it reads `undefined`), so this one is never part of
   the assistant tab's missing-config check. Only meaningful together
   with `penpotXFrontSdk`."
  (let [value (obj/get global "penpotXFrontPlatformEnv")]
    (when (string? value)
      (let [value (str/trim value)]
        (when-not (str/blank? value)
          value)))))

(def x-front-prompts
  "Optional recommended prompts handed to the host AI assistant SDK
   init config as `prompts`. Configured via `penpotXFrontPrompts` in
   resources/config.js (docker: `PENPOT_X_FRONT_PROMPTS`) — a single
   `|` separated string, split further down by
   `app.util.embed.assistant/parse-prompts`, so the raw trimmed string
   is kept here. Blank values are normalized to nil, and nil means an
   empty prompt list is sent (this one never makes the assistant tab
   fail). Only meaningful together with `penpotXFrontSdk`."
  (let [value (obj/get global "penpotXFrontPrompts")]
    (when (string? value)
      (let [value (str/trim value)]
        (when-not (str/blank? value)
          value)))))

(def x-front-welcome-render
  "Optional welcome content handed to the host AI assistant SDK init
   config as `welcomeRender` (the welcome section shown at the top of a
   new chat). The SDK accepts a string or a fn returning one; the
   environment can only carry the string form, which is passed through
   untouched (no parsing). Configured via `penpotXFrontWelcomeRender`
   in resources/config.js (docker: `PENPOT_X_FRONT_WELCOME_RENDER`).
   Blank values are normalized to nil, and nil means the key is not
   sent to the SDK at all (it keeps its own default welcome), so this
   one is never part of the assistant tab's missing-config check. Only
   meaningful together with `penpotXFrontSdk`."
  (let [value (obj/get global "penpotXFrontWelcomeRender")]
    (when (string? value)
      (let [value (str/trim value)]
        (when-not (str/blank? value)
          value)))))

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

(defn parse-beginner-guide-videos
  "Turns `penpotBeginnerGuideVideos` into a {id url} map. Blank or non-string
   values are dropped so a missing URL falls through to the modal placeholder.
   Accepts a JS object (from `js/config.js`) or a Clojure map (tests)."
  [value]
  (let [entries (cond
                  (map? value)
                  value

                  (and (some? value)
                       (not (array? value))
                       (= "object" (goog/typeOf value)))
                  (js->clj value :keywordize-keys false)

                  :else
                  nil)]
    (into {}
          (keep (fn [[k v]]
                  (let [id  (cond
                              (string? k)  k
                              (keyword? k) (name k)
                              :else        nil)
                        url (when (string? v) (str/trim v))]
                    (when (and (some? id)
                               (not (str/blank? id))
                               (some? url)
                               (not (str/blank? url)))
                      [id url]))))
          entries)))

(def beginner-guide-videos
  "CDN URL per 新手基础操作 card id. Configured via `penpotBeginnerGuideVideos`
   in resources/config.js so ops can change URLs without a frontend rebuild.

   Read once while this namespace loads, so flipping the global at runtime
   has no effect: the page must be reloaded."
  (parse-beginner-guide-videos (obj/get global "penpotBeginnerGuideVideos")))

(def show-beginner-guide
  "When true, the first visit to a workspace opens the 新手基础操作 modal
   and the help-center menu lists 新手引导视频. Configured via
   `penpotShowBeginnerGuide` in resources/config.js and defaults to true.

   Read once while this namespace loads, so flipping the global at runtime
   has no effect: the page must be reloaded."
  (parse-boolean (obj/get global "penpotShowBeginnerGuide" nil) true))

(def templates-uri        (obj/get global "penpotTemplatesURI" "https://penpot.github.io/penpot-files/"))
(def upload-chunk-size    (obj/get global "penpotUploadChunkSize" (* 1024 1024 25))) ;; 25 MiB

;; We set the current parsed flags under common for make
;; it available for common code without the need to pass
;; the flags all arround on parameters.
(set! app.common.flags/*current* flags)

(defn- normalize-uri
  [uri-str]
  ;; Ensure that the path always ends with "/"; this ensures that
  ;; all path join operations works as expected.
  (u/ensure-path-slash uri-str))

(def public-uri
  (normalize-uri (or (obj/get global "penpotPublicURI")
                     (obj/get location "origin"))))

(def mcp-ws-uri
  (or (some-> (obj/get global "penpotMcpServerURI") u/uri)
      (u/join public-uri "mcp/ws")))

(def rasterizer-uri
  (or (some-> (obj/get global "penpotRasterizerURI") normalize-uri)
      public-uri))

(def worker-uri
  (-> public-uri
      (u/join "js/worker/main.js")
      (get :path)
      (str "?version=" version-tag)))

(defn external-feature-flag
  [flag value]
  (let [f (obj/get global "externalFeatureFlag")]
    (when (fn? f)
      (f flag value))))

(defn external-session-id
  []
  (let [f (obj/get global "externalSessionId")]
    (when (fn? f) (f))))

(defn external-context-info
  []
  (let [f (obj/get global "externalContextInfo")]
    (when (fn? f) (f))))

(defn external-notify-register-success
  [profile-id]
  (let [f (obj/get global "externalNotifyRegisterSuccess")]
    (when (fn? f) (f (str profile-id)))))

(defn initialize-external-context-info
  []
  (let [f (obj/get global "initializeExternalConfigInfo")]
    (when (fn? f) (f))))

(def mcp-server-url (-> public-uri u/ensure-path-slash (u/join "mcp/stream") str))
(def mcp-help-center-uri "https://help.penpot.app/mcp/")

;; --- Helper Functions

(defn ^boolean check-browser? [candidate]
  (dm/assert! (contains? valid-browsers candidate))
  (if (= candidate :safari)
    (contains? #{:safari :safari-16 :safari-17 :safari-18 :safari-26} browser)
    (= candidate browser)))

(defn ^boolean check-platform? [candidate]
  (dm/assert! (contains? valid-platforms candidate))
  (= candidate platform))

(defn resolve-profile-photo-url
  [{:keys [photo-id fullname name color] :as profile}]
  (if (nil? photo-id)
    (avatars/generate {:name (or fullname name) :color color})
    (dm/str (u/join public-uri "assets/by-id/" photo-id))))

(defn resolve-team-photo-url
  [{:keys [photo-id name] :as team}]
  (if (nil? photo-id)
    (avatars/generate {:name name})
    (dm/str (u/join public-uri "assets/by-id/" photo-id))))

(defn resolve-media
  [id]
  (dm/str (u/join public-uri "assets/by-id/" (str id))))

(defn resolve-file-media
  ([media]
   (resolve-file-media media false))
  ([{:keys [id data-uri] :as media} thumbnail?]
   (or data-uri
       (dm/str
        (cond-> (u/join public-uri "assets/by-file-media-id/")
          (true? thumbnail?) (u/join (dm/str id "/thumbnail"))
          (false? thumbnail?) (u/join (dm/str id)))))))

(defn resolve-href
  [resource]
  (let [href (-> public-uri
                 (u/ensure-path-slash)
                 (u/join resource)
                 (get :path))]
    (str href "?version=" version-tag)))
