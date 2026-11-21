(ns zent.cli-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [zent.cli :as cli]))

(def ^:private ctx
  {:catalog {:components {:api {:kind :process :cmd "run"}}
             :presets {:full {:api {:mode :on}}}}
   :name :cli-test
   :preset-dir (str (System/getProperty "java.io.tmpdir") "/zent-cli-test-" (System/currentTimeMillis))})

(defn- run [& args] (with-out-str (cli/main ctx args)))

(deftest rebase-message-test
  (testing "given a message, then it; given an error, then it's thrown"
    (is (= "rebased, undo: x" (cli/rebase-message {:command-messages {:7 "rebased, undo: x"}} :7)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"2 uncommitted"
                          (cli/rebase-message {:command-errors {:7 "2 uncommitted"}} :7))))
  (testing "given neither - handled, but no job ran it - then a failure saying so, not a blank success"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"the daemon didn't run it"
                          (cli/rebase-message {:done [7]} :7)))))

(deftest prune-refusal-test
  (let [handles [{:kind :pid :component :api}]]
    (testing "given a preset that doesn't resolve, then refused, naming it, daemon or not"
      (is (re-find #"broken doesn't resolve" (cli/prune-refusal #{:broken} [] {:port 1}))))
    (testing "given session entries and no daemon, then refused, naming them"
      (is (re-find #"lists api" (cli/prune-refusal #{} handles nil))))
    (testing "given a daemon to ask, or nothing in the session, then no refusal"
      (is (nil? (cli/prune-refusal #{} handles {:port 1})))
      (is (nil? (cli/prune-refusal #{} [] nil))))))

(deftest help-test
  (testing "given no verb, `help`, `-h` or `--help`, then every verb is listed with the catalog's presets"
    (doseq [args [[] ["help"] ["-h"] ["--help"]]]
      (let [out (apply run args)]
        (is (every? #(str/includes? out (str "  " (:verb %))) cli/verbs) (pr-str args))
        (is (str/includes? out "Presets: full")))))

  (testing "given a verb, then `help <verb>` and `<verb> --help` both show its usage and details"
    (is (= (run "help" "reload") (run "reload" "--help")))
    (is (str/starts-with? (run "help" "reload") "usage: zent reload <component>\n"))
    (is (str/includes? (run "help" "reload") "see also: logs, sync, reload-catalog-and-code")))

  (testing "given color, then styles are added and the columns stay aligned on the plain text"
    (let [colored (cli/help-text nil ["full"] :color? true)]
      (is (str/includes? colored "\u001b[36mreload\u001b[0m \u001b[2m<component>\u001b[0m"))
      (is (= (cli/help-text nil ["full"]) (str/replace colored #"\u001b\[[0-9;]*m" "")))))

  (testing "given a preset or an unknown name, then help says what it is"
    (is (= "zent full is `zent apply full`"
           (try (cli/help-text "full" ["full"]) (catch Exception e (ex-message e)))))
    (is (str/includes? (try (cli/help-text "nope" ["full"]) (catch Exception e (ex-message e)))
                       "`zent help` lists them"))))

(deftest usage-errors-test
  (testing "given a verb missing its operand, then the error is its usage from `verbs`"
    (is (= "usage: zent reload <component> - zent help reload"
           (try (#'cli/dispatch ctx "reload" [] #{}) (catch Exception e (ex-message e)))))
    (is (= "usage: zent preset save <name> <edn> | delete <name> - zent help preset"
           (try (#'cli/dispatch ctx "preset" ["save"] #{}) (catch Exception e (ex-message e)))))))

(deftest preset-local-names-test
  (let [view {:preset "p" :components {:db {} :p.seed {}}}]
    (testing "given a running preset's own one-shot, then it's named in full, either form, or by its short name"
      (is (= :p.seed (#'cli/component-of view "p/seed") (#'cli/component-of view "p.seed")
             (#'cli/component-of view "seed")))
      (is (= :db (#'cli/component-of view "db")))))
  (testing "given a user preset named like a catalog preset that owns one-shots, then it's ignored"
    (let [dir (str (System/getProperty "java.io.tmpdir") "/zent-cli-local-" (System/nanoTime))
          c {:components {:db {:kind :external} :p.seed {:kind :external}} :owners {:p.seed :p}
             :presets {:p {:db {:mode :on} :p.seed {:mode :on}}}}]
      (clojure.java.io/make-parents (str dir "/p.edn"))
      (spit (str dir "/p.edn") "[:db]")
      (spit (str dir "/q.edn") "[:db]")
      (let [presets (:presets (binding [*err* (java.io.StringWriter.)]
                                (cli/catalog {:catalog c :name :t :preset-dir dir})))]
        (is (= {:db {:mode :on} :p.seed {:mode :on}} (:p presets)) "the catalog's own stays")
        (is (= {:db {:mode :on}} (:q presets)) "another user preset loads"))))
  (testing "a preset's own one-shot reads <preset>/<short> in the CLI"
    (is (str/starts-with? (with-out-str (#'cli/print-change :p.seed :one-shot nil :deploying)) "  p/seed "))))

(deftest print-view-like-the-dashboard-test
  (let [out (with-out-str
              (#'cli/print-view {:preset "p" :members ["api" "seed"]
                                 :components {:api {:kind "process" :status "unready" :error "not ready"}
                                              :seed {:kind "one-shot" :status "on-demand"}
                                              :old {:kind "process" :status "stopped"}}}))]
    (testing "given the daemon's JSON view, then the dashboard's components, labels and errors"
      (is (str/includes? out "unready    not ready") "an unready one's error, not only a failed one's")
      (is (str/includes? out "on demand"))
      (is (not (str/includes? out "old")) "an earlier preset's stopped component is hidden")))
  (testing "a transition reads in labels, a one-shot's own"
    (is (= "  seed                         - -> running\n"
           (with-out-str (#'cli/print-change :seed :one-shot nil :deploying))))))
