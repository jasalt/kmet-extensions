(ns schedule.privilege-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [schedule.privilege :as privilege]))

(defn attach-to-fake
  "A privilege state attached to a fake api: returns the state plus the
  captured on-tool-call hook and fns replaying the host's run events:
  emit!, start! (a prompt starting a run), follow-up! (a queued message drained
  into the live run), reply! (a response with N tool calls) and settle!."
  []
  (let [tool-hooks (atom [])
        event-handlers (atom {})
        api {:on-tool (fn [hook] (swap! tool-hooks conj hook) (fn [] nil))
             :on-event (fn [type handler]
                         (swap! event-handlers update type (fnil conj []) handler)
                         (fn [] nil))}
        state (privilege/make-privilege)
        emit! (fn [event] (doseq [h (get @event-handlers (:type event))] (h event {})))
        user! (fn [text] (emit! {:type :message-start
                                 :message {:role :user :content [{:type :text :text text}]}}))
        turn! (fn [& texts] (run! user! texts) (emit! {:type :turn-start}))]
    (privilege/attach api state)
    {:state state
     :tool-hook (first @tool-hooks)
     :emit! emit!
     :start! turn!
     :follow-up! turn!
     :reply! (fn [n] (emit! {:type :message-end
                             :message {:role :assistant :tool-calls (vec (repeat n {}))}}))
     :settle! (fn [] (emit! {:type :agent-settled}))}))

(defn call-tool
  "Invoke the captured tool-call hook with a raw string-keyed payload."
  [hook tool-name args]
  (hook {:tool-name tool-name :args args} (constantly nil)))

(deftest read-only-is-strict
  (let [{:keys [state tool-hook]} (attach-to-fake)]
    (privilege/enter! state :read-only)
    (testing "known-read allowlist passes"
      (doseq [t ["read" "grep" "find" "ls"]]
        (is (nil? (call-tool tool-hook t {"path" "x"})) (str t " should pass")))
      (is (nil? (call-tool tool-hook "schedule" {"action" "list_active"})))
      (is (nil? (call-tool tool-hook "schedule" {"action" "list"}))
          "schedule list is a read"))
    (testing "mutating/unknown tools fail closed with :terminate"
      (doseq [t ["bash" "edit" "write" "run_code" "clojure_eval" "mystery_tool"]]
        (let [r (call-tool tool-hook t {})]
          (is (map? r) (str t " should be blocked"))
          (is (true? (:block r)))
          (is (true? (:terminate r)))
          (is (str/includes? (:reason r) "read_only"))))
      (let [r (call-tool tool-hook "schedule" {"action" "create"})]
        (is (true? (:block r)) "schedule mutations are blocked")
        (is (str/includes? (:reason r) "tier=mutate"))))))

(deftest suggest-blocks-exec-not-drafting
  (let [{:keys [state tool-hook]} (attach-to-fake)]
    (privilege/enter! state :suggest)
    (is (nil? (call-tool tool-hook "edit" {})) "drafting stays open")
    (is (nil? (call-tool tool-hook "write" {})))
    (is (true? (:block (call-tool tool-hook "bash" {}))))
    (is (true? (:block (call-tool tool-hook "run_code" {}))))
    (is (true? (:block (call-tool tool-hook "schedule" {"action" "trust"}))))))

(deftest no-tier-no-block
  (let [{:keys [state tool-hook]} (attach-to-fake)]
    (is (nil? (call-tool tool-hook "bash" {})) "interactive turns are unaffected")))

(deftest settled-pops-and-depth-guards
  (let [{:keys [state tool-hook settle!]} (attach-to-fake)]
    (privilege/enter! state :read-only)
    (is (= 1 (privilege/depth state)))
    (is (true? (privilege/scheduled-turn-active? state)))
    (settle!)
    (is (= 0 (privilege/depth state)))
    (is (nil? (call-tool tool-hook "bash" {})) "stack drained — no block")
    (settle!)  ;; extra settles pop nothing
    (is (= 0 (privilege/depth state)))
    (dotimes [_ 20] (privilege/enter! state :read-only))
    (is (<= (privilege/depth state) privilege/max-depth))
    (privilege/clear! state)
    (is (= 0 (privilege/depth state)))))
