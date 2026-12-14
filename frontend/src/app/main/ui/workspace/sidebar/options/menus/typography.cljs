;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS INC Sucursal en España SL

(ns app.main.ui.workspace.sidebar.options.menus.typography
  (:require-macros [app.main.style :as stl])
  (:require
   ["react-virtualized" :as rvt]
   [app.common.data :as d]
   [app.common.data.macros :as dm]
   [app.common.exceptions :as ex]
   [app.common.types.text :as txt]
   [app.main.constants :refer [max-input-length]]
   [app.main.data.common :as dcm]
   [app.main.data.fonts :as fts]
   [app.main.data.shortcuts :as dsc]
   [app.main.data.workspace.libraries :as dwl]
   [app.main.data.workspace.undo :as dwu]
   [app.main.features :as features]
   [app.main.fonts :as fonts]
   [app.main.refs :as refs]
   [app.main.store :as st]
   [app.main.ui.components.editable-select :refer [editable-select]]
   [app.main.ui.components.numeric-input :refer [numeric-input*]]
   [app.main.ui.components.radio-buttons :refer [radio-button radio-buttons]]
   [app.main.ui.components.search-bar :refer [search-bar*]]
   [app.main.ui.components.select :refer [select]]
   [app.main.ui.context :as ctx]
   [app.main.ui.ds.buttons.button :refer [button*]]
   [app.main.ui.ds.buttons.icon-button :refer [icon-button*]]
   [app.main.ui.ds.foundations.assets.icon :refer [icon*] :as i]
   [app.main.ui.icons :as deprecated-icon]
   [app.util.dom :as dom]
   [app.util.font-style :as font-style]
   [app.util.i18n :as i18n :refer [tr]]
   [app.util.keyboard :as kbd]
   [app.util.strings :as ust]
   [app.util.timers :as tm]
   [cuerdas.core :as str]
   [goog.events :as events]
   [rumext.v2 :as mf]))

(defn- attr->string [value]
  (if (= value :multiple)
    ""
    (ust/format-precision value 2)))

