;; SPDX-FileCopyrightText: The krei Authors
;; SPDX-License-Identifier: CC0-1.0

(ns krei.facts-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [krei.facts :as facts]
            [krei.support :as support]))

(use-fixtures :each support/with-root)

(deftest detect-reads-the-only-license
  (fs/create-dirs (support/path "LICENSES"))
  (spit (support/path "LICENSES" "0BSD.txt") "text")
  (is (= {:licenses ["0BSD"]} (facts/detect support/*root*)))
  (testing "several licenses leave the fact unset"
    (spit (support/path "LICENSES" "MIT.txt") "text")
    (is (= {:licenses ["0BSD" "MIT"]} (facts/detect support/*root*)))))

(deftest detect-matches-marker-globs
  (fs/create-dirs (support/path "charts" "app"))
  (spit (support/path "charts" "app" "Chart.yaml") "name: app")
  (spit (support/path ".breto.edn") "{}")
  (is (= {:helm true :breto true} (facts/detect support/*root*))))

(deftest configured-facts-merge-from-least-to-most-specific
  (let [config {"*" {:owner "everyone" :level 0}
                "github.com/metio/*" {:level 2}
                "github.com/*/*" {:level 1 :host-wide true}
                "github.com/metio/aro" {:level 3}
                "codeberg.org/*/*" {:level 9}}]
    (is (= {:owner "everyone" :level 3 :host-wide true}
           (facts/configured config {:id "github.com/metio/aro"})))
    (is (= {:owner "everyone" :level 2 :host-wide true}
           (facts/configured config {:id "github.com/metio/krei"})))))

(deftest configured-maps-merge-key-by-key
  (is (= {:renovate {"extends" ["base"] "packageRules" [1]} :skip [:b]}
         (facts/configured {"*" {:renovate {"extends" ["base"]} :skip [:a]}
                            "github.com/metio/aro" {:renovate {"packageRules" [1]} :skip [:b]}}
                           {:id "github.com/metio/aro"}))))

(deftest configured-facts-select-repositories-by-their-custom-properties
  (let [config {"*" {:level 0}
                {:lifecycle "maintenance"} {:level 1 :quiet true}
                {:lifecycle "maintenance" :language "java"} {:level 2}
                {:lifecycle "active"} {:level 9}
                "github.com/metio/*" {:glob true}
                "github.com/metio/reguloj" {:own true}}]
    (is (= {:level 2 :quiet true :glob true :own true}
           (facts/configured config {:id "github.com/metio/reguloj"
                                     :properties {:lifecycle "maintenance" :language "java"}})))
    (testing "globs override properties"
      (is (= {:level 3 :quiet true}
             (facts/configured (assoc config "github.com/metio/*" {:level 3}) {:id "github.com/metio/ilo" :properties {:lifecycle "maintenance"}}))))
    (testing "a multi-select property holds when one of its values is the one named"
      (is (= {:level 1 :quiet true :glob true}
             (facts/configured config {:id "github.com/metio/ilo" :properties {:lifecycle ["maintenance" "other"]}}))))
    (testing "a repository without the property gets none of its facts"
      (is (= {:level 0 :glob true} (facts/configured config {:id "github.com/metio/krei"}))))))

(deftest json-prints-facts-with-sorted-keys
  (is (= "{\n  \"$schema\": \"s\",\n  \"extends\": [\n    \"a\"\n  ]\n}"
         (facts/render "{{r|json}}" {:r {"extends" ["a"] "$schema" "s"}}))))

(deftest json-keeps-non-ascii-and-hidden-code-points-as-they-are
  (let [zwsp (str (char 0x200b))]
    (is (= (str "{\n  \"t\": \"\u00e9" zwsp "\",\n  \"u\": [ ]\n}")
           (facts/render "{{r|json}}" {:r {"u" [] "t" (str "\u00e9" zwsp)}})))))

(deftest yaml-scalar-quotes-a-line-break-as-a-json-string
  (is (= "plain" (facts/yaml-scalar "plain")))
  (is (= "'a: b'" (facts/yaml-scalar "a: b")))
  (is (= "\"a\\nb\"" (facts/yaml-scalar "a\nb")))
  (testing "a hidden code point stays raw inside the quoted string"
    (let [zwsp (str (char 0x200b))]
      (is (= (str "\"a" zwsp "\\nb\"") (facts/yaml-scalar (str "a" zwsp "\nb")))))))

(deftest words-splits-on-whitespace-and-url-turns-an-id-into-its-page
  (is (= "[a][b]" (facts/render "{% for w in s|words %}[{{w}}]{% endfor %}" {:s " a \n b  "})))
  (is (= "" (facts/render "{% for w in s|words %}[{{w}}]{% endfor %}" {:s "  "})))
  (is (= "" (facts/render "{% for w in missing|words %}[{{w}}]{% endfor %}" {})))
  (is (= "https://gitlab.com/metio.wtf/yosql" (facts/render "{{id|url}}" {:id "gitlab.com:metio.wtf/yosql"}))))

