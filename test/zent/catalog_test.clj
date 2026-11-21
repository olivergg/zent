(ns zent.catalog-test
  "load-dir against test/fixtures/catalog - catalog.edn plus presets/*.edn,
  which double as a demonstration of the format a catalog repo holds."
  (:require [clojure.test :refer [deftest is testing]]
            [zent.catalog :as catalog]
            [zent.cli :as cli]))

(def ^:private home (System/getenv "HOME"))
(def ^:private no-user-presets (str (System/getProperty "java.io.tmpdir") "/zent-no-presets"))

(deftest load-dir-test
  (let [c (catalog/load-dir "test/fixtures/catalog")]
    (testing "catalog.edn is read as is, ~/ strings expanded"
      (is (= :fixture (:name c)))
      (is (= (str home "/jdk") (get-in c [:defaults :jdk-home]))))
    (testing "presets/: one per file, keyed by file name, run through zent.compose/run"
      (is (= {:full {:db {:mode :on} :api {:mode :on :workspace-dir (str home "/work")}}
              :standalone-ui {:ui {:mode :on}}
              :seeded {:db {:mode :on} :seeded.seed {:mode :on}}}
             (:presets c))))
    (testing "a preset's own one-shots: components named <preset>.<short>, owned by it"
      (is (= {:kind :one-shot :repo "db" :scripts ["./seed.sh"] :deps [:db] :attached-to :db}
             (get-in c [:components :seeded.seed])))
      (is (= {:seeded.seed :seeded} (:owners c))))
    (testing "where it was loaded from, canonical"
      (is (= (.getCanonicalPath (java.io.File. "test/fixtures/catalog")) (:dir c)))))
  (testing "a dir without a catalog.edn carrying a :name is refused"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"keyword :name"
                          (catalog/load-dir "test/fixtures")))))

(defn- catalog-dir
  "A temp catalog dir: catalog.edn `components`, presets/<name>.edn and checks/<preset>/<check>.clj from `files`."
  [components files]
  (let [dir (str (System/getProperty "java.io.tmpdir") "/zent-catalog-test-" (System/nanoTime))]
    (doseq [[path text] (assoc files "catalog.edn" (pr-str {:name :t :components components}))]
      (clojure.java.io/make-parents (str dir "/" path))
      (spit (str dir "/" path) text))
    dir))

(deftest local-one-shots-test
  (let [db {:db {:kind :docker-compose :repo "db"}}
        local "{:one-shots {:seed {:repo \"db\" :scripts [\"./s\"]}} :run [:db :seed]}"]
    (testing "given a check of the preset observing its one-shot by short name, then it observes <preset>.<short>"
      (let [c (catalog/load-dir (catalog-dir db {"presets/p.edn" local
                                                 "checks/p/c.clj" "(ns p.c {:zent/observes [:db :seed]})"}))]
        (is (= [:db :p.seed] (:observes (first (get-in c [:checks :p])))))))
    (testing "given a one-shot named like a catalog component, then its preset is ignored, others kept"
      (let [c (catalog/load-dir (catalog-dir (assoc db :seed {:kind :one-shot :repo "db" :scripts ["./s"]})
                                             {"presets/p.edn" local "presets/q.edn" "[:db]"}))]
        (is (= #{:q} (set (keys (:presets c)))))
        (is (nil? (:owners c)))))
    (testing "given a catalog component with a dot, then the catalog is refused"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"have a dot"
                            (catalog/load-dir (catalog-dir {:a.b {:kind :docker-compose :repo "db"}} {})))))
    (testing "given :owners written in catalog.edn, then it's dropped: only presets/ own"
      (let [dir (catalog-dir db {})]
        (spit (str dir "/catalog.edn") (pr-str {:name :t :components db :owners {:db :x}}))
        (is (nil? (:owners (catalog/load-dir dir))))))))

(deftest entry-point-registers-kinds-test
  (testing "zent.cli loads the built-in kinds itself - a catalog.edn can't require them"
    (is (re-find #"\[zent\.kinds\]" (slurp "src/zent/cli.clj")))))

(deftest check-test
  (let [ctx {:catalog #(catalog/load-dir "test/fixtures/catalog") :preset-dir no-user-presets}]
    (testing "given valid presets, check passes"
      (is (re-find #"3 preset\(s\) ok" (with-out-str (cli/validate! ctx)))))
    (testing "given a preset naming an unknown component, check fails and names it"
      (let [ctx (update ctx :catalog (fn [f] #(assoc-in (f) [:presets :broken] {:nope {:mode :on}})))
            out (java.io.StringWriter.)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"1 of 4 preset\(s\) refused"
                              (binding [*out* out] (cli/validate! ctx))))
        (is (re-find #"broken: .*unknown component" (str out)))))))
