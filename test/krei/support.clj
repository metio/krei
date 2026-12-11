;; SPDX-FileCopyrightText: The krei Authors
;; SPDX-License-Identifier: CC0-1.0

(ns krei.support
  (:require [babashka.fs :as fs]
            [briko.git :as git]
            [clojure.string :as str]))

(def ^:dynamic *root*
  "The directory of the running test, created and removed by `with-root`."
  nil)

(def ^:dynamic *io*
  "The io options of the running test (see krei.main/run): git reads only
  the test's own config, from an environment that names nothing but it, and
  may clone from local paths; gh is never run."
  nil)

(defn path
  "The path of `parts` below the test's directory."
  [& parts]
  (str (apply fs/path *root* parts)))

(defn with-root
  "Runs `f` in a fresh directory, with git reading only a config of this
  test's own, so commits need no signing key and identity of the machine."
  [f]
  (let [root (str (fs/canonicalize (fs/create-temp-dir {:prefix "krei-test"})))
        gitconfig (str (fs/path root "gitconfig"))]
    (spit gitconfig "[user]\n\tname = krei\n\temail = krei@example.org\n[init]\n\tdefaultBranch = main\n[commit]\n\tgpgsign = false\n[advice]\n\tdetachedHead = false\n")
    (try
      (binding [*root* root
                *io* {:git {:env {}
                            :extra-env {"GIT_CONFIG_GLOBAL" gitconfig "GIT_CONFIG_NOSYSTEM" "1"}
                            :allow-local? true}}]
        (f))
      (finally (fs/delete-tree root)))))

(defn environment
  "The variables the test's git calls add to the environment."
  []
  (get-in *io* [:git :extra-env]))

(defn git
  "Runs git in `dir` and returns its output without trailing whitespace,
  throwing on failure."
  [dir & args]
  (str/trimr (git/git! (vec args) (-> (:git *io*) (dissoc :allow-local?) (assoc :dir (str dir))))))

(defn commit!
  "Writes `files`, {relative-path content}, in `dir` and commits them."
  [dir message files]
  (doseq [[file content] files]
    (fs/create-dirs (fs/parent (fs/path dir file)))
    (spit (str (fs/path dir file)) content))
  (git dir "add" "--all")
  (git dir "commit" "--quiet" "--message" message))

(defn upstream!
  "A bare repository at `name`.git whose main holds `files`, and a work
  clone of it at `name`-work for pushing more commits."
  [name files]
  (let [bare (path (str name ".git"))
        work (path (str name "-work"))]
    (git *root* "init" "--quiet" "--bare" bare)
    (git *root* "clone" "--quiet" bare work)
    (commit! work "initial" files)
    (git work "push" "--quiet" "origin" "main")
    {:url bare :work work}))

(defn push!
  "Commits `files` to the work clone of `upstream` and pushes them to main."
  [{:keys [work]} message files]
  (commit! work message files)
  (git work "push" "--quiet" "origin" "main"))

(defn empty-upstream!
  "A bare repository at `name`.git without any branch, as a forge creates
  one."
  [name]
  (let [bare (path (str name ".git"))]
    (git *root* "init" "--quiet" "--bare" bare)
    {:url bare}))
