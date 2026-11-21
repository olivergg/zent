(ns zent.naming
  "A preset-local one-shot's name (presets/<name>.edn :one-shots): <preset>.<short> inside zent - one flat keyword,
  whole in JSON, log file names and URLs - shown <preset>/<short>. A catalog component's name has no dot."
  (:require [clojure.string :as str]))

(defn local-key [preset short] (keyword (str (name preset) "." (name short))))

(defn local? [k] (str/includes? (name k) "."))

(defn display-name
  "`k` as a person reads it: <preset>/<short> for a preset-local one, else its name."
  [k]
  (str/replace-first (name k) "." "/"))

(defn label
  "`k` on the dashboard, which shows the running preset only: a preset-local one without its preset."
  [k]
  (let [s (name k) i (str/index-of s ".")] (if i (subs s (inc i)) s)))

(defn parse-name
  "The component a person typed: <preset>/<short> or <preset>.<short> for a preset-local one."
  [s]
  (keyword (str/replace-first (str/replace-first (str s) #"^:" "") "/" ".")))
