;; SPDX-FileCopyrightText: The krei Authors
;; SPDX-License-Identifier: CC0-1.0

(ns krei.main-test
  (:require [babashka.fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]
            [krei.main :as main]
            [krei.support :as support]))

(use-fixtures :each support/with-root)

(deftest unknown-options-are-refused
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"dry-run" (main/parse ["sync" "--dry-run"])))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"cfg" (main/parse ["--cfg" "x.edn" "sync"])))
  (binding [*out* (java.io.StringWriter.) *err* (java.io.StringWriter.)]
    (is (= 1 (main/run ["--cfg" "x.edn" "list"])) "nothing runs on the default config")
    (is (= 0 (main/run ["--help"])))))

(deftest known-options-are-read-anywhere
  (is (= {:command "sync" :args [] :opts {:config "k.edn" :jobs 1}} (main/parse ["--config" "k.edn" "sync"])))
  (is (= {:command "plan" :args ["github.com/metio/*"] :opts {:config "k.edn" :jobs 4}}
         (main/parse ["plan" "github.com/metio/*" "--config" "k.edn" "--jobs" "4"]))))

(deftest invalid-command-lines-are-refused
  (doseq [argv [["sync" "--config" "a" "--config" "b"] ["sync" "--jobs" "0"] ["sync" "--jobs" "x"]
                ["sync" "--config"] ["--help=yes"] ["nonsense"]]]
    (is (thrown? clojure.lang.ExceptionInfo (main/parse argv)) (pr-str argv))))

(deftest a-refused-command-line-prints-the-usage
  (let [out (java.io.StringWriter.)
        err (java.io.StringWriter.)]
    (is (= 1 (binding [*out* out *err* err] (main/run ["nonsense"]))))
    (is (str/includes? (str err) "[ERROR] "))
    (is (str/starts-with? (str out) "Usage: krei"))))

(deftest the-help-lists-every-command-and-option
  (doseq [word ["rules" "list" "plan" "check" "sync" "apply DIR REPOSITORY" "--config FILE" "--jobs N" "-h, --help"]]
    (is (str/includes? main/usage word) word)))

(deftest one-failing-repository-does-not-stop-the-others
  (let [err (java.io.StringWriter.)
        results (binding [*err* err]
                  (#'krei.main/each-repository
                   1
                   [{:id "a"} {:id "b"} {:id "c"} {:id "d"}]
                   (fn [{:keys [id]}]
                     (case id
                       "b" (throw (RuntimeException. "EOF while reading"))
                       "d" (throw (NullPointerException.))
                       :in-sync))))]
    (is (= [:in-sync :error :in-sync :error] results))
    (is (str/includes? (str err) "[ERROR] b: EOF while reading"))
    (is (str/includes? (str err) "[ERROR] d: java.lang.NullPointerException"))))

