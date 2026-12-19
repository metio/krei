;; SPDX-FileCopyrightText: The krei Authors
;; SPDX-License-Identifier: CC0-1.0

(ns krei.markdown
  "A Markdown file as its parts: the preamble before the first second-level
  heading, then one section per `## ` heading line, up to the next one. A
  line inside a fenced code block never starts a section. The parts hold
  their text as the file has it, so a file is rebuilt byte for byte from
  the parts an edit leaves alone."
  (:require [clojure.string :as str]))

(defn- fence-after
  "The marker of the fenced code block open after `line`, given `open`, the
  one open before it, or nil."
  [open line]
  (let [[_ indent marker] (re-find #"^( {0,3})(`{3,}|~{3,})" line)]
    (cond
      (nil? marker) open
      (nil? open) marker
      (and (= (first marker) (first open))
           (<= (count open) (count marker))
           (str/blank? (subs line (+ (count indent) (count marker))))) nil
      :else open)))

(defn- heading
  "The title of the `## ` heading `line`, whichever line ending it has, or nil."
  [line]
  (second (re-matches #"## +(.*?)(?: +#+)? *\r?\n?" line)))

(defn parse
  "The parts of `text`: [{:heading nil :text preamble} {:heading h :text …} …]."
  [text]
  (loop [[line & more :as lines] (re-seq #"[^\n]*\n|[^\n]+" text)
         open nil
         parts [{:heading nil :text ""}]]
    (if-not (seq lines)
      parts
      (let [h (when-not open (heading line))]
        (recur more
               (fence-after open line)
               (if h
                 (conj parts {:heading (str/trim h) :text line})
                 (update-in parts [(dec (count parts)) :text] str line)))))))

(defn- joined
  "The text of `parts`. A part krei writes is set off from its neighbours
  by exactly one blank line, and the file ends with one newline after it."
  [parts]
  (reduce (fn [acc [before part]]
            (if (and (seq acc) (or (:managed part) (:managed before)))
              (str (str/trimr acc) "\n\n" (:text part))
              (str acc (:text part))))
          ""
          (map vector (cons nil parts) parts)))

(def ^:private header-pattern
  "The header of a preamble: an HTML comment, a first-level heading line and
  an <img> line, each optional, in that order, with the blank lines around them."
  #"(?s)\A(?:\s*<!--.*?-->)?(?:\s*# [^\n]*\n)?(?:\s*<img [^\n]*>\n)?\s*")

(defn- with-header [[preamble & sections] header]
  (cons (update preamble :text #(str header (subs % (count (re-find header-pattern %))))) sections))

(defn- section-text
  "The section `heading` holding `body`. A `## ` line in the body would start
  a section of its own on the next parse, which the edit leaves standing while
  writing the body again, so the file would grow on every run."
  [heading body]
  (when (next (parse body))
    (throw (ex-info (str "the section " heading " holds a second-level heading; use ### inside it")
                    {:krei/problem :rule})))
  (str "## " heading "\n\n" (str/replace body #"\A\n+|\s+\z" "") "\n"))

(defn- index-of [parts heading]
  (first (keep-indexed #(when (= heading (:heading %2)) %1) parts)))

(defn- with-section
  "`parts` with the section `heading` holding `body`, or without it when
  `body` is :absent. :place puts it at :start, right after the preamble, at
  :end, or {:before h} or {:after h} another section, falling back to the
  end when that section is missing; without :place the section stays where
  it is. Removing the last section leaves the file ending in one newline."
  [parts {:keys [heading body place]}]
  (let [here (index-of parts heading)
        others (vec (remove #(= heading (:heading %)) parts))]
    (if (= :absent body)
      (cond-> others
        (and here (= here (dec (count parts))) (not (str/blank? (:text (peek others)))))
        (update-in [(dec (count others)) :text] #(str (str/trimr %) "\n")))
      (let [part {:heading heading :text (section-text heading body) :managed true}
            at (cond
                 (= :start place) 1
                 (= :end place) (count others)
                 (:before place) (or (index-of others (:before place)) (count others))
                 (:after place) (if-let [i (index-of others (:after place))] (inc i) (count others))
                 here here
                 :else (count others))]
        (vec (concat (subvec others 0 at) [part] (subvec others at)))))))

(defn- crlf?
  "Whether every line of `text` ends in CRLF."
  [text]
  (and (str/includes? text "\r\n") (not (re-find #"(?<!\r)\n" text))))

(defn edit
  "`text` with the :header that `spec` names in place of the header of its
  preamble and each of its :sections set, one after the other. :header and
  each section's :body are already rendered. A file whose lines all end in
  CRLF is edited as LF and written back with CRLF, so its headings are found
  and the parts krei writes match the rest of it."
  [text {:keys [header sections] :as spec}]
  (if (crlf? text)
    (str/replace (edit (str/replace text "\r\n" "\n") spec) "\n" "\r\n")
    (let [parts (cond-> (parse text) header (with-header header))]
      (joined (reduce with-section (vec parts) sections)))))
