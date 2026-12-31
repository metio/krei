;; SPDX-FileCopyrightText: The krei Authors
;; SPDX-License-Identifier: CC0-1.0

(ns krei.builtin-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [krei.facts :as facts]
            [krei.plan :as plan]
            [krei.rules :as rules]
            [krei.support :as support]))

(use-fixtures :each support/with-root)

(def seb {:given-names "Sebastian" :family-names "Hoß" :email "seb@hoß.de"
          :old-emails ["sebhoss@pm.me" "mail@shoss.de"]})

(def devcontainers
  (facts/derive-facts {:name "devcontainers" :host "github.com" :path "metio/devcontainers"
                       :license "0BSD" :authors [seb] :keywords ["make" "podman"]
                       :security-email "security@metio.wtf" :conduct-email "abuse@metio.wtf"}))

(defn- render [rule facts]
  (let [dir (support/path "repo")]
    (fs/create-dirs dir)
    (into {} (for [{:keys [path content]} (rules/changes [(rules/load-rule [] rule)] dir facts)]
               [path (String. ^bytes content "UTF-8")]))))

(deftest citation-names-title-authors-homepage-license-and-keywords
  (is (= {"CITATION.cff"
          (str "# SPDX-FileCopyrightText: The devcontainers Authors\n"
               "# SPDX-License-Identifier: 0BSD\n"
               "\n"
               "cff-version: 1.2.0\n"
               "title: devcontainers\n"
               "message: If you use this software, please cite it as below.\n"
               "type: software\n"
               "authors:\n"
               "- family-names: Hoß\n"
               "  given-names: Sebastian\n"
               "  email: seb@hoß.de\n"
               "url: https://github.com/metio/devcontainers/\n"
               "license: 0BSD\n"
               "keywords:\n"
               "  - make\n"
               "  - podman\n")}
         (render :citation devcontainers)))
  (testing "no keywords, no keywords section; no email, no email line"
    (let [cff (get (render :citation (assoc devcontainers :keywords [] :authors [(dissoc seb :email)])) "CITATION.cff")]
      (is (str/ends-with? cff "  given-names: Sebastian\nurl: https://github.com/metio/devcontainers/\nlicense: 0BSD\n")))))

(deftest citation-quotes-what-yaml-would-misread
  (let [facts (assoc devcontainers :title "jaas: Jsonnet as a Service" :keywords ["yes" "1.0"]
                     :authors [{:given-names "Ada\nB." :family-names "#Lovelace"}])
        cff (clj-yaml.core/parse-string (get (render :citation facts) "CITATION.cff") :keywords false)]
    (is (= "jaas: Jsonnet as a Service" (get cff "title")))
    (is (= ["yes" "1.0"] (get cff "keywords")))
    (is (= [{"family-names" "#Lovelace" "given-names" "Ada\nB."}] (get cff "authors")))))

(deftest authors-lists-each-role-that-has-someone
  (is (= {"AUTHORS.md"
          (str "<!--\n"
               "SPDX-FileCopyrightText: The devcontainers Authors\n"
               "SPDX-License-Identifier: 0BSD\n"
               "-->\n"
               "\n"
               "# Authors\n"
               "\n"
               "This file lists all authors of this project. You can add yourself to this list\nonce you contributed a patch to the project.\n"
               "\n"
               "## Owners\n"
               "\n"
               "Owners have administrator access to the project.\n"
               "\n"
               "- Sebastian Hoß <seb@hoß.de>\n")}
         (render :authors devcontainers)))
  (let [md (get (render :authors (facts/derive-facts (-> devcontainers
                                                          (dissoc :owners :maintainers :contributors :translators)
                                                          (assoc :authors [seb {:given-names "Ann" :family-names "Lee" :role :translator}]))))
                "AUTHORS.md")]
    (is (str/ends-with? md "- Sebastian Hoß <seb@hoß.de>\n\n## Translators\n\nTranslators translate user facing text of the project.\n\n- Ann Lee\n"))))

(deftest mailmap-maps-old-addresses-to-the-current-one
  (is (= {".mailmap"
          (str "# SPDX-FileCopyrightText: The devcontainers Authors\n"
               "# SPDX-License-Identifier: 0BSD\n"
               "\n"
               "Sebastian Hoß <seb@hoß.de>\n"
               "Sebastian Hoß <seb@hoß.de> <sebhoss@pm.me>\n"
               "Sebastian Hoß <seb@hoß.de> <mail@shoss.de>\n")}
         (render :mailmap devcontainers))))

(deftest security-and-conduct-name-their-addresses
  (is (str/includes? (get (render :security devcontainers) "SECURITY.md") "Email <security@metio.wtf> with details"))
  (is (str/includes? (get (render :code-of-conduct devcontainers) "CODE_OF_CONDUCT.md") "enforcement at\n<abuse@metio.wtf>."))
  (is (= {} (render :security (dissoc devcontainers :security-email)))))

(deftest contributing-sets-up-the-tools-with-breto
  (let [text (get (render :contributing devcontainers) "CONTRIBUTING.md")]
    (is (str/includes? text "eval \"$(breto env)\""))
    (is (not (str/includes? text "nix develop")))))

