;; SPDX-FileCopyrightText: The krei Authors
;; SPDX-License-Identifier: CC0-1.0

(ns krei.bootstrap-test
  "A repository whose remote holds no branch yet, as a forge creates one:
  plan and check report the files its rules create, and sync pushes them
  as the first commit of the default branch."
  (:require [babashka.fs :as fs]
            [briko.process.fake :as fake]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [krei.config :as config]
            [krei.git :as git]
            [krei.main :as main]
            [krei.plan :as plan]
            [krei.rules :as rules]
            [krei.support :as support]))

(use-fixtures :each support/with-root)

(defn- setup
  "An empty upstream, a config caching below the test's directory that
  states the license `license`, the repository record of the upstream on
  github.com, the rules license-texts and license, and `io` with a gh
  that refuses every call."
  [license]
  (let [upstream (support/empty-upstream! "aro")]
    {:upstream upstream
     :config (assoc (config/defaults) :cache (support/path "cache") :signoff true
                    :facts {"*" {:license license}})
     :repository {:id "github.com/metio/aro" :host "github.com" :path "metio/aro" :name "aro"
                  :default-branch "main" :url (:url upstream)}
     :io (assoc support/*io* :gh {:runner (fake/runner [])})
     :rules [(rules/load-rule [] :license-texts) (rules/load-rule [] :license)]}))

(defn- remote
  "Runs git on the bare clone of `upstream`."
  [{:keys [url]} & args]
  (apply support/git support/*root* "--git-dir" url args))

(def ^:private zero-bsd
  "The 0BSD text krei ships."
  (slurp (str (fs/path "resources" "krei" "rules" "license-texts" "0BSD.txt"))))

(deftest inspect-plans-the-files-of-a-repository-without-a-branch
  (let [{:keys [io config rules repository]} (setup "0BSD")
        {:keys [changes bootstrap? repository]} (plan/inspect io config rules repository)]
    (is (true? bootstrap?))
    (is (true? (:bootstrap repository)) "rules can tell by the fact :bootstrap")
    (is (= ["create LICENSE (license)" "create LICENSES/0BSD.txt (license-texts)"]
           (sort (map plan/describe changes))))
    (is (= zero-bsd (String. ^bytes (:content (first (filter #(= "LICENSE" (:path %)) changes))) "UTF-8"))
        "LICENSE copies the text license-texts writes in the same run")))

(deftest sync-pushes-the-first-commit-of-the-default-branch
  (let [{:keys [upstream io config rules repository]} (setup "0BSD")
        sync! #(plan/sync! io config (plan/inspect io config rules repository))]
    (is (= {:status :bootstrapped :pushed? true} (sync!)))
    (is (= zero-bsd (str (remote upstream "show" "main:LICENSE") "\n")))
    (is (= "main" (str/trim (remote upstream "for-each-ref" "--format=%(refname:short)" "refs/heads/")))
        "main is the only branch: there is no krei/sync to merge")
    (is (str/blank? (remote upstream "log" "-1" "--format=%P" "main")) "the commit has no parent")
    (let [message (remote upstream "log" "-1" "--format=%B" "main")]
      (is (str/starts-with? message (:message config)))
      (is (str/includes? message "Signed-off-by: krei <krei@example.org>")))
    (is (empty? (fake/calls (get-in io [:gh :runner]))) "no pull request is opened")
    (testing "the next run finds the default branch and follows its rules"
      (is (= {:status :in-sync} (sync!))))))

(deftest a-commit-of-a-failed-push-is-not-the-parent-of-the-next
  (let [{:keys [upstream io config rules repository]} (setup "0BSD")
        {:keys [dir changes]} (plan/inspect io config rules repository)]
    (rules/apply! dir changes)
    (git/commit! (:git io) dir "main" "unpushed" false (map :path changes))
    (is (= :bootstrapped (:status (plan/sync! io config (plan/inspect io config rules repository)))))
    (is (str/blank? (remote upstream "log" "-1" "--format=%P" "main")))
    (is (not (str/includes? (remote upstream "log" "--format=%s" "main") "unpushed")))))

(deftest the-push-never-replaces-a-branch-created-meanwhile
  (let [{:keys [upstream io config rules repository]} (setup "0BSD")
        inspection (plan/inspect io config rules repository)
        work (support/path "work")]
    (support/git support/*root* "clone" "--quiet" (:url upstream) work)
    (support/commit! work "by hand" {"README.md" "hello"})
    (support/git work "push" "--quiet" "origin" "HEAD:refs/heads/main")
    (is (thrown? clojure.lang.ExceptionInfo (plan/sync! io config inspection)))
    (is (= "by hand" (remote upstream "log" "-1" "--format=%s" "main")))))

(deftest a-license-krei-has-no-text-for-is-reported
  (let [{:keys [io config rules repository]} (setup "LicenseRef-Own")]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no file LICENSES/LicenseRef-Own\.txt to copy"
                          (plan/inspect io config rules repository)))))

(deftest a-remote-with-branches-but-not-the-default-one-is-an-error
  (let [{:keys [upstream io config rules repository]} (setup "0BSD")
        work (support/path "work")]
    (support/git support/*root* "clone" "--quiet" (:url upstream) work)
    (support/commit! work "other" {"README.md" "hello"})
    (support/git work "push" "--quiet" "origin" "HEAD:refs/heads/develop")
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"origin has no branch main"
                          (plan/inspect io config rules repository)))
    (is (str/blank? (remote upstream "for-each-ref" "refs/heads/main")) "nothing was pushed")))

(defn- served!
  "Writes an inventory listing the empty upstream of `context` on
  forge.invalid, which git rewrites to the bare clone, and a config
  reading it, and returns the config file. The host is no GitHub host, so
  gh never runs."
  [{:keys [upstream]}]
  (let [inventory (support/path "inventory.edn")
        config-file (support/path "config.edn")]
    (spit (support/path "gitconfig") (str "[url \"" (:url upstream) "\"]\n\tinsteadOf = forge.invalid:metio/aro\n")
          :append true)
    (spit inventory (pr-str {"forge" [{:host "forge.invalid" :path "metio/aro" :name "aro" :namespace "metio"
                                       :default-branch "main" :archived false :fork false :topics []}]}))
    (spit config-file (pr-str {:inventory inventory :cache (support/path "cache")
                               :rules [:license-texts :license] :signoff true
                               :facts {"*" {:license "0BSD"}}}))
    config-file))

(defn- cli
  "The exit code and output lines of the command line `args` with the
  config `config-file`."
  [io config-file & args]
  (let [out (java.io.StringWriter.)
        err (java.io.StringWriter.)
        exit (binding [*out* out *err* err] (main/run (concat ["--config" config-file] args) io))]
    {:exit exit :out (str/split-lines (str out)) :err (str err)}))

(deftest the-command-line-reports-and-pushes-the-first-commit
  (let [{:keys [io] :as context} (setup "0BSD")
        config-file (served! context)]
    (is (= {:exit 1
            :out ["[DRIFT] forge.invalid/metio/aro: has no branch yet; sync pushes these files as the first commit of main"
                  "[DRIFT] forge.invalid/metio/aro: create LICENSES/0BSD.txt (license-texts)"
                  "[DRIFT] forge.invalid/metio/aro: create LICENSE (license)"]
            :err ""}
           (cli io config-file "check")))
    (is (= {:exit 0 :out ["[OK] forge.invalid/metio/aro: pushed the first commit of main"] :err ""}
           (cli io config-file "sync")))
    (is (= {:exit 0 :out ["[OK] forge.invalid/metio/aro follows its rules"] :err ""}
           (cli io config-file "plan")))))
