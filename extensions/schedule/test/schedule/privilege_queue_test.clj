(ns schedule.privilege-queue-test
  (:require [clojure.test :refer [deftest is]]
            [schedule.privilege :as privilege]
            [schedule.privilege-test :refer [attach-to-fake call-tool]]))

(deftest queued-tiers-activate-only-for-their-own-turn
  (let [{:keys [state tool-hook start! settle!]} (attach-to-fake)]
    (privilege/reserve! state "restricted" :read-only)
    (privilege/reserve! state "mutable" :mutate)
    (start! "ordinary user prompt")
    (is (nil? (call-tool tool-hook "bash" {})))
    (settle!)
    (start! "restricted")
    (is (:block (call-tool tool-hook "bash" {})))
    (settle!)
    (start! "mutable")
    (is (nil? (call-tool tool-hook "bash" {})))
    (settle!)
    (is (not (privilege/scheduled-turn-active? state)))))

(deftest failed-delivery-cancels-reservation
  (let [{:keys [state tool-hook start!]} (attach-to-fake)
        token (privilege/reserve! state "failed" :read-only)]
    (privilege/cancel! state token)
    (start! "failed")
    (is (nil? (call-tool tool-hook "bash" {})))
    (is (not (privilege/scheduled-turn-active? state)))))

(deftest follow-ups-drained-into-a-live-run-get-their-tier
  ;; the host runs before-agent-start once per run, never for these
  (let [{:keys [state tool-hook start! follow-up! reply! settle!]} (attach-to-fake)
        bash #(call-tool tool-hook "bash" {})]
    (privilege/reserve! state "restricted" :read-only)
    (privilege/reserve! state "mutable" :mutate)
    (start! "ordinary user prompt")
    (is (nil? (bash)))
    (is (not (privilege/scheduled-turn-active? state)) "a waiting reservation is not a scheduled turn")
    (reply! 0)
    (follow-up! "restricted")
    (reply! 2)
    (is (:block (bash)))
    (follow-up! "steered by the user")
    (is (:block (bash)) "steering does not lift the tier of a task in progress")
    (reply! 0)
    (follow-up! "mutable")
    (is (nil? (bash)))
    (is (privilege/scheduled-turn-active? state))
    (reply! 0)
    (follow-up! "ordinary follow-up")
    (is (not (privilege/scheduled-turn-active? state)))
    (settle!)
    (is (empty? (:pending @state)))))

(deftest fully-blocked-batch-finishes-the-task
  (let [{:keys [state tool-hook start! follow-up! reply!]} (attach-to-fake)]
    (privilege/reserve! state "restricted" :read-only)
    (start! "restricted")
    (reply! 1)
    (is (:block (call-tool tool-hook "bash" {})))
    (follow-up! "ordinary")
    (is (nil? (call-tool tool-hook "bash" {})))))

(deftest messages-consumed-together-take-the-strictest-tier
  (doseq [batch [["mutable" "restricted" "ordinary"] ["ordinary" "restricted" "mutable"]]]
    (let [{:keys [state tool-hook start!]} (attach-to-fake)]
      (privilege/reserve! state "mutable" :mutate)
      (privilege/reserve! state "restricted" :read-only)
      (apply start! batch)
      (is (:block (call-tool tool-hook "bash" {})) (pr-str batch)))))

(deftest aborted-queue-drops-only-its-own-reservations
  (let [{:keys [state emit! start! settle!]} (attach-to-fake)]
    (start! "ordinary")
    (privilege/reserve! state "queued" :read-only)
    (emit! {:type :queue-update :steering [] :follow-up ["queued"]})
    (privilege/reserve! state "not submitted yet" :read-only)
    (settle!)
    (is (= ["queued" "not submitted yet"] (map :prompt (:pending @state))))
    (emit! {:type :queue-update :steering [] :follow-up [] :reason :aborted})
    (settle!)
    (is (= ["not submitted yet"] (map :prompt (:pending @state))))))
