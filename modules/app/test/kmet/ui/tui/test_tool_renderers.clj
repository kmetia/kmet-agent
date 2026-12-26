(ns kmet.ui.tui.test-tool-renderers
  "Headless tests for the hiccup-compiled built-in tool renderers: the
   element-tree conversions must produce the same visible output the
   imperative builders did (line caps, expand hints, truncation warns,
   error text)."
  (:require [clojure.string :as str]
            [clojure.test :as t :refer [deftest is testing]]
            [babashka.fs :as fs]
            [kmet.tui.core :as core]
            [kmet.tui.utils :as utils]
            [kmet.ui.tui.tool-renderers :as r]
            [kmet.tui.theme :as theme]
            [kmet.test-tmp :as test-tmp]))

(def ^:private th theme/dark-theme)

(defn- plain
  "Render a renderer result headlessly, ANSI-stripped."
  [comp width]
  (when comp
    (mapv utils/strip-ansi-codes
          (core/render comp width))))

(deftest test-bash-call
  (testing "short command renders as one line, timeout suffix intact"
    (let [lines (plain (r/render-bash-call "bash" {:command "ls -la" :timeout 60}
                                           th 60 {:expanded false}) 60)]
      (is (= 1 (count lines)))
      (is (str/includes? (first lines) "$ ls -la (timeout 60s)"))))
  (testing "collapsed renders a multiline command verbatim, like expanded"
    (let [cmd (str "python3 - <<'EOF'\n"
                   (str/join "\n" (mapv #(str "body " %) (range 10)))
                   "\nEOF")
          lines (plain (r/render-bash-call "bash" {:command cmd} th 60 {:expanded false}) 60)]
      (is (= 12 (count lines)) "the whole command, no cap")
      (is (str/starts-with? (first lines) "$ python3 - <<'EOF'"))
      (is (some #(str/includes? % "body 9") lines) "the tail renders")
      (is (str/includes? (peek lines) "EOF"))
      (is (not-any? #(str/includes? % "toggle") lines) "no expand hint")))
  (testing "collapsed wraps a long single-line command in full"
    (let [cmd (str "echo " (str/join " " (repeat 200 "word")))
          lines (plain (r/render-bash-call "bash" {:command cmd} th 60 {:expanded false}) 60)]
      (is (> (count lines) 9) "more than the old 8-line head plus hint")
      (is (str/ends-with? (str/trimr (peek lines)) "word"))
      (is (not-any? #(str/includes? % "toggle") lines) "no expand hint")))
  (testing "expanded renders the command verbatim (pi parity)"
    (let [cmd (str/join "\n" (mapv #(str "line " %) (range 12)))
          lines (plain (r/render-bash-call "bash" {:command cmd} th 60 {:expanded true}) 60)]
      (is (= 12 (count lines)))
      (is (str/includes? (peek lines) "line 11"))))
  (testing "missing command keeps the `$ ...` placeholder"
    (let [lines (plain (r/render-bash-call "bash" {} th 60 {:expanded false}) 60)]
      (is (= 1 (count lines)))
      (is (str/includes? (first lines) "$ ...")))))

(deftest test-shell-call-renderer
  (testing "the shared shell-call renderer takes the prompt (pi: createShellRenderers)"
    (let [lines (plain ((r/shell-call-renderer "ps $") "powershell" {:command "Get-ChildItem"}
                                                       th 60 {})
                       60)]
      (is (= 1 (count lines)))
      (is (str/includes? (first lines) "ps $ Get-ChildItem"))))
  (testing "bash is the same renderer with `$` and the timeout suffix"
    (let [lines (plain ((r/shell-call-renderer "$") "bash" {:command "ls" :timeout 5} th 60 {})
                       60)]
      (is (str/includes? (first lines) "$ ls (timeout 5s)")))))

(deftest test-read-call
  (testing "full call shows name + path"
    (let [lines (plain (r/render-read-call "read" {:file_path "a/b.txt"} th 40 {}) 40)]
      (is (= 1 (count lines)))
      (is (str/includes? (first lines) "read a/b.txt"))))
  (testing "compact classification when not expanded"
    (let [comp (r/render-read-call "read" {:file_path "/home/u/proj/SKILL.md"} th 40
                                   {:cwd "/home/u" :expanded false})
          line (first (plain comp 40))]
      (is (str/includes? line "proj") "compact skill label shows parent dir")
      (is (not (str/includes? line "read ")) "no full call form"))))

(deftest test-read-result-line-cap-and-hint
  (testing "collapsed without error renders nothing (call line is the summary)"
    (is (nil? (r/render-read-result "x" false th 60 false nil nil nil {}))))
  (testing "expanded shows every line, no hint"
    (let [content (str/join "\n" (mapv #(str "line-" %) (range 30)))
          lines (plain (r/render-read-result content false th 60 true nil nil nil {}) 60)]
      (is (= 31 (count lines)) "spacer + 30 lines")
      (is (str/starts-with? (second lines) "line-0"))
      (is (not-any? #(str/includes? % "(+") lines))))
  (testing "error + collapsed caps at 10 lines with hint"
    (let [content (str/join "\n" (mapv #(str "line-" %) (range 30)))
          lines (plain (r/render-read-result content true th 60 false nil nil nil {}) 60)]
      (is (= 12 (count lines)) "spacer + 10 lines + more-hint")
      (is (str/starts-with? (second lines) "line-0"))
      (is (str/includes? (peek lines) "... (+20 lines,"))))
  (testing "collapsed error caps a long unbreakable line by visual lines"
    (let [content (apply str (repeat 700 "x"))
          lines (plain (r/render-read-result content true th 60 false nil nil nil {}) 60)]
      (is (= 12 (count lines)) "spacer + 10 visual lines + hint")
      (is (str/includes? (peek lines) "... (+1 lines,")
          "the line not shown in full is the one hidden line reported")))
  (testing "truncation warn renders on the visible path"
    (let [content (str/join "\n" (mapv #(str "l" %) (range 5)))
          truncation {:truncated-by :lines :output-lines 5 :total-lines 99 :max-lines 5}
          lines (plain (r/render-read-result content true th 60 false nil nil truncation {}) 60)]
      (is (some #(str/includes? % "[Truncated: showing 5 of 99") lines))))
  (testing "a byte-cut read reports the kept line count and byte limit"
    (let [truncation {:truncated-by :bytes :output-lines 2 :total-lines 100
                      :output-bytes 50000 :total-bytes 60000 :max-bytes 51200}
          lines (plain (r/render-read-result "a\nb" true th 60 true nil nil truncation {}) 60)]
      (is (some #(str/includes? % "[Truncated: showing 2 of 100 lines (50.0KB limit)]")
                lines))))
  (testing "a minimal truncation map gets a generic warning"
    (let [lines (plain (r/render-read-result "a" false th 60 true nil nil {:truncated true} {}) 60)]
      (is (some #(str/includes? % "[Truncated: output exceeds its limit]") lines)))))

(deftest test-read-result-highlight
  (testing "expanded read highlights by path language (pi: highlightCode)"
    (let [content "(defn foo [x] (+ x 1))"
          render (fn [path is-error ctx-extra]
                   (-> (r/render-read-result content is-error th 60 true
                                             nil nil nil
                                             (merge {:args {:path path}} ctx-extra))
                       (core/render 60)
                       (->> (apply str))))
          gray-esc (theme/get-fg-ansi th :tool-output)
          kw-esc (theme/get-fg-ansi th :syntax-keyword)]
      (testing "known language uses syntax colors, not toolOutput gray"
        (let [s (render "a.clj" false {})
              ;; pi's palette gives syntax punctuation/comment/meta the muted
              ;; color, which toolOutput also uses, so the restyled check is
              ;; "differs from the plain-gray render", not "has no gray".
              plain-gray (render "a.txt" false {})]
          (is (str/includes? s kw-esc) ".clj output is syntax-highlighted")
          (is (not= s plain-gray)
              ".clj output is restyled, not one toolOutput-gray span")))
      (testing "extension case does not matter (canonical language key)"
        (let [s (render "a.CLJ" false {})]
          (is (str/includes? s kw-esc) ".CLJ output is syntax-highlighted")))
      (testing "unknown language falls back to toolOutput gray"
        (let [s (render "a.txt" false {})]
          (is (str/includes? s gray-esc) ".txt output is toolOutput gray")))
      (testing "errors fall back to toolOutput even with a known language"
        (let [s (render "a.clj" true {})]
          (is (str/includes? s gray-esc) "error output is toolOutput gray")
          (is (not (str/includes? s kw-esc)) "error output is not highlighted")))
      (testing "missing path falls back to toolOutput (backward compat)"
        (let [s (-> (r/render-read-result content false th 60 true nil nil nil {})
                    (core/render 60)
                    (->> (apply str)))]
          (is (str/includes? s gray-esc)))))))

(deftest test-write-call-and-result
  (testing "invalid content arg surfaces error text"
    (let [lines (plain (r/render-write-call "write" {:file_path "f" :content :bad} th 40 {}) 40)]
      (is (some #(str/includes? % "[invalid content arg") lines))))
  (testing "content preview capped at 10 + hint"
    (let [content (str/join "\n" (mapv #(str "w-" %) (range 25)))
          lines (plain (r/render-write-call "write" {:file_path "f" :content content} th 60 {}) 60)]
      (is (= 14 (count lines)) "title + 2 spacers + 10 lines + hint")
      (is (str/includes? (peek lines) "... (+15 lines,"))))
  (testing "a long line is capped by visual lines, not logical lines"
    (let [content (str "head " (str/join " " (repeat 200 "word")))
          lines (plain (r/render-write-call "write" {:file_path "f" :content content} th 60 {}) 60)]
      (is (= 14 (count lines)) "title + 2 spacers + 10 wrapped visual lines + hint")
      (is (str/includes? (peek lines) "... (+1 lines,")
          "the line cut mid-wrap is reported as not fully shown")))
  (testing "a long first line hides the following lines behind the same budget"
    (let [content (str "head " (str/join " " (repeat 200 "word")) "\nshort-a\nshort-b")
          lines (plain (r/render-write-call "write" {:file_path "f" :content content} th 60 {}) 60)]
      (is (= 14 (count lines)))
      (is (str/includes? (peek lines) "... (+3 lines,"))
      (is (not-any? #(str/includes? % "short-") lines)
          "the short tail lines stay hidden")))
  (testing "error result renders content"
    (let [lines (plain (r/render-write-result "disk full" true th 40 false) 40)]
      (is (some #(str/includes? % "disk full") lines)))
    (is (nil? (r/render-write-result "ok" false th 40 false))))
  (testing "known-language paths highlight; unknown use toolOutput color"
    (let [content "defn foo [x]\n  (println \"hi\")"
          render (fn [p] (-> (r/render-write-call "write" {:file_path p :content content} th 60 {:expanded true})
                             (core/render 60)
                             ;; drop title + 2 spacers, keep content lines only
                             (subvec 3)))
          clj-lines (render "a.clj")
          txt-lines (render "a.txt")
          gray-esc (theme/get-fg-ansi th :tool-output)
          kw-esc (theme/get-fg-ansi th :syntax-keyword)]
      (is (some #(str/includes? % gray-esc) txt-lines) ".txt content is toolOutput gray")
      ;; syntax punctuation/comment/meta share toolOutput's muted color in
      ;; pi's palette, so assert the restyling and the keyword color.
      (is (not= clj-lines txt-lines) ".clj content is restyled")
      (is (some #(str/includes? % kw-esc) clj-lines) ".clj content is syntax-highlighted"))))

(deftest test-bash-result
  (testing "collapsed keeps the tail of the output, capped, hint at the bottom"
    (let [content (str/join "\n" (mapv #(str "r-" %) (range 12)))
          lines (plain (r/render-bash-result content false th 60 false 1000 2000 nil {}) 60)]
      (is (= 7 (count lines)) "spacer + 5 tail lines + hint")
      (is (str/starts-with? (nth lines 1) "r-7") "the tail is what is kept")
      (is (str/includes? (peek lines) "... (+7 lines,") "the hint is at the bottom")
      (is (not-any? #(str/includes? % "Took") lines)
          "the state line belongs to the component (tail line)")))
  (testing "a wrapped tail still caps the visual window and counts logical lines"
    (let [content (str/join "\n" (concat (mapv #(str "r-" %) (range 9))
                                         [(apply str (repeat 60 "w"))]))
          lines (plain (r/render-bash-result content false th 20 false 1000 2000 nil {}) 20)]
      (is (= 7 (count lines)) "spacer + 5 visual lines + hint")
      (is (str/includes? (peek lines) "... (+7 lines,")
          "the hint counts LOGICAL lines not shown in full: the nine r- lines
           above the wrapped tail are hidden, and the wrapped line is not
           consumed whole")
      (is (every? #(<= (count %) 20) (subvec lines 1 6)) "the window respects the width")))
  (testing "a big body is neither styled nor wrapped past the window"
    (let [content (str/join "\n" (mapv #(str "line " %) (range 2000)))
          wrapped-chars (atom 0)
          orig utils/wrap-text-with-ansi]
      (with-redefs [utils/wrap-text-with-ansi
                    (fn [s w] (swap! wrapped-chars + (count s)) (orig s w))]
        (r/render-bash-result content false th 60 false 1000 2000 nil {}))
      (is (< @wrapped-chars 2000)
          (str "only the tail lines are wrapped, got " @wrapped-chars " chars"))
      (is (= 2001 (count (plain (r/render-bash-result content false th 60 true 1000 2000 nil {}) 60)))
          "expanded still carries every line")))
  (testing "expanded renders every line, no hint"
    (let [content (str/join "\n" (mapv #(str "r-" %) (range 7)))
          lines (plain (r/render-bash-result content false th 60 true 1000 2000 nil {}) 60)]
      (is (= 8 (count lines)) "spacer + 7 lines")
      (is (not-any? #(str/includes? % "(+") lines))))
  (testing "no output and no timing renders an empty body"
    (is (= [] (plain (r/render-bash-result "" false th 60 false nil nil nil {}) 60)))
    (is (= [] (plain (r/render-bash-result nil false th 60 false nil nil nil {}) 60))))
  (testing "truncation warns, and the runtime's own footer is stripped first"
    (let [trunc {:truncated-by :lines :shown-lines 2 :total-lines 99
                 :full-output-path "/tmp/full.txt"}
          content "a\nb\n\n[Full output: /tmp/full.txt. Truncated: showing 2 of 99 lines]"
          lines (plain (r/render-bash-result content false th 100 true 1000 2000 trunc
                                             {:execution-started true}) 100)
          warn "[Full output: /tmp/full.txt. Truncated: showing the last 2 of 99 lines (2000 line limit)]"]
      (is (= ["a" "b"] (mapv str/trim (subvec lines 1 3)))
          "the footer copy inside the body is gone — the warn line is rebuilt")
      (is (some #(= warn (str/trimr %)) lines) "it is rebuilt from the truncation data")
      (is (= 1 (count (filter #(str/includes? % warn) lines))) "…and renders once")))
  (testing "the elapsed/took state line is the component's tail line, not the renderer's"
    (let [partial (plain (r/render-bash-result "x" false th 60 true 1000 nil nil {}) 60)
          done (plain (r/render-bash-result "x" false th 60 true 1000 3000 nil {}) 60)]
      (is (not-any? #(str/includes? % "Elapsed ") partial))
      (is (not-any? #(str/includes? % "Took") done)))))

(deftest test-edit-result-error-leg
  (testing "error content renders indented, one column in (pi: new Text(content, 1, 0))"
    (let [lines (plain (r/render-edit-result "tool blew up" true th 60 false nil nil nil {}) 60)]
      (is (= 2 (count lines)))
      (is (= "" (first lines)))
      (is (= " tool blew up" (str/trimr (second lines))))))
  (testing "an error the preview already showed is suppressed (pi dedup)"
    (is (nil? (r/render-edit-result "same" true th 60 false nil nil nil
                                    {:state {:edit-preview {:error "same"}}}))))
  (testing "success renders nothing"
    (is (nil? (r/render-edit-result "ok" false th 60 false nil nil nil {})))))

(deftest test-edit-result-preview-state
  (let [render (fn [state details]
                 (let [st (atom state)]
                   (r/render-edit-result "ok" false th 60 false nil nil nil
                                         {:state @st :details details
                                          :set-state! (fn [s] (reset! st s))})
                   @st))]
    (testing "a result diff correcting the preview replaces the cached one"
      (is (= {:edit-preview {:success? true :diff "a\nb" :diff-lines ["a" "b"]}}
             (render {} {:diff "a\nb"}))))
    (testing "a matching diff leaves state alone"
      (is (= {:edit-preview {:success? true :diff "d"}}
             (render {:edit-preview {:success? true :diff "d"}} {:diff "d"}))))
    (testing "a failed preview is cleared on a successful result"
      (is (= {} (render {:edit-preview {:success? false :error "e"}} nil))))))

(deftest test-default-renderers
  (testing "default call joins args, truncated to width"
    (let [lines (plain (r/render-default-call "grep" {:pattern "x" :path "y"} th 30 {}) 30)]
      (is (= 1 (count lines)))
      (is (str/includes? (first lines) "grep"))))
  (testing "default result previews 5 lines with expand hint"
    (let [content (str/join "\n" (mapv #(str "d-" %) (range 9)))
          lines (plain (r/render-default-result content false th 60 false) 60)]
      (is (= 7 (count lines)) "spacer + 5 lines + hint")
      (is (str/includes? (peek lines) "... (+4 lines,")))
    (testing "expanded shows everything"
      (let [content (str/join "\n" (mapv #(str "d-" %) (range 9)))
            lines (plain (r/render-default-result content false th 60 true) 60)]
        (is (= 10 (count lines)))))
    (testing "a long unbreakable line is capped by visual lines, not logical lines"
      (let [content (apply str (repeat 370 "x"))
            lines (plain (r/render-default-result content false th 60 false) 60)]
        (is (= 7 (count lines)) "spacer + 5 visual lines + hint")
        (is (str/includes? (peek lines) "... (+1 lines,")
            "the line not shown in full is the one hidden line reported")))
    (testing "fully shown head lines are consumed; only the cut line remains"
      (let [content (str "a\nb\n" (apply str (repeat 700 "x")))
            lines (plain (r/render-default-result content false th 60 false) 60)]
        (is (= 7 (count lines)) "spacer + 5 visual lines + hint")
        (is (= ["a" "b"] (mapv str/trim [(second lines) (nth lines 2)]))
            "the two short lines render in full")
        (is (str/includes? (peek lines) "... (+1 lines,")
            "only the partially shown long line is counted as hidden")))
    (testing "an ANSI-dense line under-fills the first prefix; doubling still caps it"
      (let [content (apply str (for [i (range 3000)]
                                 (str (if (even? i) "\u001b[31m" "\u001b[32m") "ab")))
            lines (plain (r/render-default-result content false th 60 false) 60)]
        (is (= 7 (count lines)) "spacer + 5 visual lines + hint")
        (is (str/includes? (peek lines) "... (+1 lines,"))))))

(deftest test-edit-preview-follows-the-runtime-cwd
  (testing "a relative edit path previews the file in the render context's
            cwd — the edit tool resolves there (resolve-tool-path), so the
            preview must too, or a switched session previews the launch
            directory's file (or reports File not found)"
    (let [dir (str (fs/absolutize (test-tmp/temp-dir! "test-edit-preview-")))]
      (try
        (fs/create-dirs dir)
        (spit (str dir "/note.txt") "one\n")
        (let [comp (r/render-edit-call "edit"
                                       {:path "note.txt"
                                        :edits [{:oldText "one" :newText "two"}]}
                                       th 60
                                       {:cwd dir :args-complete true :state {}
                                        :set-state! (fn [_])})
              lines (plain comp 60)]
          (is (some #(str/includes? % "two") lines)
              "the diff is computed from the cwd's file")
          (is (not-any? #(str/includes? % "File not found") lines)
              "no spurious not-found from the process cwd"))
        (finally (fs/delete-tree dir))))))

(deftest test-edit-preview-uses-the-injected-hub-callback
  (testing "an attached client's edit preview runs the injected hub callback
            instead of reading the local filesystem"
    (let [calls (atom [])
          context {:cwd "/hub/project" :args-complete true :state {}
                   :set-state! (fn [_])
                   :edit-preview-fn
                   (fn [path cwd edits]
                     (swap! calls conj [path cwd edits])
                     {:success? true :diff "-1 hub\n+1 HUB"
                      :diff-lines ["-1 hub" "+1 HUB"]})}
          lines (plain (r/render-edit-call
                        "edit"
                        {:path "note.txt"
                         :edits [{:oldText "hub" :newText "HUB"}]}
                        th 60 context) 60)]
      (is (= 1 (count @calls)) "the preview callback runs once")
      (is (= "note.txt" (ffirst @calls)))
      (is (= "/hub/project" (second (first @calls))))
      (is (some #(str/includes? % "HUB") lines)
          "the hub preview diff renders"))))

(deftest test-docs-classification-uses-the-hub-repo-root
  (testing "the read renderer classifies docs from the hub repo-root answer;
            a known nil answer skips the local README walk"
    (let [dir (str (fs/absolutize (test-tmp/temp-dir! "test-docs-root-")))]
      (try
        (fs/create-dirs dir)
        (spit (str dir "/README.md") "# docs\n")
        (let [context {:cwd dir :expanded false :repo-root dir}
              lines (plain (r/render-read-call "read" {:path "examples/guide.md"}
                                               th 80 context) 60)]
          (is (some #(str/includes? % "read docs examples/guide.md") lines)
              "the hub repo-root classifies a docs path"))
        (let [context {:cwd dir :expanded false :repo-root nil}
              lines (plain (r/render-read-call "read" {:path "examples/guide.md"}
                                               th 80 context) 60)]
          (is (not-any? #(str/includes? % "read docs examples/guide.md") lines)
              "a nil hub answer does not walk the client filesystem")
          (is (some #(str/includes? % "read examples/guide.md") lines)
              "the plain read call path still renders"))
        (finally (fs/delete-tree dir))))))

(deftest test-edit-call-prefers-the-recorded-result-diff
  (testing "a call already carrying the result's :details diff renders that
            diff on the first pass: no filesystem preview computation, and
            render-edit-result agrees with the cached preview (no correction
            frame). Replayed sessions hit this — the filesystem preview would
            read today's file and settle one frame later, marking the
            scrollback dirty"
    (let [dir (test-tmp/temp-dir! "test-edit-recorded-diff-")]
      (try
        (fs/create-dirs dir)
        ;; the current file would preview a lowercase "two"
        (spit (str dir "/note.txt") "one\n")
        (let [st (atom {})
              invalidated (atom 0)
              context {:cwd dir :args-complete true
                       :details {:diff "-1 one\n+1 TWO"}
                       :state @st
                       :set-state! (fn [s] (reset! st s))
                       :invalidate (fn [] (swap! invalidated inc))}
              lines (plain (r/render-edit-call "edit"
                                               {:path "note.txt"
                                                :edits [{:oldText "one" :newText "two"}]}
                                               th 60 context) 60)
              recorded {:success? true :diff "-1 one\n+1 TWO"
                        :diff-lines ["-1 one" "+1 TWO"]}]
          (is (some #(str/includes? % "TWO") lines)
              "the recorded result diff renders")
          (is (not-any? #(str/includes? % "two") lines)
              "the filesystem preview is not used")
          (is (= recorded (:edit-preview @st))
              "the recorded diff is cached as the preview")
          (r/render-edit-result "ok" false th 60 false nil nil nil (assoc context :state @st))
          (is (= recorded (:edit-preview @st)) "no correction rewrites state")
          (is (zero? @invalidated)
              "the result agrees with the recorded preview — no settle frame"))
        (finally (fs/delete-tree dir))))))

(deftest test-edit-call-skips-the-preview-for-an-errored-result
  (testing "a finished errored edit (no recorded diff) renders without the
            filesystem preview: it could only re-derive the failure, and a
            replayed call would read a file from today's worktree. The error
            then renders on the result side (no preview error to dedup)"
    (let [dir (test-tmp/temp-dir! "test-edit-errored-preview-")]
      (try
        (fs/create-dirs dir)
        ;; today's file would preview a lowercase "two"
        (spit (str dir "/note.txt") "one\n")
        (let [st (atom {})
              context {:cwd dir :args-complete true :is-partial false
                       :is-error true
                       :state {}
                       :set-state! (fn [s] (reset! st s))}
              lines (plain (r/render-edit-call "edit"
                                               {:path "note.txt"
                                                :edits [{:oldText "one" :newText "two"}]}
                                               th 60 context) 60)]
          (is (nil? (:edit-preview @st))
              "no filesystem preview is computed or cached")
          (is (not-any? #(str/includes? % "two") lines)
              "the file's would-be diff never reaches the render")
          (let [err-lines (plain (r/render-edit-result
                                  "Could not find the exact text in note.txt."
                                  true th 60 false nil nil nil
                                  (assoc context :state @st)) 60)]
            (is (some #(str/includes? % "Could not find") err-lines)
                "the recorded error renders on the result side")
            (is (nil? (:edit-preview @st)) "and no preview state is written")))
        (finally (fs/delete-tree dir))))))

(deftest test-edit-box-bg-states
  ;; build-edit-box is private; exercise via render-edit-call with a
  ;; complete-args context that skips preview (unrenderable path → pending bg)
  (let [comp (r/render-edit-call "edit" {"file_path" "f.txt"} th 60
                                 {:cwd "." :args-complete false :state {}
                                  :set-state! (fn [_])})
        raw (core/render comp 60)
        ansi (first raw)]
    (testing "pending bg while nothing rendered yet"
      (is (re-find #"\u001b\[48;" (or ansi "")) "box paints a background"))))

(deftest test-codemode-call
  (testing "short code renders as one line"
    (let [lines (plain (r/render-codemode-call "codemode" {:code "(+ 1 2)"} th 60 {:expanded false}) 60)]
      (is (= 1 (count lines)))
      (is (str/includes? (first lines) "codemode $ (+ 1 2)"))))
  (testing "an explicit timeout renders as a suffix"
    (let [lines (plain (r/render-codemode-call "codemode" {:code "1" :timeout 5} th 60 {}) 60)]
      (is (str/includes? (first lines) "(5s)"))))
  (testing "collapsed renders the whole multiline script, like expanded"
    (let [code (str/join "\n" (mapv #(str "(println " % ")") (range 20)))
          lines (plain (r/render-codemode-call "codemode" {:code code} th 60 {:expanded false}) 60)]
      (is (= 20 (count lines)) "the whole script, no cap")
      (is (str/starts-with? (first lines) "codemode $ (println 0)"))
      (is (some #(str/includes? % "(println 19)") lines) "the tail renders")
      (is (not-any? #(str/includes? % "toggle") lines) "no expand hint")))
  (testing "expanded renders the script verbatim"
    (let [code (str/join "\n" (mapv #(str "line " %) (range 12)))
          lines (plain (r/render-codemode-call "codemode" {:code code} th 60 {:expanded true}) 60)]
      (is (= 12 (count lines)))
      (is (str/includes? (peek lines) "line 11"))))
  (testing "missing code keeps the `codemode $ ...` placeholder"
    (let [lines (plain (r/render-codemode-call "codemode" {} th 60 {:expanded false}) 60)]
      (is (= 1 (count lines)))
      (is (str/includes? (first lines) "codemode $ ...")))))

(deftest test-eval-call-uses-the-code-tool-renderer
  (testing "eval reuses the code-tool call renderer with its own label"
    (let [lines (plain (r/render-codemode-call "eval" {:code "(+ 1 2)" :timeout 5} th 60 {}) 60)]
      (is (str/includes? (first lines) "eval $ (+ 1 2)"))
      (is (str/includes? (first lines) "(5s)")))))

(deftest test-codemode-call-strings
  (testing "the strings argument renders verbatim below the code"
    (let [lines (plain (r/render-codemode-call
                        "eval"
                        {:code "(bash ($ \"script\"))"
                         :strings {:script "printf 'a\\nb\\n'"}}
                        th 120 {:expanded false}) 120)]
      (is (= ["eval $ (bash ($ \"script\"))"
              ""
              "$ \"script\":"
              "printf 'a\\nb\\n'"]
             (mapv str/trimr lines)))))
  (testing "many entries render in name order, each with its own label"
    (let [lines (plain (r/render-codemode-call
                        "eval"
                        {:code "(println ($ \"b\")) (println ($ \"a\"))"
                         :strings {"b" "two" :a "one"}}
                        th 120 {}) 120)]
      (is (= ["eval $ (println ($ \"b\")) (println ($ \"a\"))"
              "$ \"a\":" "one" "$ \"b\":" "two"]
             (remove str/blank? (map str/trimr lines))))
      (is (str/starts-with? (first lines) "eval $"))))
  (testing "a long entry is capped when collapsed and full when expanded"
    (let [value (str/join "\n" (mapv #(str "line-" %) (range 25)))
          render #(plain (r/render-codemode-call
                          "eval" {:code "($ \"f\")" :strings {:f value}}
                          th 42 {:expanded %}) 42)
          collapsed (render false)
          expanded (render true)]
      (is (some #(str/includes? % "$ \"f\":") collapsed))
      (is (some #(str/includes? % "... (+15 lines") collapsed))
      (is (not-any? #(str/includes? % "line-10") collapsed) "only the head")
      (is (some #(= "line-24" (str/trimr %)) expanded))
      (is (not-any? #(str/includes? % "toggle") expanded) "no hint when full")))
  (testing "keywordized names display as their exact strings"
    (let [lines (plain (r/render-codemode-call
                        "eval"
                        {:code "1"
                         :strings {(keyword "a/b") "slash"
                                   (keyword ":leading") "colon"
                                   (keyword "with space") "space"}}
                        th 120 {}) 120)]
      (is (some #(str/includes? % "$ \"a/b\":") lines))
      (is (some #(str/includes? % "$ \":leading\":") lines))
      (is (some #(str/includes? % "$ \"with space\":") lines))))
  (testing "no strings, an empty map and non-string values add nothing"
    (doseq [args [{:code "1"}
                  {:code "1" :strings {}}
                  {:code "1" :strings {:bad 42}}]]
      (let [lines (plain (r/render-codemode-call "eval" args th 120 {}) 120)]
        (is (= 1 (count lines)) (pr-str args))))))

(deftest test-eval-call-compacts-file-mutations
  (testing "write, edit and clj edit params collapse to path and ..."
    (let [code (str "(write \"notes.clj\" \"secret\\ncontent\")\n"
                    "(edit \"notes.clj\" \"old\" \"new\")\n"
                    "(clj/edit-form {:path \"notes.clj\" :form_type \"defn\""
                    " :form_identifier \"f\" :content \"(defn f [] 1)\"})")
          lines (plain (r/render-codemode-call "eval" {:code code} th 120 {}) 120)]
      (is (= ["eval $ (write \"notes.clj\" ...)"
              "(edit \"notes.clj\" ...)"
              "(clj/edit-form {:path \"notes.clj\" ...})"]
             (mapv str/trimr lines)))
      (is (not-any? #(str/includes? % "secret") lines))
      (is (not-any? #(str/includes? % "old") lines))))
  (testing "string payloads only consumed by elided mutation params do not render"
    (let [lines (plain (r/render-codemode-call
                        "eval"
                        {:code "(write \"a.clj\" ($ \"payload\"))"
                         :strings {:payload "secret body"}}
                        th 120 {:expanded true}) 120)]
      (is (= ["eval $ (write \"a.clj\" ...)"] (mapv str/trimr lines)))))
  (testing "strings still referenced outside elided params keep rendering"
    (let [lines (plain (r/render-codemode-call
                        "eval"
                        {:code "(println ($ \"keep\"))\n(write \"a.clj\" ($ \"drop\"))"
                         :strings {"keep" "shown" "drop" "hidden"}}
                        th 120 {:expanded true}) 120)]
      (is (some #(str/includes? % "shown") lines))
      (is (some #(str/includes? % "$ \"keep\":") lines))
      (is (not-any? #(str/includes? % "hidden") lines))
      (is (not-any? #(str/includes? % "$ \"drop\":") lines))))
  (testing "unrelated code and codemode keep their full arguments"
    (is (str/includes?
         (first (plain (r/render-codemode-call "eval" {:code "(println \"full\")"}
                                               th 120 {}) 120))
         "(println \"full\")"))
    (is (str/includes?
         (first (plain (r/render-codemode-call "codemode"
                                               {:code "(println \"full\")"}
                                               th 120 {}) 120))
         "(println \"full\")")))
  (testing "partial code still renders verbatim"
    (let [lines (plain (r/render-codemode-call
                        "eval" {:code "(write \"partial"} th 120 {}) 120)]
      (is (= 1 (count lines)))
      (is (str/includes? (first lines) "(write \"partial")))))

(deftest test-codemode-call-compacts-mutation-tools
  (testing "tools mutation calls collapse to path and ..."
    (let [code (str "(tools/edit {:path \"src/a.clj\" :edits [{:oldText \"x\" :newText \"y\"}]})\n"
                    "@(tools/call \"write\" {:path \"src/b.clj\" :content \"secret\"})\n"
                    "(tools/call! \"clojure_edit\" {:path \"c.clj\" :content \"(defn f [] 1)\"})\n"
                    "(tools/call :edit {:path \"d.clj\" :edits []})")
          lines (plain (r/render-codemode-call "codemode" {:code code} th 120 {}) 120)]
      (is (= ["codemode $ (tools/edit {:path \"src/a.clj\" ...})"
              "@(tools/call \"write\" {:path \"src/b.clj\" ...})"
              "(tools/call! \"clojure_edit\" {:path \"c.clj\" ...})"
              "(tools/call :edit {:path \"d.clj\" ...})"]
             (mapv str/trimr lines)))
      (is (not-any? #(str/includes? % "secret") lines))
      (is (not-any? #(str/includes? % "oldText") lines))))
  (testing "strings payload consumed by a compacted tool call is omitted"
    (let [lines (plain (r/render-codemode-call
                        "codemode"
                        {:code "(tools/write {:path \"a.clj\" :content ($ \"payload\")})"
                         :strings {:payload "secret body"}}
                        th 120 {:expanded true}) 120)]
      (is (= ["codemode $ (tools/write {:path \"a.clj\" ...})"]
             (mapv str/trimr lines))))))

(deftest test-render-code-call
  (testing "a custom label and suffix render like the codemode call"
    (let [lines (plain (r/render-code-call "clj eval $" "(+ 1 2)"
                                           (theme/fg th :dim "  :7888") th 60 {}) 60)]
      (is (= 1 (count lines)))
      (is (str/includes? (first lines) "clj eval $ (+ 1 2)"))
      (is (str/includes? (first lines) ":7888"))))
  (testing "multi-line code renders verbatim when collapsed"
    (let [code (str/join "\n" (mapv #(str "(println " % ")") (range 20)))
          lines (plain (r/render-code-call "clj eval $" code "" th 60 {:expanded false}) 60)]
      (is (= 20 (count lines)) "the whole payload, no cap")
      (is (str/starts-with? (first lines) "clj eval $ (println 0)"))
      (is (some #(str/includes? % "(println 7)") lines))
      (is (some #(str/includes? % "(println 19)") lines) "the tail renders")
      (is (not-any? #(str/includes? % "toggle") lines) "no expand hint")))
  (testing "expanded code renders verbatim"
    (let [code (str/join "\n" (mapv #(str "line " %) (range 12)))
          lines (plain (r/render-code-call "run" code "" th 60 {:expanded true}) 60)]
      (is (= 12 (count lines)))
      (is (str/includes? (peek lines) "line 11")))))

(defn- raw-line
  "Render a renderer result and return its single ANSI-bearing line (a wide
   width keeps a short call line unwrapped)."
  [comp width]
  (first (core/render comp width)))

(deftest test-code-call-highlighting
  (testing "the code argument is syntax-highlighted beyond the bold label"
    (let [code "(defn f [x] x)"
          codemode (raw-line (r/render-codemode-call "codemode" {:code code} th 120 {}) 120)
          clj-eval (raw-line (r/render-code-call "clj eval $" code "" th 120 {}) 120)
          kw-esc (theme/get-fg-ansi th :syntax-keyword)]
      (is (str/starts-with? codemode
                            (theme/fg th :tool-title (theme/bold "codemode $ "))))
      (is (str/starts-with? clj-eval
                            (theme/fg th :tool-title (theme/bold "clj eval $ "))))
      (is (str/includes? codemode kw-esc) "codemode code is syntax-highlighted")
      (is (str/includes? clj-eval kw-esc) "clj eval code is syntax-highlighted")))
  (testing "the language arity selects the grammar"
    (let [raw (raw-line (r/render-code-call "js $" "const x = 1;" "" "javascript"
                                            th 120 {}) 120)]
      (is (str/includes? raw (theme/get-fg-ansi th :syntax-keyword))
          "JavaScript keywords come from the JavaScript grammar")))
  (testing "the highlight cache lives in renderer state and keeps other keys"
    (let [state (atom {:timer-id :ticker})
          ctx #(hash-map :state @state :set-state! (fn [s] (reset! state s)))]
      (r/render-code-call "codemode $" "(defn f [x] x)" "" th 120 (ctx))
      (is (= :ticker (:timer-id @state)) "the tool ticker's key survives")
      (let [cache (get-in @state [:code-highlight :cache])]
        (is (some? cache))
        (r/render-code-call "codemode $" "(defn f [x] (inc x))" "" th 120 (ctx))
        (is (identical? cache (get-in @state [:code-highlight :cache]))
            "a second render reuses the cache atom"))))
  (testing "collapsed and expanded render the same call line"
    (let [code "(+ 1 2)"
          render #(raw-line (r/render-codemode-call "codemode" {:code code} th 120
                                                    {:expanded %}) 120)]
      (is (= (render false) (render true)))))
  (testing "a multi-line script keeps the prompt on its first line only"
    (let [code "(defn f [x]\n  x)"
          lines (plain (r/render-codemode-call "codemode" {:code code} th 120 {}) 120)]
      (is (= 2 (count lines)))
      (is (str/starts-with? (first lines) "codemode $ (defn f [x]"))
      (is (= "  x)" (str/trimr (second lines))))))
  (testing "a leading blank line is dropped instead of stranding the prompt"
    (let [code "\n  \n(+ 1 2)\n(+ 3 4)"
          lines (plain (r/render-code-call "clj eval $" code "" th 120 {}) 120)]
      (is (= 2 (count lines)))
      (is (str/starts-with? (first lines) "clj eval $ (+ 1 2)"))
      (is (= "(+ 3 4)" (str/trimr (second lines))))))
  (testing "blank-only code keeps the placeholder"
    (let [lines (plain (r/render-code-call "run" "\n  \n" "" th 120 {}) 120)]
      (is (= 1 (count lines)))
      (is (str/includes? (first lines) "run ...")))))

(deftest test-codemode-result
  (testing "output preview and inner-call summary render"
    (let [context {:details {:calls [{:tool "read" :ok true}
                                     {:tool "bash" :ok true}
                                     {:tool "bash" :ok false}]}}
          lines (plain (r/render-codemode-result "a\nb" false th 60 true 1000 2000 nil context) 60)]
      (is (some #(= "a" (str/trim %)) lines))
      (is (= "3 tool calls: bash ×2, read, 1 failed"
             (some #(when (str/includes? % "tool call") (str/trim %)) lines)))
      (is (not-any? #(str/includes? % "Took") lines)
          "the state line belongs to the component (tail line)")))
  (testing "no inner calls → no summary line"
    (let [lines (plain (r/render-codemode-result "x" false th 60 true 1000 2000 nil {}) 60)]
      (is (not-any? #(str/includes? % "tool call") lines))
      (is (not-any? #(str/includes? % "image") lines))
      (is (not-any? #(str/includes? % "Took") lines))))
  (testing "attached images get a count line"
    (let [one (plain (r/render-codemode-result "x" false th 60 true 1000 2000 nil
                                               {:details {:images 1}}) 60)
          two (plain (r/render-codemode-result "x" false th 60 true 1000 2000 nil
                                               {:details {:images 2}}) 60)]
      (is (some #(str/includes? % "1 image attached") one))
      (is (some #(str/includes? % "2 images attached") two))))
  (testing "truncation warns like bash"
    (let [trunc {:truncated-by :lines :shown-lines 2 :total-lines 99}
          lines (plain (r/render-codemode-result "a\nb" false th 80 true 1000 2000 trunc {}) 80)]
      (is (some #(str/includes? % "Truncated: showing the last 2 of 99 lines (2000 line limit)")
                lines))))
  (testing "a partial last line warns by bytes, not a one-line count"
    (let [trunc {:truncated-by :bytes :shown-lines 1 :total-lines 1
                 :output-bytes 16384 :last-line-partial true :last-line-bytes 20000
                 :max-bytes 16384}
          lines (plain (r/render-codemode-result "xxx" false th 100 true 1000 2000 trunc {}) 100)]
      (is (some #(str/includes? % "Truncated: showing last 16.0KB of line 1 (line is 19.5KB)")
                lines))))
  (testing "a stored result is named in a live warning"
    (let [trunc {:truncated-by :lines :shown-lines 2 :total-lines 99 :result-id 7}
          lines (plain (r/render-codemode-result "a\nb" false th 100 true 1000 2000 trunc
                                                 {:execution-started true}) 100)]
      (is (some #(str/includes? % "Stored result: (result 7 :offset 0)") lines))))
  (testing "a replayed result omits ephemeral output pointers"
    (let [trunc {:truncated-by :lines :shown-lines 2 :total-lines 99
                 :result-id 7 :full-output-path "/tmp/full.txt"}
          lines (plain (r/render-bash-result "a\nb" false th 100 true 1000 2000 trunc {}) 100)]
      (is (not-any? #(str/includes? % "Stored result") lines))
      (is (not-any? #(str/includes? % "Full output") lines))))
  (testing "the script's own truncation notice is stripped from the body"
    (let [trunc {:truncated-by :lines :shown-lines 2 :total-lines 99}
          content (str "a\nb\n\n[codemode output truncated: showing the last 2 of 99 "
                       "lines (2000 line limit). Print less or return distilled data instead.]")
          lines (plain (r/render-codemode-result content false th 100 true 1000 2000 trunc {}) 100)]
      (is (not-any? #(str/includes? % "Print less") lines)
          "the model-facing notice does not render twice")
      (is (some #(str/includes? % "Truncated: showing the last 2 of 99 lines (2000 line limit)")
                lines))))
  (testing "timestamps/details no longer render a state line here"
    (let [context {:details {:elapsed-ms 3400}}
          lines (plain (r/render-codemode-result "a" false th 60 true 1000 2000 nil context) 60)]
      (is (not-any? #(str/includes? % "Took") lines)
          "state-result-nodes owns the Took line (component tail line)"))))

(deftest test-codemode-result-mutations
  (testing "full mutation previews render before output"
    (let [context {:cwd "/proj"
                   :details {:mutations [{:path "/proj/src/a.clj"
                                          :diff " 1 a\n-2 b\n+2 B"}
                                         {:path "src/b.clj"
                                          :content "(defn g [] 1)"}]}}
          lines (plain (r/render-codemode-result "out" false th 60 false 1000 2000 nil context) 60)]
      (is (some #(str/includes? % "edit src/a.clj") lines))
      (is (some #(str/includes? % "-2 b") lines))
      (is (some #(str/includes? % "+2 B") lines))
      (is (some #(str/includes? % "write src/b.clj") lines))
      (is (some #(str/includes? % "(defn g [] 1)") lines))
      (is (some #(str/includes? % "out") lines)))))

(deftest test-eval-render-result
  (testing "defined, forgotten, source and failure summaries render"
    (let [context {:details {:defined [{:name "user/a"} {:name "user/b"}]
                             :forgotten ["user/old"]
                             :sources [{:id :core}]
                             :failures [{:file "bad.clj" :error "boom"}]}}
          lines (plain (r/render-eval-result "x" false th 60 true 1000 2000 nil context) 60)]
      (is (some #(str/includes? % "2 definitions defined: user/a, user/b") lines))
      (is (some #(str/includes? % "1 definition forgotten: user/old") lines))
      (is (some #(str/includes? % "1 eval source: core") lines))
      (is (some #(str/includes? % "1 eval failure") lines))))
  (testing "empty details renders only the shared body"
    (let [lines (plain (r/render-eval-result "x" false th 60 true 1000 2000 nil {}) 60)]
      (is (not-any? #(str/includes? % "definition") lines))
      (is (not-any? #(str/includes? % "eval source") lines))
      (is (not-any? #(str/includes? % "eval failure") lines))))
  (testing "a live truncated eval names the byte slice and stored result"
    (let [trunc {:truncated-by :bytes :shown-lines 1 :total-lines 1
                 :output-bytes 16384 :last-line-partial true :last-line-bytes 20000
                 :max-bytes 16384 :result-id 3}
          lines (plain (r/render-eval-result "xxx" false th 100 true 1000 2000 trunc
                                             {:execution-started true}) 100)]
      (is (some #(str/includes? % "Truncated: showing last 16.0KB of line 1 (line is 19.5KB)")
                lines))
      (is (some #(str/includes? % "Stored result: (result 3 :offset 0)") lines)))))

(deftest test-eval-render-result-mutations
  (testing "edit mutation shows the path and styled diff in collapsed mode"
    (let [context {:cwd "/proj"
                   :details {:mutations [{:path "/proj/src/a.clj"
                                          :diff " 1 alpha\n-2 beta\n+2 BETA\n 3 gamma"}]}}
          comp (r/render-eval-result "x" false th 60 false 1000 2000 nil context)
          lines (plain comp 60)
          raw (str/join "\n" (core/render comp 60))]
      (is (some #(str/includes? % "edit src/a.clj") lines))
      (is (some #(str/includes? % "-2 beta") lines))
      (is (some #(str/includes? % "+2 BETA") lines))
      (is (some #(str/includes? % " 1 alpha") lines))
      (is (str/includes? raw (theme/get-fg-ansi th :tool-diff-removed)))
      (is (str/includes? raw (theme/get-fg-ansi th :tool-diff-added)))
      (let [idx (first (keep-indexed (fn [i l]
                                       (when (str/includes? l "edit src/a.clj")
                                         i))
                                     lines))
            next-line (nth lines (inc idx))]
        (is (str/includes? next-line " 1 alpha")
            "the diff starts directly below the heading")
        (is (not (str/blank? next-line))))))
  (testing "edit diff survives a long collapsed output preview"
    (let [output (str/join "\n" (mapv #(str "out-" %) (range 30)))
          context {:cwd "/proj"
                   :details {:mutations [{:path "a.txt"
                                          :diff "-1 old\n+1 new"}]}}
          lines (plain (r/render-eval-result output false th 60 false 1000 2000 nil context) 60)]
      (is (some #(str/includes? % "+1 new") lines))
      (is (some #(str/includes? % "... (+") lines) "output still capped")))
  (testing "write mutation renders full syntax-highlighted content when collapsed"
    (let [content (str/join "\n" (mapv #(str "(defn f" % " [] " % ")") (range 15)))
          context {:cwd "/proj"
                   :details {:mutations [{:path "src/a.clj" :content content}]}}
          comp #(r/render-eval-result "wrote" false th 60 % 1000 2000 nil context)
          collapsed (plain (comp false) 60)
          expanded (plain (comp true) 60)
          raw (str/join "\n" (core/render (comp false) 60))]
      (is (some #(str/includes? % "write src/a.clj") collapsed))
      (is (str/includes? raw (theme/get-fg-ansi th :syntax-keyword))
          "write content is syntax-highlighted")
      (is (= 15 (count (filter #(str/includes? % "(defn f") collapsed))))
      (is (= 15 (count (filter #(str/includes? % "(defn f") expanded))))
      (is (some #(str/includes? % "(defn f14 [] 14)") collapsed))
      (is (not-any? #(str/includes? % "... (+") collapsed))
      (is (not-any? #(str/includes? % "... (+") expanded))))
  (testing "unknown write languages use tool-output color"
    (let [context {:cwd "/proj"
                   :details {:mutations [{:path "notes.txt" :content "plain text"}]}}
          comp (r/render-eval-result "ok" false th 60 true 1000 2000 nil context)
          lines (plain comp 60)
          raw (str/join "\n" (core/render comp 60))]
      (is (some #(str/includes? % "plain text") lines))
      (is (str/includes? raw (theme/get-fg-ansi th :tool-output)))))
  (testing "multiple mutations keep call order"
    (let [context {:cwd "/proj"
                   :details {:mutations [{:path "a.txt" :content "new"}
                                         {:path "b.clj"
                                          :diff "-1 a\n+1 b"}]}}
          lines (plain (r/render-eval-result "ok" false th 60 true 1000 2000 nil context) 60)
          first-idx #(first (keep-indexed (fn [i l] (when (str/includes? l %) i)) lines))]
      (is (< (first-idx "write a.txt") (first-idx "edit b.clj"))))))

(deftest test-eval-render-result-full-edit-diff
  (testing "a long multi-hunk edit diff renders in full in collapsed mode"
    (let [removed (mapv #(str "-" (+ 2 %) " old-" %) (range 24))
          added (mapv #(str "+" (+ 2 %) " new-" %) (range 24))
          diff (str/join "\n" (concat [" 1 head"] removed added [" 28 tail"]))
          context {:cwd "/proj"
                   :details {:mutations [{:path "a.clj" :diff diff}]}}
          lines (plain (r/render-eval-result "(no output)" false th 80 false 1000 2000 nil context) 80)
          diff-lines (filter #(re-find #"^[+-]\d+ " %) lines)]
      (is (= 48 (count diff-lines)) "every removed and added line renders")
      (is (some #(str/includes? % "-2 old-0") diff-lines))
      (is (some #(str/includes? % "+25 new-23") diff-lines))
      (is (some #(str/includes? % " 28 tail") lines))
      (is (not-any? #(str/includes? % "... (+") lines) "no collapsed preview hint"))))

(deftest test-state-result-nodes
  (testing "running shows Elapsed in the muted foreground, with no background"
    (let [raw (core/render (r/state-result-nodes th (System/currentTimeMillis) nil false) 60)]
      (is (= 2 (count raw)) "spacer + state line")
      (is (str/includes? (peek raw) (theme/get-fg-ansi th :muted)))
      (is (not-any? #(str/includes? % (theme/get-bg-ansi th :tool-pending-bg)) raw)
          "the tail line paints no status background")
      (is (str/includes? (utils/strip-ansi-codes (peek raw)) "Elapsed "))))
  (testing "done shows Took in the default color, with no background"
    (let [raw (core/render (r/state-result-nodes th 1000 3000 false) 60)]
      (is (not-any? #(str/includes? % (theme/get-bg-ansi th :tool-success-bg)) raw))
      (is (not (str/includes? (peek raw) (theme/get-fg-ansi th :success)))
          "success stays at the default foreground")
      (is (str/includes? (utils/strip-ansi-codes (peek raw)) "Took 2.0s"))))
  (testing "error shows the (!) marker in the error foreground, with no background"
    (let [raw (core/render (r/state-result-nodes th nil nil true) 60)]
      (is (str/includes? (peek raw) (theme/get-fg-ansi th :error)))
      (is (not-any? #(str/includes? % (theme/get-bg-ansi th :tool-error-bg)) raw))
      (is (= "(!)" (str/trim (utils/strip-ansi-codes (peek raw)))))))
  (testing "replayed success (no started-at, no error) renders nothing"
    (is (nil? (r/state-result-nodes th nil nil false))))
  (testing "the measured :elapsed-ms wins over the component timestamp span"
    (let [raw (core/render (r/state-result-nodes th 1000 2000 false 3400) 60)]
      (is (str/includes? (utils/strip-ansi-codes (peek raw)) "Took 3.4s")))))
