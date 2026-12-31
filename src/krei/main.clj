;; SPDX-FileCopyrightText: The krei Authors
;; SPDX-License-Identifier: CC0-1.0

(ns krei.main
  "The krei command line."
  (:require [briko.cli :as cli]
            [briko.concurrent :as concurrent]
            [briko.text :as text]
            [clojure.string :as str]
            [krei.calendar :as calendar]
            [krei.config :as config]
            [krei.inventory :as inventory]
            [krei.plan :as plan]
            [krei.rules :as rules]))

(def ^:private spec
  "The command line: its commands and options, read by `parse` and listed
  by the help text. An option the spec does not name is refused: an ignored
  --dry-run would run the real sync, and a mistyped --config the default
  config."
  {:usage "krei [OPTIONS] COMMAND [REPOSITORY…]"
   :commands [{:name "rules" :desc "List the configured rules"}
              {:name "list" :desc "List the managed repositories"}
              {:name "plan" :desc "Show what each repository needs to follow its rules"}
              {:name "check" :desc "Like plan, exiting non-zero when a repository differs from a rule that is no warning"}
              {:name "sync" :desc "Commit the changes onto a branch, push it and open a pull request"}
              {:name "apply" :usage "apply DIR REPOSITORY" :desc "Write the changes of one REPOSITORY into the working tree DIR"}]
   :options [{:name :config :ref "FILE" :desc "The config file, $XDG_CONFIG_HOME/krei/config.edn by default"}
             {:name :jobs :ref "N" :default 1 :coerce #(let [n (parse-long %)] (when (and n (pos? n)) n))
              :desc "How many repositories plan, check and sync work on at once"}
             {:name :help :aliases [:h] :coerce :boolean :desc "Show this help"}]
   :notes "REPOSITORY is a repository name or a glob over host/path ids, such as github.com/metio/*. Without one, every managed repository is used."})

(def usage
  "The help text of the command line."
  (cli/help spec))

(def ^:private output-lock
  "Held while a line is printed, so lines of repositories worked on at once
  never mix."
  (Object.))

(defn- emit
  "Prints the line `s` to `stream`."
  [stream s]
  (locking output-lock
    (binding [*out* stream] (println s))))

(defn- say
  "Prints `prefix` and `parts` as one line to `stream`. The parts can name
  files and errors of a managed repository, so they are made printable:
  escape sequences removed, line breaks turned into spaces and hidden code
  points shown."
  [stream prefix parts]
  (emit stream (str prefix " " (text/printable (str/join parts)))))

(defn- ok "Reports a success." [& parts] (say *out* "[OK]" parts))
(defn- skipped "Reports work left undone." [& parts] (say *out* "[SKIP]" parts))
(defn- drift "Reports a difference from the rules." [& parts] (say *out* "[DRIFT]" parts))
(defn- warning "Reports a breach of a rule that is a warning." [& parts] (say *out* "[WARN]" parts))
(defn- error "Reports a failure on stderr." [& parts] (say *err* "[ERROR]" parts))

(defn- breach
  "Reports the violation `v` of the repository `id` at the level of its rule,
  with `parts` after it."
  [id v & parts]
  (apply (if (= :warning (:level v)) warning drift) id ": " (plan/violation v) parts))

(defn- each-repository
  "Calls `f` with every selected repository, at most `jobs` at once,
  reporting failures and going on with the next one. Returns the results
  in the order of `repositories`, :error for failed repositories."
  [jobs repositories f]
  (concurrent/map-all
   (fn [repository]
     (try
       (f repository)
       ;; any failure, a file a contributor of this repository committed or
       ;; a tool missing on this machine, is this repository's alone
       (catch Exception e
         (error (:id repository) ": " (or (ex-message e) (.getName (class e))))
         :error)))
   repositories
   {:parallelism jobs}))