(deftest repositories-run-at-once-keep-their-order-and-whole-lines
  (let [out (java.io.StringWriter.)
        running (atom 0)
        peak (atom 0)
        results (binding [*out* out *err* out]
                  (#'krei.main/each-repository
                   4
                   (map #(hash-map :id (str "r" %)) (range 16))
                   (fn [{:keys [id]}]
                     (swap! peak max (swap! running inc))
                     (Thread/sleep 20)
                     (#'krei.main/ok id " follows its rules")
                     (swap! running dec)
                     (if (= "r3" id) (throw (ex-info "broken" {})) id))))]
    (is (= (assoc (mapv #(str "r" %) (range 16)) 3 :error) results))
    (is (< 1 @peak 5))
    (is (every? #(re-matches #"\[(OK|ERROR)\] r\d+(: broken| follows its rules)" %) (str/split-lines (str out))))))

(deftest repository-text-is-printed-printable
  (let [out (java.io.StringWriter.)]
    (binding [*out* out] (#'krei.main/ok "evil\u001b]0;title\u0007" " x\u202Ey"))
    (is (= "[OK] evil x\\u202Ey\n" (str out)))))

(deftest an-invalid-glob-is-refused-with-an-error-line
  (let [dir (str (babashka.fs/create-temp-dir))
        inventory (str (babashka.fs/path dir "inventory.edn"))
        config (str (babashka.fs/path dir "krei.edn"))]
    (spit inventory (pr-str {"forge" [{:host "github.com" :path "metio/aro" :name "aro" :namespace "metio"
                                     :default-branch "main" :archived false :fork false :topics []}]}))
    (doseq [[content argv] [[{:inventory inventory :include ["github.com/metio/["]} ["list"]]
                            [{:inventory inventory} ["list" "metio/["]]]]
      (spit config (pr-str content))
      (let [err (java.io.StringWriter.)]
        (is (= 1 (binding [*out* (java.io.StringWriter.) *err* err]
                   (main/run (into ["--config" config] argv))))
            (pr-str content argv))
        (is (str/includes? (str err) "[ERROR] "))
        (is (str/includes? (str err) "metio/[") (str err))))))

(def ^:private in-line
  "A breto project with both commands."
  (pr-str {:commands {"ci-local" {:run ["true"]} "ci-full" {:depends ["ci-local"]}}}))

(defn- scenario!
  "A config over `repositories`, {name files}, with `settings` merged in.
  git rewrites their host forge.invalid to local bare clones. Returns a function running a krei
  command line on it: [exit-code lines]."
  [repositories settings]
  (let [inventory (support/path "inventory.edn")
        config (support/path "krei.edn")]
    (doseq [[repository files] repositories]
      (let [{:keys [url]} (support/upstream! repository files)]
        (spit (support/path "gitconfig")
              (str "[url \"" url "\"]\n\tinsteadOf = forge.invalid:metio/" repository "\n")
              :append true)))
    (spit inventory
          (pr-str {"forge" (vec (for [repository (keys repositories)]
                                 {:host "forge.invalid" :path (str "metio/" repository) :name repository :namespace "metio"
                                  :default-branch "main" :archived false :fork false :topics []}))}))
    (spit config (pr-str (merge {:inventory inventory :cache (support/path "cache") :rule-dirs []} settings)))
    (fn [& argv]
      (let [out (java.io.StringWriter.)
            exit (binding [*out* out *err* out]
                   (main/run (into ["--config" config] argv) support/*io*))]
        [exit (str/split-lines (str out))]))))

(def ^:private missing
  "forge.invalid/metio/bare: .breto.edn is no file of the repository; it has to define ci-full, ci-local (ci-commands)")

(deftest a-breach-of-a-warning-leaves-the-exit-code-alone
  (let [krei (scenario! {"bare" {"README.md" "# bare\n"} "good" {".breto.edn" in-line}}
                        {:rules [:ci-commands] :levels {:ci-commands :warning}})
        good "[OK] forge.invalid/metio/good follows its rules"]
    (is (= [0 [(str "[WARN] " missing) good]] (krei "plan")))
    (is (= [0 [(str "[WARN] " missing) good]] (krei "check")))
    (is (= [0 [(str "[WARN] " missing "; fix it by hand") "[OK] forge.invalid/metio/bare needs no file changes" good]]
           (krei "sync")))))

(deftest a-breach-of-an-error-is-drift
  (let [krei (scenario! {"bare" {"README.md" "# bare\n"}} {:rules [:ci-commands]})]
    (is (= [0 [(str "[DRIFT] " missing)]] (krei "plan")))
    (is (= [1 [(str "[DRIFT] " missing)]] (krei "check")))
    (is (= [0 [(str "[DRIFT] " missing "; fix it by hand") "[OK] forge.invalid/metio/bare needs no file changes"]]
           (krei "sync")))))

(deftest a-warning-hides-no-drift
  (let [krei (scenario! {"bare" {".golangci.yml" "{}\n"}}
                        {:rules [:no-golangci :ci-commands] :levels {:ci-commands :warning}})]
    (is (= [1 ["[DRIFT] forge.invalid/metio/bare: delete .golangci.yml (no-golangci)" (str "[WARN] " missing)]]
           (krei "check")))))

(deftest a-warning-hides-no-breach-of-an-error
  (let [krei (scenario! {"bare" {".github/workflows/verify.yml" "jobs: {}\n"}}
                        {:rules [:verify-gate :ci-commands] :levels {:ci-commands :warning}})
        [exit lines] (krei "check")]
    (is (= 1 exit))
    (is (= #{"[DRIFT] forge.invalid/metio/bare: .github/workflows/verify.yml has no job named Verify (verify-gate)"
             (str "[WARN] " missing)}
           (set lines)))))

(deftest only-the-config-exempts-from-ci-commands
  (let [krei (scenario! {"bare" {".krei.edn" "{:skip [:ci-commands] :configured-skip [:ci-commands]}"}
                         "exempt" {".krei.edn" "{:skip [] :configured-skip []}"}
                         "own" {".breto.edn" in-line ".golangci.yml" "{}\n" ".krei.edn" "{:skip [:no-golangci]}"}}
                        {:rules [:no-golangci :ci-commands]
                         :facts {"forge.invalid/metio/exempt" {:skip [:ci-commands]}}})
        exempt ["[SKIP] forge.invalid/metio/exempt: exempt from ci-commands" "[OK] forge.invalid/metio/exempt follows its rules"]]
    (is (= [1 (concat [(str "[DRIFT] " missing)] exempt
                      ["[SKIP] forge.invalid/metio/own: exempt from no-golangci" "[OK] forge.invalid/metio/own follows its rules"])]
           (krei "check")))
    (is (= [0 exempt] (krei "check" "exempt")))
    (is (= [0 ["[OK] forge.invalid/metio/exempt follows its rules"]] (krei "sync" "exempt")))))

(deftest an-invalid-level-is-one-error-line
  (let [krei (scenario! {"bare" {"README.md" "# bare\n"}} {:rules [:ci-commands] :levels {:other :warning}})]
    (is (= [1 ["[ERROR] :levels names :other, which :rules does not"]] (krei "check")))))
