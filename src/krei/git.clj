;; SPDX-FileCopyrightText: The krei Authors
;; SPDX-License-Identifier: CC0-1.0

(ns krei.git
  "Cache clones of managed repositories, and the branch krei proposes its
  changes on. Everything goes through briko.git, which runs the git command
  line without ever waiting for a prompt.

  Every function takes `opts`, the briko.git options of its calls: :runner
  (the briko.process runner, the local one when absent), :env (the
  environment git's decisions read, the process environment when absent)
  and :extra-env, plus :allow-local?, which lets a repository record name a
  local path or file:// URL to clone from."
  (:require [babashka.fs :as fs]
            [briko.fs :as bfs]
            [briko.git :as git]
            [clojure.string :as str])
  (:import (java.nio.channels FileChannel)
           (java.nio.file OpenOption StandardOpenOption)))

(def run-options
  "The briko.process options krei gives every git call over briko.git's
  defaults (no deadline, the last 64 KiB of stderr). The output krei reads
  is a commit or tree id, so 1 MiB of stdout holds it many times over."
  {:max-out-bytes 1048576})

(defn- call-options
  "The briko.git options of a call in `dir` under `opts`."
  [opts dir]
  (merge run-options (dissoc opts :allow-local?) {:dir (str dir)}))

(defn git
  "Runs git in `dir` with `args` and returns briko.process's result map
  {:exit :out :err …}. A git that cannot be started answers exit 127 with
  the reason in :err."
  [opts dir & args]
  (git/git (vec args) (call-options opts dir)))

(defn git!
  "Runs git in `dir` with `args` and returns its trimmed output. Throws
  briko.git's ::failed for a non-zero exit, naming the subcommand and the
  end of stderr."
  [opts dir & args]
  (str/trim (git/git! (vec args) (call-options opts dir))))

(defn clone-url
  "The URL to clone `repository` from: its :url, else host:path. A local
  path or file:// URL is refused unless `opts` holds :allow-local? true, and
  so is a URL that travels unencrypted or names a remote helper program."
  [opts repository]
  (git/clone-url repository (select-keys opts [:allow-local?])))

(defn cache-dir
  "The directory below `cache` holding the clone of the repository at
  `host` and `path`. The host must be a single path component and the path
  a relative one without .. or NUL, so the directory stays inside `cache`:
  krei force-checks-out and cleans it, which must never reach a working
  copy elsewhere. A record that fails this is a repository problem."
  [cache {:keys [host path]}]
  (let [refuse! #(throw (ex-info (str "the repository " host "/" path " has no directory inside the cache")
                                 {:krei/problem :repository}))
        part #(try (bfs/relative-path %)
                   (catch clojure.lang.ExceptionInfo e
                     (if (bfs/refusal? e) (refuse!) (throw e))))
        h (part host)]
    (when (str/includes? h "/")
      (refuse!))
    (str (fs/path cache h (part path)))))

(defn with-clone-lock
  "Calls `f` while holding the lock of the clone at `dir`, and returns what
  it returns. The lock is the file `dir`.lock beside the clone, so clean -x
  never removes it, and is held exclusively across processes and across
  the jobs of one run. A clone whose lock somebody else holds is refused
  with a :repository problem, never waited for: whatever holds it fetches,
  resets and cleans the same working tree."
  [dir f]
  (let [file (fs/path (str dir ".lock"))
        _ (fs/create-dirs (fs/parent file))
        channel (FileChannel/open file (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE]))]
    (try
      (let [lock (try (.tryLock channel)
                      ;; the JVM refuses a second lock on a file it already
                      ;; locks, which is another job of this run
                      (catch Exception e
                        (when-not (= "java.nio.channels.OverlappingFileLockException" (.getName (class e)))
                          (throw e))))]
        (when-not lock
          (throw (ex-info (str "the clone at " dir " is in use by another krei run") {:krei/problem :repository})))
        (f))
      ;; closing the channel releases its lock
      (finally (.close channel)))))

(defn- rev
  "The object id `spec` names in the checkout at `dir`, or nil when it
  names none. Runs briko.git/rev, which passes `spec` after
  --end-of-options and throws briko.git's ::failed for any failure other
  than a missing object, so a broken repository is never read as an
  absent revision."
  [opts dir spec]
  (git/rev dir spec (dissoc opts :allow-local?)))

