;; SPDX-FileCopyrightText: The krei Authors
;; SPDX-License-Identifier: CC0-1.0

(ns krei.git-test
  (:require [babashka.fs :as fs]
            [briko.process.fake :as fake]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [krei.git :as git]
            [krei.support :as support]))

(use-fixtures :each support/with-root)

(defn- subcommand?
  "A matcher for git calls running `sub`, directly or after `-C dir` as
  briko.git's queries do."
  [sub]
  #(and (= "git" (first %))
        (= sub (if (= "-C" (second %)) (nth % 3 nil) (second %)))))

(def ^:private head-id "1111111111111111111111111111111111111111")
(def ^:private tree-id "2222222222222222222222222222222222222222")
(def ^:private base-id "3333333333333333333333333333333333333333")

(defn- runner
  "A fake runner answering git with `rules` first. briko.git's lookup of
  core.sshCommand finds none, and any other git call succeeds silently."
  [& rules]
  (fake/runner (concat rules [[(subcommand? "config") {:exit 1}]
                              [#(= "git" (first %)) {}]])))

(defn- argvs
  "The argv of every call `r` was handed but the core.sshCommand lookups."
  [r]
  (->> (fake/calls r)
       (map :argv)
       (remove #(= "config" (second %)))
       vec))

(def ^:private repository
  {:host "github.com" :path "metio/aro" :default-branch "main"})

(deftest checkout-clones-on-first-use
  (let [r (runner [(subcommand? "rev-parse") {:out (str head-id "\n")}])
        dir (support/path "cache" "github.com" "metio" "aro")]
    (is (= head-id (git/checkout! {:runner r :env {}} dir repository)))
    (is (= [["git" "clone" "--quiet" "--no-checkout" "--" "github.com:metio/aro" dir]
            ["git" "-C" dir "rev-parse" "--verify" "--quiet" "--end-of-options" "refs/remotes/origin/main"]
            ["git" "checkout" "--quiet" "--force" "--detach" "origin/main"]
            ["git" "clean" "--quiet" "--force" "-d" "-x"]
            ["git" "-C" dir "rev-parse" "--verify" "--quiet" "--end-of-options" "HEAD"]]
           (argvs r)))
    (let [clone (first (remove #(= "config" (second (:argv %))) (fake/calls r)))]
      (is (= (support/path "cache" "github.com" "metio") (:dir (:opts clone))) "the clone runs in the parent")
      (is (= 1048576 (:max-out-bytes (:opts clone))))
      (is (= "ssh -o BatchMode=yes" (get-in clone [:opts :extra-env "GIT_SSH_COMMAND"]))))))

(deftest cache-dirs-stay-inside-the-cache
  (is (= (str (fs/path "/c" "github.com" "metio" "aro")) (git/cache-dir "/c" repository)))
  (doseq [record [{:host "github.com" :path "metio/../../../../Users/x/git/y"}
                  {:host ".." :path "../elsewhere"}
                  {:host "github.com" :path "/etc"}
                  {:host "github.com/../.." :path "x"}
                  {:host "a/b" :path "x"}
                  {:host "github.com" :path "metio/a\u0000b"}]]
    (let [e (try (git/cache-dir "/c" record) nil (catch clojure.lang.ExceptionInfo e e))]
      (is (= :repository (:krei/problem (ex-data e))) (pr-str record)))))

(deftest checkout-fetches-an-existing-clone
  (let [r (runner [(subcommand? "rev-parse") {:out (str head-id "\n")}])
        dir (support/path "aro")]
    (fs/create-dirs (fs/path dir ".git"))
    (git/checkout! {:runner r :env {}} dir repository)
    (is (= ["git" "fetch" "--quiet" "--prune" "origin"] (first (argvs r))))))

(deftest clone-urls-name-a-remote
  (is (= "github.com:metio/aro" (git/clone-url {} repository)))
  (is (= "https://example.org/aro.git" (git/clone-url {} (assoc repository :url "https://example.org/aro.git"))))
  (testing "a local path only with :allow-local?"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"local path"
                          (git/clone-url {} (assoc repository :url "/srv/aro.git"))))
    (is (= "/srv/aro.git" (git/clone-url {:allow-local? true} (assoc repository :url "/srv/aro.git")))))
  (testing "a URL running a remote helper"
    (is (thrown? clojure.lang.ExceptionInfo
                 (git/clone-url {} (assoc repository :url "ext::sh -c touch% /tmp/pwned")))))
  (testing "a path git would read as an option"
    (is (thrown? clojure.lang.ExceptionInfo (git/clone-url {} (assoc repository :path "-oProxyCommand=x"))))))

(deftest commit-stages-the-planned-paths-onto-the-branch
  (let [r (runner)]
    (git/commit! {:runner r :env {}} support/*root* "krei/sync" "subject" true ["LICENSE" "-odd"])
    (is (= [["git" "checkout" "--quiet" "-B" "krei/sync"]
            ["git" "add" "--all" "--force" "--" "LICENSE" "-odd"]
            ["git" "commit" "--quiet" "--message" "subject" "--signoff"]]
           (argvs r)))))

(deftest a-branch-read-as-an-option-is-refused
  (let [r (runner)]
    (is (thrown? clojure.lang.ExceptionInfo
                 (git/commit! {:runner r :env {}} support/*root* "--upload-pack=x" "m" false ["a"])))
    (is (= [] (argvs r)) "nothing ran")))

(defn- answer
  "The fake answer of rev-parse for the revision ending argv: `remote` for
  origin's branch, the same ids for HEAD."
  [remote]
  (fn [argv _]
    (let [spec (last argv)]
      (if (and (str/starts-with? spec "refs/remotes/origin/") (nil? remote))
        {:exit 1}
        {:out (str (if (str/ends-with? spec "^{tree}") tree-id base-id) "\n")}))))

(deftest publish-pushes-only-what-origin-lacks
  (let [same (runner [(subcommand? "rev-parse") (answer :same)])]
    (is (false? (git/publish! {:runner same :env {}} support/*root* "krei/sync")))
    (is (not-any? #(= "push" (second %)) (argvs same)))
    (is (some #(= ["git" "-C" support/*root* "rev-parse" "--verify" "--quiet" "--end-of-options"
                   "refs/remotes/origin/krei/sync^{tree}"] %)
              (argvs same))
        "the revision follows --end-of-options"))
  (let [missing (runner [(subcommand? "rev-parse") (answer nil)])]
    (is (true? (git/publish! {:runner missing :env {}} support/*root* "krei/sync")))
    (is (= ["git" "push" "--quiet" "--force" "origin" "HEAD:refs/heads/krei/sync"] (last (argvs missing))))))

(deftest a-failing-lookup-is-not-read-as-a-missing-branch
  (let [r (runner [(subcommand? "rev-parse") {:exit 128 :err "fatal: bad object\n"}])]
    (is (= :briko.git/failed
           (:type (ex-data (try (git/publish! {:runner r :env {}} support/*root* "krei/sync") nil
                                (catch clojure.lang.ExceptionInfo e e))))))
    (is (not-any? #(= "push" (second %)) (argvs r)) "nothing was pushed")))

(deftest a-checkout-without-head-is-refused
  (let [r (runner [#(= "refs/remotes/origin/main" (last %)) {:out (str head-id "\n")}]
                  [(subcommand? "rev-parse") {:exit 1}])
        dir (support/path "aro")]
    (fs/create-dirs (fs/path dir ".git"))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"has no HEAD"
                          (git/checkout! {:runner r :env {}} dir repository)))))

(deftest a-failing-git-names-its-subcommand
  (let [r (runner [(subcommand? "fetch") {:exit 128 :err "fatal: could not read from remote\n"}])
        dir (support/path "aro")]
    (fs/create-dirs (fs/path dir ".git"))
    (let [e (try (git/checkout! {:runner r :env {}} dir repository) nil
                 (catch clojure.lang.ExceptionInfo e e))]
      (is (= :briko.git/failed (:type (ex-data e))))
      (is (= "git fetch failed with exit 128: fatal: could not read from remote" (ex-message e))))))

(deftest real-git-sees-the-environment-krei-adds
  (let [opts (assoc-in (:git support/*io*) [:extra-env "GIT_AUTHOR_NAME"] "Ada")]
    (is (re-find #"^Ada " (git/git! opts support/*root* "var" "GIT_AUTHOR_IDENT")))
    (is (= "e69de29bb2d1d6434b8b29ae775ad8c2e48c5391" (git/git! opts support/*root* "hash-object" "--stdin"))
        "the hash of no bytes: git reads end of file at once instead of waiting")))
