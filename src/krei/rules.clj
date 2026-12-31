;; SPDX-FileCopyrightText: The krei Authors
;; SPDX-License-Identifier: CC0-1.0

(ns krei.rules
  "Rules describe files a repository holds. A rule is an EDN map:

    {:doc \"…\"
     :when [:license]           ; facts that must be set
     :unless [:keep-license]    ; facts that must not be set
     :files {\"LICENSE\" {:copy \"LICENSES/{{license}}.txt\"}}}

  A file is one of {:copy path-in-repository}, {:template path-beside-rule},
  {:verbatim path-beside-rule}, {:text string}, :absent, or an edit of the file in place,
  {:replace [[pattern replacement] …]} or {:markdown …} (see krei.markdown). A verbatim file
  with :optional true is left alone when the rule holds no such file. Paths, copy
  sources, templates and text are Selmer templates over the facts; a
  verbatim file is written as it is. An :absent path may be a glob, which
  deletes every file it matches. :each names a fact holding a list: the
  files are then rendered once per element, bound to {{each}}. The fact
  :skip names rules that do not apply to a repository; a rule with
  :skip-from :config reads the :skip of the config alone.

  A rule can also check what krei cannot fix, with :expect, :forbid, :gates
  and :commands (see `violations`). The config decides under :levels whether
  a breach is an :error or a :warning."
  (:require [babashka.fs :as fs]
            [briko.edn :as edn]
            [briko.fs :as bfs]
            [clojure.java.io :as io]
            [clj-yaml.core :as yaml]
            [clojure.string :as str]
            [krei.facts :as facts]
            [krei.markdown :as markdown]))

(def max-rule-bytes
  "The largest rule file krei reads, in UTF-8 bytes: 64 KiB. The largest rule
  krei ships is under 1 KiB; templates live in files of their own."
  65536)

(defn- read-rule
  "The map the rule file at `source`, a path or a resource URL, holds."
  [source]
  (let [opts {:max-bytes max-rule-bytes :expect map?}]
    (if (string? source)
      (edn/read-file source opts)
      (edn/read-string (slurp source) opts))))

(defn- rule-file
  "Where the rule named `rule` lives: {:source path :dir directory} for the
  first of `rule-dirs` holding it, else {:source resource-url :resource-dir}
  for a rule krei ships, else nil."
  [rule-dirs rule]
  (let [file (str (name rule) ".edn")]
    (or (some #(let [p (fs/path % file)] (when (fs/exists? p) {:source (str p) :dir (str (fs/parent p))})) rule-dirs)
        (when-let [resource (io/resource (str "krei/rules/" file))]
          {:source resource :resource-dir "krei/rules"}))))

(defn load-rule
  "The rule named `rule`, from the first of `rule-dirs` holding it, else
  from the rules krei ships."
  [rule-dirs rule]
  (let [{:keys [source] :as location} (rule-file rule-dirs rule)]
    (when-not location
      (throw (ex-info (str "no rule " (name rule)) {:krei/problem :config})))
    (merge (read-rule source)
           (dissoc location :source)
           {:id (keyword (name rule))})))

(defn- check-levels!
  "Throws the problem of a :levels that does not say, for some of `rules`,
  whether a breach is an :error or a :warning."
  [levels rules]
  (let [refuse! #(throw (ex-info (apply str %&) {:krei/problem :config}))
        by-id (into {} (map (juxt :id identity)) rules)]
    (when-not (map? levels)
      (refuse! ":levels is no map from a rule to :error or :warning"))
    (doseq [[id level] levels]
      (when-not (contains? by-id id)
        (refuse! ":levels names " (pr-str id) ", which :rules does not"))
      (when-not (#{:error :warning} level)
        (refuse! "the level of " (name id) " is " (pr-str level) ", expected :error or :warning"))
      ;; a change of a file is proposed or it is not, so it has no level
      (when (and (= :warning level) (seq (:files (by-id id))))
        (refuse! "the rule " (name id) " writes files, so it cannot be a :warning")))))

(defn load-rules
  "The rules the config names under :rules, each loaded from :rule-dirs or
  the rules krei ships, with the :level the config gives it under :levels,
  :error by default. The config alone sets the level: one in a rule file is
  overridden, so a new release of a rule never changes how a breach counts."
  [{:keys [rules rule-dirs levels] :or {levels {}}}]
  (let [loaded (mapv #(load-rule rule-dirs %) rules)]
    (check-levels! levels loaded)
    (mapv #(assoc % :level (get levels (:id %) :error)) loaded)))

(defn exempt?
  "Whether the repository with `facts` skips the rule: the fact :skip names
  it, or for a rule with :skip-from :config the :skip of the config alone,
  so that a repository cannot exempt itself in its .krei.edn."
  [{:keys [id skip-from]} facts]
  (contains? (set (get facts (if (= :config skip-from) :configured-skip :skip))) id))

(defn applies?
  "Whether the rule holds for `facts`: every fact of :when is set, none of
  :unless is, and the repository does not skip it. A fact is set when it
  has a value other than false, so {:maven-verify false} opts out on both
  sides."
  [{:keys [when unless] :as rule} facts]
  (and (every? #(get facts %) when)
       (not-any? #(get facts %) unless)
       (not (exempt? rule facts))))

(defn- leaves!
  "Throws the problem of a rule naming `path`, which leaves the repository."
  [path]
  (throw (ex-info (str "the path " path " leaves the repository") {:krei/problem :rule})))

(defn- within
  "What `f` returns for the checkout at `dir` and `path`, f being one of
  briko.fs's containment functions. A path that climbs out of `dir` or
  passes through a symbolic link is a rule problem."
  [f dir path]
  (try
    (f dir path)
    (catch clojure.lang.ExceptionInfo e
      (if (#{:briko.fs/escapes :briko.fs/through-symlink} (:type (ex-data e)))
        (leaves! path)
        (throw e)))))

(defn relative-path
  "`path` as a normalised relative path when it names a file inside the
  repository and outside its .git directory, a rule problem otherwise.
  briko.fs/relative-path refuses an absolute path, a .. component and NUL;
  .git is krei's own policy, since a rule writing there would rewrite the
  repository's history or configuration. It is refused in any letter case,
  because a case-insensitive file system such as macOS's default one opens
  the same directory for .GIT."
  [path]
  (let [p (try (bfs/relative-path path)
               (catch clojure.lang.ExceptionInfo e
                 (if (bfs/refusal? e) (leaves! path) (throw e))))]
    (when (some #(= ".git" (str/lower-case %)) (str/split p #"/"))
      (leaves! path))
    p))

(defn- checkout-file?
  "Whether `path` names a regular file of the checkout at `dir`: not a
  symlink, and not reached through a symlinked directory, so krei never
  reads, and then commits, a file from outside the repository."
  [dir path]
  (try
    (fs/regular-file? (bfs/resolve-within dir path) {:nofollow-links true})
    (catch clojure.lang.ExceptionInfo e
      (if (bfs/refusal? e) false (throw e)))))

(defn- template-text
  "The text of the file `template` beside the rule, or nil when there is none."
  [{:keys [dir resource-dir]} template]
  (relative-path template)
  (if dir
    (let [p (fs/path dir template)] (when (fs/regular-file? p) (slurp (str p))))
    (some-> (io/resource (str resource-dir "/" template)) slurp)))

(defn- beside-rule
  "The text of the file `template` beside the rule, which must exist."
  [rule template]
  (or (template-text rule template)
      (throw (ex-info (str "no template " template) {:krei/problem :rule}))))

(defn- copied
  "The bytes of `source`, as another rule writes it in this run if one does,
  else as the checkout at `dir` holds it."
  [dir source pending]
  (let [planned (get pending source)]
    (cond
      (bytes? planned) planned
      (checkout-file? dir source) (fs/read-all-bytes (fs/path dir source))
      :else (throw (ex-info (str "no file " source " to copy") {:krei/problem :rule})))))

(defn- preserved
  "`text` with every match of each `patterns` regex replaced by the match of
  the existing file at `path` whose first group is the same, so a value such
  as a pinned version stays as the repository has it once the file exists."
  [text dir path patterns]
  (if (and (seq patterns) (checkout-file? dir path))
      (let [existing (slurp (str (fs/path dir path)))]
        (reduce (fn [text pattern]
                  (let [re (re-pattern pattern)
                        kept (into {} (for [[whole k] (re-seq re existing)] [k whole]))]
                    (str/replace text re (fn [[whole k]] (get kept k whole)))))
                text
                patterns))
      text))

(defn- current
  "The bytes of the file `path` of the checkout at `dir`, :other when
  something else is there (a link, a directory, a file reached through a
  link), or nil when nothing is."
  [dir path]
  (let [p (fs/path dir path)]
    (when (fs/exists? p {:nofollow-links true})
      (if (checkout-file? dir path) (fs/read-all-bytes p) :other))))

(defn- utf-8
  "The text of `bytes`, or nil when they are no valid UTF-8."
  [^bytes bytes]
  (try
    (str (.decode (-> java.nio.charset.StandardCharsets/UTF_8
                      .newDecoder
                      (.onMalformedInput java.nio.charset.CodingErrorAction/REPORT)
                      (.onUnmappableCharacter java.nio.charset.CodingErrorAction/REPORT))
                  (java.nio.ByteBuffer/wrap bytes)))
    (catch java.nio.charset.CharacterCodingException _ nil)))

(defn- edited
  "The file `path` as the other rules of the run leave it, or as the
  checkout at `dir` holds it, with `f` applied to its text. A file that is
  no valid UTF-8 keeps its bytes when `f` changes nothing, and is an error
  otherwise, since writing the text back would replace every undecodable
  byte with U+FFFD."
  [dir path f pending]
  (let [before (get pending path (current dir path))]
    (if (bytes? before)
      (if-let [text (utf-8 before)]
        (let [after (f text)]
          (if (= text after) before (.getBytes ^String after "UTF-8")))
        (let [text (String. ^bytes before "UTF-8")]
          (if (= text (f text))
            before
            (throw (ex-info (str path " is no valid UTF-8, so it cannot be edited") {:krei/problem :rule})))))
      :skip)))

(defn- group-refs
  "`replacement` with each group reference ($1, ${name}) swapped for a marker
  that rendering leaves alone, and the references in marker order. As in
  java.util.regex, a $ takes the most digits that still name a group of
  `re`, and a backslash makes the next character literal."
  [replacement re]
  (let [groups (.groupCount (re-matcher re ""))
        refs (atom [])
        mark (fn [ref] (swap! refs conj ref) (str \uE000 (dec (count @refs)) \uE001))
        marked (str/replace replacement #"\\(.)|\$(\d+)|\$\{([A-Za-z][A-Za-z0-9]*)\}"
                            (fn [[_ literal digits named]]
                              (cond
                                literal literal
                                named (mark named)
                                :else (let [n (or (last (filter #(<= (parse-long %) groups)
                                                                (map #(subs digits 0 %) (range 1 (inc (count digits))))))
                                                  (subs digits 0 1))]
                                        (str (mark (parse-long n)) (subs digits (count n)))))))]
    [marked @refs]))

(defn- replaced
  "`text` with each [pattern replacement] of `replacements` applied to every
  match; a replacement refers to the groups of its pattern as $1, $2 and so on.
  Only the replacement as the rule writes it refers to groups: the facts it
  renders are written as they are, whatever $ or \\ they hold."
  [text replacements facts]
  (reduce (fn [text [pattern replacement]]
            (let [re (re-pattern pattern)
                  [marked refs] (group-refs replacement re)
                  rendered (facts/render marked facts)
                  m (re-matcher re text)
                  out (StringBuilder.)]
              (while (.find m)
                (.appendReplacement m out (java.util.regex.Matcher/quoteReplacement
                                           (str/replace rendered #"\uE000(\d+)\uE001"
                                                        (fn [[_ i]]
                                                          (let [ref (nth refs (parse-long i))]
                                                            (or (if (string? ref) (.group m ^String ref) (.group m (int ref))) "")))))))
              (.appendTail m out)
              (str out)))
          text
          replacements))

(defn- rendered-body
  "`body` rendered with `facts`, or :absent when it renders blank."
  [body facts]
  (let [text (facts/render body facts)]
    (if (str/blank? text) :absent text)))

(defn- rendered-markdown
  "The :markdown `spec` with its header and section bodies rendered."
  [spec facts]
  (cond-> (update spec :sections (fn [sections]
                                   (mapv #(cond-> % (string? (:body %)) (update :body rendered-body facts)) sections)))
    (:header spec) (update :header facts/render facts)))

(defn- edit?
  "Whether `spec` edits a file in place instead of writing all of it."
  [spec]
  (boolean (and (map? spec) (or (:replace spec) (:markdown spec)))))

(defn- content
  "The bytes `spec` puts into the file `path` of the checkout at `dir`, or :absent."
  [rule dir path spec facts pending]
  (cond
    (= :absent spec) :absent
    (:copy spec) (copied dir (relative-path (facts/render (:copy spec) facts)) pending)
    (:template spec) (.getBytes ^String (preserved (facts/render (beside-rule rule (:template spec)) facts) dir path (:preserve spec)) "UTF-8")
    (:verbatim spec) (let [path (facts/render (:verbatim spec) facts)]
                       (if-let [text (template-text rule path)]
                         (.getBytes ^String text "UTF-8")
                         (if (:optional spec)
                           :skip
                           (throw (ex-info (str "no template " path) {:krei/problem :rule})))))
    (contains? spec :text) (.getBytes ^String (facts/render (:text spec) facts) "UTF-8")
    (edit? spec) (edited dir path #(cond-> %
                                     (:replace spec) (replaced (:replace spec) facts)
                                     (:markdown spec) (markdown/edit (rendered-markdown (:markdown spec) facts)))
                         pending)
    :else (throw (ex-info (str "the rule " (name (:id rule)) " holds an unknown file " (pr-str spec)) {:krei/problem :rule}))))


(defn- comparable
  "`content` in a form = compares by value: bytes as a vector."
  [content]
  (if (bytes? content) (vec content) content))

(defn- glob?
  "Whether `path` holds a glob character."
  [path]
  (boolean (re-find #"[*?\[{]" path)))

(defn- matching
  "The files of the checkout at `dir` the glob `pattern` matches."
  [dir pattern]
  (->> (fs/glob dir pattern {:hidden true})
       (filter #(fs/regular-file? % {:nofollow-links true}))
       (map #(str (fs/relativize dir %)))
       (remove #(some #{".git"} (map str (seq (fs/path %)))))
       sort))

(defn- entries
  "Every [path spec facts] that `rule` holds for the facts `facts`, with
  :each expanded and :absent and edit globs resolved against the checkout at
  `dir`. An edit of a single path stays planned whether or not the file
  exists, since another rule may write it in the same run; `edited` skips it
  when neither does."
  [rule dir facts]
  (for [scope (if-let [each (:each rule)]
                (map #(assoc facts :each %) (get facts each))
                [facts])
        [path spec] (sort-by key (:files rule))
        :let [rendered (facts/render path scope)]
        target (cond
                 (and (or (= :absent spec) (edit? spec)) (glob? rendered)) (matching dir rendered)
                 :else [(relative-path rendered)])]
    [target spec scope]))

(defn changes
  "What the checkout at `dir` needs for `rules` to hold, given `facts`:
  [{:rule :path :action :content}] with :action one of :create, :update or
  :delete. Two rules disagreeing about one file is an error. A copy reads
  what the other rules write and edit in the same run, so it never lags a
  run behind, and a replacement edits the file as they leave it, one
  replacing rule after another."
  [rules dir facts]
  (let [claims (map-indexed #(assoc %2 :order %1)
                            (for [rule rules
                                  :when (applies? rule facts)
                                  [path spec scope] (entries rule dir facts)]
                              {:rule rule :path path :spec spec :facts scope}))
        kind #(cond (not (map? (:spec %))) :write (:copy (:spec %)) :copy (edit? (:spec %)) :replace :else :write)
        resolve (fn [pending {:keys [rule path spec facts order]}]
                  {:rule (:id rule) :path path :order order :content (content rule dir path spec facts pending)})
        written (map #(resolve {} %) (filter #(= :write (kind %)) claims))
        ;; a skipped optional file writes nothing, so it hides nothing the
        ;; checkout holds at its path from the copies and edits after it
        pending (into {} (comp (remove #(= :skip (:content %))) (map (juxt :path :content))) written)
        edit (fn [[done pending] claim]
               (let [change (resolve pending claim)]
                 (if (= :skip (:content change))
                   [done pending]
                   [(assoc done (:path change) change) (assoc pending (:path change) (:content change))])))
        ;; edits run before the copies, which read the edited files, and
        ;; edits of a copied file run after it, so neither lags a run behind
        copied? (set (map :path (filter #(= :copy (kind %)) claims)))
        edits (filter #(= :replace (kind %)) claims)
        [edited-first pending] (reduce edit [{} pending] (remove (comp copied? :path) edits))
        copies (map #(resolve pending %) (filter #(= :copy (kind %)) claims))
        ;; whole-file writes and copies are compared before any edit of
        ;; their path replaces them, since an edit resolves against only one
        ;; of them
        _ (doseq [[path claims] (group-by :path (remove #(= :skip (:content %)) (concat written copies)))
                  :when (< 1 (count (distinct (map (comp comparable :content) claims))))]
            (throw (ex-info (str "the rules " (str/join ", " (map (comp name :rule) (sort-by :order claims))) " disagree about " path)
                            {:krei/problem :rule})))
        pending (into pending (map (juxt :path :content)) copies)
        [edited-last _] (reduce edit [{} pending] (filter (comp copied? :path) edits))
        replacements (merge edited-first edited-last)
        first-claim (into {} (map (juxt key (comp :order first val))) (group-by :path claims))
        wanted (->> (concat (remove #(contains? replacements (:path %)) (concat written copies))
                            (map #(assoc % :order (first-claim (:path %))) (vals replacements)))
                    (remove #(= :skip (:content %)))
                    (sort-by :order)
                    (map #(dissoc % :order)))
        by-path (group-by :path wanted)]
    (->> (distinct (map :path wanted))
         (map #(first (by-path %)))
         (keep (fn [{:keys [path content] :as change}]
                 (let [existing (current dir path)]
                   (cond
                     (and (= :absent content) existing) (assoc change :action :delete)
                     (= :absent content) nil
                     (nil? existing) (assoc change :action :create)
                     (= (comparable existing) (comparable content)) nil
                     :else (assoc change :action :update)))))
         vec)))

(defn apply!
  "Writes `changes` into the checkout at `dir`. Each path is resolved below
  `dir` without passing through a symbolic link, and parent directories are
  created the same way, so nothing is written or created outside the
  repository."
  [dir changes]
  (doseq [{:keys [path action content]} changes]
    (if (= :delete action)
      (let [p (within bfs/resolve-within dir path)]
        (when (fs/exists? p {:nofollow-links true})
          (fs/delete-tree p)))
      ;; the rename of atomic-write! replaces a regular file or a symbolic
      ;; link at the path without following the link, so the path always
      ;; holds either the old file or the new one; a directory cannot be
      ;; renamed over and is removed first. A regular file's mode is set on
      ;; the staged file before the rename, so an executable script never
      ;; shows without its executable bits.
      (let [p (within bfs/create-parents-within! dir path)]
        (when (fs/directory? p {:nofollow-links true})
          (fs/delete-tree p))
        (bfs/atomic-write! p content {:mode :keep})))))

(defn- first-match
  "The 1-based line of the first match of `pattern` in `text` whose first
  group is not in `allowed`, or nil."
  [pattern text allowed]
  (let [m (re-matcher (re-pattern pattern) text)]
    (loop []
      (when (.find m)
        (if (and (pos? (.groupCount m)) (contains? allowed (.group m 1)))
          (recur)
          (inc (count (filter #{\newline} (subs text 0 (.start m))))))))))

(defn- glob-matches?
  "Whether the relative `path` matches the glob `pattern`."
  [pattern path]
  (.matches (.getPathMatcher (java.nio.file.FileSystems/getDefault) (str "glob:" pattern)) (fs/path path)))

(defn gate-problems
  "What keeps the job named `gate` in the workflow `text` from failing
  whenever another job of the workflow fails. GitHub counts a skipped job as
  passing a required check, so the gate has to run always, and it has to
  need every other job itself, since a job skipped behind a failed one
  would otherwise pass it."
  [text gate]
  (let [jobs (try (get (yaml/parse-string text :keywords false) "jobs")
                  (catch Exception _ ::invalid))
        [id job] (when (map? jobs)
                   (first (filter (fn [[id job]] (= gate (get job "name" id))) jobs)))
        needs (let [n (get job "needs")] (set (if (string? n) [n] n)))
        missing (sort (remove (conj needs id) (keys (when (map? jobs) jobs))))]
    (cond
      (= ::invalid jobs) ["is no valid YAML"]
      (nil? job) [(str "has no job named " gate)]
      :else (cond-> []
              (not (str/includes? (str (get job "if")) "always()"))
              (conj (str "runs " gate " only when every job it needs succeeds, so a failure skips it, which passes a required check; give it if: always()"))
              (seq missing)
              (conj (str "lets " gate " pass without " (str/join ", " missing) ", which it does not need"))))))

(defn- runs-before?
  "Whether running the command `id` of `commands` runs the command `wanted`
  first: a path of :depends leads there. A command `commands` does not hold,
  such as one of a breto group, leads nowhere."
  [commands id wanted]
  (let [depends #(let [ids (get-in commands [% :depends])] (when (sequential? ids) ids))]
    (loop [open (vec (depends id)) seen #{}]
      (let [id (peek open)]
        (cond
          (empty? open) false
          (= wanted id) true
          (contains? seen id) (recur (pop open) seen)
          :else (recur (into (pop open) (depends id)) (conj seen id)))))))

(defn command-problems
  "What the breto project `project` lacks of the commands `wanted`, {command
  [the commands that have to run before it]}. `project` is nil when the
  repository holds no such file and :invalid when the file is no EDN map.
  Only commands the project defines itself count. breto checks the shape of
  the rest, so :commands or :depends of another type count as empty."
  [project wanted]
  (let [commands (let [c (when (map? project) (:commands project))] (if (map? c) c {}))
        names (sort (keys wanted))]
    (cond
      (nil? project) [(str "is no file of the repository; it has to define " (str/join ", " names))]
      (= :invalid project) ["is no valid EDN map"]
      :else (concat
             (for [id names :when (not (contains? commands id))]
               (str "defines no command " id))
             (for [id names
                   :when (contains? commands id)
                   before (wanted id)
                   :when (not (runs-before? commands id before))]
               (str "lets " id " run without " before ", which it does not depend on"))))))

(defn- project
  "The map the EDN file `path` of the checkout at `dir` holds as `change`,
  the change of the run to it, leaves it; nil without a regular file there,
  :invalid for anything but one map within the bounds of briko.edn."
  [dir path {:keys [action content] :as change}]
  (try
    (cond
      (= :delete action) nil
      change (edn/read-bytes content {:expect map?})
      (checkout-file? dir path) (edn/read-file (str (fs/path dir path)) {:expect map?}))
    (catch clojure.lang.ExceptionInfo e
      (if (edn/refusal? e) :invalid (throw e)))))

(defn violations
  "What the checkout at `dir` breaks of the checks in `rules`, which krei
  reports but cannot fix: a fact of :expect with another value, a match of
  a :forbid pattern in a file its glob selects, unless the first group of
  the match is listed in the fact :allow names, a workflow a glob of
  :gates selects whose gate job can pass while another job fails (see
  `gate-problems`), and a breto project file named in :commands that lacks
  a command or its dependency (see `command-problems`). The files are read
  as `changes` leave them, so a breach the same run fixes is none. :level
  is the level of the rule.
  [{:rule :level :path :message}]"
  ([rules dir facts] (violations rules dir facts []))
  ([rules dir facts changes]
  (let [changed (into {} (map (juxt :path identity)) changes)
        files (fn [glob]
                (->> (concat (matching dir glob)
                             (filter #(glob-matches? glob %) (keys changed)))
                     distinct
                     (remove #(= :delete (:action (changed %))))
                     sort))
        text (fn [path]
               (if-let [{:keys [content]} (changed path)]
                 (String. ^bytes content "UTF-8")
                 (slurp (str (fs/path dir path)))))
        levels (into {} (map (juxt :id :level)) rules)]
  (mapv
   #(assoc % :level (or (levels (:rule %)) :error))
   (concat
    (for [rule rules
          :when (applies? rule facts)
          [fact wanted] (sort-by key (:expect rule))
          :let [actual (get facts fact)]
          :when (not= wanted actual)]
      {:rule (:id rule) :message (str (name fact) " is " (pr-str actual) ", expected " (pr-str wanted))})
    (for [rule rules
          :when (applies? rule facts)
          [glob patterns] (sort-by key (:forbid rule))
          path (files glob)
          :let [content (text path)
                allowed (set (map str (get facts (:allow rule))))]
          pattern patterns
          :let [line (first-match pattern content allowed)]
          :when line]
      {:rule (:id rule) :path path :message (str path ":" line " matches " pattern)})
    (for [rule rules
          :when (applies? rule facts)
          [glob gate] (sort-by key (:gates rule))
          path (files glob)
          problem (gate-problems (text path) gate)]
      {:rule (:id rule) :path path :message (str path " " problem)})
    (for [rule rules
          :when (applies? rule facts)
          [path wanted] (sort-by key (:commands rule))
          problem (command-problems (project dir path (changed path)) wanted)]
      {:rule (:id rule) :path path :message (str path " " problem)}))))))
