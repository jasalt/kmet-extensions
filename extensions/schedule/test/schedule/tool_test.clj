(ns schedule.tool-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [kmet.extension :as ext]
            [schedule.policy :as policy]
            [schedule.store :as store]
            [schedule.tool :as tool]))

(deftest list-active-hides-paused-and-finished-jobs
  (let [dir (str (fs/create-temp-dir))
        paths (store/paths dir)
        execute (atom nil)]
    (try
      (with-redefs [ext/register-tool! (fn [_ t] (reset! execute (:execute t)))]
        (tool/register-tool! {} {:paths paths :trust-file (str (fs/path dir "trusted.edn"))}
                             (policy/create-rate-limiter)))
      (let [run (fn [action] (:content (@execute {"action" action} nil nil {:cwd dir})))
            add! (fn [n] (store/create-job paths {:name n :prompt "p" :kind :prompt :scope :global
                                               :project-path dir :tier :read-only
                                               :missed-window :catch-up-one
                                               :schedule {:type :interval :every-ms 3600000 :every "1h"}}))
            live (add! "live-job")
            paused (add! "paused-job")
            finished (add! "finished-job")]
        (store/set-enabled paths (:id paused) dir false)
        (store/terminate paths finished :once)
        (let [active (run "list_active")]
          (is (str/includes? active "live-job"))
          (is (not (re-find #"paused-job|finished-job" active)))
          (is (str/includes? active "Not shown: 1 paused, 1 finished")))
        (is (every? #(str/includes? (run "list") %) ["live-job" "paused-job" "finished-job"]))
        (store/remove-job paths (:id live) dir)
        (is (str/starts-with? (run "list_active") "No active scheduled jobs. Not shown: 1 paused")))
      (finally (fs/delete-tree dir)))))
