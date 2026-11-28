;; SPDX-FileCopyrightText: The krei Authors
;; SPDX-License-Identifier: CC0-1.0

(ns krei.forge-test
  (:require [briko.process.fake :as fake]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [krei.forge :as forge]))

(def ^:private repository
  {:host "github.com" :path "metio/aro" :default-branch "main"})

(defn- problem
  "The ex-info `f` throws, or nil."
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e e)))

(deftest only-github-hosts-are-supported
  (is (forge/supported? repository))
  (is (not (forge/supported? (assoc repository :host "gitlab.com")))))

(deftest an-open-pull-request-is-reused
  (let [runner (fake/runner [[#(= "gh" (first %)) {:out "https://github.com/metio/aro/pull/7\n"}]])]
    (is (= ["https://github.com/metio/aro/pull/7" false]
           (forge/ensure-pull-request! {:runner runner} repository "krei/sync" "title" "body")))
    (is (= [["gh" "pr" "list" "--repo" "github.com/metio/aro" "--head" "krei/sync" "--state" "open"
             "--json" "url" "--jq" ".[0].url // empty"]]
           (map :argv (fake/calls runner))))
    (is (= forge/timeout-ms (:timeout-ms (:opts (first (fake/calls runner))))))))

(deftest a-missing-pull-request-is-opened
  (let [runner (fake/runner [[#(= "list" (nth % 2)) {:out "\n"}]
                             [#(= "create" (nth % 2)) {:out "Creating pull request\nhttps://github.com/metio/aro/pull/8\n"}]])]
    (is (= ["https://github.com/metio/aro/pull/8" true]
           (forge/ensure-pull-request! {:runner runner} repository "krei/sync" "title" "a body\nwith lines")))
    (is (= ["gh" "pr" "create" "--repo" "github.com/metio/aro" "--head" "krei/sync" "--base" "main"
            "--title" "title" "--body" "a body\nwith lines"]
           (:argv (second (fake/calls runner)))))))

(deftest a-failing-gh-is-a-forge-problem-with-the-first-line-of-its-error
  (let [runner (fake/runner [[#(= "gh" (first %)) {:exit 4 :err "gh: not logged in\nrun gh auth login\n"}]])
        e (problem #(forge/open-pull-request {:runner runner} repository "krei/sync"))]
    (is (= :forge (:krei/problem (ex-data e))))
    (is (= "gh: not logged in" (:reason (ex-data e))))
    (is (= "gh pr list: gh: not logged in run gh auth login" (ex-message e))
        "the message names the subcommand, not the title or body, on one line")))

(deftest gh-output-is-shown-printable
  (let [runner (fake/runner [[#(= "gh" (first %)) {:exit 1 :err "\u001b[2Jbad​token\n"}]])
        e (problem #(forge/open-pull-request {:runner runner} repository "krei/sync"))]
    (is (= "bad\\u200Btoken" (:reason (ex-data e))))
    (is (not (str/includes? (ex-message e) "\u001b")))))

(deftest a-gh-that-overruns-its-deadline-is-a-forge-problem
  (let [runner (fake/runner [[#(= "gh" (first %)) (fake/timed-out)]])
        e (problem #(forge/open-pull-request {:runner runner :timeout-ms 300} repository "krei/sync"))]
    (is (= :forge (:krei/problem (ex-data e))))
    (is (= "gh did not finish within 300 ms" (:reason (ex-data e))))
    (is (= 300 (:timeout-ms (:opts (first (fake/calls runner))))))))

(deftest a-missing-gh-is-a-forge-problem
  (let [runner (fake/runner [[#(= "gh" (first %)) (fake/not-launched)]])
        e (problem #(forge/open-pull-request {:runner runner} repository "krei/sync"))]
    (is (= :forge (:krei/problem (ex-data e))))
    (is (str/starts-with? (:reason (ex-data e)) "could not run the program"))))
