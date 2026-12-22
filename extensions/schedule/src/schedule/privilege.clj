(ns schedule.privilege
  "Structural privilege enforcement for scheduled turns.

  Port of pi-schedule src/privilege.ts, adapted to kmet's tool surface and
  the on-tool-call hook (which carries {:block true :reason str :terminate
  bool} results straight into the loop's batch-stop rule).

  read_only is strict by default: a known-read allowlist — any tool not on
  it fails closed. kmet has no web/search or terminal tools in its core, so
  the allowlist is read plus the opt-in grep/find/ls extension tools;
  run_code and clojure_eval are deliberately excluded (arbitrary-execution
  surfaces no per-tool hook can fence). KMET_SCHEDULE_PRIVILEGE_MODE=legacy
  relaxes read_only to the core blocklist (edit/write/bash). suggest blocks
  the exec surfaces but keeps drafting tools open. Blocks set :terminate —
  a scheduled turn that has wandered off-contract into a mutating tool has
  no productive path inside the fence, so a fully-blocked batch ends the
  turn without a wasted follow-up model call (kmet's loop already honors
  the hint; a mixed batch with allowed reads still reports its findings).

  Deliveries reserve their exact prompt before submission. The tier becomes
  active when the host consumes that message (:message-start), which covers
  prompts that start a run and follow-ups drained into a live one alike;
  before-agent-start runs once per run and never sees the latter. Matching
  registered prompts, rather than trusting textual tier headers, prevents
  ordinary user prompts from selecting privileges."
  (:require [schedule.util :as util]
            [clojure.string :as str]
            [kmet.extension :as ext]
            [schedule.policy :as policy]))

(def mutate-tools
  "Core mutating tools blocked under read_only (legacy mode's blocklist)."
  #{"edit" "write" "bash"})

(def exec-surfaces
  "Arbitrary-execution surfaces blocked under suggest (drafting tools stay
  open): the shell plus the script/eval tools."
  #{"bash" "run_code" "clojure_eval"})

(def read-only-allow-tools
  "Tools allowed under tier=read_only in strict mode. Deliberately excludes
  every exec surface (run_code can shell out through babashka.process, which
  no per-tool hook covers) — unknown names fail closed."
  #{"read" "grep" "find" "ls"})

(def schedule-mutate-actions
  "schedule tool actions that persist state / trigger fires / grant trust —
  blocked under read_only and suggest (a fired read_only turn must not be
  able to persist a shell job = read_only → mutate-shell escalation).
  list/history stay allowed."
  #{"create" "cancel" "enable" "disable" "run_now" "trust"})

(def max-depth
  "Defensive ceiling for the tier stack (pi PrivilegeGuard.MAX_DEPTH)."
  16)

(def ^:private initial
  "{:stack [tier ...] :pending [reservation ...]} plus the live run's progress:
  :queue is the host's last queue snapshot, :batch? is true while messages for
  the next request are being consumed, :calls counts the latest response's tool
  calls (nil until it arrives) and :blocked how many of them were refused."
  {:stack [] :pending [] :queue #{} :batch? false :calls 0 :blocked 0})

(defn make-privilege
  "A fresh privilege state atom — created per extension load; unregistered
  hooks die with the load."
  []
  (atom initial))

(defn legacy-mode?
  "True when KMET_SCHEDULE_PRIVILEGE_MODE=legacy (read_only relaxes to the
  core-tool blocklist)."
  []
  (= "legacy" (System/getenv "KMET_SCHEDULE_PRIVILEGE_MODE")))

(defn- schedule-mutation?
  "True when the tool call is the schedule tool with a mutating action."
  [tool-name args]
  (let [action (or (get args "action") (get args :action))]
    (and (= "schedule" (str/lower-case (str tool-name)))
         (not (contains? #{:list :list-active :history} (policy/as-keyword action))))))

(defn- block
  [reason]
  {:block true :reason reason :terminate true})

(defn- strictest
  "The most restrictive of TIERS, ignoring nils (nil when none is set)."
  [& tiers]
  (first (sort-by {:read-only 0 :suggest 1 :mutate 2} (remove nil? tiers))))

(defn- message-text [{:keys [content]}]
  (if (string? content) content (str/join (keep :text content))))

(defn- consume
  "State after the host consumed user message TEXT. A scheduled prompt brings
  its reserved tier. Messages consumed together share one request, so the
  strictest tier wins. An ordinary message ends a finished scheduled task, but
  one steered into a task still in progress keeps its tier."
  [{:keys [stack pending batch? calls blocked] :as s} text]
  (let [entry (first (filter #(= text (:prompt %)) pending))
        finished? (and calls (>= blocked calls))
        carried (when (or batch? (not (or entry finished?))) (peek stack))
        tier (strictest carried (:tier entry))]
    (assoc s
           :stack (if tier [tier] [])
           :batch? true
           :pending (filterv #(not= (:token entry) (:token %)) pending))))

(defn- note-queue
  "Record the host's queue snapshot and which reservations it holds."
  [s {:keys [steering follow-up]}]
  (let [queue (set (concat steering follow-up))]
    (-> s
        (assoc :queue queue)
        (update :pending (partial mapv #(cond-> % (queue (:prompt %)) (assoc :queued? true)))))))

(defn- settle
  "State after a run settled: no active tier, and no reservation for a message
  the host dropped from its queue unconsumed (abort). Reservations still queued,
  or not yet handed to the host, stay."
  [{:keys [pending queue]}]
  (assoc initial
         :queue queue
         :pending (filterv #(or (not (:queued? %)) (queue (:prompt %))) pending)))

(defn- refusal
  "The block result for a tool call under TIER, or nil when it is allowed."
  [tier {:keys [tool-name args]}]
  (when (and tier (not= :mutate tier))
    (let [tool (str/lower-case (str tool-name))
          action (or (get args "action") (get args :action))]
      (cond
        (schedule-mutation? tool-name args)
        (block (str "[schedule] blocked schedule " action
                    ": active scheduled job is tier=" (name tier)
                    " (schedule mutations need tier=mutate; list/history are allowed)"))

        (and (= :read-only tier) (contains? mutate-tools tool))
        (block (str "[schedule] blocked " tool-name ": active scheduled job is tier=read_only"))

        ;; a schedule call that got here is list/history
        (and (= :read-only tier)
             (not (legacy-mode?))
             (not= "schedule" tool)
             (not (contains? read-only-allow-tools tool)))
        (block (str "[schedule] blocked " tool-name ": active scheduled job is tier=read_only, and "
                    tool-name " is not on the read-only allowlist (unknown tools fail closed). "
                    "Set KMET_SCHEDULE_PRIVILEGE_MODE=legacy to relax to the core-tool blocklist."))

        (and (= :suggest tier) (contains? exec-surfaces tool))
        (block (str "[schedule] blocked " tool-name ": active scheduled job is tier=suggest (no shell/exec)"))))))

(defn attach
  "Register the tool-call hook and the run-tracking listeners on API for the
  runner's privilege STATE (pi PrivilegeGuard.attach)."
  [api state]
  (ext/on-event api :message-start
                (fn [{:keys [message]} _ctx]
                  (when (= :user (:role message))
                    (swap! state consume (message-text message)))))
  (ext/on-event api :turn-start
                (fn [_event _ctx]
                  (swap! state assoc :batch? false :calls nil :blocked 0)))
  (ext/on-event api :message-end
                (fn [{:keys [message]} _ctx]
                  (when (= :assistant (:role message))
                    (swap! state assoc :calls (count (:tool-calls message)) :blocked 0))))
  (ext/on-event api :queue-update (fn [event _ctx] (swap! state note-queue event)))
  (ext/on-event api :agent-settled (fn [_event _ctx] (swap! state settle)))
  (ext/on-tool api
               (fn [op next]
                 (if-let [refused (refusal (peek (:stack @state)) op)]
                   (do (swap! state update :blocked inc) refused)
                   (next op))))
  nil)

(defn- policy-tier
  "Keyword for a tier value (keyword or string, e.g. read_only/read-only)."
  [tier]
  (if (keyword? tier) tier (policy/as-keyword tier)))

(defn enter!
  "Push TIER after a successful delivery that started an agent turn
  (multi-fire follow-ups stack). Trims oldest-first at MAX-DEPTH."
  [state tier]
  (swap! state update :stack
         (fn [stack]
           (let [stack' (if (>= (count stack) max-depth)
                          (subvec (vec stack) (- (count stack) max-depth -1))
                          (vec stack))]
             (conj stack' (policy-tier tier))))))

(defn reserve!
  "Reserve the privilege for an exact prompt before submitting it to the host."
  [state prompt tier]
  (let [token (util/uuid)]
    (swap! state update :pending conj {:token token :prompt prompt :tier (policy/as-tier tier)})
    token))

(defn cancel!
  "Remove a reservation when submission fails."
  [state token]
  (swap! state update :pending #(filterv (fn [entry] (not= token (:token entry))) %))
  nil)

(defn clear!
  "Clear the tier stack (session shutdown / unload / tests)."
  [state]
  (reset! state initial)
  nil)

(defn depth
  "Active scheduled-turn depth."
  [state]
  (count (:stack @state)))

(defn scheduled-turn-active?
  "True while a scheduled delivery is the active agent turn — gates implicit
  project trust on create (a fired turn must not be able to unlock its own
  project's gate). A reservation still waiting for its turn does not count."
  [state]
  (pos? (depth state)))
