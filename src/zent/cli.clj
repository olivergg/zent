(ns zent.cli
  "The `zent` command line, for any catalog. One resident daemon (`serve`)
  owns the running stack; every other verb is a client of its HTTP API
  (zent.client), same as the dashboard and the MCP server (zent.mcp).

  The verbs and their help are `verbs` (`zent help [<verb>]`). `logs -f`,
  `attach` and `version` are handled by the launcher script (bin/zent).

  `ctx` below: {:catalog c :name kw :bin launcher-path}.
  :catalog may be a fn, called on each use so an edited catalog is picked up; :name
  keys the user's preset dir (zent.presets/user-dir); :bin is what --detach
  spawns."
  (:require [clojure.string :as str]
            [zent.checks :as checks]
            [zent.branch :as branch]
            [zent.client :as client]
            [zent.compose :as compose]
            [zent.daemon :as daemon]
            [zent.engine :as engine]
            ;; the built-in kinds' defmethods: a data catalog requires nothing
            [zent.kinds]
            [zent.logs :as logs]
            [zent.naming :as naming]
            [zent.presets :as presets]
            [zent.session :as session]
            [zent.shell :as shell]
            [zent.source :as source]
            [zent.ui.bridge :as bridge]
            [zent.ui.render :as render]
            [zent.ui.state :as state]
            [zent.ui.server :as server]))

(def log-tail-lines 200)
(def ^:private port
  ;; ZENT_PORT: a second daemon (another $HOME, e.g. docs/demo) beside the usual one
  (or (some-> (System/getenv "ZENT_PORT") parse-long) 8765))
(def ui-url (str "http://127.0.0.1:" port))
(def ^:private detach-timeout-ms 120000)

(defn- fail! [msg] (throw (ex-info msg {})))

