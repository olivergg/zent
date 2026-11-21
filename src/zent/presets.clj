(ns zent.presets
  "Presets as EDN files - a preset is a `zent.compose/run` spec, which is
  already EDN, so one can be written without touching Clojure. One file per
  preset, named after it; `~/` strings expand against $HOME.

  Two sources: a catalog's own (reviewed with it - zent.catalog) and
  a user's, built at runtime from the CLI or MCP (load-files/save!/delete!),
  which may do less (check-runtime-overlay!)."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [zent.compose :as compose]
            [zent.naming :as naming]
            [zent.schema :as schema]))

(defn expand-home
  "`x` with every `~/`-prefixed string expanded against $HOME (EDN has no getenv)."
  [x]
  (walk/postwalk #(if (and (string? %) (str/starts-with? % "~/"))
                    (str (System/getenv "HOME") (subs % 1))
                    %)
                 x))

(defn read-spec
  "The overlay a user preset's EDN text (a `compose/run` spec) describes."
  [text]
  (let [spec (edn/read-string text)]
    (when-not (vector? spec)
      (throw (ex-info (if (and (map? spec) (some #{:one-shots :run} (keys spec)))
                        "a user preset can't declare :one-shots: only a catalog's own preset may"
                        "a preset is a vector of component names and override maps")
                      {:got spec})))
    (compose/run (expand-home spec))))

(defn- check-locals!
  "Refuses a {:one-shots :run} preset that isn't one, or a local one-shot that could outlive its preset or read
  secrets."
  [preset-name {:keys [one-shots run] :as spec}]
  (let [fail #(throw (ex-info (str "preset " (name preset-name) ": " %) {:preset preset-name}))]
    (when-not (map? spec) (fail "a vector of component names and override maps, or {:one-shots :run}"))
    (when-let [ks (seq (remove #{:one-shots :run} (keys spec)))] (fail (str "unknown key(s) " (vec ks))))
    (when-not (vector? run) (fail ":run is a vector of component names and override maps"))
    (when (naming/local? preset-name) (fail "a preset declaring :one-shots can't have a dot in its name"))
    (doseq [[short cfg] one-shots]
      (when-not (and (keyword? short) (not (naming/local? short)) (map? cfg))
        (fail (str ":one-shots maps names without a dot to one-shot configs, got " (pr-str short))))
      (when-not (contains? #{nil :one-shot} (:kind cfg))
        (fail (str short " is " (:kind cfg) ": only one-shots are local")))
      (when-let [ks (seq (filter (some-fn schema/catalog-only-keys schema/local-one-shot-refused) (keys cfg)))]
        (fail (str short " sets " (vec ks) " - not on a preset-local one-shot"))))))

(defn read-repo-spec
  "{:overlay} of a catalog's own preset: read-spec's vector, or {:one-shots {short cfg} :run vector} - one-shots only
  it runs, renamed <preset>.<short> (zent.naming) in its overlay, refs included; then also :components, :owners."
  [preset-name text]
  (let [spec (expand-home (edn/read-string text))]
    (if (vector? spec)
      {:overlay (compose/run spec)}
      (do (check-locals! preset-name spec)
          (let [locals (set (keys (:one-shots spec)))
                rename #(if (locals %) (naming/local-key preset-name %) %)
                refs #(cond-> %
                        (:deps %) (update :deps (partial mapv rename))
                        (:related %) (update :related (partial mapv rename))
                        (:attached-to %) (update :attached-to rename)
                        (:source-env %) (update :source-env update-vals
                                                (fn [ref] (cond-> ref (:component ref) (update :component rename)))))
                overlay (compose/run (:run spec))]
            (doseq [[k over] overlay :when (and (locals k) (contains? over :kind))]
              (throw (ex-info (format "preset %s sets :kind on its own one-shot %s" (name preset-name) k)
                              {:preset preset-name :component k})))
            {:overlay (into {} (map (fn [[k over]] [(rename k) (refs over)])) overlay)
             :components (into {} (map (fn [[k cfg]] [(rename k) (refs (assoc cfg :kind :one-shot))])) (:one-shots spec))
             :owners (zipmap (map rename locals) (repeat preset-name))})))))

(defn check-name!
  "Refuses a preset name that isn't a plain file name: one becomes
  <dir>/<name>.edn, so `x/../../f` would write or delete outside `dir`."
  [preset-name]
  ;; the whole keyword, not (name k): (keyword "../x") has name "x"
  (let [text (if (keyword? preset-name) (subs (str preset-name) 1) (str preset-name))]
    (when-not (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]*" text)
      (throw (ex-info (format "invalid preset name %s - letters, digits, . _ - only" (pr-str text))
                      {:preset preset-name})))))

(defn- read-files
  "{preset-name (read preset-name text)} for every *.edn file directly under directory `dir` (a missing dir is just
  no presets). A file that doesn't read is skipped with a warning - one bad file mustn't take every other preset
  down."
  [dir read]
  (into {}
        (keep (fn [^java.io.File f]
                (when (str/ends-with? (.getName f) ".edn")
                  (let [preset-name (keyword (str/replace (.getName f) #"\.edn$" ""))]
                    (try
                      (check-name! preset-name)
                      [preset-name (read preset-name (slurp f))]
                      (catch Exception e
                        (binding [*out* *err*]
                          (println "ignoring preset" (.getPath f) "-" (or (ex-message e) (str e))))
                        nil))))))
        (some-> dir io/file .listFiles)))

(defn load-files
  "{preset-name overlay} for every user preset under `dir` (read-spec)."
  [dir]
  (read-files dir (fn [_ text] (read-spec text))))

(defn load-repo-files
  "{preset-name {:overlay & :components :owners}} for every catalog preset under `dir` (read-repo-spec)."
  [dir]
  (read-files dir read-repo-spec))

(defn user-dir
  "Where `catalog-name`'s runtime-built presets live - per catalog, since a
  preset only resolves against the components it was written for."
  [catalog-name]
  (str (System/getenv "HOME") "/.config/zent/presets/" (name catalog-name)))

(defn- file [dir preset-name] (io/file dir (str (name preset-name) ".edn")))

(defn user-preset? [dir preset-name] (.exists (file dir preset-name)))

(defn validate!
  "Resolves `overlay` as `preset-name` against `catalog` (same checks as any
  apply: registry, kind schemas), plus the context allowlists a deploy
  would enforce - so a preset built by prompt is refused when saved, not
  halfway through starting. Returns the resolved components."
  [catalog preset-name overlay]
  (let [resolved (compose/resolve-preset (assoc-in catalog [:presets preset-name] overlay) preset-name)]
    (doseq [[k cfg] resolved]
      (schema/check-k8s-context! k cfg)
      (schema/check-secret-contexts! k cfg))
    resolved))

(defn check-runtime-overlay!
  "Refuses an overlay setting anything beyond schema/runtime-preset-keys -
  the rule for every preset not shipped with the catalog."
  [preset-name overlay]
  (doseq [[k over] overlay]
    (compose/refuse-overrides! preset-name k over schema/runtime-preset-keys
                               (str "a user preset may only set " (vec (sort schema/runtime-preset-keys))))))

(defn save!
  "Validates `text` against `catalog`, then writes it as a user preset.
  Refuses a name the catalog itself ships - a user preset never shadows it."
  [catalog dir preset-name text]
  (check-name! preset-name)
  (when (and (contains? (:presets catalog) preset-name) (not (user-preset? dir preset-name)))
    (throw (ex-info (format "%s is one of the catalog's own presets - pick another name" (name preset-name))
                    {:preset preset-name})))
  (let [overlay (read-spec text)]
    (check-runtime-overlay! preset-name overlay)
    (validate! catalog preset-name overlay))
  (let [f (file dir preset-name)]
    (io/make-parents f)
    (spit f text)))

(defn delete!
  "Removes a user preset; a catalog preset isn't this fn's to delete."
  [dir preset-name]
  (check-name! preset-name)
  (when-not (user-preset? dir preset-name)
    (throw (ex-info (format "%s isn't a user preset" (name preset-name)) {:preset preset-name})))
  (io/delete-file (file dir preset-name)))
