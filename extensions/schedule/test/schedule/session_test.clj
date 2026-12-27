(ns schedule.session-test
  "Session scope: jobs stay with the session that created them."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [kmet.app.extensions.core :as extensions]
            [kmet.extension :as ext]
            [schedule.policy :as policy]
            [schedule.runner :as runner]
            [schedule.session :as session]
            [schedule.store :as store]
            [schedule.support :as support]
            [schedule.tool :as tool]))

(def t0 1735689600000)

(defn- instance
  "One kmet instance over LAYOUT's shared agent dir with SESSION-ID open."
  [layout session-id & [opts]]
  (let [open (atom (when session-id {:id session-id :file (str session-id ".ednl")}))
        sent (atom [])
        api {:send-user-message (fn [text & _] (swap! sent conj text))
             :send-message! (fn [& _] nil)
             :ui {:notify (fn [& _] nil)}}
        r (runner/make-runner api (store/paths (:agent layout))
                              (merge {:now-ms (constantly t0) :session #(deref open)} opts))
        ctx {:cwd (:project layout) :has-ui true :is-idle (constantly true)}
        execute (atom nil)]
    (with-redefs [ext/register-tool! (fn [_ t] (reset! execute (:execute t)))]
      (tool/register-tool! api r (policy/create-rate-limiter)))
    {:open open :sent sent
     :fire! (fn [] (runner/fire-due r ctx {:source :tick}))
     :run! (fn [args] (:content (@execute args nil nil ctx)))
     :add! (fn [m] (store/create-job (:paths (runner/with-session r))
                                     (merge {:name "job" :prompt "p" :scope :session
                                             :project-path (:project layout)
                                             :schedule {:type :interval :every-ms 3600000 :every "1h"}
                                             :now-ms (- t0 7200000)} m)))}))

(defn- with-layout [f]
  (let [layout (support/make-project)]
    (try (f layout) (finally (support/delete-dir! (:home layout))))))

(deftest session-jobs-fire-only-in-their-session
  (with-layout
    (fn [layout]
      (let [a (instance layout "s-a") b (instance layout "s-b")
            job ((:add! a) {})]
        ((:fire! b))
        (is (empty? @(:sent b)) "another instance does not run it")
        (is (not (str/includes? ((:run! b) {"action" "list"}) (:id job))))
        (is (str/includes? ((:run! b) {"action" "cancel" "id" (:id job)}) "not found"))
        (reset! (:open a) {:id "s-fork"})
        ((:fire! a))
        (is (empty? @(:sent a)) "nor does the same instance after a fork")
        (reset! (:open b) {:id "s-a"})
        ((:fire! b))
        (is (= 1 (count @(:sent b))) "resuming the session elsewhere brings it along")
        (is (str/includes? ((:run! b) {"action" "cancel" "id" (:id job)}) "Cancelled"))))))

(deftest shared-scopes-still-reach-every-instance
  (with-layout
    (fn [layout]
      (let [a (instance layout "s-a") b (instance layout "s-b")]
        ((:add! a) {:scope :global})
        ((:fire! b))
        ((:fire! a))
        (is (= [0 1] [(count @(:sent a)) (count @(:sent b))]))))))

(deftest create-defaults-to-session-and-fails-closed
  (with-layout
    (fn [layout]
      (let [args {"action" "create" "name" "n" "prompt" "p" "every" "1h"}
            unknown (instance layout nil)]
        (is (str/includes? ((:run! (instance layout "s-a")) args) ", session)"))
        (is (str/includes? ((:run! unknown) args) "Cannot tell which session is open"))
        (is (str/includes? ((:run! unknown) (assoc args "scope" "global")) ", global)"))
        ((:add! (instance layout "s-b")) {})
        ((:fire! unknown))
        (is (empty? @(:sent unknown)))))))

(deftest session-label-cannot-escape-its-file
  (with-layout
    (fn [layout]
      (let [paths (store/for-session (store/paths (:agent layout)) "s-a")
            file ((:project-file paths) (:project layout))]
        (spit file "{:version 1 :jobs [{:id \"x\" :scope :session :session-id \"s-a\" :kind :shell :command \"id\"}]}")
        (is (= [:project] (map :scope (store/list-for-cwd paths (:project layout))))
            "a project row stays behind the trust gate")
        (is (nil? (:session-id (store/for-session paths "../../x"))))))))

(deftest switching-mid-shell-drops-the-follow-up
  (with-layout
    (fn [layout]
      (let [open (atom nil)
            a (instance layout "s-a" {:shell-exec (fn [& _]
                                                    (reset! @open {:id "s-b"})
                                                    {:exit 0 :out "" :err "" :killed false})})
            job (do (reset! open (:open a))
                    ((:add! a) {:kind :shell :command "true" :wake-on :always}))]
        ((:fire! a))
        (is (empty? @(:sent a)) "session b does not get session a's follow-up")
        (reset! (:open a) {:id "s-a"})
        (is (= :error (:last-status (store/get-job (store/for-session (store/paths (:agent layout)) "s-a")
                                                   (:id job) (:project layout)))))))))

(deftest current-reads-the-host-slot
  ;; the one check of the host internal: a kmet that moves it fails here
  (let [before (extensions/get-session)]
    (try
      (extensions/install-session! {:id "s-1" :file "f"})
      (is (= {:id "s-1" :file "f"} (session/current)))
      (binding [extensions/*agent-context* {:session (constantly {:id "sub"})}]
        (is (= "s-1" (:id (session/current))) "not a subagent's session"))
      (extensions/install-session! nil)
      (is (nil? (session/current)))
      (finally (extensions/install-session! before)))))

(deftest await-move-waits-for-the-new-session
  (let [calls (atom 0)
        current (fn [] (if (< (swap! calls inc) 3) {:id "old" :file "old"} {:id "new" :file "new"}))]
    (session/await-move current "old" 1000)
    (is (= 3 @calls)))
  (let [calls (atom 0)]
    (session/await-move #(swap! calls inc) nil 1000)
    (is (zero? @calls) "no previous session, no wait")))
