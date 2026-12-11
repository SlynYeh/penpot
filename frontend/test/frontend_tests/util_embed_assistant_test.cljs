;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns frontend-tests.util-embed-assistant-test
  (:require
   [app.common.transit :as transit]
   [app.config :as cf]
   [app.util.embed.assistant :as assistant]
   [app.util.object :as obj]
   [cljs.test :as t :include-macros true]
   [promesa.core :as p]))

(def ^:private parent-origin "https://portal.example.com")

(defn- fake-io
  "Injectable postMessage double: records every posted message together
  with the target origin it was addressed to."
  []
  (let [posted (atom [])]
    {:posted posted
     :io     {:post-message! (fn [message origin]
                               (swap! posted conj {:message message :origin origin}))}}))

(defn- conn-opts
  [io parent]
  (merge (:io io)
         {:parent parent
          :target-origin parent-origin}))

(defn- fake-storage
  [m]
  #js {"getItem" (fn [k] (get m k))})

;; --- load-id-token / missing-config-keys --------------------------------

(t/deftest load-id-token-reads-and-trims-the-token
  (t/is (= "tok" (assistant/load-id-token
                  (fake-storage {"EBEE_USER_KEY" "{\"idToken\":\"  tok  \"}"})))))

(t/deftest load-id-token-returns-nil-when-unusable
  (t/is (nil? (assistant/load-id-token (fake-storage {}))))
  (t/is (nil? (assistant/load-id-token (fake-storage {"EBEE_USER_KEY" "{bad"}))))
  (t/is (nil? (assistant/load-id-token (fake-storage {"EBEE_USER_KEY" "{}"}))))
  (t/is (nil? (assistant/load-id-token
               (fake-storage {"EBEE_USER_KEY" "{\"idToken\":42}"}))))
  (t/is (nil? (assistant/load-id-token
               (fake-storage {"EBEE_USER_KEY" "{\"idToken\":\"\"}"}))))
  (t/is (nil? (assistant/load-id-token
               (fake-storage {"EBEE_USER_KEY" "{\"idToken\":\"   \"}"}))))
  (t/is (nil? (assistant/load-id-token
               (fake-storage {"EBEE_USER_KEY" "{\"other\":\"x\"}"}))))
  (t/is (nil? (assistant/load-id-token
               #js {"getItem" (fn [_] (throw (js/Error. "boom")))}))))

(t/deftest missing-config-keys-empty-when-all-set
  (t/is (= [] (assistant/missing-config-keys "app" "agent" "skill"))))

(t/deftest missing-config-keys-lists-in-fixed-order
  (t/is (= [:app-name] (assistant/missing-config-keys nil "agent" "skill")))
  (t/is (= [:agent-id :skill-name] (assistant/missing-config-keys "app" nil nil)))
  (t/is (= [:app-name :agent-id :skill-name]
           (assistant/missing-config-keys nil nil nil))))

(t/deftest id-token-poll-contract-anchors
  (t/is (= 500 assistant/id-token-poll-ms))
  (t/is (= 10 assistant/id-token-max-attempts)))

;; --- pure functions ---------------------------------------------------

(t/deftest build-message-envs-includes-page-and-file
  (let [envs (assistant/build-message-envs "page-1" "file-1" nil nil)]
    (t/is (= "page-1" (obj/get envs "PAGE_ID")))
    (t/is (= "file-1" (obj/get envs "FILE_ID")))
    (t/is (undefined? (obj/get envs "DOC_CONTENT")))
    (t/is (undefined? (obj/get envs "DOC_TITLE")))))

(t/deftest build-message-envs-includes-doc-content-when-string
  (let [envs (assistant/build-message-envs "page-1" "file-1" "the-doc" nil)]
    (t/is (= "the-doc" (obj/get envs "DOC_CONTENT"))))
  (let [envs (assistant/build-message-envs "page-1" "file-1" "" nil)]
    (t/is (= "" (obj/get envs "DOC_CONTENT"))))
  ;; Non-string doc-content is omitted, like it was never sent.
  (let [envs (assistant/build-message-envs "page-1" "file-1" 42 nil)]
    (t/is (undefined? (obj/get envs "DOC_CONTENT")))))

(t/deftest build-message-envs-includes-doc-title-when-string
  (let [envs (assistant/build-message-envs "page-1" "file-1" nil "the-design")]
    (t/is (= "the-design" (obj/get envs "DOC_TITLE"))))
  (let [envs (assistant/build-message-envs "page-1" "file-1" nil "")]
    (t/is (= "" (obj/get envs "DOC_TITLE"))))
  ;; Non-string doc-title is omitted, like it was never sent.
  (let [envs (assistant/build-message-envs "page-1" "file-1" nil 42)]
    (t/is (undefined? (obj/get envs "DOC_TITLE")))))

(t/deftest build-message-envs-preserves-existing-values
  (let [existing #js {"SDK_ENV" "keep-me"
                      "PAGE_ID" "old-page"}
        envs     (assistant/build-message-envs "page-1" "file-1"
                                               "the-doc" "the-design"
                                               existing)]
    (t/is (identical? existing envs))
    (t/is (= "keep-me" (obj/get envs "SDK_ENV")))
    (t/is (= "page-1" (obj/get envs "PAGE_ID")))
    (t/is (= "file-1" (obj/get envs "FILE_ID")))
    (t/is (= "the-doc" (obj/get envs "DOC_CONTENT")))
    (t/is (= "the-design" (obj/get envs "DOC_TITLE")))))

;; --- auto-open ---------------------------------------------------------

(t/deftest auto-open-defaults-to-one-second-and-twenty-checks
  (t/is (= 1000 assistant/auto-open-poll-ms))
  (t/is (= 20 assistant/auto-open-max-attempts)))

(t/deftest open-chat-request-with-prompt-or-attachments
  ;; a non-blank prompt alone justifies a chat
  (t/is (true? (assistant/open-chat-request? "hello" nil)))
  ;; so does a non-empty attachments vector, with or without a prompt
  (t/is (true? (assistant/open-chat-request? "" [{:name "a" :url "b"}])))
  (t/is (true? (assistant/open-chat-request? nil [{:name "a" :url "b"}])))
  ;; nothing (or effectively nothing) provided: no chat
  (t/is (false? (assistant/open-chat-request? nil nil)))
  (t/is (false? (assistant/open-chat-request? nil [])))
  (t/is (false? (assistant/open-chat-request? "" nil)))
  (t/is (false? (assistant/open-chat-request? "   " []))))

(t/deftest open-chat-prompt-defaults-when-absent
  (t/is (= "hello" (assistant/open-chat-prompt "hello")))
  (t/is (= assistant/auto-open-default-prompt
           (assistant/open-chat-prompt nil)))
  (t/is (= assistant/auto-open-default-prompt
           (assistant/open-chat-prompt "")))
  (t/is (= assistant/auto-open-default-prompt
           (assistant/open-chat-prompt "   ")))
  (t/is (= assistant/auto-open-default-prompt
           (assistant/open-chat-prompt 42))))

(t/deftest build-open-chat-options-triggers-a-fresh-answer
  (let [options (assistant/build-open-chat-options nil)]
    (t/is (true? (obj/get options "triggerAnswer")))
    (t/is (true? (obj/get options "newSession")))
    (t/is (undefined? (obj/get options "attachments"))))
  ;; an empty vector is like "not provided" for the options object
  (let [options (assistant/build-open-chat-options [])]
    (t/is (undefined? (obj/get options "attachments"))))
  (let [options (assistant/build-open-chat-options [{:name "a" :url "b"}])]
    (t/is (true? (array? (obj/get options "attachments"))))
    (t/is (= "a" (obj/get (first (obj/get options "attachments")) "name")))
    (t/is (= "b" (obj/get (first (obj/get options "attachments")) "url")))))

(t/deftest open-chat-doc-title-request-with-doc-title
  ;; a non-blank doc-title alone justifies the attachment-simulating chat
  (t/is (true? (assistant/open-chat-doc-title-request? "my design")))
  ;; absent, blank or non-string doc-title: nothing to attach
  (t/is (false? (assistant/open-chat-doc-title-request? nil)))
  (t/is (false? (assistant/open-chat-doc-title-request? "")))
  (t/is (false? (assistant/open-chat-doc-title-request? "   ")))
  (t/is (false? (assistant/open-chat-doc-title-request? 42))))

(t/deftest connect-success-reads-the-sdk-flag
  ;; only a truthy success field of the ai:connectX event opens the chat
  (t/is (true? (assistant/connect-success? #js {"success" true})))
  (t/is (false? (assistant/connect-success? #js {"success" false})))
  (t/is (false? (assistant/connect-success? #js {"message" "not connected"})))
  (t/is (false? (assistant/connect-success? #js {})))
  (t/is (false? (assistant/connect-success? nil)))
  (t/is (false? (assistant/connect-success? "success"))))

(t/deftest build-doc-title-open-chat-options-simulates-a-name-only-attachment
  (let [options (assistant/build-doc-title-open-chat-options "my design")]
    (t/is (false? (obj/get options "triggerAnswer")))
    (t/is (false? (obj/get options "newSession")))
    (let [attachments (obj/get options "attachments")]
      (t/is (array? attachments))
      (t/is (= 1 (count attachments)))
      (t/is (= "my design" (obj/get (first attachments) "name")))
      (t/is (= "" (obj/get (first attachments) "url"))))))

(defn- fake-polling
  "A polling rig whose scheduler records (fn ms) pairs instead of
  firing real timers; the tests drive the ticks manually."
  []
  (let [scheduled (atom [])
        schedules (atom 0)
        opened    (atom [])
        cancelled (atom 0)]
    {:scheduled scheduled
     :schedules schedules
     :opened    opened
     :cancelled cancelled
     :schedule! (fn [f ms] (swap! schedules inc) (swap! scheduled conj [f ms]) :timer)
     :cancel!   (fn [_timer] (swap! cancelled inc))
     :open-chat! (fn [prompt options] (swap! opened conj [prompt options]))}))

(t/deftest start-auto-open-opens-immediately-when-values-present
  (let [io      (fake-polling)
        cancel! (assistant/start-auto-open!
                 {:values!    (fn [] ["设计一个登录页" nil nil])
                  :open-chat! (:open-chat! io)
                  :schedule!  (:schedule! io)
                  :cancel!    (:cancel! io)})]
    (t/is (= 1 (count @(:opened io))))
    (let [[prompt options] (first @(:opened io))]
      (t/is (= "设计一个登录页" prompt))
      (t/is (true? (obj/get options "triggerAnswer")))
      (t/is (true? (obj/get options "newSession"))))
    (t/is (empty? @(:scheduled io)) "no poll is scheduled after opening")
    (cancel!)))

(t/deftest start-auto-open-falls-back-to-the-doc-title-attachment
  (let [io      (fake-polling)
        cancel! (assistant/start-auto-open!
                 {:values!    (fn [] [nil nil "my design"])
                  :open-chat! (:open-chat! io)
                  :schedule!  (:schedule! io)
                  :cancel!    (:cancel! io)})]
    (t/is (= 1 (count @(:opened io))))
    (let [[prompt options] (first @(:opened io))]
      (t/is (= "" prompt))
      (t/is (false? (obj/get options "triggerAnswer")))
      (t/is (false? (obj/get options "newSession")))
      (let [attachments (obj/get options "attachments")]
        (t/is (= "my design" (obj/get (first attachments) "name")))
        (t/is (= "" (obj/get (first attachments) "url")))))
    (t/is (empty? @(:scheduled io)) "no poll is scheduled after opening")
    (cancel!)))

(t/deftest start-auto-open-prefers-the-prompt-branch-over-the-doc-title
  ;; when both branches would fire, prompt/attachments win and the
  ;; doc-title is ignored
  (let [io      (fake-polling)
        cancel! (assistant/start-auto-open!
                 {:values!    (fn [] ["hi" nil "my design"])
                  :open-chat! (:open-chat! io)
                  :schedule!  (:schedule! io)
                  :cancel!    (:cancel! io)})]
    (let [[prompt options] (first @(:opened io))]
      (t/is (= "hi" prompt))
      (t/is (true? (obj/get options "triggerAnswer")))
      (t/is (undefined? (obj/get options "attachments"))))
    (cancel!)))

(t/deftest start-auto-open-polls-until-the-doc-title-arrives
  (let [io     (fake-polling)
        values (atom [nil nil nil])
        cancel! (assistant/start-auto-open!
                 {:values!    (fn [] @values)
                  :open-chat! (:open-chat! io)
                  :schedule!  (:schedule! io)
                  :cancel!    (:cancel! io)})]
    (t/is (empty? @(:opened io)))
    (t/is (= 1 (count @(:scheduled io))) "the first check schedules a retry")
    (let [[tick-2 _] (first @(:scheduled io))]
      (tick-2)
      (t/is (= 2 (count @(:scheduled io))))
      (t/is (empty? @(:opened io))))
    ;; the third check sees the doc-title and opens the simulated
    ;; attachment chat with an empty prompt
    (reset! values [nil nil "my design"])
    (let [[tick-3 _] (second @(:scheduled io))]
      (tick-3)
      (t/is (= 1 (count @(:opened io))))
      (let [[prompt options] (first @(:opened io))]
        (t/is (= "" prompt))
        (t/is (false? (obj/get options "triggerAnswer")))
        (t/is (= "my design"
                 (obj/get (first (obj/get options "attachments")) "name"))))
      (t/is (= 2 (count @(:scheduled io))) "no further poll after opening"))
    (cancel!)))

(t/deftest start-auto-open-waits-for-sdk-tool
  (let [io        (fake-polling)
        available (atom false)
        cancel!   (assistant/start-auto-open!
                   {:values!           (fn [] [nil nil "my design"])
                    :open-chat-ready?  (fn [] @available)
                    :open-chat!        (:open-chat! io)
                    :schedule!         (:schedule! io)
                    :cancel!           (:cancel! io)})]
    (t/is (empty? @(:opened io)))
    (t/is (= 1 (count @(:scheduled io))))
    (reset! available true)
    (let [[tick _] (first @(:scheduled io))]
      (tick)
      (t/is (= 1 (count @(:opened io))))
      ;; the fake only appends to the schedule record, so the first
      ;; re-schedule stays listed: an unchanged count proves the poll
      ;; stopped once the chat was opened
      (t/is (= 1 (count @(:scheduled io))) "no further poll after opening"))
    (cancel!)))

(t/deftest start-auto-open-polls-until-values-arrive
  (let [io     (fake-polling)
        values (atom [nil nil nil])
        cancel! (assistant/start-auto-open!
                 {:values!    (fn [] @values)
                  :open-chat! (:open-chat! io)
                  :schedule!  (:schedule! io)
                  :cancel!    (:cancel! io)})]
    (t/is (empty? @(:opened io)))
    (t/is (= 1 (count @(:scheduled io))) "the first check schedules a retry")
    ;; nothing yet on the second check either
    (let [[tick-2 _] (first @(:scheduled io))]
      (tick-2)
      (t/is (= 2 (count @(:scheduled io))))
      (t/is (empty? @(:opened io))))
    ;; the third check sees the attachments and opens the chat with the
    ;; default prompt
    (reset! values [nil [{:name "spec.txt" :url "https://example.com/spec.txt"}] nil])
    (let [[tick-3 _] (second @(:scheduled io))]
      (tick-3)
      (t/is (= 1 (count @(:opened io))))
      (let [[prompt options] (first @(:opened io))]
        (t/is (= assistant/auto-open-default-prompt prompt))
        (t/is (= "spec.txt"
                 (obj/get (first (obj/get options "attachments")) "name"))))
      (t/is (= 2 (count @(:scheduled io))) "no further poll after opening"))
    (cancel!)))

(t/deftest start-auto-open-gives-up-after-max-attempts
  (let [io      (fake-polling)
        cancel! (assistant/start-auto-open!
                 {:values!      (fn [] [nil nil nil])
                  :open-chat!   (:open-chat! io)
                  :schedule!    (:schedule! io)
                  :cancel!      (:cancel! io)
                  :max-attempts 3})]
    ;; drive every scheduled tick until nothing is scheduled anymore
    (loop []
      (when (seq @(:scheduled io))
        (let [[tick _] (last @(:scheduled io))]
          (swap! (:scheduled io) pop)
          (tick)
          (recur))))
    (t/is (empty? @(:scheduled io)) "the poller stops scheduling")
    (t/is (empty? @(:opened io)) "no chat was opened")
    (t/is (= 2 @(:schedules io)) "3 checks total -> 2 re-schedules")
    (cancel!)))

(t/deftest start-auto-open-cancel-clears-the-pending-poll
  (let [io      (fake-polling)
        cancel! (assistant/start-auto-open!
                 {:values!    (fn [] [nil nil nil])
                  :open-chat! (:open-chat! io)
                  :schedule!  (:schedule! io)
                  :cancel!    (:cancel! io)})]
    (cancel!)
    (t/is (= 1 @(:cancelled io)) "the pending timer was cleared")
    ;; a late tick can neither open a chat nor reschedule
    (let [[tick _] (first @(:scheduled io))]
      (tick)
      (t/is (empty? @(:opened io)))
      (t/is (= 1 (count @(:scheduled io)))))))

;; --- start-auto-open! settle callbacks -----------------------------------

(t/deftest start-auto-open-notifies-opened-once-after-dispatch
  (let [dispatched (atom 0)
        notified   (atom 0)
        exhausted  (atom 0)
        _cancel!   (assistant/start-auto-open!
                    {:values!       (fn [] ["设计一个登录页" nil nil])
                     :open-chat!    (fn [_prompt _options] (swap! dispatched inc))
                     :schedule!     (fn [_f _ms] nil)
                     :cancel!       (constantly nil)
                     :on-opened!    (fn [] (swap! notified inc))
                     :on-exhausted! (fn [] (swap! exhausted inc))})]
    (t/is (= 1 @dispatched))
    (t/is (= 1 @notified) "on-opened! fires once after the dispatch")
    (t/is (zero? @exhausted) "on-exhausted! never fires after an open")))

(t/deftest start-auto-open-notifies-exhausted-when-the-tool-never-shows-up
  (let [io        (fake-polling)
        opened    (atom 0)
        exhausted (atom 0)
        cancel!   (assistant/start-auto-open!
                   {:values!          (fn [] ["设计一个登录页" nil nil])
                    :open-chat-ready? (fn [] false)
                    :open-chat!       (:open-chat! io)
                    :schedule!        (:schedule! io)
                    :cancel!          (:cancel! io)
                    :max-attempts     3
                    :on-opened!       (fn [] (swap! opened inc))
                    :on-exhausted!    (fn [] (swap! exhausted inc))})]
    (loop []
      (when (seq @(:scheduled io))
        (let [[tick _] (last @(:scheduled io))]
          (swap! (:scheduled io) pop)
          (tick)
          (recur))))
    (t/is (zero? @opened) "no openChat dispatch happened")
    (t/is (= 1 @exhausted) "on-exhausted! fires exactly once")
    (cancel!)))

(t/deftest start-auto-open-notifies-exhausted-when-values-never-arrive
  (let [io        (fake-polling)
        opened    (atom 0)
        exhausted (atom 0)
        cancel!   (assistant/start-auto-open!
                   {:values!       (fn [] [nil nil nil])
                    :open-chat!    (:open-chat! io)
                    :schedule!     (:schedule! io)
                    :cancel!       (:cancel! io)
                    :max-attempts  2
                    :on-opened!    (fn [] (swap! opened inc))
                    :on-exhausted! (fn [] (swap! exhausted inc))})]
    (loop []
      (when (seq @(:scheduled io))
        (let [[tick _] (last @(:scheduled io))]
          (swap! (:scheduled io) pop)
          (tick)
          (recur))))
    (t/is (zero? @opened))
    (t/is (= 1 @exhausted))
    (cancel!)))

(t/deftest start-auto-open-cancel-does-not-notify
  (let [io        (fake-polling)
        opened    (atom 0)
        exhausted (atom 0)
        cancel!   (assistant/start-auto-open!
                   {:values!       (fn [] [nil nil nil])
                    :open-chat!    (:open-chat! io)
                    :schedule!     (:schedule! io)
                    :cancel!       (:cancel! io)
                    :on-opened!    (fn [] (swap! opened inc))
                    :on-exhausted! (fn [] (swap! exhausted inc))})]
    (cancel!)
    (let [[tick _] (first @(:scheduled io))]
      (tick))
    (t/is (zero? @opened))
    (t/is (zero? @exhausted) "a cancelled poll settles neither callback")))

;; --- start-token-wait! ---------------------------------------------------

(t/deftest token-wait-opens-immediately-when-the-token-is-there
  (let [io      (fake-polling)
        got     (atom nil)
        cancel! (assistant/start-token-wait!
                 {:read!      (fn [] "tok")
                  :ready!     (fn [token] (reset! got token))
                  :exhausted! (fn [] (throw (js/Error. "must not exhaust")))
                  :schedule!  (:schedule! io)
                  :cancel!    (:cancel! io)})]
    (t/is (= "tok" @got))
    (t/is (empty? @(:scheduled io)) "no poll is scheduled after a hit")
    (cancel!)))

(t/deftest token-wait-polls-until-the-token-arrives
  (let [io      (fake-polling)
        reads   (atom [nil "tok"])
        got     (atom nil)
        cancel! (assistant/start-token-wait!
                 {:read!      (fn [] (let [v (first @reads)] (swap! reads rest) v))
                  :ready!     (fn [token] (reset! got token))
                  :exhausted! (fn [] (throw (js/Error. "must not exhaust")))
                  :schedule!  (:schedule! io)
                  :cancel!    (:cancel! io)})]
    (t/is (nil? @got))
    (t/is (= 1 (count @(:scheduled io))) "the first miss schedules a retry")
    (let [[tick-2 ms] (first @(:scheduled io))]
      (t/is (= assistant/id-token-poll-ms ms) "the retry polls at the contract interval")
      (tick-2)
      (t/is (= "tok" @got))
      (t/is (= 1 (count @(:scheduled io))) "no further poll after a hit"))
    (cancel!)))

(t/deftest token-wait-gives-up-after-max-attempts
  (let [io       (fake-polling)
        checks   (atom 0)
        worn-out (atom false)
        _        (assistant/start-token-wait!
                  {:read!        (fn [] (swap! checks inc) nil)
                   :ready!       (fn [_] (throw (js/Error. "must not open")))
                   :exhausted!   (fn [] (reset! worn-out true))
                   :schedule!    (:schedule! io)
                   :cancel!      (:cancel! io)
                   :max-attempts 3})]
    ;; drive every scheduled tick until nothing is scheduled anymore
    (loop []
      (when (seq @(:scheduled io))
        (let [[tick _] (last @(:scheduled io))]
          (swap! (:scheduled io) pop)
          (tick))
        (recur)))
    (t/is (empty? @(:scheduled io)) "the poller stops scheduling")
    (t/is (= 2 @(:schedules io)) "3 checks total -> 2 re-schedules")
    (t/is (true? @worn-out))
    (t/is (= 3 @checks) "exactly max-attempts checks, the last one only exhausts")))

(t/deftest token-wait-cancel-clears-the-pending-poll
  (let [io      (fake-polling)
        cancel! (assistant/start-token-wait!
                 {:read!      (fn [] nil)
                  :ready!     (fn [_] (throw (js/Error. "must not open")))
                  :exhausted! (fn [] (throw (js/Error. "must not exhaust")))
                  :schedule!  (:schedule! io)
                  :cancel!    (:cancel! io)})]
    (cancel!)
    ;; a second call is a no-op, not another cancellation
    (cancel!)
    (t/is (= 1 @(:cancelled io)) "the pending timer was cleared")
    ;; a late tick can neither open nor reschedule
    (let [[tick _] (first @(:scheduled io))]
      (tick)
      (t/is (= 1 (count @(:scheduled io)))))))

(t/deftest token-wait-defaults-match-the-contract-anchors
  (let [io     (fake-polling)
        checks (atom 0)
        _      (assistant/start-token-wait!
                {:read!      (fn [] (swap! checks inc) nil)
                 :ready!     (fn [_] nil)
                 :exhausted! (fn [] nil)
                 :schedule!  (:schedule! io)
                 :cancel!    (:cancel! io)})]
    (loop []
      (when (seq @(:scheduled io))
        (let [[tick _] (last @(:scheduled io))]
          (swap! (:scheduled io) pop)
          (tick))
        (recur)))
    (t/is (= assistant/id-token-max-attempts @checks))))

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
                  {:tools!       (fn [] (swap! checks inc) nil)
                   :ready!       (fn [_] (reset! opened true))
                   :exhausted!   (fn [] (swap! worn-out inc))
                   :schedule!    (:schedule! io)
                   :cancel!      (:cancel! io)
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

(defn- recording-hooks
  "Wiring closures for build-init-config that record what the built
  config actually invokes: forward! produces the per-event callbacks,
  enrich-message counts the messages routed through it."
  []
  (let [events   (atom [])
        enriched (atom 0)]
    {:events   events
     :enriched enriched
     :hooks    {:enrich-message (fn [message & _args]
                                  (swap! enriched inc)
                                  message)
                :forward!       (fn [event-name]
                                  (fn [data] (swap! events conj [event-name data])))}}))

;; --- build-init-config (env config + sessionStorage edition) -------------

(t/deftest build-init-config-carries-the-local-init-values
  (let [config (assistant/build-init-config
                {:id-token "tok" :app-name "app"
                 :agent-id "agent" :skill-name "skill"}
                (:hooks (recording-hooks)))]
    (t/is (= "tok" (obj/get config "idToken")))
    (t/is (= "app" (obj/get config "appName")))
    (t/is (= "agent" (obj/get config "agentId")))
    (t/is (= "skill" (obj/get config "skillName")))
    (t/is (= "skill" (obj/get config "defaultSkillName")))
    (t/is (= "domMount" (obj/get config "layoutType")))
    ;; the host passthrough and the logo/appImage derivation are gone
    (t/is (nil? (obj/get config "appImage")))
    (t/is (nil? (obj/get config "theme")))))

(t/deftest build-init-config-omits-platform-env-when-unset
  (let [config (assistant/build-init-config
                {:id-token "tok" :app-name "app"
                 :agent-id "agent" :skill-name "skill"}
                (:hooks (recording-hooks)))]
    ;; the optional key is absent, so the SDK reads `undefined`
    (t/is (undefined? (obj/get config "xPlatformEnv")))
    (t/is (false? (.hasOwnProperty config "xPlatformEnv")))))

(t/deftest build-init-config-carries-platform-env-when-set
  (let [config (assistant/build-init-config
                {:id-token "tok" :app-name "app"
                 :agent-id "agent" :skill-name "skill"
                 :platform-env "uat"}
                (:hooks (recording-hooks)))]
    (t/is (= "uat" (obj/get config "xPlatformEnv")))))

;; --- prompts (parse-prompts / prompt-key / build-init-config) -------------

(t/deftest parse-prompts-returns-empty-when-unset
  (t/is (= [] (assistant/parse-prompts nil)))
  (t/is (= [] (assistant/parse-prompts "")))
  (t/is (= [] (assistant/parse-prompts "   ")))
  (t/is (= [] (assistant/parse-prompts 42))))

(t/deftest parse-prompts-splits-on-the-pipe-trims-and-drops-empty-pieces
  (let [prompts (assistant/parse-prompts "  a | | b  ")]
    (t/is (= ["a" "b"] (mapv :description prompts))))
  (t/is (= 1 (count (assistant/parse-prompts "a")))))

(t/deftest parse-prompts-keeps-order-and-dedupes-repeats
  (let [prompts (assistant/parse-prompts "a | b | a")]
    (t/is (= 2 (count prompts)))
    (t/is (= ["a" "b"] (mapv :description prompts)))
    (t/is (= [(assistant/prompt-key "a") (assistant/prompt-key "b")]
             (mapv :key prompts)))))

(t/deftest parse-prompts-only-the-half-width-pipe-separates
  (let [prompts (assistant/parse-prompts "甲｜乙")]
    (t/is (= 1 (count prompts)))
    (t/is (= "甲｜乙" (:description (first prompts))))))

(t/deftest parse-prompts-builds-the-sdk-record-shape
  (doseq [prompt (assistant/parse-prompts "  a  | b ")]
    (t/is (= #{:key :trigger-chat :description} (set (keys prompt))))
    (t/is (false? (:trigger-chat prompt)))))

(t/deftest parse-prompts-separators-only-yield-no-prompts
  (t/is (= [] (assistant/parse-prompts "|")))
  (t/is (= [] (assistant/parse-prompts "|||")))
  (t/is (= [] (assistant/parse-prompts " | | "))))

(t/deftest parse-prompts-drops-leading-and-trailing-separators
  (t/is (= ["a" "b"]
           (mapv :description (assistant/parse-prompts "|a|b|")))))

(t/deftest parse-prompts-trims-before-deduping-and-keeps-keys-distinct
  (let [prompts (assistant/parse-prompts "b | a |  a  | b | c")]
    (t/is (= ["b" "a" "c"] (mapv :description prompts)))
    (t/is (apply distinct? (mapv :key prompts)))
    (t/is (= (mapv assistant/prompt-key ["b" "a" "c"])
             (mapv :key prompts)))))

(t/deftest parse-prompts-keeps-whitespace-inside-a-piece
  (t/is (= "优化  布局"
           (:description (first (assistant/parse-prompts "优化  布局 | b"))))))

(t/deftest parse-prompts-trims-newlines-and-tabs-around-pieces
  (t/is (= ["a" "b"]
           (mapv :description (assistant/parse-prompts "a\n|\tb")))))

(t/deftest parse-prompts-rejects-non-string-inputs
  (t/is (= [] (assistant/parse-prompts #js {})))
  (t/is (= [] (assistant/parse-prompts true)))
  (t/is (= [] (assistant/parse-prompts 3.14))))

(t/deftest parse-prompts-keeps-quotes-and-backslashes-verbatim
  (t/is (= ["帮我\"优化\"这\\个" "检查"]
           (mapv :description
                 (assistant/parse-prompts "帮我\"优化\"这\\个 | 检查")))))

(t/deftest prompt-key-is-content-derived
  (t/is (= (assistant/prompt-key "hello") (assistant/prompt-key "hello")))
  (t/is (not= (assistant/prompt-key "hello") (assistant/prompt-key "world")))
  (t/is (re-matches #"prompt-[0-9]+" (assistant/prompt-key "hello")))
  ;; golden values pin the key format; the CLJS string hash equals the
  ;; JVM `(hash ...)` of the same content (checked on the JVM too)
  (t/is (= "prompt-1715862179" (assistant/prompt-key "hello")))
  ;; (hash "world") is negative (-2116508994): the unsigned conversion
  ;; is what keeps the key free of a second "-"
  (t/is (= "prompt-2178458302" (assistant/prompt-key "world"))))

(t/deftest build-init-config-carries-prompts-as-a-js-array
  (let [config (assistant/build-init-config
                {:id-token "tok" :app-name "app"
                 :agent-id "agent" :skill-name "skill"
                 :prompts (assistant/parse-prompts "a | b")}
                (:hooks (recording-hooks)))
        prompts (obj/get config "prompts")]
    (t/is (true? (.hasOwnProperty config "prompts")))
    (t/is (array? prompts))
    (t/is (= 2 (alength prompts)))
    (t/is (true? (.hasOwnProperty (aget prompts 0) "key")))
    (t/is (true? (.hasOwnProperty (aget prompts 0) "triggerChat")))
    (t/is (true? (.hasOwnProperty (aget prompts 0) "description")))
    (t/is (false? (obj/get (aget prompts 0) "triggerChat")))
    (t/is (false? (obj/get (aget prompts 1) "triggerChat")))
    (t/is (= "a" (obj/get (aget prompts 0) "description")))
    (t/is (= "b" (obj/get (aget prompts 1) "description")))
    (t/is (= (assistant/prompt-key "a") (obj/get (aget prompts 0) "key")))
    (t/is (= (assistant/prompt-key "b") (obj/get (aget prompts 1) "key")))))

(t/deftest build-init-config-sends-an-empty-prompt-list-when-unset
  (let [config (assistant/build-init-config
                {:id-token "tok" :app-name "app"
                 :agent-id "agent" :skill-name "skill"}
                (:hooks (recording-hooks)))
        prompts (obj/get config "prompts")]
    (t/is (true? (.hasOwnProperty config "prompts")))
    (t/is (array? prompts))
    (t/is (= 0 (alength prompts)))))

(t/deftest build-init-config-sends-an-empty-prompt-list-when-prompts-is-nil
  (let [config (assistant/build-init-config
                {:id-token "tok" :app-name "app"
                 :agent-id "agent" :skill-name "skill"
                 :prompts nil}
                (:hooks (recording-hooks)))
        prompts (obj/get config "prompts")]
    (t/is (true? (.hasOwnProperty config "prompts")))
    (t/is (array? prompts))
    (t/is (= 0 (alength prompts)))))

;; --- welcomeRender / showWelcomeName (build-init-config) ----------------

(t/deftest build-init-config-omits-welcome-render-when-unset
  (let [config (assistant/build-init-config
                {:id-token "tok" :app-name "app"
                 :agent-id "agent" :skill-name "skill"}
                (:hooks (recording-hooks)))]
    ;; the optional key is absent, so the SDK keeps its own welcome
    (t/is (undefined? (obj/get config "welcomeRender")))
    (t/is (false? (.hasOwnProperty config "welcomeRender")))))

(t/deftest build-init-config-carries-welcome-render-string-when-set
  (let [html   "<div class=\"welcome\">你好，我是 <b>设计助手</b></div>"
        config (assistant/build-init-config
                {:id-token "tok" :app-name "app"
                 :agent-id "agent" :skill-name "skill"
                 :welcome-render html}
                (:hooks (recording-hooks)))]
    (t/is (= html (obj/get config "welcomeRender")))))

(t/deftest build-init-config-carries-welcome-render-fn-when-set
  (let [render  (fn [] "<b>hi</b>")
        config (assistant/build-init-config
                {:id-token "tok" :app-name "app"
                 :agent-id "agent" :skill-name "skill"
                 :welcome-render render}
                (:hooks (recording-hooks)))]
    ;; handed over untouched: the SDK, not Penpot, decides when to call it
    (t/is (fn? (obj/get config "welcomeRender")))
    (t/is (identical? render (obj/get config "welcomeRender")))))

(t/deftest build-init-config-always-sends-show-welcome-name-false
  (doseq [config [(assistant/build-init-config
                   {:id-token "tok" :app-name "app"
                    :agent-id "agent" :skill-name "skill"}
                   (:hooks (recording-hooks)))
                  (assistant/build-init-config
                   {:id-token "tok" :app-name "app"
                    :agent-id "agent" :skill-name "skill"
                    :platform-env "uat"
                    :prompts (assistant/parse-prompts "a")
                    :welcome-render "<div/>"}
                   (:hooks (recording-hooks)))]]
    (t/is (true? (.hasOwnProperty config "showWelcomeName")))
    (t/is (false? (obj/get config "showWelcomeName")))))

(t/deftest build-init-config-overlays-the-local-wiring
  (let [{:keys [events enriched hooks]} (recording-hooks)
        config (assistant/build-init-config
                {:id-token "tok" :app-name "app"
                 :agent-id "agent" :skill-name "skill"}
                hooks)
        msg    #js {"messageId" "m1"}
        rating #js {"score" 5}]
    (t/is (fn? (obj/get config "getIdToken")))
    ;; only the correctly spelled hook is set; the misspelled
    ;; "beforeSendMesssage" was a docs typo and is not wired at all
    (t/is (fn? (obj/get config "beforeSendMessage")))
    (t/is (false? (.hasOwnProperty config "beforeSendMesssage")))
    ((obj/get config "beforeSendMessage") msg)
    ;; the real SDK calls the before-send hook with three arguments: the
    ;; wiring hands all of them through (the production callback is
    ;; variadic, see assistant/session-id-from-args)
    ((obj/get config "beforeSendMessage") msg "session-1" #js {"source" "sdk"})
    ((obj/get config "afterSendMessage") msg)
    ((obj/get config "onMessageFinish") msg)
    (let [satisfaction (obj/get config "satisfactionRating")]
      (t/is (true? (obj/get satisfaction "enabled")))
      ((obj/get satisfaction "onComplete") rating))
    (t/is (= 2 @enriched))
    (t/is (= [["afterSendMessage" msg]
              ["onMessageFinish" msg]
              ["onSatisfactionRatingComplete" rating]]
             @events))))

(t/deftest build-init-config-get-id-token-rereads-on-every-call
  (t/async done
    (let [tokens (atom ["t1" "t2"])
          config (assistant/build-init-config
                  {:id-token "init" :app-name "app"
                   :agent-id "agent" :skill-name "skill"}
                  (assoc (:hooks (recording-hooks))
                         :load-id-token!
                         (fn []
                           (let [value (first @tokens)]
                             (swap! tokens rest)
                             value))))]
      (p/then ((obj/get config "getIdToken"))
              (fn [first-value]
                (t/is (= "t1" first-value) "not the init-time snapshot")
                (p/then ((obj/get config "getIdToken"))
                        (fn [second-value]
                          (t/is (= "t2" second-value) "every call re-reads")
                          (done))))))))

;; --- post-event! --------------------------------------------------------

(t/deftest post-event-sends-the-protocol-envelope
  (let [io     (fake-io)
        parent (js-obj)
        conn   (assistant/create-conn (conn-opts io parent))]
    ((:post-event! conn) "initialized" {"timestamp" 123})
    (t/is (= 1 (count @(:posted io))))
    (let [{:keys [message origin]} (first @(:posted io))]
      (t/is (= "penpot/assistant" (unchecked-get message "scope")))
      (t/is (= "AI_ASSISTANT_EVENT" (unchecked-get message "type")))
      (t/is (= "initialized" (unchecked-get message "eventName")))
      (t/is (= 123 (unchecked-get (unchecked-get message "payload") "timestamp")))
      (t/is (nil? (unchecked-get message "reqId"))
            "one-way events carry no reqId")
      (t/is (= parent-origin origin)))
    ((:close! conn))))

(t/deftest post-event-falls-back-to-wildcard-target-origin
  ;; Nothing configured in the test environment and no injected origin:
  ;; the envelope must still go out, addressed to "*".
  (let [io     (fake-io)
        parent (js-obj)
        conn   (assistant/create-conn (assoc (conn-opts io parent) :target-origin nil))]
    ((:post-event! conn) "initialized" nil)
    (t/is (= "*" (:origin (first @(:posted io)))))
    ((:close! conn))))

(t/deftest post-event-targets-every-configured-origin
  ;; an exact-only target set addresses one envelope per origin
  (let [io     (fake-io)
        parent (js-obj)
        conn   (assistant/create-conn
                (assoc (conn-opts io parent)
                       :target-origin (fn [] ["https://a.example.com"
                                              "https://b.example.com"])))]
    ((:post-event! conn) "initialized" nil)
    (t/is (= ["https://a.example.com" "https://b.example.com"]
             (mapv :origin @(:posted io))))
    ((:close! conn))))

(t/deftest post-event-wraps-scalar-injected-target
  ;; a scalar override keeps working (one envelope, one origin)
  (let [io     (fake-io)
        parent (js-obj)
        conn   (assistant/create-conn
                (assoc (conn-opts io parent)
                       :target-origin (fn [] "https://a.example.com")))]
    ((:post-event! conn) "initialized" nil)
    (t/is (= ["https://a.example.com"] (mapv :origin @(:posted io))))
    ((:close! conn))))

(t/deftest post-event-contains-a-throwing-post-message
  ;; .postMessage throws synchronously on payloads that cannot be
  ;; structurally cloned (third party SDK data flows through here) and
  ;; on illegal target origins. Nothing here may throw into the SDK
  ;; callback that forwarded the event (a synchronous test: any escape
  ;; errors), and one failed post must not poison the outlet: the next
  ;; event is still delivered. The one-shot error log is emitted on a
  ;; microtask by the logging executor and is deliberately not asserted.
  (let [delivered (atom [])
        {:keys [post-event! close!]}
        (assistant/create-conn
         {:parent        #js {}
          :target-origin parent-origin
          :post-message! (fn [message _origin]
                           (if (= "afterSendMessage" (unchecked-get message "eventName"))
                             (throw (js/Error. "DataCloneError"))
                             (swap! delivered conj (unchecked-get message "eventName"))))})]
    (post-event! "afterSendMessage" #js {"timestamp" 1})
    (post-event! "initialized" #js {"timestamp" 2})
    (t/is (= ["initialized"] @delivered) "a failed post does not poison the outlet")
    (close!)))

;; --- close! (emit-only edition) -------------------------------------------

(t/deftest close-is-idempotent-and-drops-further-events
  (let [io (fake-io)
        {:keys [post-event! close!]}
        (assistant/create-conn (conn-opts io #js {}))]
    (post-event! "initialized" #js {"timestamp" 1})
    (close!)
    (close!)
    (post-event! "initialized" #js {"timestamp" 2})
    (t/is (= 1 (count @(:posted io))) "events after close are dropped")))

;; ---------------------------------------------------------------------------
;; v2: session memory (localStorage) and history list formatting
;; ---------------------------------------------------------------------------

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

(t/deftest session-storage-key-format
  (t/is (= "penpot-assistant-session:p1:f1"
           (assistant/session-storage-key "p1" "f1"))))

(t/deftest saved-session-id-roundtrip
  (let [storage (fake-local-storage)]
    (t/is (nil? (assistant/load-saved-session-id "p1" "f1" storage)))
    (assistant/save-session-id! "p1" "f1" "s1" {:storage storage})
    (t/is (= "s1" (assistant/load-saved-session-id "p1" "f1" storage)))
    ;; a different (profile, file) pair never sees the same slot
    (t/is (nil? (assistant/load-saved-session-id "p2" "f1" storage)))
    (assistant/clear-saved-session-id! "p1" "f1" storage)
    (t/is (nil? (assistant/load-saved-session-id "p1" "f1" storage)))))

(t/deftest saved-session-id-nil-storage-is-a-no-op
  (t/is (nil? (assistant/load-saved-session-id "p" "f" nil)))
  (t/is (nil? (assistant/save-session-id! "p" "f" "s" {:storage nil})))
  (t/is (nil? (assistant/touch-session-id! "p" "f" {:storage nil})))
  (t/is (nil? (assistant/clear-saved-session-id! "p" "f" nil))))

(t/deftest saved-session-id-throwing-storage-is-contained
  (let [storage (fake-local-storage :throwing true)]
    (t/is (nil? (assistant/load-saved-session-id "p" "f" storage)))
    (t/is (nil? (assistant/save-session-id! "p" "f" "s" {:storage storage})))
    (t/is (nil? (assistant/touch-session-id! "p" "f" {:storage storage})))
    (t/is (nil? (assistant/clear-saved-session-id! "p" "f" storage)))))

(t/deftest save-session-id-writes-the-json-format
  (let [storage (fake-local-storage)
        before  (.now js/Date)]
    (assistant/save-session-id! "p1" "f1" "s1" {:storage storage})
    (let [entry (assistant/parse-stored-entry
                 (.getItem storage "penpot-assistant-session:p1:f1"))]
      (t/is (= {:sid "s1"} (select-keys entry [:sid])))
      (t/is (>= (:ts entry) before) "the entry carries a fresh timestamp")
      (t/is (re-find #"^\{\"sid\":\"s1\",\"ts\":[0-9]+\}$"
                     (.getItem storage "penpot-assistant-session:p1:f1"))
            "the raw wire format is pinned"))))

(t/deftest save-session-id-ignores-blank-session-ids
  (let [storage (fake-local-storage)]
    (assistant/save-session-id! "p1" "f1" "" {:storage storage})
    (assistant/save-session-id! "p1" "f1" nil {:storage storage})
    (assistant/save-session-id! "p1" "f1" "   " {:storage storage})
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
    (let [ts-floor (- (.now js/Date) 5000)]
      (assistant/touch-session-id! "p1" "f1" {:storage storage})
      (let [entry (assistant/parse-stored-entry
                   (.getItem storage "penpot-assistant-session:p1:f1"))]
        (t/is (= "s1" (:sid entry)) "the sid is kept")
        (t/is (>= (:ts entry) ts-floor) "the ts jumped to now")))))

(t/deftest touch-session-id-is-a-no-op-without-an-entry
  (let [storage (fake-local-storage)]
    (assistant/touch-session-id! "p1" "f1" {:storage storage})
    (t/is (nil? (.getItem storage "penpot-assistant-session:p1:f1"))
          "no key was created")))

(t/deftest touch-session-id-upgrades-a-legacy-entry-in-place
  (let [storage (fake-local-storage)]
    (.setItem storage "penpot-assistant-session:p1:f1" "legacy-sid")
    (assistant/touch-session-id! "p1" "f1" {:storage storage})
    (let [entry (assistant/parse-stored-entry
                 (.getItem storage "penpot-assistant-session:p1:f1"))]
      (t/is (= "legacy-sid" (:sid entry)))
      (t/is (pos? (:ts entry)) "no longer a ts-0 entry"))))

(t/deftest touch-session-id-never-adds-or-removes-keys
  (let [storage (fake-local-storage)]
    (assistant/save-session-id! "p1" "f1" "s1" {:storage storage})
    (let [before (vec (js/Object.keys storage))]
      (assistant/touch-session-id! "p1" "f1" {:storage storage})
      (assistant/touch-session-id! "p1" "missing" {:storage storage})
      (t/is (= before (vec (js/Object.keys storage)))))))

(t/deftest touch-session-id-throwing-storage-is-contained
  (let [calls   (atom 0)
        storage #js {"getItem"    (fn [_] (swap! calls inc) (throw (js/Error. "boom")))
                     "setItem"    (fn [_ _] (throw (js/Error. "boom")))
                     "removeItem" (fn [_] (throw (js/Error. "boom")))}]
    (t/is (nil? (assistant/touch-session-id! "p" "f" {:storage storage})))
    (t/is (pos? @calls) "the throwing storage was actually reached")))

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
    (t/is (= "s-p2" (assistant/load-saved-session-id "p2" "keep" storage))
          "another profile's entry is never evicted")
    (t/is (nil? (.getItem storage "penpot-assistant-session:p1:old")))
    (t/is (= "s-new" (assistant/load-saved-session-id "p1" "new" storage)))))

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

;; The config knob's evaluated default must never drift from the util
;; layer's contract anchor (the pos-int? else-branch literal is not
;; exercised at def time; this pins the path the component relies on).
(t/deftest config-default-matches-the-contract-anchor
  (t/is (= assistant/default-max-files cf/x-front-session-cache-max-files)))

;; --- settle-restore! ------------------------------------------------------

(defn- flush-async
  "Runs `f` on the next macrotask tick so promesa's microtask
  callbacks (p/handle dispatch) have settled, then calls done."
  [done f]
  (js/setTimeout (fn [] (f) (done)) 0))

(t/deftest settle-restore-dispatches-restored-on-resolve
  (t/async done
    (let [calls (atom [])]
      (assistant/settle-restore!
       {:change!      (fn [_] nil)
        :saved-id     "s1"
        :adopt!       (fn [_] (p/resolved nil))
        :on-restored! (fn [_] (swap! calls conj :restored))
        :on-failed!   (fn [_] (swap! calls conj :failed))})
      (flush-async done (fn [] (t/is (= [:restored] @calls)))))))

(t/deftest settle-restore-dispatches-failed-on-a-real-rejection
  (t/async done
    (let [calls  (atom [])
          reason (js/Error. "boom")]
      (assistant/settle-restore!
       {:change!      (fn [_] nil)
        :saved-id     "s1"
        :adopt!       (fn [_] (p/rejected reason))
        :on-restored! (fn [_] (swap! calls conj :restored))
        :on-failed!   (fn [e] (swap! calls conj [:failed e]))})
      (flush-async done (fn []
                          (t/is (= [[:failed reason]] @calls))
                          (t/is (identical? reason (second (first @calls)))))))))

(t/deftest settle-restore-survives-a-falsy-rejection-reason
  ;; THE sentinel regression pin: promesa passes the rejection reason
  ;; through unnormalized, so reject(nil) must reach on-failed!, never
  ;; read as success
  (t/async done
    (let [calls (atom [])]
      (assistant/settle-restore!
       {:change!      (fn [_] nil)
        :saved-id     "s1"
        :adopt!       (fn [_] (p/rejected nil))
        :on-restored! (fn [_] (swap! calls conj :restored))
        :on-failed!   (fn [_] (swap! calls conj :failed))})
      (flush-async done (fn [] (t/is (= [:failed] @calls)))))))

(t/deftest settle-restore-dispatches-failed-on-a-synchronous-throw
  (t/async done
    (let [calls  (atom [])
          cause  (js/Error. "sync")]
      (assistant/settle-restore!
       {:change!      (fn [_] (throw cause))
        :saved-id     "s1"
        :adopt!       (fn [_] (p/resolved nil))
        :on-restored! (fn [_] (swap! calls conj :restored))
        :on-failed!   (fn [e] (swap! calls conj [:failed e]))})
      (flush-async done (fn [] (t/is (= [[:failed cause]] @calls)))))))

(t/deftest settle-restore-keeps-on-failed-out-of-on-restored-throws
  ;; structural: an error thrown by the success handler must reject
  ;; the returned promise instead of being routed to on-failed!
  (t/async done
    (let [calls (atom [])]
      (-> (assistant/settle-restore!
           {:change!      (fn [_] nil)
            :saved-id     "s1"
            :adopt!       (fn [_] (p/resolved nil))
            :on-restored! (fn [_] (throw (js/Error. "handler")))
            :on-failed!   (fn [_] (swap! calls conj :failed))})
          (p/catch (fn [_e] (swap! calls conj :rejected))))
      (flush-async done (fn [] (t/is (= [:rejected] @calls)))))))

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
  ;; anything else non-blank — the v2 plain strings, junk like
  ;; arrays, scalars or truncated JSON — is a ts-0 legacy entry
  (t/is (= {:sid "[1,2]" :ts 0} (assistant/parse-stored-entry "[1,2]")))
  (t/is (= {:sid "123" :ts 0} (assistant/parse-stored-entry "123")))
  (t/is (= {:sid "null" :ts 0} (assistant/parse-stored-entry "null")))
  (t/is (= {:sid "true" :ts 0} (assistant/parse-stored-entry "true")))
  (t/is (= {:sid "{\"sid\":\"s1\",\"ts\":12" :ts 0}
           (assistant/parse-stored-entry "{\"sid\":\"s1\",\"ts\":12")))
  (t/is (nil? (assistant/parse-stored-entry "{\"sid\":\"s1\",\"ts\":\"5\"}")))
  (t/is (nil? (assistant/parse-stored-entry "{\"sid\":123,\"ts\":5}"))))

(t/deftest sanitize-max-files-falls-back-to-the-default
  (t/is (= 20 (assistant/sanitize-max-files nil)))
  (t/is (= 20 (assistant/sanitize-max-files 0)))
  (t/is (= 20 (assistant/sanitize-max-files -3)))
  (t/is (= 20 (assistant/sanitize-max-files "20")))
  (t/is (= 20 (assistant/sanitize-max-files 2.5)))
  (t/is (= 1 (assistant/sanitize-max-files 1)))
  (t/is (= 30 (assistant/sanitize-max-files 30))))

(t/deftest parse-sdk-timestamp-units
  ;; 13 digit numeric string -> epoch millis
  (let [date (assistant/parse-sdk-timestamp "1732012800000")]
    (t/is (some? date))
    (t/is (= 1732012800000 (.getTime date))))
  ;; 10 digit numeric string -> epoch seconds (same instant)
  (let [date (assistant/parse-sdk-timestamp "1732012800")]
    (t/is (some? date))
    (t/is (= 1732012800000 (.getTime date)))))

(t/deftest parse-sdk-timestamp-garbage
  (t/is (nil? (assistant/parse-sdk-timestamp nil)))
  (t/is (nil? (assistant/parse-sdk-timestamp "")))
  (t/is (nil? (assistant/parse-sdk-timestamp "not-a-date"))))

(t/deftest format-session-time-fixed-shape
  ;; timezone independent assertions: the two unit spellings of the same
  ;; instant format identically, and the shape is always yyyy-MM-dd HH:mm
  (let [via-ms (assistant/format-session-time "1732012800000")
        via-s  (assistant/format-session-time "1732012800")]
    (t/is (some? via-ms))
    (t/is (= via-ms via-s))
    (t/is (re-find #"^\d{4}-\d{2}-\d{2} \d{2}:\d{2}$" via-ms))))

(t/deftest format-session-time-invalid
  (t/is (nil? (assistant/format-session-time "garbage")))
  (t/is (nil? (assistant/format-session-time nil))))

;; ---------------------------------------------------------------------------
;; v2.1: age grouped history list (today / last 7 days / last 30 days)
;; ---------------------------------------------------------------------------

(defn- hist-session
  "A session object with `uid` and, when `updated-at-ms` is given, an
  epoch-millis `updatedAt` (the unit SDK timestamps use)."
  [uid updated-at-ms]
  (cond-> #js {:uid uid}
    (some? updated-at-ms)
    (obj/set! "updatedAt" (str updated-at-ms))))

(defn- hist-now
  "The fixed 'now' of the grouping tests: 2026-11-20 12:00 local time."
  []
  (js/Date. 2026 10 20 12 0 0 0))

(defn- ms-at
  "Epoch millis of 12:00 on 2026-`month`-`day` local time (month is the
  js Date month index, 0 = January)."
  [month day]
  (.getTime (js/Date. 2026 month day 12)))

(defn- group-uids
  "Runs the grouping against the fixed now and flattens it to an
  ordered `[group-key [uid ...]]` vector for assertions."
  [sessions]
  (mapv (fn [{:keys [key sessions]}]
          [key (mapv #(obj/get % "uid") sessions)])
        (assistant/group-sessions-by-age sessions (hist-now))))

(t/deftest group-sessions-buckets-boundaries-and-order
  ;; boundaries: 7 days ago still belongs to the last-7-days bucket,
  ;; 8 days ago to last-30-days, 31 days ago is dropped entirely
  (let [sessions #js [(hist-session "d30" (ms-at 9 21))
                      (hist-session "today" (ms-at 10 20))
                      (hist-session "d31" (ms-at 9 20))
                      (hist-session "d7" (ms-at 10 13))
                      (hist-session "d8" (ms-at 10 12))
                      (hist-session "yesterday" (ms-at 10 19))]]
    (t/is (= [[:today ["today"]]
              [:last-7-days ["yesterday" "d7"]]
              [:last-30-days ["d8" "d30"]]]
             (group-uids sessions)))))

(t/deftest group-sessions-omits-empty-buckets
  (let [sessions #js [(hist-session "only-today" (ms-at 10 20))]]
    (t/is (= [[:today ["only-today"]]] (group-uids sessions)))))

(t/deftest group-sessions-drops-everything-older-than-30-days
  ;; a list whose every session is too old must yield no groups at all,
  ;; so the UI falls back to its empty state
  (let [sessions #js [(hist-session "old" (ms-at 9 20))]]
    (t/is (= [] (assistant/group-sessions-by-age sessions (hist-now))))))

(t/deftest group-sessions-future-timestamps-count-as-today
  ;; an SDK clock running ahead of the browser must not hide sessions
  (let [sessions #js [(hist-session "skewed" (+ (.getTime (hist-now)) 300000))]]
    (t/is (= [[:today ["skewed"]]] (group-uids sessions)))))

(t/deftest group-sessions-keeps-undated-sessions-reachable
  ;; no updatedAt at all or an unparseable one keeps the session in the
  ;; most inclusive bucket instead of silently hiding it; junk entries
  ;; that are not objects are skipped
  (let [garbage (obj/set! #js {:uid "garbage"} "updatedAt" "not-a-date")
        sessions #js [(hist-session "no-date" nil) "junk" garbage]]
    (t/is (= [[:last-30-days ["no-date" "garbage"]]] (group-uids sessions)))))

(t/deftest group-sessions-rejects-non-array-input
  (t/is (nil? (assistant/group-sessions-by-age nil (hist-now))))
  (t/is (nil? (assistant/group-sessions-by-age #js {} (hist-now))))
  (t/is (nil? (assistant/group-sessions-by-age "nope" (hist-now)))))

(t/deftest group-sessions-single-arity-uses-the-real-current-date
  ;; regression: the one-arg call used by the UI must bucket against
  ;; an actual js/Date, not a timestamp number (Date.now), which made
  ;; start-of-day throw "getFullYear is not a function"
  (let [fresh-ms (.getTime (js/Date.))]
    (t/is (= [[:today ["fresh"]]]
             (mapv (fn [{:keys [key sessions]}]
                     [key (mapv #(obj/get % "uid") sessions)])
                   (assistant/group-sessions-by-age
                    #js [(hist-session "fresh" fresh-ms)]))))))

;;; -------------------------------------------------------------------------
;;; v2 SDK tools extraction (the call-time contract with the UI
;;; component). The component keeps no ready-time snapshot: every SDK
;;; call re-extracts from the current global, so these tests pin what
;;; a fresh extraction must deliver.
;;; -------------------------------------------------------------------------

(defn- mk-fake-tools
  "A fake v2 tools object tagged with `tag`; its changeSessionId
  records the tag of the instance it was invoked on (through `this`)
  plus the session id."
  [tag]
  #js {"tag" tag
       "changeSessionId"
       (fn [id]
         (this-as self #js [(unchecked-get self "tag") id]))
       "jsSdk" #js {"getSessionList" (fn [] #js {"sessions" #js []})}})

(t/deftest extract-sdk-tools-binds-methods-to-their-owner
  (let [sdk  #js {"getTools" (fn [] (mk-fake-tools "gen0"))}
        {:keys [change-session-id! get-session-list!]}
        (assistant/extract-sdk-tools sdk)]
    (t/is (fn? change-session-id!))
    (t/is (fn? get-session-list!))
    ;; `this` inside the SDK method is the tools object it came from
    (t/is (= ["gen0" "s1"] (js->clj (change-session-id! "s1"))))
    (t/is (object? (get-session-list!)))))

(t/deftest extract-sdk-tools-follows-the-replaced-generation
  ;; simulates the SDK script being re-executed while the session
  ;; stays ready: getTools now returns a NEW tools object, and a fresh
  ;; extraction must reach the new generation. The previously bound
  ;; function keeps serving the old generation — which is exactly why
  ;; the UI must re-extract at call time instead of keeping a snapshot.
  (let [gen       (atom 0)
        tools-ref (atom (mk-fake-tools (str "gen" @gen)))
        sdk       #js {"getTools" (fn [] @tools-ref)}
        first!    (:change-session-id! (assistant/extract-sdk-tools sdk))]
    (reset! gen 1)
    (reset! tools-ref (mk-fake-tools (str "gen" @gen)))
    (let [second! (:change-session-id! (assistant/extract-sdk-tools sdk))]
      (t/is (not (identical? first! second!)))
      (t/is (= ["gen1" "x"] (js->clj (second! "x"))))
      (t/is (= ["gen0" "x"] (js->clj (first! "x")))))))

(t/deftest extract-sdk-tools-degrades-gracefully
  ;; a tools object without the v2 members yields a map of nils
  (let [result (assistant/extract-sdk-tools
                #js {"getTools" (fn [] #js {"jsSdk" #js {}})})]
    (t/is (map? result))
    (t/is (nil? (:change-session-id! result)))
    (t/is (nil? (:get-session-list! result)))
    (t/is (nil? (:open-chat! result))))
  ;; no tools object at all, a throwing getTools, a non-object sdk or
  ;; no sdk yields nil
  (t/is (nil? (assistant/extract-sdk-tools #js {"getTools" (fn [] nil)})))
  (t/is (nil? (assistant/extract-sdk-tools
               #js {"getTools" (fn [] (throw (js/Error. "boom")))})))
  (t/is (nil? (assistant/extract-sdk-tools #js {})))
  (t/is (nil? (assistant/extract-sdk-tools nil))))

(t/deftest extract-sdk-tools-accepts-an-object-gettools-and-binds-open-chat
  ;; per the host SDK docs getTools may carry the members directly
  ;; instead of being a function; openChat must bind to that same
  ;; object so `this` survives (this is the auto-open entry point).
  (let [tools #js {"tag" "obj"
                   "openChat"
                   (fn [prompt options]
                     (this-as self
                              #js [(unchecked-get self "tag") prompt
                                   (unchecked-get options "triggerAnswer")]))
                   "changeSessionId" (fn [_] nil)
                   "jsSdk" #js {"getSessionList" (fn [] nil)}}
        {:keys [open-chat! change-session-id!]}
        (assistant/extract-sdk-tools #js {"getTools" tools})]
    (t/is (fn? open-chat!))
    (t/is (fn? change-session-id!))
    (t/is (= ["obj" "hi" true]
             (js->clj (open-chat! "hi" #js {"triggerAnswer" true}))))))

;;; -------------------------------------------------------------------------
;;; SDK forward events contract: the exact event names the UI component
;;; subscribes with `on` and forwards to the host page. The host page
;;; relies on these names, so they are pinned here.
;;; -------------------------------------------------------------------------

(t/deftest sdk-forward-events-contract
  (t/is (= ["ai:connectX" "ai:tokenError" "ai:changeSession" "ai:createNewSession"]
           (vec assistant/sdk-forward-events))))

;;; -------------------------------------------------------------------------
;;; v3: selection context injection — chip markup, cache keys, the
;;; incremental protocol text and the cache migration. The model-side
;;; protocol strings are anchors: every scenario pins the text character
;;; for character through an injected :encode; the real Transit encoder
;;; gets one dedicated round-trip test.
;;; -------------------------------------------------------------------------

(defn- sel-shape
  "A minimal current-page shape map for the selection tests: `id`,
  `shape-name` and `parent-id` — the fields every pinned string below
  references — plus `:type` so the stripped shape is never empty."
  [id shape-name parent-id]
  {:id id :name shape-name :parent-id parent-id :type :rect})

(defn- sel-encode
  "The injected encoder of the exact-string tests: deterministic,
  name-derived and short enough to read inside a pinned string."
  [shape]
  (str "T:" (:name shape)))

;; --- quick-operation-render-html (the selection chip) ---------------------

(t/deftest quick-operation-render-html-is-the-static-hidden-chip
  (let [html assistant/quick-operation-render-html]
    (t/is (string? html))
    ;; the exact markup, character for character (the host SDK inserts
    ;; it via innerHTML)
    (t/is (= "<div class=\"penpot-selection\" style=\"display:none\"><div class=\"penpot-selection-icon\"><svg width=\"1em\" height=\"1em\" class=\"icon-move\" fill=\"none\" stroke=\"currentColor\"><use href=\"#icon-move\"></use></svg></div><div class=\"penpot-selection-title\">选中的图层：</div></div>"
             html))
    (t/is (some? (re-find #"display:none" html)))
    (t/is (some? (re-find #"class=\"penpot-selection\"" html)))
    (t/is (some? (re-find #"penpot-selection-title" html)))
    (t/is (some? (re-find #"#icon-move" html)))
    ;; the inline svg attributes: the CSS module `.icon` class has a
    ;; hashed name a static string cannot reference, without them the
    ;; icon renders as a solid black shape
    (t/is (some? (re-find #"fill=\"none\" stroke=\"currentColor\"" html)))
    (t/is (some? (re-find #"选中的图层：" html)) "the empty title")
    (t/is (nil? (re-find #"\n" html)) "one compact line, no newlines")))

(t/deftest build-init-config-always-provides-quick-operation-render
  (doseq [config [(assistant/build-init-config
                   {:id-token "tok" :app-name "app"
                    :agent-id "agent" :skill-name "skill"}
                   (:hooks (recording-hooks)))
                  (assistant/build-init-config
                   {:id-token "tok" :app-name "app"
                    :agent-id "agent" :skill-name "skill"
                    :platform-env "uat"
                    :prompts (assistant/parse-prompts "a")
                    :welcome-render "<div/>"}
                   (:hooks (recording-hooks)))]]
    (t/is (true? (.hasOwnProperty config "quickOperationRender")))
    (t/is (fn? (obj/get config "quickOperationRender")))))

(t/deftest build-init-config-quick-operation-render-resolves-to-the-chip
  (t/async done
    (let [config (assistant/build-init-config
                  {:id-token "tok" :app-name "app"
                   :agent-id "agent" :skill-name "skill"}
                  (:hooks (recording-hooks)))
          render (obj/get config "quickOperationRender")]
      (t/is (fn? render))
      (if (fn? render)
        (p/then (render)
                (fn [html]
                  (t/is (= assistant/quick-operation-render-html html))
                  (done)))
        (done)))))

;; --- selection-context-key / unsaved --------------------------------------

(t/deftest selection-context-key-builds-the-cache-key
  (t/is (= ["file-1" "session-1"]
           (assistant/selection-context-key "file-1" "session-1")))
  ;; the file part is always stringified (uuid file ids included)
  (t/is (= ["8ba143c8-13ff-48f7-8851-d0d062ad2be1" "session-1"]
           (assistant/selection-context-key
            #uuid "8ba143c8-13ff-48f7-8851-d0d062ad2be1" "session-1"))))

(t/deftest selection-context-key-normalizes-the-session-id-to-unsaved
  ;; nil / blank / non-string session ids are conversations the host
  ;; has not named yet: they all land on the ::unsaved sentinel
  (t/is (= ["file-1" assistant/unsaved]
           (assistant/selection-context-key "file-1" nil)))
  (t/is (= ["file-1" assistant/unsaved]
           (assistant/selection-context-key "file-1" "")))
  (t/is (= ["file-1" assistant/unsaved]
           (assistant/selection-context-key "file-1" "   ")))
  (t/is (= ["file-1" assistant/unsaved]
           (assistant/selection-context-key "file-1" 42))))

(t/deftest selection-context-key-equal-inputs-equal-keys
  (t/is (= (assistant/selection-context-key "f1" "s1")
           (assistant/selection-context-key "f1" "s1")))
  (t/is (not= (assistant/selection-context-key "f1" "s1")
              (assistant/selection-context-key "f1" "s2")))
  (t/is (not= (assistant/selection-context-key "f1" "s1")
              (assistant/selection-context-key "f2" "s1"))))

(t/deftest unsaved-is-the-namespace-keyword-sentinel
  ;; pins the literal: the component refers to `assistant/unsaved`, the
  ;; normalization contract writes it as `::unsaved`
  (t/is (= :app.util.embed.assistant/unsaved assistant/unsaved)))

;; --- sdk-session-id (before-send hook resolution) -------------------------

(t/deftest sdk-session-id-string-arg-wins
  ;; the SDK may pass the session id as the hook's second argument, as
  ;; a plain string; it wins over the message field
  (t/is (= "s-arg"
           (assistant/sdk-session-id "s-arg"
                                     (js-obj "sessionId" "s-msg"))))
  ;; an object arg's sessionId wins over the message's too
  (t/is (= "s-arg2"
           (assistant/sdk-session-id #js {"sessionId" "s-arg2"}
                                     (js-obj "sessionId" "s-msg")))))

(t/deftest sdk-session-id-falls-through-to-the-message-field
  ;; an absent / blank / unusable arg resolves through to the message's
  ;; own sessionId ({contents: [...], sessionId})
  (doseq [arg [nil "" "   " 42 true #js {}]]
    (t/is (= "s-msg" (assistant/sdk-session-id arg (js-obj "sessionId" "s-msg")))
          (str "arg: " (pr-str arg))))
  ;; an object arg with an unusable sessionId falls through as well
  (t/is (= "s-msg"
           (assistant/sdk-session-id #js {"sessionId" ""}
                                     (js-obj "sessionId" "s-msg")))))

(t/deftest sdk-session-id-returns-nil-when-nothing-is-usable
  ;; nil means "no usable id anywhere": the caller then falls back to
  ;; the session it tracks and finally to ::unsaved (that chain lives
  ;; in the component, not here)
  (t/is (nil? (assistant/sdk-session-id nil (js-obj "contents" #js []))))
  (t/is (nil? (assistant/sdk-session-id nil #js {})))
  (t/is (nil? (assistant/sdk-session-id #js {} #js {})))
  (t/is (nil? (assistant/sdk-session-id nil nil))))

(t/deftest sdk-session-id-trims-whitespace
  (t/is (= "s-1" (assistant/sdk-session-id "  s-1  " nil)))
  (t/is (= "s-2" (assistant/sdk-session-id nil (js-obj "sessionId" "  s-2  "))))
  ;; whitespace-only is unusable, not a short id
  (t/is (nil? (assistant/sdk-session-id "   " (js-obj "sessionId" "   ")))))

(t/deftest sdk-session-id-ignores-non-string-ids
  (doseq [id [42 true false #js {"x" 1}]]
    (t/is (nil? (assistant/sdk-session-id nil (js-obj "sessionId" id)))
          (str "sessionId: " (pr-str id)))))

(t/deftest sdk-session-id-accepts-nil-arg-and-nil-message
  (t/is (nil? (assistant/sdk-session-id nil nil)))
  (t/is (= "s-arg" (assistant/sdk-session-id "s-arg" nil))))

;; --- session-id-from-args (the real 3-argument hook call) -----------------

(t/deftest session-id-from-args-scans-every-argument-in-order
  ;; the documented signature has two arguments, the real SDK calls the
  ;; hook with three: whichever one carries the id is used, in order
  (t/is (= "s-2"
           (assistant/session-id-from-args
            ["s-2"] (js-obj "sessionId" "s-msg"))))
  (t/is (= "s-3"
           (assistant/session-id-from-args
            [nil #js {"sessionId" "s-3"}]
            (js-obj "sessionId" "s-msg"))))
  ;; the first usable argument wins, like sdk-session-id's own order
  (t/is (= "s-1" (assistant/session-id-from-args ["s-1" "s-2"] nil))))

(t/deftest session-id-from-args-falls-through-to-the-message-field
  ;; unusable / id-less extra arguments (an options object, a blank
  ;; string, a non-string) must not shadow the message's sessionId
  (doseq [args [[] [nil] ["" "   "] [#js {} 42]
                [nil #js {"source" "mock"}]]]
    (t/is (= "s-msg"
             (assistant/session-id-from-args args
                                             (js-obj "sessionId" "s-msg")))
          (str "args: " (pr-str (vec args))))))

(t/deftest session-id-from-args-returns-nil-when-nothing-is-usable
  (t/is (nil? (assistant/session-id-from-args [] #js {"contents" #js []})))
  (t/is (nil? (assistant/session-id-from-args [nil] nil)))
  (t/is (nil? (assistant/session-id-from-args [] nil))))

;; --- selection-context (the model-side protocol) --------------------------

(t/deftest selection-context-first-message-sends-the-full-selection
  (let [{:keys [text next-cache]}
        (assistant/selection-context
         {:cache {}
          :objects {"a" (sel-shape "a" "A" "pa")}
          :selected ["a"]
          :encode sel-encode})]
    (t/is (= (str "[当前选区]\n"
                  "当前选中的图层ID：a\n"
                  "本轮新增/更新的图层数据：\n"
                  "- 图层ID：a\n"
                  "  父节点ID：pa\n"
                  "  Transit：T:A")
             text))
    (t/is (= {"a" {:id "a" :name "A" :parent-id "pa" :type :rect}}
             next-cache))))

(t/deftest selection-context-sorts-the-selection-by-id-string
  (let [{:keys [text]}
        (assistant/selection-context
         {:cache {}
          :objects {"a" (sel-shape "a" "A" "pa")
                    "b" (sel-shape "b" "B" "pb")
                    "c" (sel-shape "c" "C" "pc")}
          :selected ["c" "a" "b"]
          :encode sel-encode})]
    (t/is (= (str "[当前选区]\n"
                  "当前选中的图层ID：a, b, c\n"
                  "本轮新增/更新的图层数据：\n"
                  "- 图层ID：a\n"
                  "  父节点ID：pa\n"
                  "  Transit：T:A\n"
                  "- 图层ID：b\n"
                  "  父节点ID：pb\n"
                  "  Transit：T:B\n"
                  "- 图层ID：c\n"
                  "  父节点ID：pc\n"
                  "  Transit：T:C")
             text)))
  ;; the sort is by the STRING form, so "10" sorts before "9"
  (let [{:keys [text]}
        (assistant/selection-context
         {:cache {}
          :objects {"10" (sel-shape "10" "ten" "p")
                    "9" (sel-shape "9" "nine" "p")}
          :selected ["9" "10"]
          :encode sel-encode})]
    (t/is (= (str "[当前选区]\n"
                  "当前选中的图层ID：10, 9\n"
                  "本轮新增/更新的图层数据：\n"
                  "- 图层ID：10\n"
                  "  父节点ID：p\n"
                  "  Transit：T:ten\n"
                  "- 图层ID：9\n"
                  "  父节点ID：p\n"
                  "  Transit：T:nine")
             text))))

(t/deftest selection-context-settled-selection-sends-only-the-id-line
  ;; the context is exactly what was sent before: the text collapses to
  ;; header + id line with the suffix, no other paragraph
  (let [cache {"a" {:id "a" :name "A" :parent-id "pa" :type :rect}}
        {:keys [text next-cache]}
        (assistant/selection-context
         {:cache cache
          :objects {"a" (sel-shape "a" "A" "pa")}
          :selected ["a"]
          :encode sel-encode})]
    (t/is (= "[当前选区]\n当前选中的图层ID：a（数据未变化，沿用前文）"
             text))
    (t/is (= cache next-cache))))

(t/deftest selection-context-new-layer-joins-the-new-paragraph
  (let [{:keys [text]}
        (assistant/selection-context
         {:cache {"a" {:id "a" :name "A" :parent-id "pa" :type :rect}}
          :objects {"a" (sel-shape "a" "A" "pa")
                    "b" (sel-shape "b" "B" "pb")}
          :selected ["a" "b"]
          :encode sel-encode})]
    (t/is (= (str "[当前选区]\n"
                  "当前选中的图层ID：a, b\n"
                  "本轮新增/更新的图层数据：\n"
                  "- 图层ID：b\n"
                  "  父节点ID：pb\n"
                  "  Transit：T:B\n"
                  "数据未变化、沿用前文的图层：a")
             text))))

(t/deftest selection-context-edited-layer-is-resent
  ;; any difference after stripping resends the whole layer
  (let [{:keys [text]}
        (assistant/selection-context
         {:cache {"a" {:id "a" :name "A" :parent-id "pa" :type :rect}
                  "b" {:id "b" :name "B" :parent-id "pb" :type :rect}}
          :objects {"a" (sel-shape "a" "A2" "pa")
                    "b" (sel-shape "b" "B" "pb")}
          :selected ["a" "b"]
          :encode sel-encode})]
    (t/is (= (str "[当前选区]\n"
                  "当前选中的图层ID：a, b\n"
                  "本轮新增/更新的图层数据：\n"
                  "- 图层ID：a\n"
                  "  父节点ID：pa\n"
                  "  Transit：T:A2\n"
                  "数据未变化、沿用前文的图层：b")
             text))))

(t/deftest selection-context-deselected-layer-goes-to-the-invalidated-list
  ;; the object is still on the page: 取消选中
  (let [{:keys [text next-cache]}
        (assistant/selection-context
         {:cache {"a" {:id "a" :name "A" :parent-id "pa" :type :rect}
                  "b" {:id "b" :name "B" :parent-id "pb" :type :rect}}
          :objects {"a" (sel-shape "a" "A" "pa")
                    "b" (sel-shape "b" "B" "pb")}
          :selected ["a"]
          :encode sel-encode})]
    (t/is (= (str "[当前选区]\n"
                  "当前选中的图层ID：a\n"
                  "数据未变化、沿用前文的图层：a\n"
                  "已失效的选区数据（请忽略之前提供的这些图层数据）：b（取消选中）")
             text))
    (t/is (= {"a" {:id "a" :name "A" :parent-id "pa" :type :rect}}
             next-cache))))

(t/deftest selection-context-deleted-layer-is-tagged-deleted
  ;; the object is gone from the page: 已删除
  (let [{:keys [text]}
        (assistant/selection-context
         {:cache {"a" {:id "a" :name "A" :parent-id "pa" :type :rect}
                  "x" {:id "x" :name "X" :parent-id "px" :type :rect}}
          :objects {"a" (sel-shape "a" "A" "pa")}
          :selected ["a"]
          :encode sel-encode})]
    (t/is (= (str "[当前选区]\n"
                  "当前选中的图层ID：a\n"
                  "数据未变化、沿用前文的图层：a\n"
                  "已失效的选区数据（请忽略之前提供的这些图层数据）：x（已删除）")
             text))))

(t/deftest selection-context-nothing-selected-empty-cache
  (let [{:keys [text next-cache]}
        (assistant/selection-context
         {:cache {}
          :objects {"a" (sel-shape "a" "A" "pa")}
          :selected []
          :encode sel-encode})]
    (t/is (= "[当前选区]\n当前选中的图层ID：无" text))
    (t/is (= {} next-cache))))

(t/deftest selection-context-nothing-selected-invalidates-the-whole-cache
  (let [{:keys [text next-cache]}
        (assistant/selection-context
         {:cache {"a" {:id "a" :name "A" :parent-id "pa" :type :rect}
                  "b" {:id "b" :name "B" :parent-id "pb" :type :rect}}
          :objects {"a" (sel-shape "a" "A" "pa")
                    "b" (sel-shape "b" "B" "pb")}
          :selected []
          :encode sel-encode})]
    (t/is (= (str "[当前选区]\n"
                  "当前选中的图层ID：无\n"
                  "已失效的选区数据（请忽略之前提供的这些图层数据）：a（取消选中）, b（取消选中）")
             text))
    (t/is (= {} next-cache))))

(t/deftest selection-context-invalidated-entries-split-deleted-and-deselected
  ;; a cache entry still in :objects reads as a deselection, one that
  ;; vanished from the page reads as a deletion
  (let [{:keys [text]}
        (assistant/selection-context
         {:cache {"a" {:id "a" :name "A" :parent-id "pa" :type :rect}
                  "x" {:id "x" :name "X" :parent-id "px" :type :rect}
                  "y" {:id "y" :name "Y" :parent-id "py" :type :rect}}
          :objects {"a" (sel-shape "a" "A" "pa")
                    "x" (sel-shape "x" "X" "px")}
          :selected []
          :encode sel-encode})]
    (t/is (= (str "[当前选区]\n"
                  "当前选中的图层ID：无\n"
                  "已失效的选区数据（请忽略之前提供的这些图层数据）：a（取消选中）, x（取消选中）, y（已删除）")
             text))))

(t/deftest selection-context-normalizes-the-processed-selection
  ;; ids without an entry in :objects are ignored, duplicates collapse
  ;; and the kept ids are sorted by their string form
  (let [{:keys [text next-cache]}
        (assistant/selection-context
         {:cache {}
          :objects {"a" (sel-shape "a" "A" "pa")
                    "b" (sel-shape "b" "B" "pb")}
          :selected ["ghost" "b" "a" "b"]
          :encode sel-encode})]
    (t/is (= (str "[当前选区]\n"
                  "当前选中的图层ID：a, b\n"
                  "本轮新增/更新的图层数据：\n"
                  "- 图层ID：a\n"
                  "  父节点ID：pa\n"
                  "  Transit：T:A\n"
                  "- 图层ID：b\n"
                  "  父节点ID：pb\n"
                  "  Transit：T:B")
             text))
    (t/is (= #{"a" "b"} (set (keys next-cache))))))

(t/deftest selection-context-strips-subtree-and-position-data
  (let [seen   (atom nil)
        encode (fn [shape] (reset! seen shape) (str "T:" (:name shape)))
        {:keys [text next-cache]}
        (assistant/selection-context
         {:cache {}
          :objects {"a" (assoc (sel-shape "a" "A" "pa")
                               :shapes [{:id "child"}]
                               :position-data {:p 1})}
          :selected ["a"]
          :encode encode})]
    ;; what reaches the encoder and what lands in the cache is the
    ;; stripped shape, never the raw one
    (t/is (nil? (:shapes @seen)))
    (t/is (nil? (:position-data @seen)))
    (t/is (= "A" (:name @seen)))
    (t/is (nil? (:shapes (get next-cache "a"))))
    (t/is (nil? (:position-data (get next-cache "a"))))
    (t/is (= (str "[当前选区]\n"
                  "当前选中的图层ID：a\n"
                  "本轮新增/更新的图层数据：\n"
                  "- 图层ID：a\n"
                  "  父节点ID：pa\n"
                  "  Transit：T:A")
             text))))

(t/deftest selection-context-next-cache-holds-exactly-the-selection
  (let [{:keys [next-cache]}
        (assistant/selection-context
         {:cache {"a" {:id "a" :name "A" :parent-id "pa" :type :rect}
                  "x" {:id "x" :name "X" :parent-id "px" :type :rect}}
          :objects {"a" (sel-shape "a" "A" "pa")
                    "b" (sel-shape "b" "B" "pb")}
          :selected ["a" "b"]
          :encode sel-encode})]
    ;; the invalidated x is dropped, the new b is added
    (t/is (= {"a" {:id "a" :name "A" :parent-id "pa" :type :rect}
              "b" {:id "b" :name "B" :parent-id "pb" :type :rect}}
             next-cache))))

(t/deftest selection-context-subtree-only-changes-are-not-a-change
  ;; :shapes / :position-data are excluded from the comparison, so a
  ;; shape whose only edits are those fields stays "unchanged"
  (let [cache {"a" {:id "a" :name "A" :parent-id "pa" :type :rect}}
        {:keys [text next-cache]}
        (assistant/selection-context
         {:cache cache
          :objects {"a" (assoc (sel-shape "a" "A" "pa")
                               :shapes [{:id "moved-child"}]
                               :position-data {:p 2})}
          :selected ["a"]
          :encode sel-encode})]
    (t/is (= "[当前选区]\n当前选中的图层ID：a（数据未变化，沿用前文）"
             text))
    (t/is (= cache next-cache))))

(t/deftest selection-context-accepts-nil-cache-and-nil-objects
  ;; nil cache / nil objects behave as empty maps
  (let [{:keys [text next-cache]}
        (assistant/selection-context
         {:cache nil :objects nil :selected ["a"] :encode sel-encode})]
    (t/is (= "[当前选区]\n当前选中的图层ID：无" text))
    (t/is (= {} next-cache)))
  ;; with no objects map at all every cached id reads as deleted
  (let [{:keys [text]}
        (assistant/selection-context
         {:cache {"a" {:id "a" :name "A" :parent-id "pa" :type :rect}}
          :objects nil
          :selected []
          :encode sel-encode})]
    (t/is (= (str "[当前选区]\n"
                  "当前选中的图层ID：无\n"
                  "已失效的选区数据（请忽略之前提供的这些图层数据）：a（已删除）")
             text))))

(t/deftest selection-context-real-transit-encoder-round-trips
  ;; the production path: no :encode injected, the default
  ;; app.common.transit/encode-str runs and the Transit line decodes
  ;; back to the stripped shape
  (let [{:keys [text next-cache]}
        (assistant/selection-context
         {:cache {}
          :objects {"a" (assoc (sel-shape "a" "图层A" "pa")
                               :shapes [{:id "child"}]
                               :position-data {:p 1})}
          :selected ["a"]})
        transit-line (some #(when (re-find #"^  Transit：" %) %)
                           (if (string? text) (re-seq #"[^\n]+" text) []))]
    (t/is (some? transit-line) "the Transit line is present")
    (when (string? transit-line)
      (let [encoded (subs transit-line (count "  Transit："))
            decoded (transit/decode-str encoded)]
        (t/is (pos? (count encoded)) "the Transit payload is non-blank")
        (t/is (map? decoded))
        (t/is (= "图层A" (:name decoded)))
        (t/is (= "pa" (:parent-id decoded)))
        (t/is (= :rect (:type decoded)))
        (t/is (nil? (:shapes decoded)))
        (t/is (nil? (:position-data decoded)))
        (t/is (= (get next-cache "a") decoded))))))

(t/deftest selection-context-text-uses-bare-newline-joins
  ;; paragraphs are joined with \n only: no trailing newline, no \r
  (let [{:keys [text]}
        (assistant/selection-context
         {:cache {"a" {:id "a" :name "A" :parent-id "pa" :type :rect}}
          :objects {"a" (sel-shape "a" "A" "pa")
                    "b" (sel-shape "b" "B" "pb")}
          :selected ["a" "b"]
          :encode sel-encode})]
    (t/is (nil? (re-find #"\n$" text)) "no trailing newline")
    (t/is (nil? (re-find #"\r" text)) "no carriage returns")
    ;; header + id line + paragraph header + 3 layer lines + unchanged
    ;; = 7 lines, 6 bare \n joins
    (t/is (= 6 (count (re-seq #"\n" text))))))

;; --- migrate-selection-context ---------------------------------------------

(t/deftest migrate-selection-context-moves-the-entry
  (let [cache {["f" assistant/unsaved] {"a" {:id "a"}}
               ["f" "other"] {"b" {:id "b"}}}
        result (assistant/migrate-selection-context
                cache ["f" assistant/unsaved] ["f" "s1"])]
    (t/is (= {"a" {:id "a"}} (get result ["f" "s1"])))
    (t/is (nil? (get result ["f" assistant/unsaved])) "the old slot is gone")
    (t/is (= {"b" {:id "b"}} (get result ["f" "other"]))
          "unrelated keys untouched")))

(t/deftest migrate-selection-context-nothing-to-move-returns-unchanged
  (let [cache {["f" "s1"] {"a" {:id "a"}}}]
    (t/is (identical? cache
                      (assistant/migrate-selection-context
                       cache ["f" "missing"] ["f" "s1"])))))

(t/deftest migrate-selection-context-overwrites-the-destination
  ;; the unsaved conversation is the most recent one, it wins
  (let [cache {["f" assistant/unsaved] {"new" {:id "new"}}
               ["f" "s1"] {"old" {:id "old"}}}
        result (assistant/migrate-selection-context
                cache ["f" assistant/unsaved] ["f" "s1"])]
    (t/is (= {"new" {:id "new"}} (get result ["f" "s1"])))
    (t/is (nil? (get result ["f" assistant/unsaved])))))

(t/deftest migrate-selection-context-same-key-is-a-no-op
  (let [cache {["f" "s1"] {"a" {:id "a"}}}]
    (t/is (identical? cache
                      (assistant/migrate-selection-context
                       cache ["f" "s1"] ["f" "s1"])))))

(t/deftest migrate-selection-context-nil-cache
  (t/is (nil? (assistant/migrate-selection-context
               nil ["f" assistant/unsaved] ["f" "s1"]))))
