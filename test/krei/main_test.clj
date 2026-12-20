;; SPDX-FileCopyrightText: The krei Authors
;; SPDX-License-Identifier: CC0-1.0

(ns krei.main-test
  (:require [babashka.fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [krei.main :as main]))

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
