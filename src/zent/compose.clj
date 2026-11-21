(ns zent.compose
  "Means of combination: merging
  component overlays into a resolved, validated component set.

  An overlay is {component-name {cfg-key value}} - the same shape whether
  it's a mode assignment, a reusable group, or a whole preset. There is no
  preset type: a preset *is* an overlay, so presets can be diffed, merged
  and select-keys'd as plain data without re-running any logic.

  This namespace knows nothing about any particular component - it works
  over whatever catalog it's handed (see zent.engine's docstring for the
  catalog shape)."
  (:require [clojure.string :as str]
            [zent.schema :as schema]
            [zent.source :as source]))

(defn run
  "A preset as it reads: the components to run, some with overrides.

  Takes any mix of component names, override maps and groups of either -
  nested vectors are spliced, so a group is a plain vector of names that
  composes by being mentioned. A name turns its component on; a map applies
  to the name just before it:

    (run [:broker :broker-seed]         ; a group, on
         :api {:kind :external})        ; on, with overrides

  Returns the same overlay shape resolve-preset already takes - naming a
  component IS turning it on, so :mode never appears in a catalog, but it's
  still what comes out, and the engine is none the wiser."
  [& specs]
  (:overlay
   (reduce (fn [{:keys [overlay current] :as state} x]
             (cond
               (keyword? x)
               {:overlay (update overlay x merge {:mode :on}) :current x}

               ;; after the name it qualifies, so overrides win over the
               ;; :mode this just put there - `:a {:mode :off}` still works
               (map? x)
               (if current
                 (assoc state :overlay (update overlay current merge x))
                 (throw (ex-info "overrides with no component before them"
                                 {:overrides x})))

               :else
               (throw (ex-info "a preset takes component names, override maps, and groups of those"
                               {:got x :type (type x)}))))
           {:overlay {} :current nil}
           (flatten specs))))

(defn refuse-overrides!
  "Throws if `over` (a preset's overrides for component `k`) sets a key
  `allowed?` rejects - the shape of every preset restriction."
  [preset-name k over allowed? why]
  (when-let [ks (seq (remove allowed? (keys over)))]
    (throw (ex-info (format "preset %s sets %s on %s - %s" (name preset-name) (vec ks) k why)
                    {:preset preset-name :component k :keys (vec ks)}))))

(defn- refuse-unknown-refs!
  "Refuses a :deps/:related/:attached-to/:source-env naming no catalog
  component: a dep outside the preset is skipped (zent.topo), so a typo'd one
  would let its dependent start without waiting."
  [k cfg known]
  (doseq [[ref-key refs] {:deps (:deps cfg)
                          :related (:related cfg)
                          :attached-to (some-> (:attached-to cfg) vector)
                          :source-env (keep :component (vals (:source-env cfg)))}
          :let [unknown (remove known refs)]
          :when (seq unknown)]
    (throw (ex-info (format "%s: %s names unknown component(s) %s" k ref-key (vec unknown))
                    {:component k :key ref-key :unknown (vec unknown)}))))

(defn- pin-sources
  "Pins each :source-env entry of `cfg` to where its source is - :repo
  :branch :from :workspace-dir :org, all zent.kinds needs to find the dir: a
  :component's cfg in this preset (`resolved`), else its catalog entry; a
  :repo's main clone. So a :branch set on a source component in the preset
  changes `cfg` too: its dependent redeploys."
  [k cfg resolved components defaults]
  (cond-> cfg
    (:source-env cfg)
    (update :source-env update-vals
            (fn [{:keys [component repo] :as ref}]
              (let [source (cond component (or (get resolved component) (merge defaults (get components component)))
                                 repo (assoc defaults :repo repo))
                    coords (select-keys source [:repo :branch :from :workspace-dir :org])]
                (when-not (:repo coords)
                  (throw (ex-info (format "%s: :source-env %s has no :repo" k (or component "entry"))
                                  {:component k :source component})))
                (merge ref coords))))))

