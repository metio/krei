;; SPDX-FileCopyrightText: The krei Authors
;; SPDX-License-Identifier: CC0-1.0

(ns krei.plan
  "Comparing one repository with its rules, and proposing the difference
  as a pull request."
  (:require [clojure.string :as str]
            [krei.facts :as facts]
            [krei.forge :as forge]
            [krei.git :as git]
            [krei.rules :as rules]))

(defn settle
  "[facts changes] for `rules` on the checkout at `dir`. The pins of facts
  are read again from the files as the changes leave them, and the changes
  follow the facts once more when that moves a pin, so a file that copies a
  pin agrees with a pin another rule writes in the same run."
  [config rules repository dir]
  (let [before (facts/facts config repository dir)
        changes (rules/changes rules dir before)
        after (facts/facts config repository dir changes)]
    (if (= before after)
      [before changes]
      [after (rules/changes rules dir after)])))

(defn locked
  "Calls `f` while holding the lock of the cache clone of `repository`,
  and returns what it returns. Everything that checks out, inspects or
  syncs that clone runs inside it, so no other run resets the clone between
  the changes written and their commit."
  [config repository f]
  (git/with-clone-lock (git/cache-dir (:cache config) repository) f))

(defn inspect
  "The changes `repository` needs for `rules` to hold on its default branch:
  {:repository :dir :changes :violations :exempt :bootstrap?}. :exempt lists
  the ids of the rules the repository skips. :bootstrap? is true
  when the remote holds no branch yet, so the changes start the default
  branch, and the repository then carries the fact :bootstrap. `io` holds
  the options of the git calls under :git (see krei.git)."
  [io config rules repository]
  (let [dir (git/cache-dir (:cache config) repository)
        bootstrap? (nil? (git/checkout! (:git io) dir repository))
        repository (cond-> repository bootstrap? (assoc :bootstrap true))
        [facts changes] (settle config rules repository dir)]
    {:repository repository
     :dir dir
     :changes changes
     :violations (rules/violations rules dir facts changes)
     :exempt (mapv :id (filter #(rules/exempt? % facts) rules))
     :bootstrap? bootstrap?}))

(defn apply-into!
  "Writes the changes `repository` needs for `rules` into the working tree at
  `dir`, reading the facts from that tree, and returns them. The tree keeps
  whatever else it holds, so rule output and changes of its own land together."
  [config rules repository dir]
  (let [[_ changes] (settle config rules repository dir)]
    (rules/apply! dir changes)
    changes))

(defn violation
  "The line reporting the violation of a rule."
  [{:keys [rule message]}]
  (str message " (" (name rule) ")"))

(defn describe
  "The line describing a planned change."
  [{:keys [action path rule]}]
  (str (name action) " " path " (" (name rule) ")"))

(defn- body
  "The pull request body listing `changes`."
  [changes]
  (str/join "\n" (map #(str "- " (describe %)) changes)))

(defn sync!
  "Commits the changes of `inspection` onto the krei branch, pushes it, and
  opens a pull request for it where the host supports one. Returns
  {:status :pushed?, :pull-request, :opened?}; :status is :in-sync when there
  is nothing to change, :pushed without a pull request, with the forge's
  :reason when opening one failed, and :bootstrapped when the changes became
  the first commit of a default branch that did not exist yet: no merge
  queue or pull request has a base to start from there. `io` holds the
  options of the git calls under :git (see krei.git) and of the gh calls
  under :gh (see krei.forge)."
  [io {:keys [branch message signoff]} {:keys [repository dir changes bootstrap?]}]
  (cond
    (empty? changes)
    {:status :in-sync}

    bootstrap?
    (let [default-branch (:default-branch repository)]
      (rules/apply! dir changes)
      (git/commit! (:git io) dir default-branch (str message "\n\n" (body changes)) signoff (map :path changes))
      {:status :bootstrapped :pushed? (git/publish-first! (:git io) dir default-branch)})

    :else
    (do (rules/apply! dir changes)
        (git/commit! (:git io) dir branch (str message "\n\n" (body changes)) signoff (map :path changes))
        (let [pushed? (git/publish! (:git io) dir branch)]
          (if (forge/supported? repository)
            (try
              (let [[url opened?] (forge/ensure-pull-request! (:gh io) repository branch message (body changes))]
                {:status :proposed :pushed? pushed? :pull-request url :opened? opened?})
              (catch clojure.lang.ExceptionInfo e
                (if (= :forge (:krei/problem (ex-data e)))
                  {:status :pushed :pushed? pushed? :reason (:reason (ex-data e))}
                  (throw e))))
            {:status :pushed :pushed? pushed?})))))
