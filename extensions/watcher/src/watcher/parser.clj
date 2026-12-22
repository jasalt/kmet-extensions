(ns watcher.parser
  "Line-comment parser adapted from pi-watcher. Not a language parser."
  (:require [clojure.string :as str]))

(def eol #"\r\n|\n|\r")

(defn lines [s] (str/split s eol -1))

(def ^:private styles
  "Line-comment prefixes by lower-case file extension or whole file name."
  (into {}
        (for [[prefixes names]
              {[";"] "clj cljs cljc cljd cljr clje edn bb jank lpy phel el lisp lsp cl scm ss sld rkt fnl hy asm"
               ["#"] "py pyi pyx rb rake gemspec sh bash zsh fish ksh yaml yml toml pl pm r jl ex exs nix cmake mk tcl awk nim cr graphql gql properties env conf janet gd dockerfile containerfile makefile gnumakefile rakefile gemfile justfile .bashrc .zshrc .profile .gitignore .dockerignore .editorconfig"
               ["//"] "c h cc cpp cxx hh hpp hxx m mm java js jsx mjs cjs ts tsx mts cts go rs swift kt kts scala sc cs fs fsx dart zig groovy gradle proto scss sass less jsonc json5 sol glsl wgsl vue svelte astro"
               ["--"] "sql lua hs elm purs adb ads vhd vhdl"
               ["#" "//"] "php tf tfvars hcl"
               [";" "#"] "ini cfg"}
              n (str/split names #" ")]
          [n prefixes])))

(defn- comment-style
  "How line comments look in the file at PATH. Unknown types accept every
  prefix, but only on lines holding nothing else: guessing inside a line would
  let cleanup cut code."
  [path]
  (let [file (str/lower-case (last (str/split (str path) #"[/\\]")))
        prefixes (or (styles file) (styles (last (str/split file #"\."))))]
    {:prefixes (or prefixes ["#" "//" "--" ";"])
     :whole-line? (nil? prefixes)
     ;; ' quotes a form in Lisps and ` a template
     :quotes (if (= [";"] prefixes) #{\"} #{\' \" \`})}))

(defn- prefix-at
  "The comment prefix starting at index I of LINE under STYLE, or nil. `#` and
  `;` count only at the start or after whitespace, so `$#` stays code."
  [^String line i {:keys [prefixes whole-line?]}]
  (let [spaced? (or (zero? i) (re-matches #"\s" (str (nth line (dec i)))))]
    (when-let [prefix (first (filter #(.startsWith line % i) prefixes))]
      (when (and (or spaced? (#{"//" "--"} prefix))
                 (or (not whole-line?)
                     (and (str/blank? (subs line 0 i))
                          (re-find #"^(?:;+|#|//|--)(?:\s|$)" (subs line i)))))
        (if (= ";" prefix) (re-find #"^;+" (subs line i)) prefix)))))

(defn line-comment
  "The line comment on LINE of the file at PATH, or nil."
  [^String line path]
  (let [{:keys [quotes] :as style} (comment-style path)]
    (loop [i 0 quote nil]
      (when (< i (.length line))
        (let [c (.charAt line i)]
          (cond
            (= c \\) (recur (+ i 2) quote)
            quote (recur (inc i) (when (not= c quote) quote))
            (quotes c) (recur (inc i) c)
            :else
            (if-let [prefix (prefix-at line i style)]
              {:start i :prefix prefix :kind (if (str/starts-with? prefix ";") ";" prefix)
               :text (str/trim (subs line (+ i (count prefix))))}
              (recur (inc i) nil))))))))

(defn parse [source path marker]
  (let [comments (mapv #(line-comment % path) (lines source))
        token (str (java.util.regex.Pattern/quote marker) "[!?.]")
        pattern (re-pattern (str "(?i)(?:^(" token ")(?=$|[^A-Za-z0-9_])|\\s(" token ")$)"))]
    (vec
     (keep-indexed
      (fn [i comment]
        (when-let [match (and comment (re-find pattern (:text comment)))]
          (let [text (or (nth match 1) (nth match 2))
                kind (:kind comment)
                start (loop [n i] (if (and (pos? n) (= kind (:kind (nth comments (dec n))))) (recur (dec n)) n))
                end (loop [n i] (if (and (< (inc n) (count comments)) (= kind (:kind (nth comments (inc n))))) (recur (inc n)) n))
                block (str/join "\n" (map (comp str/lower-case :text) (subvec comments start (inc end))))]
            {:path path :line (inc i) :start start :end end :instruction (:text comment)
             :action (case (last text) \! :edit \? :ask :context)
             :id [path block]})))
      comments))))

(defn cleanup
  "Reparse before removing only unchanged handled marker lines; preserve inline code."
  [source path marker ids]
  (let [handled (filter #(contains? ids (:id %)) (parse source path marker))
        line-nos (set (map :line handled))
        sep (or (re-find eol source) "\n")]
    (str/join sep
              (keep-indexed
               (fn [i line]
                 (if (contains? line-nos (inc i))
                   (let [before (subs line 0 (:start (line-comment line path)))]
                     (when-not (str/blank? before) (str/trimr before)))
                   line))
               (lines source)))))