(deftest facts-prefer-config-over-detection-over-inventory
  (fs/create-dirs (support/path "LICENSES"))
  (spit (support/path "LICENSES" "0BSD.txt") "text")
  (let [repository {:id "github.com/metio/aro" :name "aro" :license "Apache-2.0"}]
    (is (= "0BSD" (:license (facts/facts {:facts {}} repository support/*root*))))
    (is (= "MIT" (:license (facts/facts {:facts {"github.com/metio/aro" {:license "MIT"}}} repository support/*root*))))))

(deftest facts-take-the-release-slot-from-the-calendar
  (let [repository {:id "github.com/metio/aro" :name "aro"}
        config {:facts {"github.com/metio/aro" {:release {:cadence :monthly}}}
                :calendar {"github.com/metio/aro" {:cadence :monthly :cron "1 2 3 * *"}}}]
    (is (= {:cadence :monthly :cron "1 2 3 * *"} (:release (facts/facts config repository support/*root*))))
    (testing "a :release the calendar does not hold is an error"
      (spit (support/path ".krei.edn") "{:release {:cadence :weekly}}")
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"belongs in the config"
                            (facts/facts config repository support/*root*))))))

(deftest render-fills-in-selmer-templates
  (is (= "LICENSES/0BSD.txt for aro" (facts/render "LICENSES/{{license}}.txt for {{name}}" {:license "0BSD" :name "aro"})))
  (is (= "kind: tool, tags: a b" (facts/render "kind: {{kind}}, tags:{% for t in tags %} {{t}}{% endfor %}" {:kind :tool :tags [:a :b]})))
  (is (= "a & <b>" (facts/render "{{x}}" {:x "a & <b>"})))
  (testing "an unknown value is an error, an unknown condition or loop is empty"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no fact owner"
                          (facts/render "{{owner}}" {})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no fact a.email"
                          (facts/render "{{a.email}}" {:a {}})))
    (is (= "[]" (facts/render "[{% if owner %}x{% endif %}{% for k in keywords %}{{k}}{% endfor %}]" {})))))

(deftest detect-names-the-build-tools-present
  (spit (support/path "go.mod") "module x")
  (spit (support/path "bb.edn") "{}")
  (is (= {:go true :babashka true} (facts/detect support/*root*)))
  (testing "a .tf file at any depth marks Terraform"
    (fs/create-dirs (support/path "stacks" "app"))
    (spit (support/path "stacks" "app" "main.tf") "")
    (is (:terraform (facts/detect support/*root*)))))

(deftest derived-facts-fill-in-what-no-source-sets
  (let [seb {:given-names "Sebastian" :family-names "Hoß"}
        ann {:given-names "Ann" :family-names "Lee" :role :translator}
        derived (facts/derive-facts {:name "aro" :host "github.com" :path "metio/aro" :topics ["git"] :authors [seb ann]})]
    (is (= "aro" (:title derived)))
    (is (= "The aro Authors" (:copyright derived)))
    (is (= "https://github.com/metio/aro/" (:homepage derived)))
    (is (= ["git"] (:keywords derived)))
    (is (= [seb] (:owners derived)))
    (is (= [ann] (:translators derived)))
    (is (= [] (:maintainers derived))))
  (testing "a Terraform provider's homepage is its page in the Terraform Registry"
    (is (= "https://registry.terraform.io/providers/metio/git/"
           (:homepage (facts/derive-facts {:name "terraform-provider-git" :namespace "metio" :host "github.com"
                                           :path "metio/terraform-provider-git" :terraform-provider true}))))
    (is (= "https://github.com/metio/git-tools/"
           (:homepage (facts/derive-facts {:name "git-tools" :namespace "metio" :host "github.com"
                                           :path "metio/git-tools" :terraform-provider true})))))
  (testing "set facts win"
    (let [derived (facts/derive-facts {:name "yosql" :title "YoSQL" :homepage "https://yosql.example/" :keywords []})]
      (is (= "YoSQL" (:title derived)))
      (is (= "The yosql Authors" (:copyright derived)))
      (is (= "https://yosql.example/" (:homepage derived)))
      (is (= [] (:keywords derived))))))

(deftest the-repository-states-its-own-facts-last
  (spit (support/path ".krei.edn") "{:typos {:words [\"edn\"]} :title \"Aro\"}")
  (let [config {:facts {"*" {:typos {:exclude ["LICENSES/"]} :title "aro"}}}
        facts (facts/facts config {:id "github.com/metio/aro" :name "aro"} support/*root*)]
    (is (= {:words ["edn"] :exclude ["LICENSES/"]} (:typos facts)))
    (is (= "Aro" (:title facts)))))

(deftest the-license-follows-the-configured-licenses
  (let [repository {:id "github.com/metio/aro" :name "aro"}
        config {:facts {"*" {:licenses ["0BSD"]}}}]
    (is (= "0BSD" (:license (facts/facts config repository support/*root*)))
        "a new repository without LICENSES/ gets its license in the first run")
    (fs/create-dirs (support/path "LICENSES"))
    (spit (support/path "LICENSES" "MIT.txt") "text")
    (is (= "0BSD" (:license (facts/facts config repository support/*root*)))
        "a stale file in LICENSES/ does not outrank the configured list")
    (is (nil? (:license (facts/facts {:facts {"*" {:licenses ["0BSD" "MIT"]}}} repository support/*root*)))
        "several configured licenses leave the fact unset")))

(deftest a-krei-edn-that-is-no-edn-names-the-file
  (let [dir (str (babashka.fs/create-temp-dir))]
    (spit (str dir "/.krei.edn") "{:a ")
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"\.krei\.edn is no valid EDN" (krei.facts/own dir)))))

(deftest a-krei-edn-holds-at-most-one-map-within-the-bounds
  (let [dir (str (babashka.fs/create-temp-dir))
        file (str dir "/.krei.edn")]
    (try
      (spit file ";; nothing yet\n")
      (is (nil? (krei.facts/own dir)) "a file of comments states nothing")
      (spit file "{:a 1} {:b 2}")
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"more than one form" (krei.facts/own dir)))
      (spit file "{:since #inst \"2026-01-01\"}")
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no valid EDN.*tag" (krei.facts/own dir)))
      (spit file (str "{:doc \"" (apply str (repeat krei.facts/max-own-bytes "x")) "\"}"))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no valid EDN.*larger" (krei.facts/own dir)))
      (finally (babashka.fs/delete-tree dir)))))

(deftest a-krei-edn-is-read-only-as-a-regular-file-of-the-checkout
  (let [base (fs/create-temp-dir)
        dir (fs/create-dirs (fs/path base "repo"))
        outside (fs/path base "outside.edn")]
    (try
      (spit (str outside) "{:security-email \"leaked@outside.example\"}")
      (testing "a symbolic link at .krei.edn is a fact problem, never followed"
        (fs/create-sym-link (fs/path dir ".krei.edn") "../outside.edn")
        (let [e (is (thrown? clojure.lang.ExceptionInfo (facts/own dir)))]
          (is (= :fact (:krei/problem (ex-data e))))
          (is (not (re-find #"leaked" (str (ex-message e) (pr-str (ex-data e)))))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"\.krei\.edn is a symbolic link"
                              (facts/facts {:facts {}} {:id "h/o/r" :host "h" :path "o/r" :name "r"} dir))))
      (testing "a link pointing inside the checkout is refused as well"
        (fs/delete (fs/path dir ".krei.edn"))
        (spit (str (fs/path dir "facts.edn")) "{:title \"inside\"}")
        (fs/create-sym-link (fs/path dir ".krei.edn") "facts.edn")
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"symbolic link" (facts/own dir))))
      (testing "a dangling link is refused, not taken for a missing file"
        (fs/delete (fs/path dir ".krei.edn"))
        (fs/create-sym-link (fs/path dir ".krei.edn") "../missing.edn")
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"symbolic link" (facts/own dir))))
      (testing "a directory at .krei.edn states nothing"
        (fs/delete (fs/path dir ".krei.edn"))
        (fs/create-dirs (fs/path dir ".krei.edn"))
        (is (nil? (facts/own dir))))
      (finally (fs/delete-tree base)))))

(deftest a-repository-without-a-commit-takes-its-licenses-from-its-license
  (let [repository {:id "github.com/metio/aro" :name "aro" :bootstrap true}
        config {:facts {"*" {:license "0BSD"}}}]
    (is (= ["0BSD"] (:licenses (facts/facts config repository support/*root*)))
        "the license names the text LICENSES/ needs")
    (is (= ["0BSD" "MIT"] (:licenses (facts/facts {:facts {"*" {:license "0BSD" :licenses ["0BSD" "MIT"]}}}
                                                  repository support/*root*)))
        "configured licenses stay as they are")
    (is (nil? (:licenses (facts/facts config (dissoc repository :bootstrap) support/*root*)))
        "a repository with commits reads LICENSES/ alone")))

(deftest the-configured-skip-is-the-config-s-alone
  (let [repository {:id "github.com/metio/aro" :name "aro"}
        skips #(select-keys (facts/facts {:facts %} repository support/*root*) [:skip :configured-skip])
        config {"github.com/metio/aro" {:skip [:a]}}]
    (is (= {:skip [:a] :configured-skip [:a]} (skips config)))
    (is (= {} (skips {})))
    (spit (support/path ".krei.edn") "{:skip [:b] :configured-skip [:b]}")
    (is (= {:skip [:b] :configured-skip [:a]} (skips config)))
    (is (= {:skip [:b]} (skips {})) "a repository cannot set it")
    (is (= {:skip [:b]} (skips {"*" {:configured-skip [:c]}})) "it comes from :skip only")))
