(ns kmet.app.libs.test-path
  "Shared path helpers: /new folder resolution and directory-only argument
   completion."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :as t :refer [deftest is testing]]
            [kmet.app.libs.path :as path]
            [kmet.test-tmp :as test-tmp]))

(deftest folder-completions-test
  (let [root (test-tmp/temp-dir! "test-folder-completions-")
        base (str (fs/create-dirs (fs/path root "base")))]
    (fs/create-dirs (fs/path base "alpha"))
    (fs/create-dirs (fs/path base "alpha" "inner"))
    (fs/create-dirs (fs/path base "alpine" "inner"))
    (fs/create-dirs (fs/path base "space dir"))
    (fs/create-dirs (fs/path base ".hidden"))
    (fs/write-lines (fs/path base "alpha.txt") ["not a folder"])
    (testing "only matching directories are suggested, with a trailing slash"
      (is (= [{:value "alpha/" :label "alpha/"}
              {:value "alpine/" :label "alpine/"}]
             (path/folder-completions base "al"))))
    (testing "a directory prefix is entered and preserved"
      (is (= [{:value "alpine/inner/" :label "inner/"}]
             (path/folder-completions base "alpine/")))
      (is (= [{:value "./alpha/" :label "alpha/"}
              {:value "./alpine/" :label "alpine/"}]
             (path/folder-completions base "./al"))))
    (testing "a matching directory with whitespace completes quoted"
      (is (= [{:value "\"space dir/\"" :label "space dir/"}]
             (path/folder-completions base "sp")))
      (is (= [{:value "\"space dir/\"" :label "space dir/"}]
             (path/folder-completions base "\"sp"))))
    (testing "hidden directories match a dot prefix and files never match"
      (is (= [{:value ".hidden/" :label ".hidden/"}]
             (path/folder-completions base ".h")))
      (is (nil? (path/folder-completions base "alpha.txt"))))
    (testing "absolute and parent-relative prefixes complete"
      (let [alpha (str (fs/normalize (fs/absolutize (fs/path base "alpha"))))]
        (is (= [{:value (str (str/replace alpha "\\" "/") "/inner/")
                 :label "inner/"}]
               (path/folder-completions base (str alpha "/")))))
      (is (some #(= "../base/" (:value %))
                (path/folder-completions base "../"))))))

(deftest resolve-folder-test
  (let [base (str (fs/create-dirs (test-tmp/temp-dir! "test-resolve-folder-")))]
    (testing "absent or blank argument keeps the client folder"
      (is (= (str (fs/normalize (fs/absolutize base)))
             (path/resolve-folder base nil)))
      (is (= (str (fs/normalize (fs/absolutize base)))
             (path/resolve-folder base "  "))))
    (testing "relative path joins the base and absolute path passes through"
      (is (= (str (fs/normalize (fs/absolutize (fs/path base "sub"))))
             (path/resolve-folder base "sub")))
      (let [abs (str (fs/normalize (fs/absolutize (fs/path base "other"))))]
        (is (= abs (path/resolve-folder base abs)))))
    (testing "~ expands to home"
      (is (= (str (fs/normalize (fs/absolutize (fs/home))))
             (path/resolve-folder base "~"))))))