(deftest contributing-follows-the-repository
  (let [text #(get (render :contributing %) "CONTRIBUTING.md")]
    (is (str/includes? (text devcontainers) "Participation is governed by our [Code of Conduct](CODE_OF_CONDUCT.md).\n"))
    (is (str/includes? (text devcontainers) "The `main` branch always holds"))
    (testing "no link to a code of conduct the repository does not get"
      (let [without (text (dissoc devcontainers :conduct-email))]
        (is (not (str/includes? without "CODE_OF_CONDUCT.md")))
        (is (str/ends-with? without "```\n"))))
    (testing "the default branch the repository has"
      (let [trunk (text (assoc devcontainers :default-branch "trunk"))]
        (is (str/includes? trunk "The `trunk` branch always holds"))
        (is (str/includes? trunk "`git rebase --signoff trunk`."))))))

(deftest static-files-carry-the-repository-header
  (doseq [rule [:editorconfig :gitattributes :contributing]
          [path text] (render rule devcontainers)]
    (is (str/includes? text "SPDX-FileCopyrightText: The devcontainers Authors\n") path)
    (is (str/includes? text "SPDX-License-Identifier: 0BSD\n") path)
    (is (not (str/includes? text "{{")) path)))

(deftest go-sum-license-only-in-go-modules
  (is (= {} (render :go-sum-license devcontainers)))
  (is (= {"go.sum.license" "# SPDX-FileCopyrightText: The devcontainers Authors\n# SPDX-License-Identifier: 0BSD\n"}
         (render :go-sum-license (assoc devcontainers :go true)))))

(def health-config
  {"github.com/metio/*" {:health-files-from "github.com/metio/.github"}
   "github.com/metio/.github" {:health-files-from nil :copyright "The metio Authors"}})

(defn- health-changes [id]
  (let [dir (support/path id)
        facts (merge devcontainers (facts/configured health-config {:id id}))
        health [:security :code-of-conduct :contributing :no-health-files]]
    (fs/create-dirs dir)
    (doseq [file ["SECURITY.md" "CODE_OF_CONDUCT.md" "CONTRIBUTING.md"]]
      (spit (str (fs/path dir file)) "local copy\n"))
    (sort (for [{:keys [action path rule]} (rules/changes (mapv #(rules/load-rule [] %) health) dir facts)]
            [action path rule]))))

(deftest health-files-come-from-the-org-repository
  (testing "repositories of the organization drop their own copies"
    (is (= [[:delete "CODE_OF_CONDUCT.md" :no-health-files]
            [:delete "CONTRIBUTING.md" :no-health-files]
            [:delete "SECURITY.md" :no-health-files]]
           (health-changes "github.com/metio/reguloj"))))
  (testing "the org repository keeps the files the others fall back to"
    (is (= #{:code-of-conduct :contributing :security}
           (set (map last (health-changes "github.com/metio/.github")))))))

(deftest license-texts-and-license-follow-the-spdx-reference
  (let [dir (support/path "repo")
        spdx (slurp (clojure.java.io/resource "krei/rules/license-texts/0BSD.txt"))]
    (fs/create-dirs (fs/path dir "LICENSES"))
    (spit (str (fs/path dir "LICENSES" "0BSD.txt")) "wrapped variant")
    (spit (str (fs/path dir "LICENSES" "LicenseRef-X.txt")) "own text")
    (let [changes (rules/changes (mapv #(rules/load-rule [] %) [:license :license-texts]) dir
                                 (assoc devcontainers :licenses ["0BSD" "LicenseRef-X"]))]
      (is (= [["LICENSE" spdx] ["LICENSES/0BSD.txt" spdx]]
             (map (juxt :path #(String. ^bytes (:content %) "UTF-8")) changes))))))

(deftest renovate-extends-the-shared-preset-and-keeps-additions
  (let [facts (assoc devcontainers :renovate {"$schema" "https://docs.renovatebot.com/renovate-schema.json"
                                              "extends" ["github>metio/renovate-config"]
                                              "git-submodules" {"enabled" true}})]
    (is (= (str "// SPDX-FileCopyrightText: The devcontainers Authors\n"
                "// SPDX-License-Identifier: 0BSD\n"
                "{\n"
                "  \"$schema\": \"https://docs.renovatebot.com/renovate-schema.json\",\n"
                "  \"extends\": [\n"
                "    \"github>metio/renovate-config\"\n"
                "  ],\n"
                "  \"git-submodules\": {\n"
                "    \"enabled\": true\n"
                "  }\n"
                "}\n")
           (get (render :renovate facts) "renovate.json5")))))

(deftest gitignore-follows-the-detected-tools
  (let [gitignore #(get (render :gitignore (merge devcontainers %)) ".gitignore")]
    (is (str/includes? (gitignore {:terraform true}) "**/.terraform/*\n*.tfplan\n*.tfstate\n"))
    (is (str/includes? (gitignore {:nix true}) "result\nresult-*\n.direnv/\n"))
    (is (not-any? #(str/includes? (gitignore {}) %) [".tfplan" ".direnv/"]))))

(def java-library
  (merge devcontainers {:default-branch "main" :maven true :breto true
                        :ci {:ref "abc123" :version "2026.11.1"}
                        :maven-central {:paths "src/main/java pom.xml"}
                        :release {:cadence :monthly :cron "23 4 3 * *"}}))

(deftest maven-central-release-calls-the-shared-workflow-on-its-slot
  (let [release (get (render :maven-central-release java-library) ".github/workflows/release.yml")]
    (is (str/includes? release "on:\n  schedule:\n    - cron: 23 4 3 * *\n  workflow_dispatch:\n"))
    (is (str/includes? release "  group: ${{ github.workflow }}\n"))
    (is (str/includes? release "maven-central-release.yml@abc123 # 2026.11.1\n    with:\n      paths: src/main/java pom.xml\n    secrets:\n      MAVEN_CENTRAL_USERNAME: ${{ secrets.MAVEN_CENTRAL_USERNAME }}\n"))
    (testing "deploy-args only when set"
      (is (not (str/includes? release "deploy-args")))
      (is (str/includes? (get (render :maven-central-release (assoc-in java-library [:maven-central :deploy-args] "--projects a"))
                              ".github/workflows/release.yml")
                         "      deploy-args: --projects a\n    secrets:\n")))
    (testing "on every push without a slot"
      (is (str/includes? (get (render :maven-central-release (assoc java-library :release {:cadence :push}))
                              ".github/workflows/release.yml")
                         "on:\n  push:\n    branches:\n      - main\n  workflow_dispatch:\n")))
    (testing "needs the opt-in facts"
      (is (empty? (render :maven-central-release (dissoc java-library :maven-central))))
      (is (empty? (render :maven-central-release (dissoc java-library :release)))))))

(def babashka-tool
  (merge devcontainers {:name "aro" :default-branch "main" :babashka true :breto true
                        :ci {:ref "abc123" :version "2026.11.1"}
                        :babashka-release {}}))

(deftest babashka-release-builds-the-tool-it-is-named-after
  (let [release #(get (render :babashka-release (assoc babashka-tool :babashka-release %)) ".github/workflows/release.yml")]
    (is (str/includes? (release {}) "on:\n  push:\n    branches: [main]\n  workflow_dispatch:\n"))
    (is (str/includes? (release {}) "          paths: .github/workflows/release.yml src bb.edn aro .breto.edn README.md\n"))
    (is (str/includes? (release {}) "        run: bb uberjar target/aro.jar -m aro.main\n"))
    (is (str/includes? (release {}) "babashka-executable@abc123 # 2026.11.1\n        with:\n          name: aro\n          jar: target/aro.jar\n"))
    (is (str/includes? (release {}) "          version: ${{ steps.version.outputs.version }}\n"))
    (testing "paths and build when set"
      (is (str/includes? (release {:paths "src resources bb.edn aro"}) " src resources bb.edn aro .breto.edn README.md\n"))
      (is (str/includes? (release {:build "bb build"}) "        run: bb build\n")))
    (testing "on its slot when it has one"
      (is (str/includes? (get (render :babashka-release (assoc babashka-tool :release {:cadence :weekly :cron "7 3 * * 1"}))
                              ".github/workflows/release.yml")
                         "on:\n  schedule:\n    - cron: 7 3 * * 1\n  workflow_dispatch:\n")))
    (testing "needs the opt-in fact"
      (is (empty? (render :babashka-release (dissoc babashka-tool :babashka-release)))))))

(def terraform-provider
  (merge devcontainers {:name "terraform-provider-git" :go true :breto true :terraform-provider true
                        :ci {:ref "abc123" :version "2026.11.1"}
                        :release {:cadence :weekly :cron "7 3 * * 1"}
                        :terraform-provider-release {}}))

(deftest terraform-provider-release-builds-every-platform-go-supports
  (let [release #(get (render :terraform-provider-release (assoc terraform-provider :terraform-provider-release %)) ".github/workflows/release.yml")]
    (is (str/includes? (release {}) "on:\n  schedule:\n    - cron: 7 3 * * 1\n  workflow_dispatch:\n"))
    (is (str/includes? (release {}) "binary=\"terraform-provider-git_v${VERSION}\"\n"))
    (is (str/includes? (release {}) "metio/ci/breto@abc123 # 2026.11.1\n"))
    (testing "the first release counts as needed, and a failed check fails the run"
      (is (str/includes? (release {}) "      - id: gate\n        uses: metio/ci/needs-release@abc123 # 2026.11.1\n        with:\n          paths: .\n"))
      (is (str/includes? (release {}) "    if: needs.prepare.outputs.needed == 'true'\n"))
      (is (not (str/includes? (release {}) "gh release view"))))
    (is (= 13 (count (re-seq #"- goos: " (release {})))))
    (is (str/includes? (release {}) "          - goos: windows\n            goarch: arm64\n"))
    (is (not (str/includes? (release {}) "          - goos: windows\n            goarch: arm\n")))
    (is (not (str/includes? (release {}) "          - goos: darwin\n            goarch: arm\n")))
    (is (not (str/includes? (release {}) "Send Mail")))
    (is (str/ends-with? (release {}) "          GH_TOKEN: ${{ github.token }}\n"))
    (is (str/ends-with? (release {:notify true}) "          server: ${{ secrets.MATRIX_SERVER }}\n"))
    (testing "platforms, build timeout and notifications when set"
      (is (= "          - goos: linux\n            goarch: amd64\n    env:"
             (re-find #"          - goos: .*\n.*\n    env:" (release {:platforms [{:goos "linux" :goarch "amd64"}]}))))
      (is (str/includes? (release {:build-timeout-minutes 60}) "    timeout-minutes: 60\n    strategy:"))
      (is (str/includes? (release {:notify true}) "      - name: Send Mail\n"))
      (is (str/includes? (release {:notify true}) "      - name: Send Matrix Message\n")))
    (testing "needs the opt-in fact and a slot"
      (is (empty? (render :terraform-provider-release (dissoc terraform-provider :terraform-provider-release))))
      (is (empty? (render :terraform-provider-release (dissoc terraform-provider :release)))))))

(def rust-tool
  (merge devcontainers {:name "pasejo" :cargo true
                        :ci {:ref "abc123" :version "2026.11.1"}
                        :release {:cadence :weekly :cron "7 3 * * 1"}
                        :rust-release {}}))

(deftest rust-release-archives-every-target
  (let [release #(get (render :rust-release (assoc rust-tool :rust-release %)) ".github/workflows/release.yml")]
    (is (str/includes? (release {}) "on:\n  schedule:\n    - cron: 7 3 * * 1\n  workflow_dispatch:\n"))
    (is (str/includes? (release {}) "          PATHS: src Cargo.toml Cargo.lock\n"))
    (is (= 9 (count (re-seq #"- target: " (release {})))))
    (is (str/includes? (release {}) "          binary=pasejo\n"))
    (is (str/includes? (release {}) "metio/ci/cosign-sign-blob@abc123 # 2026.11.1\n"))
    (is (str/ends-with? (release {}) "          GH_TOKEN: ${{ github.token }}\n"))
    (testing "targets, paths, crates.io and notifications when set"
      (is (str/includes? (release {:targets [{:target "x86_64-unknown-linux-gnu" :os "ubuntu-latest" :cross true}]})
                         "          - target: x86_64-unknown-linux-gnu\n            os: ubuntu-latest\n            cross: true\n    env:"))
      (is (str/includes? (release {:paths "src Cargo.lock"}) "          PATHS: src Cargo.lock\n"))
      (is (str/includes? (release {}) "            aarch64-unknown-linux-gnu)\n              echo CC_aarch64_unknown_linux_gnu=aarch64-linux-gnu-gcc >> \"$GITHUB_ENV\"\n              echo CARGO_TARGET_AARCH64_UNKNOWN_LINUX_GNU_LINKER=aarch64-linux-gnu-gcc >> \"$GITHUB_ENV\"\n")
          "the cross linker the job installs is the one cargo links with")
      (is (str/includes? (release {:crates-io true}) "      - name: Publish to crates.io\n"))
      (is (str/ends-with? (release {:crates-io true}) "          RUSTFLAGS: -A warnings\n"))
      (is (str/ends-with? (release {:notify true}) "          server: ${{ secrets.MATRIX_SERVER }}\n"))
      (is (str/includes? (release {:notify true}) "subject: pasejo version ${{ needs.prepare.outputs.release_version }} published")))
    (testing "needs the opt-in fact and a slot"
      (is (empty? (render :rust-release (dissoc rust-tool :rust-release))))
      (is (empty? (render :rust-release (dissoc rust-tool :release)))))))

(def controller
  (merge devcontainers {:name "jaas" :default-branch "main" :go true :breto true :container true
                        :ci {:ref "abc123" :version "2026.11.1"}
                        :controller-release {:upgrading "https://jaas.example/upgrading/"
                                             :verifying "https://jaas.example/verifying/"}}))

(deftest controller-release-ships-the-image-and-binaries
  (let [release #(get (render :controller-release (update controller :controller-release merge %)) ".github/workflows/release.yml")]
    (is (str/includes? (release {}) "on:\n  push:\n    branches: [main]\n  workflow_dispatch:\n"))
    (is (str/includes? (release {}) "          paths: go.mod main.go internal api config Dockerfile\n"))
    (is (str/includes? (release {}) "          pack jaas .\n        env:"))
    (is (str/includes? (release {}) "Pull the container from \\`${IMAGE}:${VERSION}\\`."))
    (is (= 2 (count (re-seq #"ghcr\.io/\$\{\{ github\.repository \}\}" (release {}))))
        "the notes name the image the container job pushes")
    (is (str/includes? (release {}) "See **Upgrading** — ${UPGRADING} —"))
    (is (str/includes? (release {}) "          UPGRADING: \"https://jaas.example/upgrading/\"\n"))
    (is (str/includes? (release {}) "Prebuilt binaries are attached below:\n"))
    (is (str/includes? (release {}) "metio/ci/container-release@abc123 # 2026.11.1\n"))
    (is (str/ends-with? (release {}) "          NOTES: ${{ steps.notes.outputs.file }}\n"))
    (testing "the checksums carry the name the archives carry, whatever the event"
      (is (str/includes? (release {}) "      SUMS: jaas_${{ needs.prepare.outputs.version }}_SHA256SUMS\n"))
      (is (str/includes? (release {}) "          file: dist/jaas_${{ needs.prepare.outputs.version }}_SHA256SUMS\n"))
      (is (not (str/includes? (release {}) "github.event.repository"))))
    (testing "binaries, paths and usage when set"
      (let [two (release {:binaries [{:name "ctl" :package "./cmd"} {:name "ctlcli" :package "./cmd/cli"}]})]
        (is (str/includes? two "          pack ctl ./cmd\n          pack ctlcli ./cmd/cli\n        env:"))
        (is (str/includes? two "attached below for \\`ctl\\` and \\`ctlcli\\`:\n")))
      (is (str/includes? (release {:paths "go.mod cmd"}) "          paths: go.mod cmd\n"))
      (is (str/includes? (release {:usage "Rename it."}) "\n\n          ${USAGE}\n\n          ## Verify"))
      (is (str/includes? (release {:usage "Rename it."}) "          USAGE: \"Rename it.\"\n")))
    (testing "the usage reaches the notes as data, never as YAML or shell"
      (let [usage "Run `kubectl delete crd old`.\nThen: upgrade."
            workflow (clj-yaml.core/parse-string (release {:usage usage}) :keywords false)
            step (first (filter #(= "Append usage and verification footer" (get % "name"))
                                (get-in workflow ["jobs" "github" "steps"])))]
        (is (= usage (get-in step ["env" "USAGE"])))
        (is (not (str/includes? (get step "run") "kubectl")))))
    (testing "needs the opt-in fact"
      (is (empty? (render :controller-release (dissoc controller :controller-release)))))))

(deftest maven-verify-passes-inputs-only-when-set
  (let [verify #(get (render :maven-verify (assoc java-library :maven-verify %)) ".github/workflows/verify.yml")]
    (is (str/includes? (verify {}) "maven.yml@abc123 # 2026.11.1\n  github-actions:\n"))
    (is (str/includes? (verify {:goals "--activate-profiles=native verify"})
                       "    with:\n      goals: --activate-profiles=native verify\n  github-actions:\n"))
    (is (str/includes? (verify {}) "    branches: [main]\n"))
    (is (not (str/includes? (verify {}) "reuse")))
    (is (str/includes? (verify {}) "    needs: [maven, github-actions]\n"))
    (is (str/includes? (verify {}) "          NEEDS: ${{ toJSON(needs) }}\n"))))

(deftest no-legacy-java-ci-only-once-maven-verify-runs
  (let [dir (support/path "repo")]
    (doseq [f ["java.properties" ".github/actions/managed-java/action.yml" ".github/workflows/reuse.yml"]]
      (fs/create-dirs (fs/parent (fs/path dir f)))
      (spit (str (fs/path dir f)) "x"))
    (is (= #{"java.properties" ".github/actions/managed-java/action.yml" ".github/workflows/reuse.yml"}
           (set (map :path (rules/changes [(rules/load-rule [] :no-legacy-java-ci)] dir (assoc java-library :maven-verify {}))))))
    (is (empty? (rules/changes [(rules/load-rule [] :no-legacy-java-ci)] dir java-library)))))

(deftest workflow-rules-keep-the-pins-the-repository-has
  (let [dir (support/path "repo")
        file (str dir "/.github/workflows/verify.yml")
        fresh (get (render :maven-verify (assoc java-library :maven-verify {})) ".github/workflows/verify.yml")
        bumped (-> fresh
                   (str/replace #"actions/checkout@[0-9a-f]{40} # v7" "actions/checkout@1111111111111111111111111111111111111111 # v8"))]
    (testing "a new file carries the template's pins"
      (is (str/includes? fresh "actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1 # v7")))
    (fs/create-dirs (fs/parent file))
    (spit file bumped)
    (testing "an existing file keeps its own pins, so Renovate's bumps are no drift"
      (is (empty? (rules/changes [(rules/load-rule [] :maven-verify)] dir (assoc java-library :maven-verify {})))))
    (testing "everything else still follows the template"
      (spit file (str/replace bumped "timeout-minutes: 5" "timeout-minutes: 9"))
      (let [[change] (rules/changes [(rules/load-rule [] :maven-verify)] dir (assoc java-library :maven-verify {}))
            text (String. ^bytes (:content change) "UTF-8")]
        (is (= :update (:action change)))
        (is (str/includes? text "timeout-minutes: 5"))
        (is (str/includes? text "actions/checkout@1111111111111111111111111111111111111111 # v8"))))))

(deftest reuse-workflow-replaces-an-old-action-and-keeps-pins
  (let [dir (support/path "repo")
        file (str dir "/.github/workflows/reuse.yml")
        facts (assoc devcontainers :default-branch "main" :reuse-workflow true)
        changes #(rules/changes [(rules/load-rule [] :reuse-workflow)] dir %)]
    (fs/create-dirs (fs/parent file))
    (spit file "jobs:\n  reuse:\n    steps:\n      - uses: fsfe/reuse-action@v2\n")
    (let [[change] (changes facts)
          text (String. ^bytes (:content change) "UTF-8")]
      (is (= :update (:action change)))
      (is (str/includes? text "fsfe/reuse-action@676e2d560c9a403aa252096d99fcab3e1132b0f5 # v6\n"))
      (is (str/includes? text "    branches: [main]\n"))
      (spit file text))
    (spit file (str/replace (slurp file) #"reuse-action@[0-9a-f]{40} # v6" "reuse-action@2222222222222222222222222222222222222222 # v7"))
    (is (empty? (changes facts)))
    (is (empty? (changes (assoc facts :maven-verify {}))))))

(deftest pinned-reuse-action-reports-tags
  (let [dir (support/path "repo")
        rule [(rules/load-rule [] :pinned-reuse-action)]
        file (str dir "/.github/workflows/verify.yml")]
    (fs/create-dirs (fs/parent file))
    (spit file "      - uses: fsfe/reuse-action@676e2d560c9a403aa252096d99fcab3e1132b0f5 # v6\n")
    (is (empty? (rules/violations rule dir devcontainers)))
    (spit file "      - uses: fsfe/reuse-action@v5\n")
    (is (= [".github/workflows/verify.yml"] (map :path (rules/violations rule dir devcontainers))))))

(deftest checks-read-the-files-as-the-changes-leave-them
  (let [dir (support/path "repo")
        file (str dir "/.github/workflows/reuse.yml")
        facts (assoc devcontainers :default-branch "main" :reuse-workflow true)
        rules [(rules/load-rule [] :reuse-workflow) (rules/load-rule [] :pinned-reuse-action)]]
    (fs/create-dirs (fs/parent file))
    (spit file "      - uses: fsfe/reuse-action@v2\n")
    (testing "the tree as it stands breaks the check"
      (is (= 1 (count (rules/violations rules dir facts)))))
    (testing "the change that pins the action fixes it in the same run"
      (is (empty? (rules/violations rules dir facts (rules/changes rules dir facts)))))
    (testing "a file the changes create is checked too"
      (is (= [".github/workflows/new.yml"]
             (map :path (rules/violations rules dir facts
                                          (conj (rules/changes rules dir facts)
                                                {:rule :x :path ".github/workflows/new.yml" :action :create
                                                 :content (.getBytes "uses: fsfe/reuse-action@v5\n" "UTF-8")}))))))
    (testing "a file the changes delete is not"
      (is (empty? (rules/violations rules dir facts [{:rule :x :path ".github/workflows/reuse.yml" :action :delete}]))))))

(deftest shared-toolchains-reports-own-pins
  (let [dir (support/path "repo")
        rule [(rules/load-rule [] :shared-toolchains)]
        file (str dir "/.breto.edn")
        facts (assoc devcontainers :breto true)]
    (fs/create-dirs dir)
    (spit file "{:packages [\"@go\" \"@lint\" \"jq\"]}\n")
    (is (empty? (rules/violations rule dir facts)))
    (spit file "{:packages [\"@go\" \"helm@3.19.0\"]}\n")
    (is (= [".breto.edn"] (map :path (rules/violations rule dir facts))))
    (testing "a package in :breto-pins may carry its own version, the others may not"
      (is (empty? (rules/violations rule dir (assoc facts :breto-pins ["helm"]))))
      (spit file "{:packages [\"helm@3.19.0\" \"kind@0.31.0\"]}\n")
      (is (= [".breto.edn:1 matches \"([A-Za-z0-9._+-]+)@[0-9][^\"]*\" (shared-toolchains)"]
             (map plan/violation (rules/violations rule dir (assoc facts :breto-pins ["helm"])))))
      (spit file "{:packages [\"kind@0.31.0\" \"helm@3.19.0\"]}\n")
      (is (= 1 (count (rules/violations rule dir (assoc facts :breto-pins ["helm"]))))))))

(deftest main-branch-reports-master-without-touching-files
  (let [dir (support/path "repo")
        rule [(rules/load-rule [] :main-branch)]
        write (fn [path text]
                (fs/create-dirs (fs/parent (fs/path dir path)))
                (spit (str (fs/path dir path)) text))]
    (fs/create-dirs dir)
    (is (empty? (rules/violations rule dir (assoc devcontainers :default-branch "main"))))
    (is (= ["default-branch is \"master\", expected \"main\" (main-branch)"]
           (map plan/violation (rules/violations rule dir (assoc devcontainers :default-branch "master")))))
    (write ".github/workflows/verify.yml" "on:\n  pull_request:\n    branches: [master]\n")
    (write ".github/workflows/release.yml" "on:\n  push:\n    branches:\n      - main\n      - master\n")
    (write "README.md" "See https://github.com/metio/devcontainers/blob/master/README.md\n")
    (write "docs/guide.md" "Uses https://github.com/metio/devcontainers/tree/master/docs\n")
    (write ".github/workflows/publish.yml" "      - uses: wjdp/htmltest-action@master\n")
    (is (= [".github/workflows/release.yml" ".github/workflows/verify.yml" "README.md" "docs/guide.md"]
           (sort (distinct (map :path (rules/violations rule dir (assoc devcontainers :default-branch "main"))))))
        "a third-party action on its master branch is fine")
    (is (empty? (rules/changes rule dir (assoc devcontainers :default-branch "master"))))))

(deftest verify-gate-reports-a-gate-a-failure-can-pass
  (let [dir (support/path "repo")
        rule [(rules/load-rule [] :verify-gate)]
        file (str dir "/.github/workflows/verify.yml")
        write #(spit file %)]
    (fs/create-dirs (fs/parent (fs/path file)))
    (testing "a repository without the workflow has nothing to check"
      (is (empty? (rules/violations rule dir devcontainers))))
    (write "jobs:\n  lint:\n    runs-on: ubuntu-latest\n  test:\n    runs-on: ubuntu-latest\n  verify:\n    name: Verify\n    needs: [lint, test]\n    if: always()\n")
    (is (empty? (rules/violations rule dir devcontainers)))
    (testing "a job named Verify by its key counts as well"
      (write "jobs:\n  lint:\n    runs-on: ubuntu-latest\n  Verify:\n    needs: lint\n    if: ${{ always() }}\n")
      (is (empty? (rules/violations rule dir devcontainers))))
    (write "jobs:\n  lint:\n    runs-on: ubuntu-latest\n  test:\n    needs: lint\n  verify:\n    name: Verify\n    needs: test\n")
    (is (= [".github/workflows/verify.yml runs Verify only when every job it needs succeeds, so a failure skips it, which passes a required check; give it if: always() (verify-gate)"
            ".github/workflows/verify.yml lets Verify pass without lint, which it does not need (verify-gate)"]
           (map plan/violation (rules/violations rule dir devcontainers))))
    (write "jobs:\n  build:\n    name: Build ${{ matrix.target }}\n")
    (is (= [".github/workflows/verify.yml has no job named Verify (verify-gate)"]
           (map plan/violation (rules/violations rule dir devcontainers))))
    (write "jobs: [\n")
    (is (= [".github/workflows/verify.yml is no valid YAML (verify-gate)"]
           (map plan/violation (rules/violations rule dir devcontainers))))))

(defn- readme [facts text]
  (let [dir (support/path "repo")]
    (fs/create-dirs dir)
    (spit (str (fs/path dir "README.md")) text)
    (some-> (first (rules/changes [(rules/load-rule [] :readme-mirrors)] dir facts)) :content (String. "UTF-8"))))

(deftest readme-mirrors-follows-the-mirrors-property
  (let [two (assoc devcontainers :properties {:mirrors "gitlab.com:metio.wtf/yosql  codeberg.org:metio.wtf/yosql"})
        section "## Mirrors\n\n- [gitlab.com/metio.wtf/yosql](https://gitlab.com/metio.wtf/yosql)\n- [codeberg.org/metio.wtf/yosql](https://codeberg.org/metio.wtf/yosql)\n"]
    (testing "the section lists each mirror in order before the License section"
      (is (= (str "# app\n\n## Usage\n\nRun it.\n\n" section "\n## License\n\n[0BSD](LICENSES/0BSD.txt).\n")
             (readme two "# app\n\n## Usage\n\nRun it.\n\n## License\n\n[0BSD](LICENSES/0BSD.txt).\n"))))
    (testing "without a License section, the section goes at the end"
      (is (= (str "# app\n\n## Usage\n\nRun it.\n\n" section)
             (readme two "# app\n\n## Usage\n\nRun it.\n"))))
    (testing "a README that holds the section needs no change"
      (is (nil? (readme two (str "# app\n\n" section "\n## License\n\nL.\n")))))
    (testing "a blank or absent property removes the section"
      (doseq [facts [(assoc devcontainers :properties {:mirrors " "}) (assoc devcontainers :properties {}) devcontainers]]
        (is (= "# app\n\n## License\n\nL.\n" (readme facts (str "# app\n\n" section "\n## License\n\nL.\n"))))))
    (testing "without the property or the section, the README stays as it is"
      (is (nil? (readme devcontainers "# app\n\n## License\n\nL.\n"))))))

(deftest rust-release-sets-the-version-of-the-package-alone
  (let [workflow (clj-yaml.core/parse-string (get (render :rust-release rust-tool) ".github/workflows/release.yml") :keywords false)
        script (get (first (filter #(= "Set the release version" (get % "name")) (get-in workflow ["jobs" "build" "steps"]))) "run")
        set-version (fn [toml]
                      (let [dir (fs/create-temp-dir)]
                        (spit (str (fs/path dir "Cargo.toml")) toml)
                        (let [{:keys [exit]} (babashka.process/shell {:dir (str dir) :continue true :out :string :err :string
                                                                       :extra-env {"VERSION" "2026.11.23"}}
                                                                      "bash" "-eo" "pipefail" "-c" script)]
                          [exit (slurp (str (fs/path dir "Cargo.toml")))])))]
    (is (= [0 "[package]\nname = \"a\"\nversion = \"2026.11.23\"\n\n[dependencies.serde]\nversion = \"1.0\"\n"]
           (set-version "[package]\nname = \"a\"\nversion = \"0.1.0\"\n\n[dependencies.serde]\nversion = \"1.0\"\n"))
        "a dependency table keeps its version")
    (is (= [0 "[package]\nauthors = [\"x\"]\nversion = \"2026.11.23\"\n"]
           (set-version "[package]\nauthors = [\"x\"]\nversion = \"0.1.0\"\n"))
        "authors before version does not stop the edit")
    (is (= [0 "[workspace.package]\nversion = \"2026.11.23\"\n\n[package]\nversion.workspace = true\n"]
           (set-version "[workspace.package]\nversion = \"0.1.0\"\n\n[package]\nversion.workspace = true\n")))
    (is (= 1 (first (set-version "[package]\nversion.workspace = true\n")))
        "a version that lives elsewhere fails the build instead of shipping a stale one")))

(deftest mailmap-leaves-out-authors-without-an-email
  (is (= (str "# SPDX-FileCopyrightText: The devcontainers Authors\n"
              "# SPDX-License-Identifier: 0BSD\n"
              "\n"
              "Sebastian Hoß <seb@hoß.de>\n"
              "Sebastian Hoß <seb@hoß.de> <sebhoss@pm.me>\n"
              "Sebastian Hoß <seb@hoß.de> <mail@shoss.de>\n")
         (get (render :mailmap (update devcontainers :authors conj {:given-names "Ada" :family-names "Lovelace"})) ".mailmap"))))

(deftest ci-commands-reports-a-breto-project-without-the-two-commands
  (let [dir (support/path "repo")
        file (str dir "/.breto.edn")
        rule [(rules/load-rule [] :ci-commands)]
        messages (fn [& [changes]] (map :message (rules/violations rule dir {} (or changes []))))
        given (fn [content] (spit file content) (messages))
        no-file [".breto.edn is no file of the repository; it has to define ci-full, ci-local"]
        neither [".breto.edn defines no command ci-full" ".breto.edn defines no command ci-local"]
        no-edge [".breto.edn lets ci-full run without ci-local, which it does not depend on"]
        invalid [".breto.edn is no valid EDN map"]
        good (pr-str {:commands {"ci-local" {:run ["true"]} "ci-full" {:depends ["ci-local"]}}})]
    (fs/create-dirs dir)
    (testing "a repository without the file is reported"
      (is (= no-file (messages))))
    (testing "the dependency holds directly and through other commands"
      (is (= [] (given good)))
      (is (= [] (given (pr-str {:commands {"ci-local" {:run ["true"]}
                                           "checks" {:depends ["ci-lint" "ci-local"]}
                                           "ci-full" {:depends ["checks" "e2e"]}
                                           "e2e" {:run ["true"]}}})))))
    (testing "each missing command is reported"
      (is (= neither (given "{:packages [\"@lint\"]}")))
      (is (= [(first neither)] (given (pr-str {:commands {"ci-local" {:run ["true"]}}}))))
      (is (= [(second neither)] (given (pr-str {:commands {"ci-full" {:depends ["ci-local"]}}})))))
    (testing "ci-full has to lead to ci-local"
      (doseq [depends [nil [] ["ci-lint"] ["ci-full"] ["a"] "ci-local" {"ci-local" true} [nil]]]
        (is (= no-edge (given (pr-str {:commands {"ci-local" {:run ["true"]}
                                                  "a" {:depends ["b"]}
                                                  "b" {:depends ["a"]}
                                                  "ci-full" {:run ["true"] :depends depends}}})))
            (pr-str depends))))
    (testing "names in a comment do not count"
      (is (= neither (given (str "{:packages []\n ;; " good "\n #_#_:commands " (pr-str (:commands (read-string good))) "}")))))
    (testing "commands of the wrong type count as none"
      (doseq [commands [["ci-local" "ci-full"] "ci-local" #{"ci-local" "ci-full"} nil]]
        (is (= neither (given (pr-str {:commands commands}))) (pr-str commands))))
    (testing "what is no EDN map is reported without its text"
      (doseq [content ["" "{:commands" "[1]" "{} {}" "{:a #secret 1}" (str (apply str (repeat 100 "[")) (apply str (repeat 100 "]")))
                       (str "{:a \"" (apply str (repeat 1100000 "x")) "\"}")]]
        (is (= invalid (given content)) (subs content 0 (min 20 (count content))))))
    (testing "the file is read as the changes of the run leave it"
      (spit file good)
      (is (= no-file (messages [{:rule :x :path ".breto.edn" :action :delete :content :absent}])))
      (is (= neither (messages [{:rule :x :path ".breto.edn" :action :update :content (.getBytes "{}")}])))
      (fs/delete file)
      (is (= [] (messages [{:rule :x :path ".breto.edn" :action :create :content (.getBytes ^String good)}]))))
    (testing "a symbolic link is no file of the repository"
      (spit (support/path "elsewhere.edn") good)
      (fs/create-sym-link file (support/path "elsewhere.edn"))
      (is (= no-file (messages))))))