(defn- refuse-split-worktrees!
  "Refuses `resolved` running one [repo branch] worktree from two refs - :from :origin-worktree and :local-worktree
  (zent.source/from) - its components' or their :source-env's: one dir can't be at both."
  [resolved]
  (let [uses (for [[k cfg] resolved
                   [who coords] (cons [k cfg] (for [[var ref] (:source-env cfg)] [(str k " :source-env " var) ref]))
                   :let [mode (source/from coords)]
                   :when (source/worktree-from mode)]
               {:at [(:repo coords) (:branch coords)] :who who :from mode})]
    (doseq [[[repo branch] us] (group-by :at uses)
            :let [by-from (group-by :from us)]
            :when (< 1 (count by-from))]
      (let [who #(str/join ", " (sort (map (comp str :who) (by-from %))))]
        (throw (ex-info (format "%s@%s has one worktree, run :from :origin-worktree by %s and :from :local-worktree by %s - it can't be at both"
                                repo branch (who :origin-worktree) (who :local-worktree))
                        {:repo repo :branch branch}))))))

(defn resolve-preset
  "Resolves `preset-name` in `catalog` to {component-name validated-cfg}.

  Each component's cfg is its catalog :defaults, then its registry entry,
  then the preset's overlay - later winning; its :source-env is then pinned
  to its sources (pin-sources). Pure: no source resolution, no secrets read,
  no processes started, so this is what tests and a UI can call freely."
  [catalog preset-name]
  (let [{:keys [components presets defaults owners]} (schema/validate-catalog! catalog)
        ;; a preset's own one-shots (zent.catalog :owners) are its alone: named or referred to by it only
        visible? #(contains? #{nil preset-name} (get owners %))
        known (set (filter visible? (keys components)))
        ;; the registry is checked closed, before any merging: a typo'd key
        ;; in a hand-written entry should be named, not silently ignored
        _ (schema/validate-registry! components)
        overlay (or (get presets preset-name)
                    (throw (ex-info (str "unknown preset: " preset-name)
                                    {:preset preset-name :known (vec (keys presets))})))
        resolved (into {}
                       (map (fn [[k over]]
                              (when-not (visible? k)
                                (throw (ex-info (format "preset %s names %s, private to preset %s"
                                                        (name preset-name) k (name (get owners k)))
                                                {:preset preset-name :component k :owner (get owners k)})))
                              (let [base (or (get components k)
                                             (throw (ex-info (str "preset " preset-name
                                                                  " references unknown component " k)
                                                             {:preset preset-name :component k})))]
                                (refuse-overrides! preset-name k over (complement schema/catalog-only-keys)
                                                   "only the catalog may")
                                (when (:secret-env base)
                                  (refuse-overrides! preset-name k over schema/secret-safe-overrides
                                                     (str "it reads secrets, only " (vec (sort schema/secret-safe-overrides))
                                                          " may be set there")))
                                (let [cfg (schema/validate-component! k (update (merge defaults base over) :deps vec))]
                                  (refuse-unknown-refs! k cfg known)
                                  [k cfg]))))
                       overlay)]
    ;; a second pass: pinning a :source-env needs its sources' resolved cfgs
    (doto (into {} (map (fn [[k cfg]] [k (pin-sources k cfg resolved components defaults)])) resolved)
      refuse-split-worktrees!)))

(defn catalog-repos
  "The repos `catalog`'s components run or read, a :source-env's included."
  [catalog]
  (set (keep :repo (mapcat #(cons % (vals (:source-env %))) (vals (:components catalog))))))

(defn worktree-users
  "{:users {worktree-path #{preset}} :unresolved #{preset}}: the worktrees each of `catalog`'s presets
  runs from, a :source-env's included, and the presets that don't resolve - which may use any."
  [catalog]
  (let [by-preset (for [p (keys (:presets catalog))]
                    [p (try (resolve-preset catalog p) (catch clojure.lang.ExceptionInfo _ nil))])]
    {:users (apply merge-with into {}
                   (for [[p resolved] by-preset
                         [_ cfg] resolved
                         coords (cons cfg (vals (:source-env cfg)))
                         :when (and (:repo coords) (source/worktree? coords))]
                     {(source/checkout-dir coords) #{p}}))
     :unresolved (set (keep (fn [[p resolved]] (when-not resolved p)) by-preset))}))

(defn running-worktrees
  "{worktree-path #{:<component> (running)}}: the worktrees a daemon's view `components` run or read
  from - all but what's stopped, in the shape of worktree-users' :users."
  [components]
  (apply merge-with into {}
         (for [[n {:keys [status source source-env]}] components
               :when (not (#{:off :stopped} (keyword status)))
               path (keep :worktree (cons source (vals source-env)))]
           {path #{(keyword (str (name n) " (running)"))}})))
