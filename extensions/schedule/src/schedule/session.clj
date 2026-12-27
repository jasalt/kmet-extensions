(ns schedule.session
  "The id of the session this kmet instance has open.

  kmet 0.6 has no public session-id call, so this reads the process-wide
  session slot the interactive and rpc front ends re-install on every session
  move. This is the only namespace that touches that host internal. It fails
  closed: no slot (print and server modes), an unusable id or a changed host
  all answer nil, and session-scope jobs then neither fire nor get created."
  (:require [clojure.string :as str]))

(defn valid-id
  "ID when it is safe to use as a file name, else nil."
  [id]
  (when (and (string? id) (re-matches #"[A-Za-z0-9_-]{1,128}" id)) id))

(defn current
  "The open session as {:id str :file str}, or nil when it is unknown. The
  running agent's own context is masked: a job must belong to the session the
  ticker will see, not to a subagent's or a server connection's."
  []
  (try
    (let [get-session (requiring-resolve 'kmet.app.extensions.core/get-session)
          agent-context (requiring-resolve 'kmet.app.extensions.core/*agent-context*)
          session (with-bindings {agent-context nil} (get-session))]
      (when-let [id (valid-id (:id session))]
        {:id id :file (some-> (:file session) str not-empty)}))
    (catch Throwable _ nil)))

(defn await-move
  "Wait until CURRENT-FN no longer answers the session stored in PREVIOUS-FILE,
  at most TIMEOUT-MS. The interactive front end emits :session-start on another
  thread and may re-install the slot just after it. Re-opening the same session
  never changes the slot, so that wait simply runs out."
  [current-fn previous-file timeout-ms]
  (when-not (str/blank? (str previous-file))
    (loop [left (quot timeout-ms 20)]
      (let [session (current-fn)]
        (when (and (pos? left)
                   (or (nil? session) (= (str previous-file) (:file session))))
          (Thread/sleep 20)
          (recur (dec left))))))
  nil)
