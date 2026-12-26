;; SPDX-FileCopyrightText: The krei Authors
;; SPDX-License-Identifier: CC0-1.0

(ns krei.forge
  "Pull requests for the branch krei pushes, opened with the gh command
  line on GitHub hosts.

  Every call takes `opts`: :runner, the briko.process runner gh runs
  through (the local one when absent), and :timeout-ms, the deadline of one
  gh call (`timeout-ms` when absent)."
  (:require [briko.json :as json]
            [briko.process :as process]
            [briko.text :as text]
            [clojure.string :as str]))

(defn supported?
  "Whether krei can open a pull request on the host of `repository`."
  [{:keys [host]}]
  (= "github.com" host))

(def timeout-ms
  "How long one gh call may take: two minutes. Each call is one or two
  requests to the GitHub API; a stalled one becomes a forge problem for that
  repository, which leaves its branch pushed, instead of holding the whole
  run."
  120000)

(defn- gh!
  "Runs gh with `args` and returns its trimmed output. Throws a :forge
  problem whose :reason is the first line of gh's error, shown printable,
  when gh fails, overruns its deadline or cannot be started."
  [opts & args]
  (let [deadline (:timeout-ms opts timeout-ms)
        {:keys [exit out err timed-out?]}
        (process/run (into ["gh"] args) {:runner (:runner opts) :timeout-ms deadline})
        err (if timed-out? (str "gh did not finish within " deadline " ms\n" err) err)]
    (when-not (zero? exit)
      (throw (ex-info (str "gh " (first args) " " (second args) ": " (text/printable err))
                      {:krei/problem :forge :reason (text/printable (first (str/split-lines (str/trim err))))})))
    (str/trim out)))

(defn- slug
  "The host/path name gh's --repo reads for `repository`."
  [{:keys [host path]}]
  (str host "/" path))

(def list-limit
  "How many open pull requests gh lists at most. gh stops at 30 unless told
  otherwise, and the pull request of every fork whose branch has the same
  name is listed beside the repository's own."
  100)

(defn- unreadable-list
  "The :forge problem for output of gh pr list krei cannot read."
  [reason]
  (let [reason (text/printable reason)]
    (ex-info (str "gh pr list: " reason) {:krei/problem :forge :reason reason})))

(defn- own-pull-request
  "The URL of the first pull request in `out`, the JSON gh pr list printed,
  whose head branch lives in the repository itself, or nil. Throws a :forge
  problem when `out` is no JSON array."
  [out]
  (let [pull-requests (try
                        (json/parse-string out {:keys #{"url" "isCrossRepository"}})
                        (catch clojure.lang.ExceptionInfo e
                          (throw (if (json/refusal? e) (unreadable-list (ex-message e)) e))))]
    (when-not (sequential? pull-requests)
      (throw (unreadable-list "the output is no JSON array")))
    (some (fn [{:keys [url isCrossRepository]}]
            (when (and (false? isCrossRepository) (string? url) (not (str/blank? url)))
              url))
          (filter map? pull-requests))))

(defn open-pull-request
  "The URL of the open pull request from `branch` of the repository itself
  into its default branch, or nil. gh matches the name of the head branch
  alone, so a fork's pull request from a branch of the same name is listed
  too and skipped here."
  [opts {:keys [default-branch] :as repository} branch]
  (own-pull-request
   (gh! opts "pr" "list" "--repo" (slug repository) "--head" branch "--base" default-branch
        "--state" "open" "--limit" (str list-limit) "--json" "url,isCrossRepository")))

(defn ensure-pull-request!
  "The URL of the pull request from `branch` of the repository itself into
  the default branch, opened when there is none. Returns [url opened?]."
  [opts {:keys [default-branch] :as repository} branch title body]
  (if-let [url (open-pull-request opts repository branch)]
    [url false]
    [(last (str/split-lines (gh! opts "pr" "create" "--repo" (slug repository) "--head" branch
                                 "--base" default-branch "--title" title "--body" body)))
     true]))
