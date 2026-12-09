(ns kmet.app.session.test-bash-text
  "The provider-visible text of a bash session entry."
  (:require [clojure.string :as str]
            [clojure.test :as t]
            [kmet.app.session.bash-text :as bash-text]))

(t/deftest test-bash-entry-text
  (t/testing "derived from the entry's command/output (pi: bashExecutionToText)"
    (let [text (bash-text/bash-entry-text {:command "ls" :output "a\nb" :exit-code 0})]
      (t/is (str/includes? text "Ran `ls`"))
      (t/is (str/includes? text "a\nb")))
    (t/is (str/includes? (bash-text/bash-entry-text {:command "ls" :output "o" :exit-code 3})
                         "Command exited with code 3")
          "a non-zero exit is reported")
    (t/is (str/includes? (bash-text/bash-entry-text {:command "ls" :output "o" :cancelled true})
                         "(command cancelled)")))
  (t/testing "an explicit text block vector wins — a context edit's replacement"
    (t/is (= "replacement"
             (bash-text/bash-entry-text {:command "ls" :output "original"
                                         :content [{:type :text :text "replacement"}]})))
    (t/is (str/includes? (bash-text/bash-entry-text
                          {:command "ls" :content [{:content ""}]})
                         "Ran `ls`")
          "other block shapes still derive from the command")
    (t/is (= "" (bash-text/bash-entry-text
                 {:command "ls" :output "original" :content [{:type :text :text ""}]}))
          "an empty text replacement is still a replacement (the block type,
           not the emptiness, decides)")))
