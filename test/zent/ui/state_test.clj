(ns zent.ui.state-test
  (:require [clojure.test :refer [deftest is testing]]
            [zent.ui.state :as state]))

(defn- step [s at components] (state/record-transitions at s (assoc s :components components)))

(deftest fresh-catalog-test
  (let [before [@state/catalog @state/catalog-fn]]
    (try
      (state/set-catalog! {:presets {:p {}}})
      (testing "given no catalog-fn, then the running catalog as is"
        (reset! state/catalog-fn nil)
        (is (= {:presets {:p {}}} (state/fresh-catalog!))))
      (testing "given a preset edited on disk, then the preview's catalog has it, and so does the running one"
        (reset! state/catalog-fn (constantly {:presets {:p {:svc {:branch "new"}}}}))
        (is (= "new" (get-in (state/fresh-catalog!) [:presets :p :svc :branch])))
        (is (= "new" (get-in @state/catalog [:presets :p :svc :branch]))))
      (finally (state/set-catalog! (first before)) (reset! state/catalog-fn (second before))))))

(deftest request-git-test
  (let [queue! (fn [cfg] (state/request-git! :rebase :svc cfg)
                 (last @state/control))
        cfg {:repo "svc"}]
    (reset! state/control [])
    (with-redefs [zent.source/checkout-git (constantly nil)]
      (testing "given no repo there, then nothing queued"
        (is (nil? (state/request-git! :rebase :nope {:kind :process})))
        (is (empty? @state/control)))
      (testing "given a repo, then queued as a job: nothing runs until the engine takes it"
        (let [ran (atom 0)]
          (with-redefs [zent.source/rebase! (fn [_] (swap! ran inc) {:ok true :message "rebased, undo: x"})]
            (let [{:keys [action name run id]} (queue! cfg)]
              (is (= [:job :svc 0] [action name @ran]))
              (testing "when it runs, then what it did is kept under its id"
                (run id)
                (is (= 1 @ran))
                (is (= "rebased, undo: x" (get-in @state/view-state [:command-messages id]))))))))
      (testing "given a refusal, then it throws why: the command's :error"
        (with-redefs [zent.source/rebase! (constantly {:ok false :message "2 uncommitted"})]
          (let [{:keys [run id]} (queue! cfg)]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"2 uncommitted" (run id)))
            (is (nil? (get-in @state/view-state [:command-messages id]))))))
      (testing "given a checkout, then the same job runs zent.source/checkout!"
        (with-redefs [zent.source/checkout! (constantly {:ok true :message "checked out x"})]
          (let [id (state/request-git! :checkout :svc cfg)]
            ((:run (last @state/control)) id)
            (is (= "checked out x" (get-in @state/view-state [:command-messages id]))))))
      (testing "given a job leaving an undo, then it's kept, and queued once as a job of its own"
        (with-redefs [zent.source/fast-forward! (constantly {:ok true :message "fast-forwarded" :undo ["true"]})]
          (let [id (state/request-git! :fast-forward :svc cfg)]
            ((:run (last @state/control)) id)
            (is (= {:name :svc :argv ["true"]} (get-in @state/view-state [:command-undo id])))
            (let [undo-id (state/request-undo! id)]
              (is (some? undo-id))
              (is (nil? (state/request-undo! id)) "once")
              ((:run (last @state/control)) undo-id)
              (is (= "undone: true" (get-in @state/view-state [:command-messages undo-id]))))))))
    (reset! state/control [])))