(def verbs
  "Every verb, in help order, grouped by `:group`: `:args` its usage, `:doc` one line, `:more` the
  details `zent help <verb>` adds, `:see` the verbs it's mistaken for or used with."
  [{:verb "apply" :group "Everyday" :args "<preset>"
    :doc "switch to <preset>, starting the daemon if needed; waits until settled"
    :more ["Stops what <preset> doesn't name, except :keep-warm and :permanent components,"
           "and redeploys a running one it configures differently. `zent <preset>` is the same."]
    :see ["preview" "presets" "status"]}
   {:verb "status" :group "Everyday"
    :doc "what's running, per component"
    :more ["Without a daemon, what the session still lists."]}
   {:verb "logs" :group "Everyday" :args "[-f] <component>"
    :doc "a component's output (last 200 lines, -f to follow)"
    :more ["Files in ~/.cache/zent/logs/. The dashboard's Logs tab interleaves them all."]}
   {:verb "reload" :group "Everyday" :args "<component>"
    :doc "redeploy one running component now"
    :more ["reload-catalog-and-code is another verb: it re-reads the catalog and zent's own code."]
    :see ["logs" "sync" "reload-catalog-and-code"]}
   {:verb "sync" :group "Everyday" :args "<component>"
    :doc "zent's worktree to its ref (origin/<branch>, or your local one), then redeploy"
    :more ["A reload restarts the commit already there; an apply syncs only what it (re)deploys."
           "Refused for a worktree with uncommitted files or commits on no branch (it says how to keep"
           "them), and for a component running your main worktree as it is (:from :main-worktree, no :branch)."]
    :see ["reload" "rebase" "worktrees"]}
   {:verb "rebase" :group "Everyday" :args "<component>"
    :doc "fetch, then rebase its branch onto origin's default branch"
    :more ["Behind, and no conflict merge-tree can see: else it says why and touches nothing. A"
           "rebase that stops anyway is aborted. Reload to run it. By :from:"
           "  no :branch, :main-worktree  your main worktree's branch, its uncommitted files autostashed"
           "                              (left in the stash if they conflict with the rebased branch)"
           "  :local-worktree             your local <branch>, in zent's worktree - refused while another"
           "                              checkout has it out (rebase it there), or with uncommitted files"
           "  :origin-worktree            a trial rebase: the worktree's commit rebased, no branch moved -"
           "                              the next sync reverts it; refused with uncommitted files"
           "zent never pushes: a rebased branch on origin needs your push --force-with-lease."]
    :see ["reload" "sync"]}
   {:verb "worktrees" :group "Everyday" :args "[prune]"
    :doc "list zent's :branch worktrees; prune removes the unused, clean ones"
    :more ["Each with its repo, branch, commit, uncommitted files, commits on no branch, and the"
           "presets running it. prune keeps any of a repo not in this catalog, a preset uses, a component"
           "runs from or that holds work, saying why; it refuses to run when a preset doesn't resolve or no"
           "daemon answers for the session."]
    :see ["sync"]}
   {:verb "stop" :group "Everyday" :args "[<component>...]"
    :doc "stop just these, or all but :permanent components"
    :see ["shutdown"]}
   {:verb "presets" :group "Before switching"
    :doc "list presets (* = active, + = yours)"}
   {:verb "preview" :group "Before switching" :args "<preset>"
    :doc "what <preset> would run, and what applying it would stop, start or redeploy"
    :see ["apply"]}
   {:verb "serve" :group "Daemon" :args "[<preset>] [--detach] [--ui]"
    :doc "run the daemon here, or in the background, <preset> applied at start; --ui opens the dashboard"
    :more ["--detach writes its output to ~/.cache/zent/serve.log (`zent attach`)."
           "Usually not needed: apply starts a daemon when none runs."]
    :see ["apply" "attach" "shutdown"]}
   {:verb "attach" :group "Daemon"
    :doc "follow a detached daemon's output"}
   {:verb "shutdown" :group "Daemon"
    :doc "stop the daemon and what it runs, :permanent components excepted"
    :see ["stop"]}
   {:verb "reload-catalog-and-code" :group "Daemon"
    :doc "re-read the catalog and zent's own code, keeping what runs"
    :more ["What a running loop already holds isn't swapped: a change there needs"
           "`zent shutdown`, then `zent apply <preset>`."]
    :see ["reload"]}
   {:verb "version" :group "Daemon"
    :doc "this zent's version (brew: HEAD-<sha>; a clone: git describe)"}
   {:verb "validate" :group "Catalog"
    :doc "every preset resolves and validates, checks included - a catalog's test"
    :see ["verify"]}
   {:verb "verify" :group "Catalog" :args "[<preset> [<check>...]] [--only=<test>,...]"
    :doc "run a preset's checks (the daemon's by default); fails unless all pass"
    :more ["A check that writes (:zent/writes) runs only when named."]
    :see ["validate"]}
   {:verb "preset" :group "Catalog" :args "save <name> <edn> | delete <name>"
    :doc "save or delete a preset of your own, registered with a running daemon"
    :more ["Saved in ~/.config/zent/presets/<catalog>/. It may pick components and set"
           "branch, image, port, context... never what code runs (:cmd, :env, :scripts)."
           "e.g. zent preset save mine '{:api {:mode :on :branch \"fix-x\"}}'"]}
   {:verb "mcp" :group "Advanced"
    :doc "MCP server on stdio: these verbs as tools, for an agent"}
   {:verb "teardown" :group "Advanced"
    :doc "no daemon: tear down everything the session lists, :permanent components included"
    :more ["It also stops the stacks you started yourself through zent, so don't use it to clean up."]}])

