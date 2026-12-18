;; SPDX-FileCopyrightText: The krei Authors
;; SPDX-License-Identifier: CC0-1.0

(ns krei.pins
  "Facts read from the pins a repository's own workflows hold. A spec

    {:uses \"metio/ci\"
     :files [\".github/workflows/*.yml\"]
     :exclude [\".github/workflows/warm-cache.yml\"]}

  names an action or reusable workflow by its repository and says which
  files to read; the fact is {:ref <commit> :version <release>} of its
  newest pin, so a file krei renders can follow the pins Renovate moves
  elsewhere. An optional :at-least {:ref :version} is the oldest release
  the fact may name, for a workflow that older releases do not have, and
  the fact when the files pin none. Only a pin at a full 40-digit commit
  with a release in its comment counts: a branch, a tag or a short commit
  is never copied, since the copy would run whatever the name points to
  later."
  (:require [babashka.fs :as fs]
            [briko.fs :as bfs]
            [clojure.string :as str]))

(def default-files
  "The files a spec without :files reads."
  [".github/workflows/*.yml" ".github/workflows/*.yaml"])

(def max-file-bytes
  "The largest file krei reads pins from, in bytes: 1 MiB. A workflow is a
  few KiB; a larger file is no workflow krei should trust."
  1048576)

(defn- problem [message]
  (ex-info message {:krei/problem :fact}))

(defn- glob-matches?
  "Whether the relative `path` matches the glob `pattern`."
  [pattern path]
  (.matches (.getPathMatcher (java.nio.file.FileSystems/getDefault) (str "glob:" pattern)) (fs/path path)))

(defn- checkout-file?
  "Whether `path` names a regular file of the checkout at `dir`, neither a
  symbolic link nor reached through one."
  [dir path]
  (try
    (fs/regular-file? (bfs/resolve-within dir path) {:nofollow-links true})
    (catch clojure.lang.ExceptionInfo e
      (if (bfs/refusal? e) false (throw e)))))

(defn view
  "The files of the checkout at `dir` as `changes` leave them
  ([{:path :action :content}], see krei.rules/changes): {:paths f :text g},
  where (f glob) lists the relative paths of the files the glob matches and
  (g path) returns the text of one."
  [dir changes]
  (let [changed (into {} (map (juxt :path identity)) changes)]
    {:paths (fn [glob]
              (->> (concat (->> (fs/glob dir glob {:hidden true})
                                (map #(str (fs/relativize dir %)))
                                (filter #(checkout-file? dir %)))
                           (filter #(glob-matches? glob %) (keys changed)))
                   distinct
                   (remove #(some #{".git"} (str/split % #"/")))
                   (remove #(= :delete (:action (changed %))))
                   sort))
     :text (fn [path]
             (let [too-large #(problem (str path " is larger than " max-file-bytes " bytes, so krei reads no pins from it"))
                   ^bytes bytes (if-let [{:keys [content]} (changed path)]
                                  content
                                  ;; The size is checked before the read, so a
                                  ;; huge file is never loaded into memory.
                                  (let [p (fs/path dir path)]
                                    (when (< max-file-bytes (fs/size p))
                                      (throw (too-large)))
                                    (fs/read-all-bytes p)))]
               (when (< max-file-bytes (alength bytes))
                 (throw (too-large)))
               (String. bytes "UTF-8")))}))

(defn version
  "The numbers of the release `s`, such as [2026 12 1220427] for
  2026.12.1220427 or [1 4 0] for v1.4.0, or nil when `s` names no release."
  [s]
  (when-let [[_ numbers] (re-matches #"v?(\d+(?:\.\d+)*)" (str s))]
    (mapv parse-long (str/split numbers #"\."))))

(defn- newer?
  "Whether the release numbers `a` come after `b`, comparing number by
  number, with a release that ends earlier coming first."
  [a b]
  (pos? (compare (into a (repeat (max 0 (- (count b) (count a))) -1))
                 (into b (repeat (max 0 (- (count a) (count b))) -1)))))

(defn- uses-pattern
  "The regex of a `uses:` line naming `uses` or a path below it: group 1 is
  the opening quote, group 2 the ref after @, group 3 the first word of the
  comment after it."
  [uses]
  (re-pattern (str "(?m)^[ \\t]*(?:-[ \\t]+)?uses:[ \\t]*([\"']?)"
                   (java.util.regex.Pattern/quote uses)
                   "(?:/[^@\\s\"']*)?@([^\\s\"'#]+)\\1(?:[ \\t]+#[ \\t]*(\\S*)[^\\r\\n]*)?[ \\t]*$")))

(defn occurrences
  "Every pin of `uses` in `text`: [{:ref :comment}], the comment nil when
  the line has none."
  [uses text]
  (for [[_ _ ref comment] (re-seq (uses-pattern uses) text)]
    {:ref ref :comment comment}))

(def ^:private commit #"[0-9a-f]{40}")

(defn- check-spec!
  "Throws the problem of a spec that names no action, holds a key of the
  wrong type, or an :at-least that is no release at a full commit."
  [fact {:keys [uses files exclude at-least] :as spec}]
  (when-not (map? spec)
    (throw (problem (str "the pins spec " (name fact) " is no map"))))
  (when-not (and (string? uses) (re-matches #"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+" uses))
    (throw (problem (str "the pins spec " (name fact) " needs :uses naming an owner/repository, not " (pr-str uses)))))
  (doseq [[k v] {:files files :exclude exclude}
          :when (and (some? v) (not (and (sequential? v) (every? string? v))))]
    (throw (problem (str "the " k " of the pins spec " (name fact) " is no list of globs"))))
  (when (and (some? at-least)
             (not (and (map? at-least)
                       (string? (:ref at-least)) (re-matches commit (:ref at-least))
                       (version (:version at-least)))))
    (throw (problem (str "the :at-least of the pins spec " (name fact)
                         " needs a :ref of 40 hex digits and a release as :version, not " (pr-str at-least))))))

(defn pin
  "The newest of the pins of the action or workflow the spec names among the
  files of `view` it selects and the spec's :at-least, as {:ref :version}, or
  nil when there is none. Only a full 40-digit commit with a release in its
  comment counts. Two commits under the newest release are a problem, since
  nothing tells which one the release is."
  [fact {:keys [uses files exclude at-least] :as spec} {:keys [paths text]}]
  (check-spec! fact spec)
  (let [excluded? (fn [path] (some #(glob-matches? % path) exclude))
        found (for [path (distinct (mapcat paths (or files default-files)))
                    :when (not (excluded? path))
                    {:keys [ref comment]} (occurrences uses (text path))
                    :let [numbers (version comment)]
                    :when (and numbers (re-matches commit ref))]
                {:ref ref :version comment :numbers numbers :path path})
        pins (cond-> (vec found)
               at-least (conj {:ref (:ref at-least) :version (:version at-least)
                               :numbers (version (:version at-least)) :path (str "the :at-least of " (name fact))}))]
    (when (seq pins)
      (let [newest (reduce (fn [a b] (if (newer? (:numbers b) (:numbers a)) b a)) pins)
            same (filter #(= (:numbers newest) (:numbers %)) pins)
            refs (sort (distinct (map :ref same)))]
        (when (< 1 (count refs))
          (throw (problem (str "the pins of " uses " name " (str/join " and " refs) " for one release "
                               (:version newest) " in " (str/join ", " (sort (distinct (map :path same))))
                               ", so " (name fact) " has no single commit"))))
        {:ref (:ref newest) :version (:version newest)}))))

(defn pins
  "The facts the specs of `specs`, {fact spec}, read from `view`: each fact
  whose spec finds a pin, mapped to it."
  [specs view]
  (when (and (some? specs) (not (map? specs)))
    (throw (problem ":pins is no map of facts to specs")))
  (into {} (for [[fact spec] (sort-by (comp str key) specs)
                 :let [found (pin fact spec view)]
                 :when found]
             [fact found])))