(deftest listening-ports-test
  (is (= #{"8765" "5432"}
         (state/listening-ports (str "COMMAND PID USER FD TYPE DEVICE SIZE/OFF NODE NAME\n"
                                     "jolt 26704 me 12u IPv4 0x1 0t0 TCP 127.0.0.1:8765 (LISTEN)\n"
                                     "ssh 501 me 9u IPv6 0x2 0t0 TCP *:5432 (LISTEN)\n"
                                     "ssh 501 me 8u IPv4 0x3 0t0 TCP *:5432 (LISTEN)\n"))))
  (is (= #{} (state/listening-ports nil))))

(deftest set-preset-members-test
  (testing "the view keeps an earlier preset's components, :members names this one's own"
    (let [s (-> state/empty-state
                (state/set-preset :a {:db {:kind :process :mode :on} :api {:kind :process :mode :on}})
                (state/set-preset :b {:db {:kind :process :mode :on}}))]
      (is (= #{:db :api} (set (keys (:components s)))))
      (is (= [:db] (:members s))))))

(deftest shown-components-test
  (let [comps {:db {:status :up} :api {:status :stopped} :old {:status :stopped} :warm {:status :warm}}]
    (testing "the preset's own, stopped or not, plus what still runs outside it"
      (is (= #{:db :api :warm} (set (keys (state/shown-components {:components comps :members [:db :api]}))))))
    (testing "no :members yet: everything"
      (is (= comps (state/shown-components {:components comps}))))))

(deftest record-transitions-clock-test
  (let [s0 (step {} 1000 {:api {:status :waiting}})
        s1 (step s0 3000 {:api {:status :deploying}})
        s2 (step s1 3500 {:api {:status :deploying}})
        s3 (step s2 45000 {:api {:status :up}})
        s4 (step s3 60000 {:api {:status :up}})
        s5 (step s4 70000 {:api {:status :deploying}})]
    (testing "a component is stamped when it enters a status, kept while it stays"
      (is (= 1000 (get-in s0 [:components :api :since])))
      (is (= 3000 (get-in s2 [:components :api :since]))))
    (testing "leaving :deploying keeps how long the start took, until the next start"
      (is (= 42000 (get-in s3 [:components :api :took])))
      (is (= {:status :up :since 45000 :took 42000} (get-in s4 [:components :api])))
      (is (nil? (get-in s5 [:components :api :took]))))))

(deftest git-view-test
  (testing "given a preset pinning a branch, then the card knows what was wanted; an apply keeps
            the git state and deployed commit already read"
    (let [s (-> state/empty-state
                (state/set-preset :a {:api {:kind :process :mode :on :repo "api" :branch "feature/x"}})
                (assoc-in [:components :api :git] {:sha "abc"})
                (assoc-in [:components :api :deployed-sha] "abc")
                (state/set-preset :b {:api {:kind :process :mode :on :repo "api"}}))]
      (is (nil? (get-in s [:components :api :wanted-branch])))
      (is (= {:sha "abc"} (get-in s [:components :api :git])))
      (is (= "abc" (get-in s [:components :api :deployed-sha])))))
  (let [cfg {:kind :process :mode :on :repo "api"}]
    (with-redefs [zent.source/describe (constantly nil)
                  zent.source/checkout-dir (constantly "/w/api")
                  zent.source/git-status (constantly {:sha "abc" :branch "main"})]
      (reset! state/view-state state/empty-state)
      (state/observe-preset-resolved! :a {:api cfg :ide (assoc cfg :kind :external)})
      (testing "given a deploy, then its commit is recorded and git read at once"
        (state/observe-deployed! :api cfg)
        (is (= "abc" (get-in @state/view-state [:components :api :deployed-sha])))
        (is (= {:sha "abc" :branch "main"} (get-in @state/view-state [:components :api :git]))))
      (testing "an :external one has no deployed commit: zent ran nothing"
        (state/observe-deployed! :ide (assoc cfg :kind :external))
        (is (nil? (get-in @state/view-state [:components :ide :deployed-sha]))))
      (testing "a refresh reads every described component; unchanged, it pushes nothing"
        (state/refresh-git!)
        (is (= {:sha "abc" :branch "main"} (get-in @state/view-state [:components :ide :git])))
        (let [before @state/view-state]
          (state/refresh-git!)
          (is (identical? before @state/view-state)))))
    (testing "a git failure doesn't fail the deploy it follows"
      (with-redefs [zent.source/checkout-dir (fn [_] (throw (ex-info "repo gone" {})))]
        (is (nil? (state/observe-deployed! :api cfg)))))))

(deftest set-usage-test
  (testing "given a sample, then each shown component gets its :usage, and one without loses a stale one"
    (let [s {:components {:a {:status :up :usage {:cpu 50}} :b {:status :stopped :usage {:cpu 5}}}}
          after (state/set-usage s {:a {:cpu 10 :rss 1 :level :calm} :zz {:cpu 1}})]
      (is (= {:cpu 10 :rss 1 :level :calm} (get-in after [:components :a :usage])))
      (is (not (contains? (get-in after [:components :b]) :usage)))
      (testing "and a name not shown isn't invented"
        (is (not (contains? (:components after) :zz)))))))
