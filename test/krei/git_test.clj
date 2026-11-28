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
  "A matcher for git calls running `sub`."
  [sub]
  #(and (= "git" (first %)) (= sub (second %))))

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
  (let [r (runner [(subcommand? "rev-parse") {:out "abc123\n"}])
        dir (support/path "cache" "github.com" "metio" "aro")]
    (is (= "abc123" (git/checkout! {:runner r :env {}} dir repository)))
    (is (= [["git" "clone" "--quiet" "--no-checkout" "--" "github.com:metio/aro" dir]
            ["git" "checkout" "--quiet" "--force" "--detach" "origin/main"]
            ["git" "clean" "--quiet" "--force" "-d" "-x"]
            ["git" "rev-parse" "HEAD"]]
           (argvs r)))
    (let [clone (first (remove #(= "config" (second (:argv %))) (fake/calls r)))]
      (is (= (support/path "cache" "github.com" "metio") (:dir (:opts clone))) "the clone runs in the parent")
      (is (= 1048576 (:max-out-bytes (:opts clone))))
      (is (= "ssh -o BatchMode=yes" (get-in clone [:opts :extra-env "GIT_SSH_COMMAND"]))))))

(deftest checkout-fetches-an-existing-clone
  (let [r (runner)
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

(deftest publish-pushes-only-what-origin-lacks
  (let [same (runner [(subcommand? "rev-parse") (fn [argv _] {:out (if (str/ends-with? (last argv) "^{tree}") "tree\n" "base\n")})])]
    (is (false? (git/publish! {:runner same :env {}} support/*root* "krei/sync")))
    (is (not-any? #(= "push" (second %)) (argvs same))))
  (let [missing (runner [(subcommand? "rev-parse") (fn [argv _] (if (some #{"--verify"} argv) {:exit 1} {:out "x\n"}))])]
    (is (true? (git/publish! {:runner missing :env {}} support/*root* "krei/sync")))
    (is (= ["git" "push" "--quiet" "--force" "origin" "HEAD:refs/heads/krei/sync"] (last (argvs missing))))))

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