(defn- get-next-font
  [{:keys [id] :as current} fonts]
  (if (seq fonts)
    (let [index (d/index-of-pred fonts #(= (:id %) id))
          index (or index -1)
          next  (ex/ignoring (nth fonts (inc index)))]
      (or next (first fonts)))
    current))

(defn- get-prev-font
  [{:keys [id] :as current} fonts]
  (if (seq fonts)
    (let [index (d/index-of-pred fonts #(= (:id %) id))
          next  (ex/ignoring (nth fonts (dec index)))]
      (or next (peek fonts)))
    current))

(defn font-select-options
  "Sidebar font-family select options. Mixed selection prepends a blank row.
  Recent fonts, when present, appear under a non-selectable group header."
  ([fonts font-id mixed-label]
   (font-select-options fonts font-id mixed-label nil nil))
  ([fonts font-id mixed-label recent-fonts recent-label]
   (let [font-option (fn [font]
                       {:value (:id font)
                        :key   (:id font)
                        :label (:name font)})
         all-options (mapv font-option fonts)
         recent-rows (when (seq recent-fonts)
                       (into [{:group-header true
                               :label recent-label}]
                             (concat (map font-option recent-fonts)
                                     [:separator])))
         mixed-row   (when (or (= font-id :multiple) (= font-id "mixed"))
                       [{:value ""
                         :key   :multiple-fonts
                         :label mixed-label}])]
     (into [] (concat mixed-row recent-rows all-options)))))

(defn font-select-value
  "Value shown by the sidebar font-family select."
  [font-id font]
  (if (or (= font-id :multiple) (= font-id "mixed"))
    ""
    (or (:id font) "")))

(mf/defc font-item*
  {::mf/wrap [mf/memo]}
  [{:keys [font is-current on-click style]}]
  (let [item-ref (mf/use-ref)
        on-click (mf/use-fn (mf/deps font) #(on-click font))]

    (mf/use-effect
     (mf/deps is-current)
     (fn []
       (when is-current
         (let [element (mf/ref-val item-ref)]
           (when-not (dom/is-in-viewport? element)
             (dom/scroll-into-view! element))))))

    [:div {:class (stl/css :font-wrapper)
           :style style
           :ref item-ref
           :on-click on-click}
     [:div {:class  (stl/css-case :font-item true
                                  :selected is-current)}
      [:span {:class (stl/css :font-item-label)} (:name font)]
      (when is-current
        [:> icon* {:icon-id i/tick
                   :size "s"}])]]))

(declare row-renderer)

(defn filter-fonts
  [{:keys [term backends]} fonts]
  (let [term (str/lower term)
        xform (cond-> (map identity)
                (seq term)
                (comp (filter #(str/includes? (str/lower (:name %)) term)))

                (seq backends)
                (comp (filter #(contains? backends (:backend %)))))]
    (into [] xform fonts)))

(mf/defc font-selector*
  [{:keys [on-select on-close current-font show-recent full-size]}]
  (let [selected      (mf/use-state current-font)
        state*        (mf/use-state
                       #(do {:term "" :backends #{}}))
        state         (deref state*)

        flist         (mf/use-ref)
        input         (mf/use-ref)
        wrapper-ref   (mf/use-ref)
        listening-ref (mf/use-ref false)

        fonts         (mf/deref fonts/fonts)
        fonts         (mf/with-memo [state fonts]
                        (filter-fonts state fonts))

        recent-fonts  (mf/deref refs/recent-fonts)
        recent-fonts  (mf/with-memo [state recent-fonts]
                        ;; FORK(字体列表只保留 Noto Sans SC): 历史 localStorage 里的
                        ;; sourcesanspro / google 字体不在「最近使用」中显示。
                        (->> (filter-fonts state recent-fonts)
                             (filter fonts/font-visible?)))


        full-size?    (boolean (and full-size show-recent))

        select-next
        (mf/use-fn
         (mf/deps fonts)
         (fn [event]
           (dom/stop-propagation event)
           (dom/prevent-default event)
           (swap! selected get-next-font fonts)))

        select-prev
        (mf/use-fn
         (mf/deps fonts)
         (fn [event]
           (dom/stop-propagation event)
           (dom/prevent-default event)
           (swap! selected get-prev-font fonts)))

        on-key-down
        (mf/use-fn
         (mf/deps fonts)
         (fn [event]
           (cond
             (kbd/up-arrow? event)   (select-prev event)
             (kbd/down-arrow? event) (select-next event)
             (kbd/esc? event)        (on-close)
             (kbd/enter? event)      (on-close)
             :else                   (dom/focus! (mf/ref-val input)))))

        on-filter-change
        (mf/use-fn
         (fn [event]
           (swap! state* assoc :term event)))

        on-select-and-close
        (mf/use-fn
         (mf/deps on-select on-close)
         (fn [font]
           (on-select font)
           (on-close)))

        on-click-outside
        (mf/use-fn
         (mf/deps on-close)
         (fn [event]
           (when (mf/ref-val listening-ref)
             (let [wrapper (mf/ref-val wrapper-ref)]
               (when (and (some? wrapper)
                          (not (dom/child? (dom/get-target event) wrapper)))
                 (on-close))))))]

    (mf/with-effect [fonts]
      (let [key (events/listen js/document "keydown" on-key-down)]
        #(events/unlistenByKey key)))

    (mf/with-effect []
      (let [key (events/listen js/document "click" on-click-outside)]
        (tm/schedule #(mf/set-ref-val! listening-ref true))
        #(events/unlistenByKey key)))

    (mf/with-effect [@selected]
      (when-let [inst (mf/ref-val flist)]
        (when-let [index (:index @selected)]
          (.scrollToRow ^js inst index))))

    (mf/with-effect [@selected]
      (on-select @selected))

    (mf/with-effect []
      (st/emit! (dsc/push-shortcuts :typography {}))
      (fn []
        (st/emit! (dsc/pop-shortcuts :typography))))

    (mf/with-effect []
      (let [index  (d/index-of-pred fonts #(= (:id %) (:id current-font)))
            inst   (mf/ref-val flist)]
        (tm/schedule
         #(let [offset (.getOffsetForRow ^js inst #js {:alignment "center" :index index})]
            (.scrollToPosition ^js inst offset)))))

    [:div {:class [(stl/css-case :font-selector true
                                 :fonts-on-modal (not full-size?))]
           :ref wrapper-ref}
     [:div {:class (stl/css-case :font-selector-dropdown true
                                 :font-selector-dropdown-full-size full-size?)}
      [:div {:class (stl/css :header)}
       [:> search-bar* {:on-change on-filter-change
                        :value (:term state)
                        :auto-focus true
                        :placeholder (tr "workspace.options.search-font")}]
       (when (and recent-fonts show-recent)
         [:section {:class (stl/css :show-recent)}
          [:p {:class (stl/css :header-title)} (tr "workspace.options.recent-fonts")]
          (for [[idx font] (d/enumerate recent-fonts)]
            [:> font-item* {:key (dm/str "font-" idx)
                            :font font
                            :style {}
                            :on-click on-select-and-close
                            :is-current (= (:id font) (:id @selected))}])])]

      [:div {:class (stl/css-case :fonts-list true
                                  :fonts-list-full-size full-size?)}
       [:> rvt/AutoSizer {}
        (fn [props]
          (let [width  (unchecked-get props "width")
                height (unchecked-get props "height")
                render #(row-renderer fonts @selected on-select-and-close %)]
            (mf/html
             [:> rvt/List #js {:height height
                               :ref flist
                               :width width
                               :rowCount (count fonts)
                               :rowHeight 36
                               :rowRenderer render}])))]]]]))

(defn row-renderer
  [fonts selected on-select props]
  (let [index (unchecked-get props "index")
        key   (unchecked-get props "key")
        style (unchecked-get props "style")
        font  (nth fonts index)]
    (mf/html
     [:> font-item* {:key key
                     :font font
                     :style style
                     :on-click on-select
                     :is-current (= (:id font) (:id selected))}])))

(mf/defc font-variant-control*
  {::mf/private true}
  [{:keys [font font-variant-id on-apply-variant on-blur]}]
  ;; B toggle + style dropdown for both custom and builtin/default fonts.
  ;; SemiBold/Bold/ExtraBold/Black → Regular; otherwise → Bold.
  (let [custom-font?    (= :custom (:backend font))
        mixed?          (or (= font-variant-id :multiple)
                            (= font-variant-id "mixed"))
        variants        (:variants font)
        style-index     (mf/with-memo [variants]
                          (font-style/custom-style-index variants))
        current-variant (when-not mixed?
                          (d/seek #(= (:id %) font-variant-id) variants))
        current-style   (some-> current-variant font-style/variant->custom-style)
        bold-selected?  (font-style/variant-bold-selected? current-variant)
        toggle-style    (font-style/custom-bold-target-style bold-selected?)
        can-toggle?     (some? (get style-index toggle-style))
        bold-label      (tr "workspace.options.text-options.bold")

        builtin-options
        (mf/with-memo [variants mixed?]
          (let [basic (->> (or variants [])
                           (mapv (fn [variant]
                                   {:value (:id variant)
                                    :key   (pr-str variant)
                                    :label (font-style/variant-style-label variant)})))
                mixed-row {:value ""
                           :key   :multiple-variants
                           :label "--"}]
            (if mixed?
              (into [mixed-row] basic)
              basic)))

        custom-options
        (mf/with-memo [style-index mixed?]
          (let [basic     (font-style/custom-style-options style-index)
                mixed-row {:value ""
                           :key   :multiple-variants
                           :label "--"}]
            (if mixed?
              (into [mixed-row] basic)
              basic)))

        on-builtin-change
        (mf/use-fn
         (mf/deps variants on-apply-variant)
         (fn [new-variant-id]
           (on-apply-variant (d/seek #(= new-variant-id (:id %)) variants))))

        on-custom-change
        (mf/use-fn
         (mf/deps style-index on-apply-variant)
         (fn [style]
           (on-apply-variant (get style-index style))))

        on-bold-click
        (mf/use-fn
         (mf/deps style-index toggle-style can-toggle? on-apply-variant)
         (fn [event]
           (dom/prevent-default event)
           (when can-toggle?
             (on-apply-variant (get style-index toggle-style)))))]

    [:div {:class (stl/css :font-style-combo)}
     [:button {:type "button"
               :class (stl/css-case :font-bold-toggle true
                                    :is-selected bold-selected?)
               :aria-pressed (boolean bold-selected?)
               :aria-label bold-label
               :disabled (not can-toggle?)
               :on-click on-bold-click}
      "B"]
     [:span {:class (stl/css :font-style-divider)
             :aria-hidden true}]
     (if custom-font?
       [:& select
        {:class (stl/css :font-variant-select-combo)
         :default-value (if mixed? "" (or current-style ""))
         :options custom-options
         :on-change on-custom-change
         :on-blur on-blur}]
       [:& select
        {:class (stl/css :font-variant-select-combo)
         :default-value (let [value (attr->string font-variant-id)]
                          (if (= value "mixed") "" value))
         :options builtin-options
         :on-change on-builtin-change
         :on-blur on-blur}])]))

(mf/defc font-options*
  [{:keys [values on-change on-blur show-recent]}]
  (let [{:keys [font-id font-size font-variant-id]} values

        font-id         (or font-id (:font-id txt/default-typography))
        font-size       (or font-size (:font-size txt/default-typography))
        font-variant-id (or font-variant-id (:font-variant-id txt/default-typography))

        fonts           (mf/deref fonts/fontsdb)
        font-list       (mf/deref fonts/fonts)
        font            (get fonts font-id)
        ;; FORK: 匹配不到字体（如旧文件引用已停用的 google 字体）时默认显示
        ;; Noto Sans SC，不再显示「字体已删除」占位符。
        font            (or font (get fonts fonts/fallback-font-id))
        mixed-label     (tr "inspect.attributes.typography.mixed-font-family")
        recent-label    (tr "workspace.options.recent-fonts")
        recent-fonts    (mf/deref refs/recent-fonts)
        recent-fonts    (mf/with-memo [recent-fonts show-recent]
                          (when show-recent
                            (into [] (filter fonts/font-visible?) recent-fonts)))
        font-options    (mf/with-memo [font-list font-id mixed-label recent-fonts recent-label]
                          (font-select-options font-list font-id mixed-label recent-fonts recent-label))
        font-value      (font-select-value font-id font)

        change-font
        (mf/use-fn
         (mf/deps on-change fonts)
         (fn [new-font-id]
           (let [{:keys [family] :as font} (get fonts new-font-id)
                 {:keys [id name weight style]} (fonts/get-default-variant font)]
             (on-change {:font-id new-font-id
                         :font-family family
                         :font-variant-id (or id name)
                         :font-weight weight
                         :font-style style}))))

        on-font-family-change
        (mf/use-fn
         (mf/deps change-font fonts font-id on-blur)
         (fn [new-font-id]
           (when (and (not (str/empty? new-font-id))
                      (not= font-id new-font-id))
             (change-font new-font-id)
             (when-let [new-font (get fonts new-font-id)]
               (st/emit! (fts/add-recent-font new-font))))
           (when (some? on-blur)
             (on-blur))))

        on-font-size-change
        (mf/use-fn
         (mf/deps on-change)
         (fn [new-font-size]
           (when-not (str/empty? new-font-size)
             (on-change {:font-size (str new-font-size)}))))

        apply-variant
        (mf/use-fn
         (mf/deps font on-change on-blur)
         (fn [variant]
           (when (some? variant)
             (on-change {:font-id (:id font)
                         :font-family (:family font)
                         :font-variant-id (:id variant)
                         :font-weight (:weight variant)
                         :font-style (:style variant)}))
           ;; NOTE: the select component we are using does not fire on-blur event
           ;; so we need to call on-blur manually
           (when (some? on-blur)
             (on-blur))))]

    [:*
     [:div {:class (stl/css :font-option)
            :title (tr "inspect.attributes.typography.font-family")}
      [:& select
       {:class (stl/css :font-family-select)
        :default-value font-value
        :options font-options
        :on-change on-font-family-change}]]

     [:div {:class (stl/css :font-modifiers)}
      [:div {:class (stl/css :font-variant-options)
             :title (tr "inspect.attributes.typography.font-style")}
       [:> font-variant-control*
        {:font font
         :font-variant-id font-variant-id
         :on-apply-variant apply-variant
         :on-blur on-blur}]]

      [:div {:class (stl/css :font-size-options)
             :title (tr "inspect.attributes.typography.font-size")}
       (let [size-options [8 9 10 11 12 14 16 18 24 36 48 72]
             size-options (if (= font-size :multiple) (into [""] size-options) size-options)]
         [:& editable-select
          {:value (if (= font-size :multiple) :multiple (attr->string font-size))
           :class (stl/css :font-size-select)
           :aria-label (tr "inspect.attributes.typography.font-size")
           :input-class (stl/css :numeric-input)
           :options size-options
           :type "number"
           :placeholder (tr "settings.multiple")
           :min 3
           :max 1000
           :on-change on-font-size-change
           :on-blur on-blur}])]]]))

(mf/defc spacing-options*
  [{:keys [values on-change on-blur fill]}]
  (let [{:keys [line-height
                letter-spacing]} values
        line-height    (or line-height "1.2")
        letter-spacing (or letter-spacing "0")
        handle-change
        (fn [value attr]
          (on-change {attr (ust/format-precision value 2)}))]

    [:div {:class (stl/css-case :spacing-options true
                                :spacing-options-fill fill)}
     [:div {:class (stl/css-case :line-height true
                                 :line-height-in-grid fill)
            :title (tr "inspect.attributes.typography.line-height")}
      [:span {:class (stl/css :icon)
              :alt (tr "workspace.options.text-options.line-height")}
       deprecated-icon/text-lineheight]
      [:> numeric-input*
       {:min -200
        :max 200
        :step 0.1
        :default-value "1.2"
        :class (stl/css :line-height-input)
        :aria-label (tr "inspect.attributes.typography.line-height")
        :value (attr->string line-height)
        :placeholder (if (= :multiple line-height) (tr "settings.multiple") "--")
        :nillable (= :multiple line-height)
        :on-change #(handle-change % :line-height)
        :on-blur on-blur}]]

     [:div {:class (stl/css-case :letter-spacing true
                                 :letter-spacing-in-grid fill)
            :title (tr "inspect.attributes.typography.letter-spacing")}
      [:span
       {:class (stl/css :icon)
        :alt (tr "workspace.options.text-options.letter-spacing")}
       deprecated-icon/text-letterspacing]
      [:> numeric-input*
       {:min -200
        :max 200
        :step 0.1
        :default-value "0"
        :class (stl/css :letter-spacing-input)
        :aria-label (tr "inspect.attributes.typography.letter-spacing")
        :value (attr->string letter-spacing)
        :placeholder (if (= :multiple letter-spacing) (tr "settings.multiple") "--")
        :on-change #(handle-change % :letter-spacing)
        :nillable (= :multiple letter-spacing)
        :on-blur on-blur}]]]))

(mf/defc text-transform-options*
  [{:keys [values on-change on-blur]}]
  (let [text-transform (or (:text-transform values) "none")
        unset-value    (if (features/active-feature? @st/state "text-editor/v2") "none" "unset")
        handle-change
        (fn [type]
          (if (= text-transform type)
            (on-change {:text-transform unset-value})
            (on-change {:text-transform type}))
          (when (some? on-blur) (on-blur)))]

    [:div {:class (stl/css :text-transform)}
     [:& radio-buttons {:selected text-transform
                        :on-change handle-change
                        :name "text-transform"}
      [:& radio-button {:icon i/text-uppercase
                        :type "checkbox"
                        :title (tr "inspect.attributes.typography.text-transform.uppercase")
                        :value "uppercase"
                        :id "text-transform-uppercase"}]
      [:& radio-button {:icon i/text-mixed
                        :type "checkbox"
                        :value "capitalize"
                        :title (tr "inspect.attributes.typography.text-transform.capitalize")
                        :id "text-transform-capitalize"}]
      [:& radio-button {:icon i/text-lowercase
                        :type "checkbox"
                        :title (tr "inspect.attributes.typography.text-transform.lowercase")
                        :value "lowercase"
                        :id "text-transform-lowercase"}]]]))

(def text-transform-enabled?
  "When false, uppercase/capitalize/lowercase controls are omitted."
  false)

(mf/defc text-options*
  [{:keys [ids editor values on-change on-blur show-recent show-spacing]}]
  (let [show-spacing (if (nil? show-spacing) true show-spacing)
        opts         (mf/props
                      {:editor      editor
                       :ids         ids
                       :values      values
                       :on-change   on-change
                       :on-blur     on-blur
                       :show-recent show-recent})]
    [:div {:class (stl/css :text-options)}
     [:> font-options* opts]
     (when show-spacing
       [:div {:class (stl/css :typography-variations)}
        [:> spacing-options* opts]
        (when text-transform-enabled?
          [:> text-transform-options* opts])])]))

(mf/defc typography-advanced-options*
  {::mf/wrap [mf/memo]}
  [{:keys [is-visible typography is-editable name-input-ref on-close on-change on-name-blur
           is-local navigate-to-library on-key-down file-id is-asset?]}]
  (let [ref            (mf/use-ref nil)
        font-data      (fonts/get-font-data (:font-id typography))
        typography-id  (:id typography)
        show-actions?  (and is-asset? is-editable)
        display-name   (font-style/localized-typography-name (:name typography))

        on-delete
        (mf/use-fn
         (mf/deps typography-id file-id on-close)
         (fn []
           (on-close)
           (let [undo-id (js/Symbol)]
             (st/emit! (dwu/start-undo-transaction undo-id)
                       (dwl/delete-typography typography-id)
                       (dwl/sync-file file-id file-id :typographies typography-id)
                       (dwu/commit-undo-transaction undo-id)))))

        on-duplicate
        (mf/use-fn
         (mf/deps file-id typography-id)
         (fn []
           (st/emit! (dwl/duplicate-typography file-id typography-id))))]
    (fonts/ensure-loaded! (:font-id typography))

    (mf/use-effect
     (mf/deps is-visible)
     (fn []
       (when-let [node (mf/ref-val ref)]
         (when is-visible
           (dom/scroll-into-view-if-needed! node)))))

    (when is-visible
      [:div {:ref ref
             :class (stl/css :advanced-options-wrapper)}

       (if ^boolean is-editable
         [:*
          [:div {:class (stl/css :font-name-wrapper)}
           [:div {:class (stl/css :typography-sample-input)
                  :style {:font-family (:font-family typography)
                          :font-weight (:font-weight typography)
                          :font-style (:font-style typography)}}
            (tr "workspace.assets.typography.sample")]

           [:input
            {:class (stl/css :adv-typography-name)
             :type "text"
             :ref name-input-ref
             :default-value display-name
             :max-length max-input-length
             :on-key-down on-key-down
             :on-blur on-name-blur}]

           [:div {:class (stl/css :action-btns)}
            (when show-actions?
              [:*
               [:> icon-button* {:variant "action"
                                 :aria-label (tr "workspace.assets.duplicate")
                                 :on-click on-duplicate
                                 :icon i/clipboard}]
               [:> icon-button* {:variant "action"
                                 :aria-label (tr "workspace.assets.delete")
                                 :on-click on-delete
                                 :icon i/delete}]])
            [:> icon-button* {:variant "action"
                              :aria-label (tr "labels.close")
                              :on-click on-close
                              :icon i/tick}]]]

          [:> text-options* {:values typography
                             :on-change on-change
                             :show-recent false}]]

         [:div {:class (stl/css :typography-info-wrapper)}
          [:div {:class (stl/css :typography-name-wrapper)}
           [:div {:class (stl/css :typography-sample)

                  :style {:font-family (:font-family typography)
                          :font-weight (:font-weight typography)
                          :font-style (:font-style typography)}}
            (tr "workspace.assets.typography.sample")]

           [:div {:class (stl/css :typography-name)
                  :title (font-style/localized-typography-name (:name typography))}
            (font-style/localized-typography-name (:name typography))]
           [:span {:class (stl/css :typography-font)}
            (:name font-data)]
           [:> icon-button* {:variant "ghost"
                             :aria-label (tr "labels.close")
                             :on-click on-close
                             :icon i/menu}]]

          [:div {:class (stl/css :info-row)}
           [:span {:class (stl/css :info-label)}  (tr "workspace.assets.typography.font-style")]
           [:span {:class (stl/css :info-content)} (font-style/localized-font-style (:font-variant-id typography))]]

          [:div {:class (stl/css :info-row)}
           [:span {:class (stl/css :info-label)}  (tr "workspace.assets.typography.font-size")]
           [:span {:class (stl/css :info-content)} (:font-size typography)]]

          [:div {:class (stl/css :info-row)}
           [:span {:class (stl/css :info-label)}  (tr "workspace.assets.typography.line-height")]
           [:span {:class (stl/css :info-content)} (:line-height typography)]]

          [:div {:class (stl/css :info-row)}
           [:span {:class (stl/css :info-label)}  (tr "workspace.assets.typography.letter-spacing")]
           [:span {:class (stl/css :info-content)} (:letter-spacing typography)]]

          [:div {:class (stl/css :info-row)}
           [:span {:class (stl/css :info-label)}  (tr "workspace.assets.typography.text-transform")]
           [:span {:class (stl/css :info-content)} (:text-transform typography)]]

          (when-not is-local
            [:> button* {:variant "secondary"
                         :style {:display "none"}
                         :on-click navigate-to-library}
             (tr "workspace.assets.typography.go-to-edit")])])])))

(mf/defc typography-entry*
  [{:keys [file-id typography is-local is-selected on-click on-change on-detach on-context-menu is-editing is-renaming is-focus-name external-open* is-asset?]}]
  (let [name-input-ref       (mf/use-ref)
        read-only?           (mf/use-ctx ctx/workspace-read-only?)
        editable?            (and is-local (not read-only?))

        open*                (mf/use-state is-editing)
        open?                (deref open*)
        font-data            (fonts/get-font-data (:font-id typography))
        name-only?           (= (:name typography) (:name font-data))
        display-name          (font-style/localized-typography-name (:name typography))

        on-name-blur
        (mf/use-fn
         (mf/deps on-change typography)
         (fn [event]
           (let [name      (dom/get-target-val event)
                 stored    (:name typography)
                 localized (font-style/localized-typography-name stored)]
             (when-not (str/blank? name)
               (on-change {:name (if (or (= name stored) (= name localized))
                                   stored
                                   name)})
               (st/emit! #(update % :workspace-global dissoc :rename-typography))))))

        on-open
        (mf/use-fn #(reset! open* true))

        on-close
        (mf/use-fn #(reset! open* false))

        navigate-to-library
        (mf/use-fn
         (mf/deps file-id)
         (fn []
           (when file-id
             (st/emit! (dcm/go-to-workspace :file-id file-id)))))

        on-key-down
        (mf/use-fn
         (fn [event]
           (let [enter?     (kbd/enter? event)
                 esc?       (kbd/esc? event)
                 input-node (dom/get-target event)]
             (when ^boolean enter?
               (dom/blur! input-node))
             (when ^boolean esc?
               (dom/blur! input-node)))))]

    (mf/with-effect [is-editing]
      (when is-editing
        (reset! open* is-editing)))

    (mf/with-effect [open?]
      (when (some? external-open*)
        (reset! external-open* open?)))

    (mf/with-effect [is-focus-name]
      (when is-focus-name
        (tm/schedule
         #(when-let [node (mf/ref-val name-input-ref)]
            (dom/focus! node)
            (dom/select-text! node)))))

    [:*
     [:div {:class (stl/css-case :typography-entry true
                                 :selected ^boolean is-selected)
            :style {:display (when ^boolean open? "none")}}
      (if is-renaming
        [:div {:class (stl/css :font-name-wrapper)}
         [:div
          {:class (stl/css :typography-sample-input)
           :style {:font-family (:font-family typography)
                   :font-weight (:font-weight typography)
                   :font-style (:font-style typography)}}
          (tr "workspace.assets.typography.sample")]

         [:input
          {:class (stl/css :adv-typography-name)
           :type "text"
           :ref name-input-ref
           :default-value display-name
           :max-length max-input-length
           :on-key-down on-key-down
           :on-blur on-name-blur}]]
        [:div
         {:class (stl/css-case :typography-selection-wrapper true
                               :is-selectable ^boolean on-click)
          :on-click on-click
          :on-context-menu on-context-menu}
         [:div
          {:class (stl/css :typography-sample)
           :style {:font-family (:font-family typography)
                   :font-weight (:font-weight typography)
                   :font-style (:font-style typography)}}
          (tr "workspace.assets.typography.sample")]

         [:div {:class (stl/css :name-block)
                :title (if name-only?
                         display-name
                         (dm/str display-name " (" (:name font-data) ")"))}
          (if name-only?
            [:span  {:class (stl/css :typography-name)} display-name]
            [:*
             display-name
             [:span  {:class (stl/css :typography-name :typography-font)} (:name font-data)]])]])
      [:div {:class (stl/css :element-set-actions)}
       (when ^boolean on-detach
         [:> icon-button* {:variant "action"
                           :aria-label (tr "settings.detach")
                           :on-click on-detach
                           :icon i/detach}])
       [:> icon-button* {:variant "action"
                         :aria-label (tr "labels.open")
                         :on-click on-open
                         :icon i/menu}]]]

     [:> typography-advanced-options*
      {:is-visible open?
       :on-close on-close
       :typography  typography
       :is-editable editable?
       :name-input-ref  name-input-ref
       :on-change  on-change
       :on-name-blur on-name-blur
       :on-key-down on-key-down
       :file-id file-id
       :is-asset? is-asset?
       :is-local  is-local
       :navigate-to-library navigate-to-library}]]))
