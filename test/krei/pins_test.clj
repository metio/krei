;; SPDX-FileCopyrightText: The krei Authors
;; SPDX-License-Identifier: CC0-1.0

(ns krei.pins-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [krei.facts :as facts]
            [krei.pins :as pins]
            [krei.support :as support]))

(use-fixtures :each support/with-root)

(def old-sha "1111111111111111111111111111111111111111")
(def new-sha "2222222222222222222222222222222222222222")
(def other-sha "3333333333333333333333333333333333333333")

(def spec {:uses "metio/ci" :exclude [".github/workflows/warm-cache.yml"]})

(defn- workflows!
  "Writes `files`, {name content}, below .github/workflows of the test's
  directory."
  [files]
  (fs/create-dirs (support/path ".github" "workflows"))
  (doseq [[file content] files]
    (spit (support/path ".github" "workflows" file) content)))

(defn- read-pin
  ([] (read-pin spec nil))
  ([s] (read-pin s nil))
  ([s changes] (pins/pin :ci-pin s (pins/view support/*root* changes))))

(deftest versions-compare-number-by-number
  (is (= [2026 12 1220427] (pins/version "2026.12.1220427")))
  (is (= [1 4 0] (pins/version "v1.4.0")))
  (is (nil? (pins/version "metio/ci#94")))
  (is (nil? (pins/version "main")))
  (is (nil? (pins/version nil))))

(deftest the-newest-release-among-the-workflows-is-the-pin
  (workflows! {"verify.yml" (str "jobs:\n  a:\n    steps:\n      - uses: metio/ci/breto@" old-sha " # 2026.12.1220427\n"
                                 "      - uses: metio/ci/leaks@" new-sha " # 2026.12.2205642\n")
               "baseline.yml" (str "jobs:\n  b:\n    uses: metio/ci/.github/workflows/baseline.yml@" old-sha " # 2026.12.1220427\n")})
  (is (= {:ref new-sha :version "2026.12.2205642"} (read-pin)))
  (testing "a later day compares as a larger third number"
    (workflows! {"verify.yml" (str "    uses: metio/ci/breto@" old-sha " # 2026.11.29225659\n")
                 "baseline.yml" (str "    uses: metio/ci/breto@" new-sha " # 2026.12.1220427\n")})
    (is (= {:ref new-sha :version "2026.12.1220427"} (read-pin)))))

(deftest the-excluded-file-never-pins-itself
  (workflows! {"verify.yml" (str "      - uses: metio/ci/breto@" old-sha " # 2026.11.29225659\n")
               "warm-cache.yml" (str "    uses: metio/ci/.github/workflows/warm-cache.yml@" new-sha " # 2026.12.1220427\n")})
  (is (= {:ref old-sha :version "2026.11.29225659"} (read-pin)))
  (testing "without the exclusion it counts like any other workflow"
    (is (= new-sha (:ref (read-pin {:uses "metio/ci"}))))))

(deftest only-a-full-commit-with-a-release-is-copied
  (testing "a branch, a tag and a short commit are never copied"
    (workflows! {"verify.yml" (str "      - uses: metio/ci/breto@main # 2027.1.1\n"
                                   "      - uses: metio/ci/leaks@2027.1.1\n"
                                   "      - uses: metio/ci/dco@2222222 # 2027.1.1\n"
                                   "      - uses: metio/ci/policy@" (apply str (repeat 40 "A")) " # 2027.1.1\n")})
    (is (nil? (read-pin))))
  (testing "a commit whose comment names no release does not count"
    (workflows! {"verify.yml" (str "      - uses: metio/ci/breto@" old-sha " # 2026.11.29225659\n"
                                   "    uses: metio/ci/.github/workflows/golang.yml@" new-sha " # metio/ci#94\n"
                                   "      - uses: metio/ci/leaks@" other-sha "\n")})
    (is (= {:ref old-sha :version "2026.11.29225659"} (read-pin))))
  (testing "a full commit beside a newer branch pin still wins"
    (workflows! {"verify.yml" (str "      - uses: metio/ci/breto@" old-sha " # 2026.11.29225659\n"
                                   "      - uses: metio/ci/leaks@main # 2099.1.1\n")})
    (is (= old-sha (:ref (read-pin))))))

(deftest two-commits-for-the-newest-release-are-a-problem
  (workflows! {"verify.yml" (str "      - uses: metio/ci/breto@" old-sha " # 2026.12.1220427\n")
               "baseline.yml" (str "    uses: metio/ci/.github/workflows/baseline.yml@" new-sha " # 2026.12.1220427\n")})
  (let [e (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no single commit" (read-pin)))]
    (is (= :fact (:krei/problem (ex-data e)))))
  (testing "two commits under an older release do not matter"
    (workflows! {"verify.yml" (str "      - uses: metio/ci/breto@" old-sha " # 2026.11.1\n")
                 "baseline.yml" (str "    uses: metio/ci/.github/workflows/baseline.yml@" new-sha " # 2026.11.1\n")
                 "leaks.yml" (str "      - uses: metio/ci/leaks@" other-sha " # 2026.12.1\n")})
    (is (= other-sha (:ref (read-pin))))))

(deftest only-uses-lines-of-the-named-repository-count
  (workflows! {"verify.yml" (str "      - uses: metio/ci-tools/x@" new-sha " # 2099.1.1\n"
                                 "      # uses: metio/ci/breto@" other-sha " # 2099.1.1\n"
                                 "      - run: echo uses: metio/ci/breto@" other-sha " # 2099.1.1\n"
                                 "      - uses: other/metio/ci@" other-sha " # 2099.1.1\n"
                                 "      - uses: \"metio/ci/breto@" old-sha "\" # 2026.12.1220427 dies on a large diff\n")})
  (is (= {:ref old-sha :version "2026.12.1220427"} (read-pin)))
  (testing "the repository itself, without a path, is an action too"
    (workflows! {"verify.yml" (str "      - uses: metio/ci@" new-sha " # 2026.12.1\n")})
    (is (= new-sha (:ref (read-pin)))))
  (testing "a line ending in CRLF reads like any other"
    (workflows! {"verify.yml" (str "      - uses: metio/ci/breto@" new-sha " # 2026.12.1\r\n"
                                   "      - uses: metio/ci/leaks@" old-sha "\r\n")})
    (is (= new-sha (:ref (read-pin))))))

(deftest no-pin-reads-as-none
  (is (nil? (read-pin)) "a repository without workflows")
  (workflows! {"verify.yml" "jobs: {}\n"})
  (is (nil? (read-pin)))
  (is (= {} (pins/pins {:ci-pin spec} (pins/view support/*root* nil)))))

(deftest a-linked-workflow-is-never-read
  (let [outside (support/path "outside.yml")]
    (spit outside (str "      - uses: metio/ci/breto@" new-sha " # 2026.12.1\n"))
    (fs/create-dirs (support/path ".github" "workflows"))
    (fs/create-sym-link (support/path ".github" "workflows" "verify.yml") outside)
    (is (nil? (read-pin)))))

(deftest a-huge-workflow-is-a-problem
  (workflows! {"verify.yml" (apply str (repeat (inc pins/max-file-bytes) "x"))})
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"larger than" (read-pin))))

(deftest a-workflow-too-large-to-read-is-a-problem
  (workflows! {})
  (with-open [f (java.io.RandomAccessFile. (str (support/path ".github" "workflows" "verify.yml")) "rw")]
    (.setLength f (+ 2 (long Integer/MAX_VALUE))))
  (let [e (try (read-pin) nil (catch Throwable e e))]
    (is (instance? clojure.lang.ExceptionInfo e))
    (is (= :fact (:krei/problem (ex-data e))))))

(deftest a-spec-names-an-owner-and-repository
  (doseq [bad [{} {:uses "metio"} {:uses "metio/ci/breto"} {:uses "metio/ci@x"} {:uses :metio/ci}]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"needs :uses" (read-pin bad)) (pr-str bad)))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no list of globs" (read-pin {:uses "metio/ci" :files ".github/*.yml"})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no list of globs" (read-pin {:uses "metio/ci" :exclude [:a]})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no map" (read-pin "metio/ci")))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no map of facts" (pins/pins [:ci-pin spec] (pins/view support/*root* nil)))))

(deftest files-select-what-is-read
  (fs/create-dirs (support/path ".github" "actions" "build"))
  (spit (support/path ".github" "actions" "build" "action.yml") (str "    - uses: actions/checkout@" new-sha " # v4.2.0\n"))
  (workflows! {"verify.yml" (str "      - uses: actions/checkout@" old-sha " # v4.10.0\n")})
  (is (= {:ref new-sha :version "v4.2.0"} (read-pin {:uses "actions/checkout" :files [".github/actions/*/action.yml"]})))
  (is (= {:ref old-sha :version "v4.10.0"} (read-pin {:uses "actions/checkout" :files [".github/**.yml"]}))))

(deftest the-view-reads-the-files-as-the-changes-leave-them
  (workflows! {"verify.yml" (str "      - uses: metio/ci/breto@" old-sha " # 2026.11.1\n")
               "gone.yml" (str "      - uses: metio/ci/breto@" other-sha " # 2026.12.9\n")})
  (let [changes [{:path ".github/workflows/baseline.yml" :action :create
                  :content (.getBytes (str "    uses: metio/ci/x.yml@" new-sha " # 2026.12.1\n") "UTF-8")}
                 {:path ".github/workflows/gone.yml" :action :delete :content :absent}]]
    (is (= other-sha (:ref (read-pin))))
    (is (= {:ref new-sha :version "2026.12.1"} (read-pin spec changes)))))

(deftest facts-carry-the-pins-their-specs-find
  (let [repository {:id "github.com/metio/aro" :name "aro"}
        fallback {:ref other-sha :version "2026.1.1"}
        config {:facts {"*" {:pins {:ci-pin spec} :ci-pin fallback}}}]
    (testing "a spec that finds nothing keeps what the config sets"
      (is (= fallback (:ci-pin (facts/facts config repository support/*root*))))
      (is (nil? (:ci-pin (facts/facts {:facts {"*" {:pins {:ci-pin spec}}}} repository support/*root*)))))
    (testing "a pin found in the workflows replaces it"
      (workflows! {"verify.yml" (str "      - uses: metio/ci/breto@" new-sha " # 2026.12.1\n")})
      (is (= {:ref new-sha :version "2026.12.1"} (:ci-pin (facts/facts config repository support/*root*)))))
    (testing "the repository may name its own spec"
      (spit (support/path ".krei.edn") "{:pins {:ci-pin {:uses \"metio/other\"}}}")
      (is (= fallback (:ci-pin (facts/facts config repository support/*root*)))))))

(deftest at-least-is-the-oldest-release-the-fact-names
  (let [floor {:ref other-sha :version "2026.12.1220427"}
        with-floor (assoc spec :at-least floor)]
    (testing "older pins in the workflows give the floor"
      (workflows! {"verify.yml" (str "      - uses: metio/ci/breto@" old-sha " # 2026.11.29225659\n")})
      (is (= floor (read-pin with-floor))))
    (testing "no pin at all gives the floor"
      (workflows! {"verify.yml" "jobs: {}\n"})
      (is (= floor (read-pin with-floor))))
    (testing "a newer pin in the workflows wins"
      (workflows! {"verify.yml" (str "      - uses: metio/ci/breto@" new-sha " # 2026.12.2205642\n")})
      (is (= {:ref new-sha :version "2026.12.2205642"} (read-pin with-floor))))
    (testing "the floor's release at another commit is a problem"
      (workflows! {"verify.yml" (str "      - uses: metio/ci/breto@" new-sha " # 2026.12.1220427\n")})
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"the :at-least of ci-pin" (read-pin with-floor))))
    (testing "the floor itself is a release at a full commit"
      (doseq [bad [{:ref "4c9199e" :version "2026.12.1220427"}
                   {:ref other-sha :version "main"}
                   {:ref other-sha}
                   "2026.12.1220427"]]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"needs a :ref of 40 hex digits"
                              (read-pin (assoc spec :at-least bad)))
            (pr-str bad))))))
