;; SPDX-FileCopyrightText: The krei Authors
;; SPDX-License-Identifier: CC0-1.0

(ns krei.inventory
  "The repositories krei can manage, read from the inventory aro writes:
  a map from source id to repository records."
  (:require [babashka.fs :as fs]
            [briko.inventory :as briko])
  (:import (java.nio.file FileSystems)))

(defn id
  "The id krei matches globs and facts against, host/path. aro names a
  repository host:path; krei keeps its own form because every include,
  exclude and facts pattern of a configuration is written against it."
  [{:keys [host path]}]
  (str host "/" path))

(defn- merge-records
  "One record of the repository several sources record, from `records` in
  the order of their sources. Its topics and properties are those of every
  record; a property or any other field the records disagree on keeps the
  value of the first record. Sources fetched at different times can
  disagree on any field, and a repository listed twice would be cloned,
  checked and synced twice in one run."
  [records]
  (let [properties (apply merge (reverse (keep :properties records)))]
    (cond-> (assoc (first records) :topics (into [] (comp (mapcat :topics) (distinct)) records))
      properties (assoc :properties properties))))

(defn read-inventory
  "Every repository in the inventory at `path`, once each and ordered by
  :id, merging the records of every source naming it. briko.inventory reads
  the file within its bounds and refuses a malformed record instead of
  dropping it."
  [path]
  (->> (try
         (:sources (briko/read-file path))
         (catch clojure.lang.ExceptionInfo e
           (if (= ::briko/missing (:type (ex-data e)))
             (throw (ex-info (str "no inventory at " path "; run aro fetch first") {:krei/problem :config} e))
             (throw e))))
       (sort-by key)
       (mapcat val)
       (map #(assoc % :id (id %)))
       (group-by :id)
       (sort-by key)
       (map (comp merge-records val))))

(defn glob-matches?
  "Whether `pattern` matches the repository `id`. `*` stays within one path
  segment, `**` spans several. A malformed pattern is a mistake of the
  config or the command line, refused as such."
  [pattern id]
  (let [matcher (try
                  (.getPathMatcher (FileSystems/getDefault) (str "glob:" pattern))
                  (catch java.util.regex.PatternSyntaxException e
                    (throw (ex-info (str "the glob " pattern " is invalid: " (.getDescription e))
                                    {:krei/problem :config} e))))]
    (.matches matcher (fs/path id))))

(defn matches?
  "Whether `pattern` matches the name or the id of `repository`."
  [pattern {:keys [name id]}]
  (or (glob-matches? pattern name) (glob-matches? pattern id)))

(defn- matches-any? [patterns repository]
  (some #(matches? % repository) patterns))

(defn select
  "The repositories of `inventory` the config manages, narrowed to those
  matching one of `filters` when any are given."
  [{:keys [include exclude archived forks]} inventory filters]
  (cond->> inventory
    (seq include) (filter #(matches-any? include %))
    (seq exclude) (remove #(matches-any? exclude %))
    (not archived) (remove :archived)
    (not forks) (remove :fork)
    (seq filters) (filter #(matches-any? filters %))))
