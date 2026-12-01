(ns zent.probe
  "Readiness probing - waiting for something to answer before dependents
  proceed. A spec is data, {:type :http-poll
  :url \"...\"}; nil means nothing to wait for."
  (:require [zent.logs :as logs]
            [zent.shell :as shell]))

(defn- http-ok?
  "One GET. --max-time: a server that accepts but never answers (an IDE-run
  app paused on a breakpoint) must not hang a liveness check or a wait."
  [url]
  (zero? (:exit (shell/sh! ["curl" "-sf" "--max-time" "5" url]))))

(defn- sleep! [ms] (Thread/sleep (long ms)))

(defn wait-http-ready!
  "Polls `url` until it answers or `timeout-ms` elapses - every 250ms at first, doubling up to `interval-ms`:
  what starts fast counts as up when it is, a slow start isn't polled hard."
  [url & {:keys [interval-ms timeout-ms] :or {interval-ms 2000 timeout-ms 60000}}]
  (let [deadline (+ (logs/now-ms) timeout-ms)]
    (loop [wait (min 250 interval-ms)]
      (cond
        (http-ok? url) true
        (> (logs/now-ms) deadline)
        (throw (ex-info (str "Timed out waiting for " url) {:url url}))
        :else (do (sleep! wait) (recur (min (* 2 wait) interval-ms)))))))

(defn- check-type! [{:keys [type] :as spec}]
  (when-not (= :http-poll type)
    (throw (ex-info (str "unknown readiness :type " type) {:readiness spec}))))

(defn ready?
  "One-shot, non-blocking check of `spec` (true when there's none) - for
  liveness rechecks, where a retrying wait would block the loop."
  [spec]
  (or (nil? spec) (do (check-type! spec) (http-ok? (:url spec)))))

(defn wait-ready!
  "Waits on readiness spec `spec` for component `name`, if any; true when
  there was nothing to wait for."
  [name spec]
  (or (nil? spec)
      (do (check-type! spec)
          (println (format "[%s] waiting for %s" name (:url spec)))
          (wait-http-ready! (:url spec) :timeout-ms (* 1000 (:timeout-s spec 60))))))