(defn- rev!
  "The object id `spec`, one of krei's own revisions such as HEAD^, names
  in the checkout at `dir`. Throws when it names none, since krei only asks
  for revisions a checkout it made always has."
  [opts dir spec]
  (or (rev opts dir spec)
      (throw (ex-info (str "the checkout at " dir " has no " spec) {:spec spec}))))

(defn- branches?
  "Whether origin holds any branch, as the last fetch saw it."
  [opts dir]
  (not (str/blank? (git! opts dir "for-each-ref" "--count=1" "--format=%(refname)" "refs/remotes/origin/"))))

(defn- unborn!
  "Empties the checkout at `dir` onto the unborn `branch`, for a remote
  without any branch: HEAD names `branch` before its first commit, and the
  index and the working tree hold nothing. A local `branch` left by an
  earlier run whose push failed is deleted, so the first commit has no
  parent."
  [opts dir branch]
  (let [ref (str "refs/heads/" (git/operand branch))]
    (when (rev opts dir ref)
      (git! opts dir "update-ref" "-d" ref))
    (git! opts dir "symbolic-ref" "HEAD" ref)
    (git! opts dir "read-tree" "--empty")
    (git! opts dir "clean" "--quiet" "--force" "-d" "-x")))

(defn checkout!
  "A clean checkout of the default branch of `repository` at `dir`, cloned
  on first use and fetched afterwards. Returns the commit checked out, or
  nil when origin holds no branch at all, as a repository just created
  does: the checkout is then empty, on the default branch before its first
  commit. A remote holding branches but not the default one is an error."
  [opts dir {:keys [default-branch] :as repository}]
  (if (fs/directory? (fs/path dir ".git"))
    (git! opts dir "fetch" "--quiet" "--prune" "origin")
    (do (fs/create-dirs (fs/parent dir))
        (git! opts (fs/parent dir) "clone" "--quiet" "--no-checkout" "--" (clone-url opts repository) (str dir))))
  (let [start (str "origin/" default-branch)]
    (cond
      (rev opts dir (str "refs/remotes/" start)) (do (git! opts dir "checkout" "--quiet" "--force" "--detach" start)
                                                     (git! opts dir "clean" "--quiet" "--force" "-d" "-x")
                                                     (rev! opts dir "HEAD"))
      (branches? opts dir) (throw (ex-info (str "origin has no branch " default-branch) {:krei/problem :repository}))
      :else (do (unborn! opts dir default-branch) nil))))

(defn commit!
  "Commits the files `paths` of the checkout at `dir` onto `branch`, started
  from the commit checked out. A path the repository's .gitignore ignores is
  staged all the same, since krei planned it and compares the working tree,
  ignored files included. A branch name starting with - is refused, since
  git would read it as an option."
  [opts dir branch message signoff paths]
  (git! opts dir "checkout" "--quiet" "-B" (git/operand branch))
  (apply git! opts dir "add" "--all" "--force" "--" paths)
  (apply git! opts dir "commit" "--quiet" "--message" message (when signoff ["--signoff"])))

(defn publish!
  "Pushes `branch` to origin, replacing what is there. Returns false when
  origin already holds the same files there on the same base commit, so
  nothing was pushed. A branch on an older base is pushed even with the same
  files, since it could not be fast-forwarded onto the default branch."
  [opts dir branch]
  (if (and (= (rev opts dir (str "refs/remotes/origin/" branch "^{tree}")) (rev! opts dir "HEAD^{tree}"))
           (= (rev opts dir (str "refs/remotes/origin/" branch "^")) (rev! opts dir "HEAD^")))
    false
    (do (git! opts dir "push" "--quiet" "--force" "origin" (str "HEAD:refs/heads/" (git/operand branch)))
        true)))

(defn publish-first!
  "Pushes the commit checked out at `dir` as the first commit of `branch`
  on origin. Without --force, so a branch someone created since the fetch
  is never replaced: git refuses the push."
  [opts dir branch]
  (git! opts dir "push" "--quiet" "origin" (str "HEAD:refs/heads/" (git/operand branch)))
  true)