(defn- verb-entry [verb] (some #(when (= verb (:verb %)) %) verbs))

(defn- usage [verb]
  (str/trimr (str "usage: zent " verb " " (:args (verb-entry verb)))))

(defn- painter
  "(fn [style s]): `s` in an ANSI `style` (:title :verb :args :name) when
  `color?`, as is otherwise."
  [color?]
  (let [codes {:title "1" :verb "36" :args "2" :name "32"}]
    (fn [style s] (if color? (str "\u001b[" (codes style) "m" s "\u001b[0m") s))))

(defn- help-row [paint {:keys [verb args doc]}]
  ;; padded on the plain text: escape codes have no width
  (let [width (count (str/trimr (str verb " " args)))
        left (str (paint :verb verb) (when args (str " " (paint :args args))))]
    (str "  " left (if (< width 30) (str/join (repeat (- 30 width) " ")) (str "\n" (str/join (repeat 32 " ")))) doc)))

(defn help-text
  "`zent help`: the verbs by group, then `presets` (the catalog's names); or,
  given `verb`, its usage and details. `color?`: ANSI-styled."
  [verb presets & {:keys [color?]}]
  (let [paint (painter color?)]
    (if verb
      (let [{:keys [doc more see]}
            (or (verb-entry verb)
                (fail! (if (some #{verb} presets)
                         (str "zent " verb " is `zent apply " verb "`")
                         (str "no verb " verb " - `zent help` lists them"))))]
        (str/join "\n" (cond-> [(paint :title (usage verb)) "" doc]
                         more (into more)
                         see (conj "" (str "see also: " (str/join ", " (map #(paint :verb %) see)))))))
      (str/join "\n" (concat [(str (paint :title "zent") " - local dev stacks from a catalog. Dashboard: " ui-url)]
                             (mapcat (fn [g] (cons (str "\n" (paint :title g))
                                                   (map #(help-row paint %) (filter #(= g (:group %)) verbs))))
                                     (distinct (map :group verbs)))
                             [""
                              (str (paint :title "Presets: ")
                                   (if (seq presets) (str/join ", " (map #(paint :name %) presets)) "none")
                                   " - `zent <preset>` applies one")
                              "Details: zent help <verb>, or zent <verb> --help"])))))

(defn- preset-dir [ctx] (or (:preset-dir ctx) (presets/user-dir (:name ctx))))

(defn catalog
  "The catalog plus the user's own presets - re-read on every call, so a
  long-lived caller (zent.mcp) sees a preset it just saved."
  [ctx]
  (let [c (let [c (:catalog ctx)] (if (fn? c) (c) c))
        owning (set (vals (:owners c)))
        mine (into {} (filter (fn [[p overlay]]
                                ;; a file edited by hand gets the same rule as one saved here
                                (try (presets/check-runtime-overlay! p overlay)
                                     ;; nor may it take over a catalog preset's own one-shots
                                     (when (owning p)
                                       (throw (ex-info (format "user preset %s: the catalog's own runs one-shots only it may"
                                                               (name p))
                                                       {:preset p})))
                                     true
                                     (catch clojure.lang.ExceptionInfo e
                                       (binding [*out* *err*] (println "ignoring" (ex-message e)))
                                       false))))
                   (presets/load-files (preset-dir ctx)))]
    (update c :presets merge mine)))

(defn- open-browser!
  "Best-effort `open` (macOS) or `xdg-open` (Linux) - a dashboard nobody looks
  at because they forgot the URL isn't worth failing over, so any hiccup is silent."
  [url]
  (let [opener (if (str/starts-with? (System/getProperty "os.name") "Mac") "open" "xdg-open")]
    (try (shell/sh! [opener url]) (catch Exception _ nil))))

(defn- live [] (daemon/live daemon/default-path))

(defn- warn-if-stale!
  "`d`, after a warning when it runs another zent version than this one."
  [d]
  (when (daemon/outdated? d (server/version))
    (binding [*out* *err*]
      (println (format (str "warning: zent serve (pid %d) runs zent %s, this is %s - "
                            "`zent shutdown && zent serve --detach` moves it here (stopping all but :permanent), "
                            "then `zent apply <preset>`")
                       (:pid d) (:version d) (server/version)))))
  d)

(defn- refuse-if-running! []
  (when-let [{:keys [pid]} (live)]
    (fail! (format "zent serve already running (pid %d) - `zent status`, `zent attach`" pid))))

(defn- serve! [ctx preset ui?]
  (refuse-if-running!)
  (let [token (server/start! :port port)]
    (.addShutdownHook (Runtime/getRuntime) (Thread. #(daemon/clear! daemon/default-path)))
    ;; the card goes up only once the session is adopted: a client (or
    ;; --detach, waiting on it) never sees a stack that's still being filled in
    (bridge/serve! (catalog ctx) :initial-preset preset
                   :catalog-fn #(catalog ctx)
                   :on-ready (fn []
                               (daemon/register! daemon/default-path {:port port :token token :version (server/version)})
                               (when ui? (open-browser! ui-url)))))
  ;; only reached on :shutdown - the server's own thread would keep us alive
  (System/exit 0))

(defn detach!
  "Starts `<bin> serve [preset]` in the background and waits for its card. nohup:
  closing this terminal must not take the daemon with it."
  [ctx preset ui?]
  (refuse-if-running!)
  (daemon/reset-log! daemon/log-path)
  (let [proc (shell/spawn! (cond-> ["nohup" (:bin ctx) "serve"] preset (conj (name preset)) ui? (conj "--ui"))
                           :log-file daemon/log-path)
        deadline (+ (System/currentTimeMillis) detach-timeout-ms)]
    (loop []
      (if-let [d (live)]
        (do (println (format "zent serve running (pid %d) - %s, `zent attach` for its output" (:pid d) ui-url))
            d)
        (if (or (not (.isAlive proc)) (> (System/currentTimeMillis) deadline))
          (do (run! println (take-last 20 (str/split-lines (slurp daemon/log-path))))
              (fail! "zent serve didn't come up - see its output above"))
          (do (Thread/sleep 300) (recur)))))))

(defn- daemon! []
  (warn-if-stale! (or (live) (fail! "no zent serve running - `zent serve --detach`"))))

;; the dashboard's wording and rules (zent.ui.render, zent.ui.state), so the two never disagree

(defn- print-change [n kind old new]
  (println (format "  %-28s %s -> %s" (naming/display-name n) (if old (render/label-of kind old) "-")
                   (render/label-of kind new))))

(defn- print-view [{:keys [preset members components]}]
  (println "preset:" (or preset "none"))
  (let [comps (update-vals components #(-> % (update :kind keyword) (update :status keyword)))]
    (doseq [[n {:keys [kind status permanent error]}]
            (sort-by key (state/shown-components {:components comps :members (map keyword members)}))]
      (println (str/trimr (format "  %-28s %-17s %-10s %s%s" (naming/display-name n) (name kind) (render/label-of kind status)
                                  (if permanent "permanent " "")
                                  (if (and error (render/error-shown? status)) error "")))))))

(defn- run-command!
  "POSTs `path`, waits for the daemon to process it, prints the result -
  and fails (non-zero exit) if the daemon reports the command failed."
  [d path]
  (let [queued (client/request d :post path)
        view (client/await! d queued print-change)]
    (print-view view)
    (when-let [error (get-in view [:command-errors (keyword (str (:id queued)))])]
      (fail! error))))

(defn- check-preset! [ctx preset]
  (let [known (:presets (catalog ctx))]
    (when-not (contains? known preset)
      (fail! (format "unknown preset %s - known: %s" (name preset)
                     (str/join ", " (sort (map name (keys known)))))))))

(defn- component-of
  "The component `s` names in the running stack `view`: <preset>/<short> or <preset>.<short> for a preset's own
  one-shot, or <short> alone when the running preset has one by that name (zent.naming)."
  [{:keys [preset components]} s]
  (let [k (naming/parse-name s)
        local (some-> preset (naming/local-key k))]
    (if (and (not (components k)) local (components local)) local k)))

(defn- check-components!
  "The components `names` name in the running stack (component-of), or fails naming those it doesn't run."
  [d names]
  (let [view (client/request d :get "/api/view")
        ks (mapv #(component-of view %) names)]
    (when-let [unknown (seq (remove (:components view) ks))]
      (fail! (format "not in the running stack: %s" (str/join ", " (map naming/display-name unknown)))))
    ks))

(defn apply! [ctx preset]
  (check-preset! ctx preset)
  (let [d (or (some-> (live) warn-if-stale!) (detach! ctx nil false))]
    (run-command! d (str "/api/apply/" (name preset)))))

(defn status! []
  (if-let [{:keys [pid started-at] :as d} (some-> (live) warn-if-stale!)]
    (do (println (format "zent serve pid %d (zent %s), up %d min - %s" pid (:version d "unknown")
                         (quot (- (System/currentTimeMillis) started-at) 60000) ui-url))
        (print-view (client/request d :get "/api/view")))
    (let [recorded (:handles (session/read-session session/default-path))]
      (println "no zent serve running")
      (when (seq recorded)
        (println "session still lists (`zent serve` adopts them, `zent teardown` tears them down):"
                 (str/join ", " (map (comp name :component) recorded)))))))

(defn stop! [names]
  (let [d (daemon!)]
    (if (seq names)
      (let [ks (check-components! d names)
            ;; all queued first: the last id covers the whole batch, events from the first's :seq
            queued (mapv #(client/request d :post (str "/api/stop/" (name %))) ks)]
        (print-view (client/await! d {:id (:id (peek queued)) :seq (:seq (first queued))} print-change)))
      (run-command! d "/api/stop-all"))))

(defn reload! [component]
  (let [d (daemon!)
        [k] (check-components! d [component])]
    (run-command! d (str "/api/reload/" (name k)))))

(defn sync! [component]
  (let [d (daemon!)
        [k] (check-components! d [component])]
    (run-command! d (str "/api/sync/" (name k)))))

(defn rebase-message
  "What rebase command `id` (its key in `view`) did, or throws why not: done with neither message nor
  error means no job ran it - a shutdown took it, or a daemon older than :job."
  [view id]
  (or (get-in view [:command-messages id])
      (fail! (or (get-in view [:command-errors id])
                 "the daemon didn't run it - `zent shutdown`, then `zent apply <preset>`, and try again"))))

(defn rebase! [component]
  (let [d (daemon!)
        [k] (check-components! d [component])
        queued (client/request d :post (str "/api/rebase/" (name k)))
        view (client/await! d queued print-change)]
    (println (rebase-message view (keyword (str (:id queued)))))))

(defn prune-refusal
  "Why `worktrees prune` can't tell what's unused, or nil: `unresolved` presets may use any worktree,
  and without a `daemon?` to ask, nothing says where the session's `handles` run (a pid has no dir)."
  [unresolved handles daemon?]
  (cond
    (seq unresolved) (str "not pruning: " (str/join ", " (map name (sort unresolved)))
                          " doesn't resolve, it may use any worktree - fix it first")
    (and (seq handles) (not daemon?)) (str "not pruning: the session lists " (str/join ", " (map (comp name :component) handles))
                                           " and no daemon can say where they run - `zent serve --detach` adopts them")))

(defn worktrees!
  "Lists zent's worktrees (zent.branch/worktrees) and the presets using each; with `prune?`, removes
  the ones branch/prune! may, unless prune-refusal says it can't tell."
  [ctx prune?]
  (let [c (catalog ctx)
        {:keys [users unresolved]} (compose/worktree-users c)
        entries (branch/worktrees)
        presets #(str/join "," (map name (sort (get users (:path %)))))]
    (cond
      (empty? entries) (println "no worktrees in" (branch/worktrees-root))
      prune? (let [d (live)]
               (when-let [why (prune-refusal unresolved (:handles (session/read-session session/default-path)) d)]
                 (fail! why))
               (let [running (when d (compose/running-worktrees (:components (client/request d :get "/api/view"))))
                     {:keys [removed kept]} (branch/prune! entries (merge-with into users running) (compose/catalog-repos c))]
                 (doseq [{:keys [path]} removed] (println "removed" path))
                 (doseq [[{:keys [path]} why] kept] (println "kept   " path "-" why))))
      :else (do (println (format "%-24s %-30s %-8s %5s %9s  %s" "REPO" "BRANCH" "HEAD" "DIRTY" "NO-BRANCH" "PRESETS / PATH"))
                (doseq [{:keys [repo path head dirty unreachable] :as e} entries
                        :let [dir (.getName (java.io.File. ^String path))]]
                  (println (format "%-24s %-30s %-8s %5s %9s  %s" (or repo "?")
                                   ;; the dir's name: <repo>-<branch, / as _>
                                   (cond-> dir (and repo (str/starts-with? dir (str repo "-"))) (subs (inc (count repo))))
                                   (or head "?") (or dirty "?") (or unreachable "?")
                                   (str (let [ps (presets e)] (if (seq ps) ps "-")) "  " path))))))))

(defn reload-catalog-and-code! []
  (let [d (daemon!)
        view (client/await! d (client/request d :post "/api/reload-catalog-and-code") print-change)
        {:keys [reloaded failed error]} (:code-reload view)]
    (if failed
      (fail! (format "reloaded %d namespace(s), then %s failed: %s" reloaded failed error))
      (println (format "reloaded %d namespace(s)" reloaded)))))

(defn- shutdown! []
  (let [d (daemon!)]
    (client/request d :post "/api/shutdown")
    (while (live) (Thread/sleep 300))
    (println "zent serve stopped")))

(defn presets! [ctx]
  (let [active (some-> (live) (client/request :get "/api/view") :preset)]
    (doseq [p (sort (map name (keys (:presets (catalog ctx)))))]
      (println (str (if (= p active) "*" " ")
                    (if (presets/user-preset? (preset-dir ctx) p) "+" " ")
                    " " p)))))

(defn preview! [ctx preset]
  (check-preset! ctx preset)
  (let [c (catalog ctx)
        resolved (sort-by key (presets/validate! c preset (get-in c [:presets preset])))]
    (doseq [[n {:keys [kind deps permanent context use-secret-env secret-env]}] resolved]
      (println (str/trimr (format "  %-28s %-17s %s" (naming/display-name n) (name kind)
                                  (str/join " " (cond-> []
                                                  permanent (conj "permanent")
                                                  context (conj (str "context " context))
                                                  use-secret-env (conj (str "secrets from " (str/join "," (distinct (map :context (vals secret-env))))))
                                                  (seq deps) (conj (str "waits for " (str/join ", " (map naming/display-name deps))))))))))
    (when-let [refusals (seq (keep (comp source/main-worktree-refusal val) resolved))]
      (println "\nAn apply would refuse:")
      (doseq [why refusals] (println "  " why))))
  ;; what an apply would change, from what the running daemon has up
  (when-let [{:keys [redeploy] :as p} (some-> (live) (client/request :get (str "/api/preview/" (name preset))) :plan)]
    (let [row (fn [k label] (when (seq (k p)) [[label (str/join ", " (map naming/display-name (k p)))]]))
          lines (concat (row :stop "stop") (row :keep-warm "keep warm")
                        (for [[n why] redeploy] ["redeploy" (str (naming/display-name n) " (" why ")")])
                        (row :start "start") (row :unchanged "unchanged"))]
      (println "\nApplied now, it would:")
      (if (seq lines)
        (doseq [[what who] lines] (println (format "  %-10s %s" what who)))
        (println "  change nothing")))))

(defn validate!
  "Validates every preset as an apply would, and the presets' checks
  (zent.checks/problems); fails if any is refused."
  [ctx]
  (let [c (catalog ctx)
        all (sort (keys (:presets c)))
        bad (filterv (fn [p]
                       (try (presets/validate! c p (get-in c [:presets p])) false
                            (catch clojure.lang.ExceptionInfo e
                              (println (format "  %s: %s" (name p) (ex-message e)))
                              true)))
                     all)
        check-problems (checks/problems c)
        n-checks (reduce + (map count (vals (:checks c))))]
    (run! #(println (str "  check " %)) check-problems)
    (cond
      (seq bad) (fail! (format "%d of %d preset(s) refused" (count bad) (count all)))
      (seq check-problems) (fail! (format "%d check problem(s)" (count check-problems)))
      :else (println (str (format "%d preset(s) ok" (count all))
                          (when (pos? n-checks) (format ", %d check(s) ok" n-checks)))))))

(defn verify!
  "Runs `preset`'s checks - the daemon's preset when nil; those named in
  `check-names` when given, else all but the ones that write (:writes, run
  only when named); only the `tests` named when given - and prints each
  result. Fails unless every one passed: :unknown is no pass."
  [ctx preset check-names tests]
  (let [c (catalog ctx)
        preset (or preset (some-> (live) (client/request :get "/api/view") :preset keyword)
                   (fail! (str (usage "verify") " - no daemon to take its preset from")))
        _ (check-preset! ctx preset)
        all (get-in c [:checks preset])
        names (set (map :name all))
        wanted (if (seq check-names) (set (map keyword check-names)) (set (map :name (remove :writes all))))
        chosen (filterv (comp wanted :name) all)]
    (when (empty? all) (fail! (format "%s has no checks (checks/%s/)" (name preset) (checks/dir-name preset))))
    (when-let [unknown (seq (remove names wanted))]
      (fail! (format "%s: no check %s - its checks: %s" (name preset) (str/join ", " (map name unknown))
                     (str/join ", " (map (comp name :name) all)))))
    (when-let [skipped (and (empty? check-names) (seq (filter :writes all)))]
      (println (format "skipped, it writes - name it to run it: %s" (str/join ", " (map (comp name :name) skipped)))))
    (when (empty? chosen) (fail! (format "%s: every check writes - name the one to run" (name preset))))
    (let [results (doall (for [{:keys [problem] :as chk} chosen]
                           (let [r (if problem
                                     ;; not run: a result judging nothing, :unknown
                                     (assoc (checks/parse [] 0) :preset preset :check (:name chk) :error problem)
                                     (checks/run! preset chk tests))]
                             (when-not (:none-matched r) (run! println (checks/report r)))
                             r)))
          judged (remove :none-matched results)
          not-passing (remove #(= :pass (:status %)) judged)
          ran (set (mapcat #(map :name (:tests %)) judged))
          unknown (remove ran (map str tests))]
      (cond
        (seq not-passing) (fail! (format "%d of %d check(s) not passing" (count not-passing) (count judged)))
        ;; after: a run that died listed no test, its failure says why
        (seq unknown) (fail! (format "%s: no test %s in the checks run" (name preset) (str/join ", " unknown)))))))

(defn save-preset!
  "Validates and saves `text` as the user's preset `preset`, and registers it
  with a running daemon so it can be applied right away."
  [ctx preset text]
  (presets/save! (catalog ctx) (preset-dir ctx) preset text)
  (println (format "saved %s/%s.edn" (preset-dir ctx) (name preset)))
  (when-let [d (live)]
    (client/request d :post (str "/api/presets/" (name preset)) text)
    (println "registered with the running zent serve")))

(defn delete-preset! [ctx preset]
  (presets/delete! (preset-dir ctx) preset)
  (println "deleted" (name preset))
  (when-let [d (live)]
    (client/request d :post (str "/api/presets/" (name preset) "/delete"))))

(defn- teardown! []
  (when-let [{:keys [pid]} (live)]
    (fail! (format "zent serve (pid %d) owns the session - `zent stop` or `zent shutdown`" pid)))
  (let [{:keys [stopped errors]} (engine/teardown!)]
    (println (format "stopped %d, %d error(s)" (count stopped) (count errors)))
    (doseq [{:keys [handle error]} errors]
      (println "  failed:" (pr-str handle) "-" (ex-message error)))))

(defn- print-log [component lines]
  (if (seq lines)
    (run! println lines)
    (println (format "no log for %s - has it been started?" (naming/display-name component)))))

(defn- log-component
  "The component `s` names (component-of, against the running stack if any, else as typed)."
  [s]
  (if-let [d (live)] (component-of (client/request d :get "/api/view") s) (naming/parse-name s)))

(defn logs! [component n]
  (let [k (log-component component)]
    (print-log k (logs/tail k n))))

(defn redacted-logs!
  "logs! for a reader who mustn't see secrets (zent.mcp): through the daemon,
  which masks what it read (zent.secrets/redact). Without one, only a
  component that reads no secrets is served from the file directly. Plain
  text either way: colour codes are noise to an agent."
  [ctx component n]
  (let [k (log-component component)]
    (if-let [d (live)]
      (print-log k (take-last n (:lines (client/request d :get (str "/api/logs/" (name k))))))
      (if (get-in (catalog ctx) [:components k :secret-env])
        (fail! (format "%s reads secrets - its log is only served through a running zent serve, which masks them"
                       (naming/display-name k)))
        (print-log k (map logs/strip-ansi (logs/tail k n)))))))

(defn- print-help! [ctx verb]
  ;; a broken catalog mustn't keep the help from showing
  (println (help-text verb (try (sort (map name (keys (:presets (catalog ctx)))))
                                (catch Exception _ nil))
                      ;; set by bin/zent: stdout is a terminal and NO_COLOR is unset
                      :color? (= "1" (System/getenv "ZENT_COLOR")))))

(defn- dispatch [ctx verb args flags]
  (let [[arg arg2] args
        ui? (flags "--ui")
        need (fn [x] (or x (fail! (str (usage verb) " - zent help " verb))))]
    (case verb
      "serve" (serve! ctx (some-> arg keyword) ui?)
      "apply" (apply! ctx (keyword (need arg)))
      "status" (status!)
      "stop" (stop! args)
      "reload" (reload! (need arg))
      "rebase" (rebase! (need arg))
      "sync" (sync! (need arg))
      "worktrees" (case arg nil (worktrees! ctx false) "prune" (worktrees! ctx true) (need nil))
      "shutdown" (shutdown!)
      "reload-catalog-and-code" (reload-catalog-and-code!)
      "presets" (presets! ctx)
      "preview" (preview! ctx (keyword (need arg)))
      "validate" (validate! ctx)
      "verify" (verify! ctx (some-> arg keyword) (rest args)
                        (checks/only (some #(when (str/starts-with? % "--only=") (subs % 7)) flags)))
      "preset" (case arg
                 "save" (save-preset! ctx (keyword (need arg2)) (need (nth args 2 nil)))
                 "delete" (delete-preset! ctx (keyword (need arg2)))
                 (need nil))
      "mcp" ((requiring-resolve 'zent.mcp/serve!) ctx)
      "teardown" (teardown!)
      "logs" (logs! (need arg) log-tail-lines)
      (if (contains? (:presets (catalog ctx)) (keyword verb))
        (apply! ctx (keyword verb))
        (fail! (str "unknown verb or preset: " verb " - `zent help` lists them"))))))

(defn main
  "Runs the `zent` command line `args` against `ctx`."
  [ctx args]
  (let [flags (set (filter #(str/starts-with? % "--") args))
        [verb & operands] (remove flags args)]
    (try
      (cond
        (or (nil? verb) (#{"help" "-h"} verb)) (print-help! ctx (first operands))
        (flags "--help") (print-help! ctx verb)
        (and (= verb "serve") (flags "--detach")) (detach! ctx (some-> (first operands) keyword) (flags "--ui"))
        :else (dispatch ctx verb operands flags))
      ;; ex-info is how every verb reports a user-facing error (bad preset,
      ;; no daemon, refused config) - anything else is a bug, trace and all
      (catch clojure.lang.ExceptionInfo e
        (println (ex-message e))
        (System/exit 1)))))
