(ns zent.catalog
  "A catalog as plain files: <dir>/catalog.edn ({:name :defaults :components
  ...}, `~/` strings expanded), one preset per <dir>/presets/<name>.edn
  (zent.presets) - and, the only code a catalog may hold, its presets' checks
  under <dir>/checks/ (zent.checks)."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [zent.checks :as checks]
            [zent.naming :as naming]
            [zent.presets :as presets]))

(defn- without-clashes
  "`repo` (presets/load-repo-files) without a preset whose own one-shot is named like a catalog component, warned."
  [repo components]
  (into {} (remove (fn [[p {:keys [owners]}]]
                     (when-let [clash (seq (filter components (map (comp keyword naming/label) (keys owners))))]
                       (binding [*out* *err*]
                         (println "ignoring preset" (name p) "- its one-shot(s)" (mapv name clash)
                                  "are named like catalog components"))
                       true)))
        repo))

(defn- observing-locals
  "`found` (checks/discover) with a check's :observes short name of its preset's own one-shot made <preset>.<short>."
  [found owners]
  (into {} (map (fn [[p cs]]
                  [p (mapv (fn [c] (update c :observes (partial mapv #(let [k (naming/local-key p %)]
                                                                         (if (= p (owners k)) k %)))))
                           cs)]))
        found))

(defn load-dir [dir]
  (let [f (io/file dir "catalog.edn")
        catalog (when (.exists f) (presets/expand-home (edn/read-string (slurp f))))]
    (when-not (keyword? (:name catalog))
      (throw (ex-info (format "%s: a map with a keyword :name (it keys the user's presets) expected"
                              (.getPath f))
                      {:file (.getPath f)})))
    (when-let [dotted (seq (filter naming/local? (keys (:components catalog))))]
      (throw (ex-info (format "%s: component name(s) %s have a dot - kept for a preset's own one-shots (<preset>.<name>)"
                              (.getPath f) (vec dotted))
                      {:file (.getPath f) :components (vec dotted)})))
    (let [repo (without-clashes (presets/load-repo-files (io/file dir "presets")) (:components catalog))
          owners (apply merge {} (map :owners (vals repo)))
          found (observing-locals (checks/discover dir) owners)]
      (cond-> (-> (dissoc catalog :owners)
                  (update :components merge (apply merge {} (map :components (vals repo))))
                  (assoc :presets (update-vals repo :overlay) :dir (.getCanonicalPath (io/file dir))))
        (seq owners) (assoc :owners owners)
        (seq found) (assoc :checks found)))))
