;; SPDX-FileCopyrightText: The krei Authors
;; SPDX-License-Identifier: CC0-1.0

(ns krei.plan-test
  (:require [babashka.fs :as fs]
            [briko.process.fake :as fake]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [krei.config :as config]
            [krei.plan :as plan]
            [krei.rules :as rules]
            [krei.support :as support]))

(use-fixtures :each support/with-root)

(defn- setup
  "An upstream holding `files`, a config caching below the test's
  directory, the repository record of the upstream on `host` (example.org,
  where krei opens no pull request, when absent), the rules license and
  no-golangci, and `io` with gh answered by `gh`, a fake runner (one
  refusing every call when absent)."
  ([files] (setup files nil))
  ([files {:keys [host gh] :or {host "example.org"}}]
   (let [upstream (support/upstream! "aro" files)
         config (assoc (config/defaults) :cache (support/path "cache") :signoff true)
         repository {:id (str host "/metio/aro") :host host :path "metio/aro" :name "aro"
                     :default-branch "main" :url (:url upstream)}]
     {:upstream upstream :config config :repository repository
      :io (assoc support/*io* :gh {:runner (or gh (fake/runner []))})
      :rules [(rules/load-rule [] :license) (rules/load-rule [] :no-golangci)]})))

(defn- gh
  "A gh stand-in on a forge holding at most one pull request, which pr
  create opens at `url`."
  [url]
  (let [opened (atom nil)
        command (fn [sub] #(= ["gh" "pr" sub] (take 3 %)))]
    (fake/runner [[(command "list") (fn [_ _] {:out (str @opened "\n")})]
                  [(command "create") (fn [_ _] (reset! opened url) {:out (str "Creating pull request\n" url "\n")})]])))

(defn- argv-after
  "The value following `flag` in `argv`."
  [argv flag]
  (second (drop-while #(not= flag %) argv)))

(defn- remote-file
  "The content of `file` on `branch` of the upstream."
  [{:keys [url]} branch file]
  (support/git support/*root* "--git-dir" url "show" (str branch ":" file)))

(deftest inspect-reports-what-the-default-branch-needs
  (let [{:keys [io config rules repository]} (setup {"LICENSES/0BSD.txt" "zero" ".golangci.yml" "x"})
        {:keys [changes]} (plan/inspect io config rules repository)]
    (is (= ["create LICENSE (license)" "delete .golangci.yml (no-golangci)"]
           (map plan/describe changes)))))

(deftest apply-into-writes-the-changes-beside-local-edits
  (let [{:keys [config rules repository]} (setup {"README.md" "x"})
        dir (support/path "work")]
    (doseq [[file content] {"LICENSES/0BSD.txt" "zero" ".golangci.yml" "x" "pom.xml" "local"}]
      (fs/create-dirs (fs/parent (fs/path dir file)))
      (spit (str (fs/path dir file)) content))
    (is (= ["create LICENSE (license)" "delete .golangci.yml (no-golangci)"]
           (map plan/describe (plan/apply-into! config rules repository dir))))
    (is (= "zero" (slurp (str dir "/LICENSE"))))
    (is (not (fs/exists? (fs/path dir ".golangci.yml"))))
    (is (= "local" (slurp (str dir "/pom.xml"))))))

(deftest sync-pushes-the-branch-and-proposes-it-once
  (let [url "https://github.com/metio/aro/pull/1"
        runner (gh url)
        {:keys [upstream io config rules repository]} (setup {"LICENSES/0BSD.txt" "zero"} {:host "github.com" :gh runner})
        sync! #(plan/sync! io config (plan/inspect io config rules repository))]
    (is (= {:status :proposed :pushed? true :pull-request url :opened? true} (sync!)))
    (is (= "zero" (remote-file upstream "krei/sync" "LICENSE")))
    (is (str/includes? (support/git support/*root* "--git-dir" (:url upstream) "log" "-1" "--format=%B" "krei/sync")
                       "Signed-off-by: krei <krei@example.org>"))
    (let [create (:argv (second (fake/calls runner)))]
      (is (= ["gh" "pr" "create" "--repo" "github.com/metio/aro" "--head" "krei/sync" "--base" "main"]
             (take 9 create)))
      (is (= (:message config) (argv-after create "--title")))
      (is (= "- create LICENSE (license)" (argv-after create "--body"))))
    (testing "a second run with nothing new pushes nothing"
      (is (= {:status :proposed :pushed? false :pull-request url :opened? false} (sync!))))
    (testing "the branch follows a new default branch"
      (support/push! upstream "more" {"README.md" "hello"})
      (is (true? (:pushed? (sync!))))
      (is (= "hello" (remote-file upstream "krei/sync" "README.md"))))
    (testing "the branch moves onto a new default branch that leaves the same files"
      (support/push! upstream "same files" {"LICENSE" "other"})
      (is (true? (:pushed? (sync!))))
      (is (= (support/git support/*root* "--git-dir" (:url upstream) "rev-parse" "main")
             (support/git support/*root* "--git-dir" (:url upstream) "rev-parse" "krei/sync^"))))
    (testing "once merged the repository follows its rules"
      (support/push! upstream "merge" {"LICENSE" "zero"})
      (is (= {:status :in-sync} (sync!))))
    (is (= 1 (count (filter #(= "create" (get-in % [:argv 2])) (fake/calls runner))))
        "the pull request is opened once")))

(deftest sync-without-forge-support-only-pushes
  (let [{:keys [upstream io config rules repository]} (setup {"LICENSES/0BSD.txt" "zero"})]
    (is (= {:status :pushed :pushed? true} (plan/sync! io config (plan/inspect io config rules repository))))
    (is (= "zero" (remote-file upstream "krei/sync" "LICENSE")))
    (is (empty? (fake/calls (get-in io [:gh :runner]))) "gh is never run")))

(deftest sync-keeps-the-push-when-the-forge-fails
  (let [unauthenticated (fake/runner [[#(= "gh" (first %)) {:exit 4 :err "not logged in\nrun gh auth login\n"}]])
        {:keys [upstream io config rules repository]} (setup {"LICENSES/0BSD.txt" "zero"} {:host "github.com" :gh unauthenticated})]
    (is (= {:status :pushed :pushed? true :reason "not logged in"}
           (plan/sync! io config (plan/inspect io config rules repository))))
    (is (= "zero" (remote-file upstream "krei/sync" "LICENSE")))
    (testing "a second run still names the reason"
      (is (= {:status :pushed :pushed? false :reason "not logged in"}
             (plan/sync! io config (plan/inspect io config rules repository)))))))

(deftest inspect-starts-from-a-clean-checkout
  (let [{:keys [io config rules repository]} (setup {"LICENSES/0BSD.txt" "zero"})
        {:keys [dir]} (plan/inspect io config rules repository)]
    (spit (str dir "/LICENSE") "leftover")
    (spit (str dir "/stray.txt") "junk")
    (is (= ["create LICENSE (license)"] (map plan/describe (:changes (plan/inspect io config rules repository)))))))

(deftest sync-commits-a-planned-file-the-repository-ignores
  (let [{:keys [upstream io config repository]} (setup {".gitignore" "*.local\n" ".golangci.yml" "x"})
        rules [{:id :settings :files {"settings.local" {:text "x"}}} (rules/load-rule [] :no-golangci)]]
    (is (= :pushed (:status (plan/sync! io config (plan/inspect io config rules repository)))))
    (is (= "x" (remote-file upstream "krei/sync" "settings.local")))
    (is (str/blank? (support/git support/*root* "--git-dir" (:url upstream) "ls-tree" "--name-only" "krei/sync" ".golangci.yml"))
        "a deletion is staged as well")))