(defn- plan!
  "Reports what each of `repositories` needs to follow `rules`. Returns
  :in-sync, :warning when it breaks only rules that are warnings, :drift or
  :error for each."
  [{:keys [io jobs]} config repositories rules]
  (each-repository
   jobs
   repositories
   (fn [repository]
     (let [{:keys [changes violations exempt bootstrap?]}
           (plan/locked config repository #(plan/inspect io config rules repository))]
       (when (seq exempt)
         (skipped (:id repository) ": exempt from " (str/join ", " (map name exempt))))
       (if (and (empty? changes) (empty? violations))
         (ok (:id repository) " follows its rules")
         (do (when (and bootstrap? (seq changes))
               (drift (:id repository) ": has no branch yet; sync pushes these files as the first commit of "
                      (:default-branch repository)))
             (doseq [change changes]
               (drift (:id repository) ": " (plan/describe change)))
             (doseq [v violations]
               (breach (:id repository) v))))
       (cond
         (or (seq changes) (some #(not= :warning (:level %)) violations)) :drift
         (seq violations) :warning
         :else :in-sync)))))

(defn- sync-all!
  "Proposes the changes each of `repositories` needs to follow `rules`, and
  reports what was pushed and opened. Returns the status of each, :error
  for a failed one."
  [{:keys [io jobs]} config repositories rules]
  (each-repository
   jobs
   repositories
   (fn [repository]
     (let [id (:id repository)
           {:keys [status pushed? pull-request opened? reason violations]}
           (plan/locked config repository
                        (fn []
                          (let [inspection (plan/inspect io config rules repository)]
                            (doseq [v (:violations inspection)]
                              (breach id v "; fix it by hand"))
                            (assoc (plan/sync! io config inspection) :violations (:violations inspection)))))
           by-hand (str "; open a pull request for it by hand" (when reason (str " (" reason ")")))]
       (case status
         :in-sync (ok id (if (seq violations) " needs no file changes" " follows its rules"))
         :bootstrapped (ok id ": pushed the first commit of " (:default-branch repository))
         :pushed (cond
                   pushed? (ok id ": pushed " (:branch config) by-hand)
                   reason (skipped id ": " (:branch config) " already holds these changes" by-hand)
                   :else (skipped id ": " (:branch config) " already holds these changes"))
         :proposed (cond
                     opened? (ok id ": opened " pull-request)
                     pushed? (ok id ": updated " pull-request)
                     :else (skipped id ": " pull-request " already holds these changes")))
       status))))

(defn- apply!
  "Writes the changes the one repository of `repositories` needs into the
  working tree `dir`, and reports them."
  [config repositories rules dir]
  (cond
    (nil? dir) (do (error "apply needs a working tree: krei apply DIR REPOSITORY") [:error])
    (not= 1 (count repositories)) (do (error "apply needs exactly one repository, got " (count repositories)) [:error])
    :else (each-repository
           1
           repositories
           (fn [repository]
             (let [changes (plan/apply-into! config rules repository dir)]
               (if (empty? changes)
                 (ok (:id repository) " follows its rules")
                 (doseq [change changes]
                   (ok (:id repository) ": " (plan/describe change))))
               :applied)))))

(defn- list!
  "Lists `repositories` with their default branches."
  [repositories]
  (doseq [{:keys [id default-branch]} repositories]
    (emit *out* (text/printable (str id " " default-branch))))
  [])

(defn- rules!
  "Lists `rules` with their descriptions."
  [rules]
  (doseq [{:keys [id doc]} rules]
    (emit *out* (str (text/printable (name id)) (when doc (str "  " (text/printable doc))))))
  [])

(defn- unmatched
  "The `filters` that match none of `repositories`, each reported."
  [repositories filters]
  (for [f filters
        :when (not-any? #(inventory/matches? f %) repositories)]
    (do (error "no managed repository matches " f) :error)))

(defn parse
  "{:command :args :opts} of `argv`, read by `spec`. Refuses an option the
  spec does not name, an unknown command and an option given twice."
  [argv]
  (cli/parse argv spec))

(def default-io
  "The programs krei runs: git and gh on this host, deciding from the
  process environment."
  {:git {} :gh {}})

(defn run
  "Runs the command `argv` names and returns the process exit code. `io`
  holds the options of the git calls under :git (see krei.git) and of the
  gh calls under :gh (see krei.forge), `default-io` when absent."
  ([argv] (run argv default-io))
  ([argv io]
   (try
     (let [{:keys [command args opts]} (parse argv)
           [dir filters] (if (= "apply" command) [(first args) (rest args)] [nil args])
           context {:io io :jobs (:jobs opts)}]
       (if (or (:help opts) (nil? command))
         (do (print usage) (flush) 0)
         (let [config (config/load-config (or (:config opts) (config/default-path)))
               rules (delay (rules/load-rules config))
               inventory (delay (inventory/read-inventory (:inventory config)))
               repositories (delay (inventory/select config @inventory filters))
               planned (delay (assoc config :calendar (calendar/calendar config (inventory/select config @inventory nil))))
               results (case command
                         "rules" (rules! @rules)
                         "list" (list! @repositories)
                         ("plan" "check") (plan! context @planned @repositories @rules)
                         "sync" (sync-all! context @planned @repositories @rules)
                         "apply" (apply! @planned @repositories @rules dir))
               results (concat (when (realized? repositories) (unmatched @repositories filters)) results)
               failed? (some #{:error} results)
               drifted? (and (= "check" command) (some #{:drift} results))]
           (if (or failed? drifted?) 1 0))))
     (catch clojure.lang.ExceptionInfo e
       (error (ex-message e))
       (when (cli/refusal-types (:type (ex-data e)))
         (print usage)
         (flush))
       1))))

(defn -main
  "Runs krei with the command line `argv` and exits with its code."
  [& argv]
  (System/exit (run argv)))
