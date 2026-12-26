;; SPDX-FileCopyrightText: The krei Authors
;; SPDX-License-Identifier: CC0-1.0

(ns krei.plan-test
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [briko.process.fake :as fake]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [krei.config :as config]
            [krei.git :as git]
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
    (fake/runner [[(command "list") (fn [_ _]
                                    {:out (if-let [url @opened]
                                            (str "[{\"url\":\"" url "\",\"isCrossRepository\":false}]\n")
                                            "[]\n")})]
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

(def ^:private pinned-rules
  "A rule writing baseline.yml at the configured :ci pin, and one copying the
  pin the workflows hold into warm-cache.yml."
  [{:id :baseline :when [:ci]
    :files {".github/workflows/baseline.yml" {:text "    uses: metio/ci/.github/workflows/baseline.yml@{{ci.ref}} # {{ci.version}}\n"}}}
   {:id :warm :when [:ci-pin]
    :files {".github/workflows/warm-cache.yml" {:text "    uses: metio/ci/.github/workflows/warm-cache.yml@{{ci-pin.ref}} # {{ci-pin.version}}\n"}}}])

(def ^:private old-pin "1111111111111111111111111111111111111111")
(def ^:private new-pin "2222222222222222222222222222222222222222")

(defn- pinned-config
  [config ci]
  (assoc config :facts {"*" (cond-> {:pins {:ci-pin {:uses "metio/ci" :exclude [".github/workflows/warm-cache.yml"]}}}
                              ci (assoc :ci ci))}))

(defn- content-of [changes path]
  (some #(when (= path (:path %)) (String. ^bytes (:content %) "UTF-8")) changes))

(deftest a-copied-pin-follows-a-pin-another-rule-writes-in-the-same-run
  (let [{:keys [io config repository]} (setup {".github/workflows/verify.yml" (str "      - uses: metio/ci/breto@" old-pin " # 2026.11.1\n")})
        config (pinned-config config {:ref new-pin :version "2026.12.2"})
        {:keys [changes]} (plan/inspect io config pinned-rules repository)]
    (is (= (str "    uses: metio/ci/.github/workflows/warm-cache.yml@" new-pin " # 2026.12.2\n")
           (content-of changes ".github/workflows/warm-cache.yml")))
    (testing "apply follows the same pin"
      (let [dir (support/path "work")]
        (fs/create-dirs (fs/path dir ".github" "workflows"))
        (spit (str dir "/.github/workflows/verify.yml") (str "      - uses: metio/ci/breto@" old-pin " # 2026.11.1\n"))
        (plan/apply-into! config pinned-rules repository dir)
        (is (= (str "    uses: metio/ci/.github/workflows/warm-cache.yml@" new-pin " # 2026.12.2\n")
               (slurp (str dir "/.github/workflows/warm-cache.yml"))))))))

(deftest a-copied-pin-moves-when-the-workflows-move-and-only-then
  (let [{:keys [upstream io config repository]}
        (setup {".github/workflows/verify.yml" (str "      - uses: metio/ci/breto@" old-pin " # 2026.11.1\n")
                ".github/workflows/warm-cache.yml" (str "    uses: metio/ci/.github/workflows/warm-cache.yml@" old-pin " # 2026.11.1\n")})
        config (pinned-config config nil)]
    (is (empty? (:changes (plan/inspect io config pinned-rules repository))) "in line with the workflows")
    (support/push! upstream "bump" {".github/workflows/verify.yml" (str "      - uses: metio/ci/breto@" new-pin " # 2026.12.2\n")})
    (is (= [["update .github/workflows/warm-cache.yml (warm)"]
            (str "    uses: metio/ci/.github/workflows/warm-cache.yml@" new-pin " # 2026.12.2\n")]
           (let [{:keys [changes]} (plan/inspect io config pinned-rules repository)]
             [(mapv plan/describe changes) (content-of changes ".github/workflows/warm-cache.yml")])))))

(deftest no-pin-in-the-workflows-writes-no-copy
  (let [{:keys [io config repository]} (setup {".github/workflows/verify.yml" "      - uses: metio/ci/breto@main\n"})]
    (is (empty? (:changes (plan/inspect io (pinned-config config nil) pinned-rules repository))))))

(defn- hold-lock!
  "A bb process holding the lock file `file` until its stdin closes, started
  once it holds it."
  [file]
  (let [p (process/process {:in :pipe :out :pipe :err :inherit}
                           "bb" "-e"
                           (str "(import (java.nio.channels FileChannel) (java.nio.file StandardOpenOption OpenOption))"
                                "(let [c (FileChannel/open (babashka.fs/path " (pr-str file) ")"
                                "        (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE]))]"
                                "  (.lock c) (println \"locked\") (flush) (slurp *in*) (.close c))"))]
    (is (= "locked" (.readLine (io/reader (:out p)))))
    p))

(deftest a-clone-another-process-works-on-is-left-alone
  (let [{:keys [upstream io config rules repository]} (setup {"LICENSES/0BSD.txt" "zero"})
        dir (git/cache-dir (:cache config) repository)
        _ (fs/create-dirs (fs/parent dir))
        holder (hold-lock! (str dir ".lock"))]
    (try
      (let [e (try (plan/locked config repository #(plan/sync! io config (plan/inspect io config rules repository)))
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (= :repository (:krei/problem (ex-data e))))
        (is (str/includes? (ex-message e) "in use")))
      (is (not (fs/exists? dir)) "the clone was never touched")
      (finally (.close (:in holder)) @holder))
    (is (= {:status :pushed :pushed? true}
           (plan/locked config repository #(plan/sync! io config (plan/inspect io config rules repository)))))
    (is (= "zero" (remote-file upstream "krei/sync" "LICENSE")))))

(deftest a-clone-is-locked-against-jobs-of-the-same-run
  (let [{:keys [config repository]} (setup {"README.md" "x"})
        inner (try (plan/locked config repository #(plan/locked config repository (constantly :ran)))
                   (catch clojure.lang.ExceptionInfo e e))]
    (is (= :repository (:krei/problem (ex-data inner))))
    (is (= :ran (plan/locked config repository (constantly :ran))) "the lock is released")))
